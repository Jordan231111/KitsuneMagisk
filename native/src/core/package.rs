use crate::consts::{APP_PACKAGE_NAME, APP_VERSION_CODE, PROTOCOL_VERSION};
use crate::daemon::{AID_APP_END, AID_APP_START, AID_USER_OFFSET, MagiskD, to_app_id, to_user_id};
use crate::ffi::{DbEntryKey, get_magisk_tmp, install_apk, uninstall_pkg};
use base::{
    BufReadExt, Directory, FsPathBuilder, LoggedResult, ReadExt, ResultExt, Utf8CStrBuf,
    Utf8CString, cstr, error, fd_get_attr, libc, log_err, warn,
};
use bit_set::BitSet;
use nix::errno::Errno;
use nix::fcntl::OFlag;
use nix::sys::stat::SFlag;
use std::collections::{BTreeMap, BTreeSet};
use std::fs::File;
use std::io;
use std::io::{Cursor, Read, Seek, SeekFrom};
use std::os::fd::AsRawFd;
use std::time::Duration;

const EOCD_MAGIC: u32 = 0x06054B50;
const APK_SIGNING_BLOCK_MAGIC: [u8; 16] = *b"APK Sig Block 42";
const SIGNATURE_SCHEME_V2_MAGIC: u32 = 0x7109871A;
const PACKAGES_XML: &str = "/data/system/packages.xml";

macro_rules! bad_apk {
    ($msg:literal) => {
        io::Error::new(io::ErrorKind::InvalidData, concat!("cert: ", $msg))
    };
}

/*
 * A v2/v3 signed APK has the format as following
 *
 * +---------------+
 * | zip content   |
 * +---------------+
 * | signing block |
 * +---------------+
 * | central dir   |
 * +---------------+
 * | EOCD          |
 * +---------------+
 *
 * Scan from end of file to find EOCD, and figure our way back to the
 * offset of the signing block. Next, directly extract the certificate
 * from the v2 signature block.
 *
 * All structures above are mostly just for documentation purpose.
 *
 * This method extracts the first certificate of the first signer
 * within the APK v2 signature block.
 */
fn read_certificate(apk: &mut File, version: i32) -> io::Result<Vec<u8>> {
    let mut u64_val = 0u64;

    // Find EOCD
    for i in 0u16.. {
        let mut comment_sz = 0u16;
        apk.seek(SeekFrom::End(-(size_of_val(&comment_sz) as i64) - i as i64))?;
        apk.read_pod(&mut comment_sz)?;

        if comment_sz == i {
            apk.seek(SeekFrom::Current(-22))?;
            let mut magic = 0u32;
            apk.read_pod(&mut magic)?;
            if magic == EOCD_MAGIC {
                break;
            }
        }
        if i == 0xffff {
            Err(bad_apk!("invalid APK format"))?;
        }
    }

    // We are now at EOCD + sizeof(magic)
    // Seek and read central_dir_off to find the start of the central directory
    let mut central_dir_off = 0u32;
    apk.seek(SeekFrom::Current(12))?;
    apk.read_pod(&mut central_dir_off)?;

    // Code for parse APK comment to get version code
    if version >= 0 {
        let mut comment_sz = 0u16;
        apk.read_pod(&mut comment_sz)?;
        let mut comment = vec![0u8; comment_sz as usize];
        apk.read_exact(&mut comment)?;
        let mut comment = Cursor::new(&comment);
        let mut apk_ver = 0;
        let mut protocol = 0;
        comment.for_each_prop(|k, v| {
            if k == "versionCode" {
                apk_ver = v.parse::<i32>().unwrap_or(0);
            } else if k == "protocolVersion" {
                protocol = v.parse::<i32>().unwrap_or(0);
            }
            true
        });
        if version > apk_ver {
            Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "APK version too low",
            ))?;
        }
        if protocol != PROTOCOL_VERSION {
            Err(io::Error::new(
                io::ErrorKind::Unsupported,
                "incompatible manager protocol",
            ))?;
        }
    }

    // A v2 field starts with a 32-bit byte count. Never follow a nested
    // length beyond its own enclosing record.
    fn field_end(apk: &mut File, limit: u64) -> io::Result<u64> {
        let pos = apk.stream_position()?;
        if pos + 4 > limit {
            Err(bad_apk!("truncated signing field"))?;
        }
        let mut len = 0u32;
        apk.read_pod(&mut len)?;
        let end = pos + 4 + u64::from(len);
        if end > limit {
            Err(bad_apk!("invalid signing field length"))?;
        }
        Ok(end)
    }

    let cd = u64::from(central_dir_off);
    let seq_end = cd
        .checked_sub(24)
        .ok_or_else(|| bad_apk!("invalid central directory"))?;
    apk.seek(SeekFrom::Start(seq_end))?;
    apk.read_pod(&mut u64_val)?;
    let mut magic = [0u8; 16];
    apk.read_exact(&mut magic)?;
    if magic != APK_SIGNING_BLOCK_MAGIC {
        Err(bad_apk!("invalid signing block magic"))?;
    }
    if u64_val < 24 || u64_val > cd - 8 {
        Err(bad_apk!("invalid signing block size"))?;
    }
    let mut cur = cd - u64_val;
    apk.seek(SeekFrom::Start(cur - 8))?;
    let mut signing_blk_sz = 0u64;
    apk.read_pod(&mut signing_blk_sz)?;
    if signing_blk_sz != u64_val {
        Err(bad_apk!("invalid signing block size"))?;
    }

    // Scan the entire sequence, including padding and any newer Android
    // scheme IDs. Only the first signer of the unique v2 block supplies a cert.
    let mut v2_cert = None;
    while cur < seq_end {
        if seq_end - cur < 12 {
            Err(bad_apk!("truncated id-value pair"))?;
        }
        apk.read_pod(&mut u64_val)?;
        if u64_val < 4 || u64_val > seq_end - cur - 8 {
            Err(bad_apk!("invalid id-value pair length"))?;
        }
        let pair_end = cur + 8 + u64_val;
        let mut id = 0u32;
        apk.read_pod(&mut id)?;
        if id == SIGNATURE_SCHEME_V2_MAGIC {
            if v2_cert.is_some() {
                Err(bad_apk!("duplicate signature scheme v2 block"))?;
            }
            let signers = field_end(apk, pair_end)?;
            let signer = field_end(apk, signers)?;
            let data = field_end(apk, signer)?;
            let digests = field_end(apk, data)?;
            apk.seek(SeekFrom::Start(digests))?;
            let certificates = field_end(apk, data)?;
            let first = field_end(apk, certificates)?;
            let len = first - apk.stream_position()?;
            // A leaf certificate is normally a few KiB. Bound allocation even
            // when all outer lengths refer to a very large file.
            if !(1..=1024 * 1024).contains(&len) {
                Err(bad_apk!("invalid certificate length"))?;
            }
            let mut cert = vec![0; len as usize];
            apk.read_exact(&mut cert)?;
            v2_cert = Some(cert);
        }
        cur = apk.seek(SeekFrom::Start(pair_end))?;
    }
    v2_cert.ok_or_else(|| bad_apk!("cannot find certificate"))
}

fn find_apk_path_in(dir: &mut Directory, parent: &str, pkg: &str) -> LoggedResult<Utf8CString> {
    while let Some(e) = dir.read()? {
        if !e.is_dir() {
            continue;
        }
        // Walk the open directory, retaining each PackageManager path component.
        // Resolving the descriptor via procfs can fail during early startup.
        let name: &str = e.name();
        let name_bytes = name.as_bytes();
        if name_bytes.starts_with(pkg.as_bytes()) && name_bytes.get(pkg.len()) == Some(&b'-') {
            return Ok(format!("{parent}/{name}/base.apk").into());
        }
        if name_bytes.starts_with(b"~~") {
            let path = format!("{parent}/{name}");
            // PackageManager can remove another package between readdir and
            // openat, especially while hiding/restoring the manager itself.
            let mut child = match e.open_as_dir() {
                Ok(child) => child,
                Err(err) if err.errno == Errno::ENOENT => continue,
                Err(err) => return Err(err.into()),
            };
            let apk = find_apk_path_in(&mut child, &path, pkg)?;
            if !apk.is_empty() {
                return Ok(apk);
            }
        }
    }
    Ok(Utf8CString::default())
}

fn find_apk_path(pkg: &str) -> LoggedResult<Utf8CString> {
    let root = cstr!("/data/app");
    find_apk_path_in(&mut Directory::open(root)?, root, pkg)
}

enum Status {
    Installed,
    NotInstalled,
    CertMismatch,
    Incompatible,
    Unavailable,
}

pub struct ManagerInfo {
    stub_apk_fd: Option<File>,
    trusted_cert: Vec<u8>,
    repackaged_app_id: i32,
    repackaged_pkg: String,
    repackaged_cert: Vec<u8>,
    tracked_files: BTreeMap<i32, TrackedFile>,
}

impl Default for ManagerInfo {
    fn default() -> Self {
        ManagerInfo {
            stub_apk_fd: None,
            trusted_cert: Vec::new(),
            repackaged_app_id: -1,
            repackaged_pkg: String::new(),
            repackaged_cert: Vec::new(),
            tracked_files: BTreeMap::new(),
        }
    }
}

#[derive(Default, PartialEq)]
struct FileIdentity {
    device: u64,
    inode: u64,
    owner: u32,
    timestamp: Duration,
}

impl FileIdentity {
    #[allow(clippy::unnecessary_cast)]
    fn from_attr(attr: &base::FileAttr) -> Self {
        let st = &attr.st;
        Self {
            device: st.st_dev as u64,
            inode: st.st_ino as u64,
            owner: st.st_uid,
            timestamp: Duration::new(st.st_ctime as u64, st.st_ctime_nsec as u32),
        }
    }
}

#[derive(Default)]
struct TrackedFile {
    path: Utf8CString,
    identity: FileIdentity,
}

impl TrackedFile {
    fn new(path: Utf8CString) -> TrackedFile {
        let attr = match path.get_attr() {
            Ok(attr) => attr,
            Err(_) => return TrackedFile::default(),
        };
        TrackedFile {
            path,
            identity: FileIdentity::from_attr(&attr),
        }
    }

    fn is_same(&self) -> bool {
        if self.path.is_empty() {
            return false;
        }
        let attr = match self.path.get_attr() {
            Ok(attr) => attr,
            Err(_) => return false,
        };
        attr.is_file() && FileIdentity::from_attr(&attr) == self.identity
    }
}

impl ManagerInfo {
    fn check_dyn(&mut self, daemon: &MagiskD, user: i32, pkg: &str) -> Status {
        let apk = cstr::buf::default()
            .join_path(daemon.app_data_dir())
            .join_path_fmt(user)
            .join_path(pkg)
            .join_path("dyn")
            .join_path("current.apk");
        let identity;
        let cert = match apk
            .open(OFlag::O_RDONLY | OFlag::O_CLOEXEC | OFlag::O_NOFOLLOW | OFlag::O_NONBLOCK)
        {
            Ok(mut fd) => {
                let Ok(attr) = fd_get_attr(fd.as_raw_fd()) else {
                    return Status::Unavailable;
                };
                if !attr.is_file() {
                    return Status::Unavailable;
                }
                identity = FileIdentity::from_attr(&attr);
                match read_certificate(&mut fd, APP_VERSION_CODE) {
                    Ok(cert) => cert,
                    Err(e) if e.kind() == io::ErrorKind::Unsupported => {
                        warn!("pkg: {}", e);
                        return Status::Incompatible;
                    }
                    Err(e) => {
                        warn!("pkg: {}", e);
                        vec![]
                    }
                }
            }
            Err(_) => {
                warn!("pkg: no dyn APK, ignore");
                return Status::NotInstalled;
            }
        };

        if cert.is_empty() || cert != self.trusted_cert {
            error!("pkg: dyn APK signature mismatch: {}", apk);
            return Status::CertMismatch;
        }

        // Bind the cached record to the actual file we read. A replacement
        // between open and publication has never been verified.
        let uid = daemon.get_package_uid(user, pkg);
        let tracked = TrackedFile {
            path: apk.to_owned(),
            identity,
        };
        if uid < 0
            || to_user_id(uid) != user
            || uid as u32 != tracked.identity.owner
            || !tracked.is_same()
        {
            return Status::Unavailable;
        }
        self.repackaged_app_id = to_app_id(uid);
        self.tracked_files.insert(user, tracked);
        Status::Installed
    }

    fn check_stub(&mut self, user: i32, pkg: &str) -> Status {
        let Ok(apk) = find_apk_path(pkg) else {
            return Status::Unavailable;
        };
        if apk.is_empty() {
            return Status::NotInstalled;
        }

        let cert = match apk.open(OFlag::O_RDONLY | OFlag::O_CLOEXEC) {
            Ok(mut fd) => read_certificate(&mut fd, -1).log().unwrap_or_default(),
            Err(_) => return Status::NotInstalled,
        };

        if cert.is_empty() || (pkg == self.repackaged_pkg && cert != self.repackaged_cert) {
            error!("pkg: repackaged APK signature invalid: {}", apk);
            uninstall_pkg(&apk);
            return Status::CertMismatch;
        }

        self.repackaged_pkg.clear();
        self.repackaged_pkg.push_str(pkg);
        self.repackaged_cert = cert;
        self.tracked_files.insert(user, TrackedFile::new(apk));
        Status::Installed
    }

    fn check_orig(&mut self, user: i32) -> Status {
        let Ok(apk) = find_apk_path(APP_PACKAGE_NAME) else {
            return Status::Unavailable;
        };
        if apk.is_empty() {
            return Status::NotInstalled;
        }

        let cert = match apk.open(OFlag::O_RDONLY | OFlag::O_CLOEXEC) {
            Ok(mut fd) => match read_certificate(&mut fd, APP_VERSION_CODE) {
                Ok(cert) => cert,
                Err(e) if e.kind() == io::ErrorKind::Unsupported => {
                    warn!("pkg: {}", e);
                    return Status::Incompatible;
                }
                Err(e) => {
                    warn!("pkg: {}", e);
                    vec![]
                }
            },
            Err(_) => return Status::NotInstalled,
        };

        if cert.is_empty() || cert != self.trusted_cert {
            error!("pkg: APK signature mismatch: {}", apk);
            #[cfg(all(feature = "check-signature", not(debug_assertions)))]
            {
                uninstall_pkg(cstr!(APP_PACKAGE_NAME));
                return Status::CertMismatch;
            }
        }

        self.tracked_files.insert(user, TrackedFile::new(apk));
        Status::Installed
    }

    fn install_stub(&mut self) {
        if let Some(ref mut stub_fd) = self.stub_apk_fd {
            // Copy the stub APK
            let tmp_apk = cstr!("/data/stub.apk");
            let result = || -> LoggedResult<()> {
                {
                    let mut tmp_apk_file = tmp_apk.create(
                        OFlag::O_WRONLY | OFlag::O_CREAT | OFlag::O_TRUNC | OFlag::O_CLOEXEC,
                        0o600,
                    )?;
                    io::copy(stub_fd, &mut tmp_apk_file)?;
                }
                // Seek the fd back to start
                stub_fd.seek(SeekFrom::Start(0))?;
                Ok(())
            }();
            if result.is_ok() {
                install_apk(tmp_apk);
            }
        }
    }

    fn get_manager(&mut self, daemon: &MagiskD, user: i32, mut install: bool) -> (i32, &str) {
        let db_pkg = daemon.get_db_string(DbEntryKey::SuManager);

        // If database changed, always re-check files
        if db_pkg != self.repackaged_pkg {
            self.tracked_files.remove(&user);
        }

        if let Some(file) = self.tracked_files.get(&user)
            && file.is_same()
        {
            // no APK
            if &file.path == PACKAGES_XML {
                if install && !daemon.is_emulator {
                    self.install_stub();
                }
                return (-1, "");
            }
            // dyn APK is still the same
            if file.path.starts_with(daemon.app_data_dir().as_str()) {
                return (file.identity.owner as i32, &self.repackaged_pkg);
            }
            // stub APK is still the same
            if !self.repackaged_pkg.is_empty() {
                return if matches!(
                    self.check_dyn(daemon, user, self.repackaged_pkg.clone().as_str()),
                    Status::Installed
                ) {
                    (
                        user * AID_USER_OFFSET + self.repackaged_app_id,
                        &self.repackaged_pkg,
                    )
                } else {
                    (-1, "")
                };
            }
            // orig APK is still the same
            let uid = daemon.get_package_uid(user, APP_PACKAGE_NAME);
            return if uid < 0 {
                (-1, "")
            } else {
                (uid, APP_PACKAGE_NAME)
            };
        }

        if !db_pkg.is_empty() {
            match self.check_stub(user, &db_pkg) {
                Status::Installed => {
                    return if matches!(self.check_dyn(daemon, user, &db_pkg), Status::Installed) {
                        (
                            user * AID_USER_OFFSET + self.repackaged_app_id,
                            &self.repackaged_pkg,
                        )
                    } else {
                        (-1, "")
                    };
                }
                Status::NotInstalled => {
                    daemon.rm_db_string(DbEntryKey::SuManager).ok();
                }
                Status::CertMismatch => {
                    install = true;
                    daemon.rm_db_string(DbEntryKey::SuManager).ok();
                }
                Status::Incompatible | Status::Unavailable => return (-1, ""),
            }
        }

        self.repackaged_pkg.clear();
        self.repackaged_cert.clear();

        match self.check_orig(user) {
            Status::Installed => {
                let uid = daemon.get_package_uid(user, APP_PACKAGE_NAME);
                return if uid < 0 {
                    (-1, "")
                } else {
                    (uid, APP_PACKAGE_NAME)
                };
            }
            Status::CertMismatch => install = true,
            // A valid but incompatible manager must not be uninstalled or replaced.
            Status::Incompatible | Status::Unavailable => return (-1, ""),
            Status::NotInstalled => {}
        }

        // If we cannot find any manager, track packages.xml for new package installs
        self.tracked_files
            .insert(user, TrackedFile::new(PACKAGES_XML.into()));

        if install && !daemon.is_emulator {
            self.install_stub();
        }
        (-1, "")
    }
}

impl MagiskD {
    fn get_package_uid(&self, user: i32, pkg: &str) -> i32 {
        let path = cstr::buf::default()
            .join_path(self.app_data_dir())
            .join_path_fmt(user)
            .join_path(pkg);
        path.get_attr()
            .map(|attr| attr.st.st_uid as i32)
            .unwrap_or(-1)
    }

    pub fn preserve_stub_apk(&self) {
        let mut info = self.manager_info.lock();

        let apk = cstr::buf::default()
            .join_path(get_magisk_tmp())
            .join_path("stub.apk");

        if let Ok(mut fd) = apk.open(OFlag::O_RDONLY | OFlag::O_CLOEXEC) {
            info.trusted_cert = read_certificate(&mut fd, APP_VERSION_CODE)
                .log()
                .unwrap_or_default();
            // Seek the fd back to start
            fd.seek(SeekFrom::Start(0)).log_ok();
            info.stub_apk_fd = Some(fd);
        }

        apk.remove().log_ok();
    }

    pub fn get_manager_uid(&self, user: i32) -> i32 {
        let mut info = self.manager_info.lock();
        let (uid, _) = info.get_manager(self, user, false);
        uid
    }

    pub fn manager_needs_mounts(&self, uid: i32) -> bool {
        let user = crate::daemon::to_user_id(uid);
        let mut info = self.manager_info.lock();
        let (verified, _) = info.get_manager(self, user, false);
        if verified == uid {
            return true;
        }
        // A registered, certificate-checked stub must keep the mount namespace
        // while it seeds dyn/current.apk on first launch or repairs that payload.
        // This is visibility only: get_manager_uid still verifies the full APK
        // before SU authorization or provider manager identity is granted.
        !info.repackaged_pkg.is_empty()
            && !info.repackaged_cert.is_empty()
            && self.get_package_uid(user, &info.repackaged_pkg) == uid
    }

    pub fn get_manager(&self, user: i32, install: bool) -> (i32, String) {
        let mut info = self.manager_info.lock();
        let (uid, pkg) = info.get_manager(self, user, install);
        (uid, pkg.to_string())
    }

    pub fn ensure_manager(&self) {
        let mut info = self.manager_info.lock();
        let _ = info.get_manager(self, 0, true);
    }

    // A partial scan cannot establish that a package has been uninstalled.
    pub fn get_app_no_list(&self) -> LoggedResult<(BitSet, BTreeSet<i32>)> {
        let mut apps = BitSet::new();
        let mut users = BTreeSet::new();
        let mut root = Directory::open(self.app_data_dir())?;
        while let Some(entry) = root.read()? {
            let name = entry.name().as_str();
            if !name.bytes().all(|b| b.is_ascii_digit()) {
                continue;
            }
            let user = name.parse::<i32>()?;
            let mut dir = if self.sdk_int < 24 && name == "0" && entry.is_symlink() {
                // Android 6 installd links /data/user/0 to /data/data/.
                let mut target = cstr::buf::default();
                entry.read_link(&mut target)?;
                if !matches!(target.as_str(), "/data/data" | "/data/data/") {
                    return log_err!("pkg: unexpected primary user directory");
                }
                Directory::open(cstr!("/data/data"))?
            } else {
                entry.open_as_dir()?
            };

            let mut populated = false;
            while let Some(package) = dir.read()? {
                let st = package.get_stat()?;
                if SFlag::from_bits_truncate(st.st_mode as libc::mode_t) != SFlag::S_IFDIR {
                    continue;
                }
                let uid = st.st_uid as i32;
                let app_id = to_app_id(uid);
                if (AID_APP_START..=AID_APP_END).contains(&app_id) {
                    if to_user_id(uid) != user {
                        return log_err!("pkg: inconsistent package owner for user {user}");
                    }
                    apps.insert((app_id - AID_APP_START) as usize);
                    populated = true;
                }
            }
            if !populated || !users.insert(user) {
                return log_err!("pkg: incomplete package inventory for user {user}");
            }
        }
        if !users.contains(&0) {
            return log_err!("pkg: missing primary user inventory");
        }
        Ok((apps, users))
    }
}
