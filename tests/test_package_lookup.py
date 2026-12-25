"""Run the production package lookup with a disappearing directory entry."""
from pathlib import Path
import os
import re
import sqlite3
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class PackageLookupTest(unittest.TestCase):
    @unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                         "Requires configured ONDK")
    def test_bootstrap_identity_and_su_cache_lifetime(self):
        package = (ROOT / "native/src/core/package.rs").read_text()
        daemon = (ROOT / "native/src/core/su/daemon.rs").read_text()
        identity = package[package.index("#[derive(Default, PartialEq)]\nstruct FileIdentity"):
                           package.index("#[derive(Default)]\nstruct TrackedFile")]
        cache = daemon[daemon.index("        let previous = self.cached_su_info.lock()"):
                       daemon.index('    #[cfg(feature = "su-check-db")]')]
        # Hold time fixed inside the reuse window. Only the file attributes,
        # database decision and mutex adapters are supplied by this harness.
        program = r'''
use std::sync::{Arc, Mutex, MutexGuard};
use std::time::Duration;
mod base {
    #[derive(Default)]
    pub struct FileAttr { pub st: Stat }
    #[derive(Default)]
    pub struct Stat {
        pub st_dev: u64, pub st_ino: u64, pub st_uid: u32,
        pub st_ctime: i64, pub st_ctime_nsec: i64,
    }
}
''' + identity + r'''
struct Lock<T>(Mutex<T>);
impl<T> Lock<T> { fn lock(&self) -> MutexGuard<'_,T> { self.0.lock().unwrap() } }
struct Access;
impl Access { fn is_fresh(&self) -> bool { true } }
struct Decision { uid: i32, eval_uid: i32, allowed: bool, access: Lock<Access> }
fn decision(uid: i32, eval_uid: i32, allowed: bool) -> Arc<Decision> {
    Arc::new(Decision { uid, eval_uid, allowed, access: Lock(Mutex::new(Access)) })
}
struct Daemon { cached_su_info: Lock<Arc<Decision>>, manager_present: bool }
impl Daemon {
    fn build_su_info(&self, uid: i32) -> Arc<Decision> {
        decision(uid, -1, self.manager_present)
    }
    fn request(&self, uid: i32) -> Arc<Decision> {
''' + cache + r'''
}
fn main() {
    let mut a = base::FileAttr::default();
    a.st.st_ino = 71;
    a.st.st_uid = 10123;
    let known = FileIdentity::from_attr(&a);
    for field in 0..5 {
        let mut changed = base::FileAttr::default();
        changed.st.st_ino = 71;
        changed.st.st_uid = 10123;
        match field {
            0 => changed.st.st_dev += 1,
            1 => changed.st.st_ino += 1,
            2 => changed.st.st_uid += 1,
            3 => changed.st.st_ctime += 1,
            _ => changed.st.st_ctime_nsec += 1,
        }
        assert!(FileIdentity::from_attr(&changed) != known);
    }
    let uid = 10123;
    let mut d = Daemon { cached_su_info: Lock(Mutex::new(decision(-1,-1,false))), manager_present:true };
    assert!(d.request(uid).allowed);
    d.manager_present=false;
    assert!(!d.request(uid).allowed);
    d.manager_present=true;
    assert!(d.request(uid).allowed);
    // An ordinary explicit denial still takes precedence while fresh.
    let denial = decision(uid, uid, false);
    *d.cached_su_info.lock() = denial.clone();
    assert!(Arc::ptr_eq(&denial, &d.request(uid)));
}
'''
        with tempfile.TemporaryDirectory(prefix="manager-authorization-") as folder:
            path = Path(folder) / "lifetime.rs"
            path.write_text(program)
            binary = path.with_suffix("")
            subprocess.run([sys.executable, str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                            str(path), "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True, timeout=10)

    @unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                         "Requires configured ONDK")
    def test_package_removal_does_not_hide_another_installed_manager(self):
        source = (ROOT / "native/src/core/package.rs").read_text()
        lookup = source[source.index("fn find_apk_path_in("):source.index("\nenum Status")]
        # Adapt only the filesystem/string boundary. The lookup is unchanged.
        harness = r'''
#![allow(dead_code, non_camel_case_types)]
use std::collections::VecDeque;
type Utf8CString = String;
type LoggedResult<T> = Result<T, Error>;
macro_rules! cstr { ($s:literal) => { $s }; }
#[derive(Debug, PartialEq, Clone, Copy)]
enum Errno { ENOENT, EACCES }
#[derive(Debug)]
struct Error { errno: Errno }
struct Entry { name: String, child: Result<Directory, Error> }
impl Entry {
    fn name(&self) -> &str { &self.name }
    fn is_dir(&self) -> bool { true }
    fn open_as_dir(self) -> LoggedResult<Directory> { self.child }
}
struct Directory { entries: VecDeque<Entry> }
impl Directory {
    fn open(_: &str) -> LoggedResult<Self> { unreachable!() }
    fn read(&mut self) -> LoggedResult<Option<Entry>> { Ok(self.entries.pop_front()) }
    fn new(entries: Vec<Entry>) -> Self { Self { entries: entries.into() } }
}
fn entry(name: &str, children: Vec<Entry>) -> Entry {
    Entry { name: name.into(), child: Ok(Directory::new(children)) }
}
fn missing(errno: Errno) -> Entry {
    Entry { name: "~~removed-original".into(), child: Err(Error { errno }) }
}
'''
        main = r'''
fn main() {
    let pkg = "repackaged.io.github.jordan231111.magisk";
    let manager = || entry("~~hidden", vec![entry(&format!("{pkg}-token"), vec![])]);
    // The original package was listed, then removed before openat.
    let mut dir = Directory::new(vec![missing(Errno::ENOENT), manager()]);
    assert_eq!(find_apk_path_in(&mut dir, "/data/app", pkg).unwrap(),
               format!("/data/app/~~hidden/{pkg}-token/base.apk"));
    let mut dir = Directory::new(vec![entry("~~empty", vec![]), entry("~~outer", vec![manager()])]);
    assert_eq!(find_apk_path_in(&mut dir, "/data/app", pkg).unwrap(),
               format!("/data/app/~~outer/~~hidden/{pkg}-token/base.apk"));
    // Pre-Android 11 layout and exact package-prefix boundaries.
    let mut dir = Directory::new(vec![entry(pkg, vec![]),
        entry(&format!("{pkg}.other-token"), vec![]), entry(&format!("{pkg}-legacy"), vec![])]);
    assert_eq!(find_apk_path_in(&mut dir, "/data/app", pkg).unwrap(),
               format!("/data/app/{pkg}-legacy/base.apk"));
    let mut dir = Directory::new(vec![missing(Errno::ENOENT)]);
    assert!(find_apk_path_in(&mut dir, "/data/app", pkg).unwrap().is_empty());
    // A failed scan must remain an error, not a claim that the manager is absent.
    let mut dir = Directory::new(vec![missing(Errno::EACCES), manager()]);
    assert_eq!(find_apk_path_in(&mut dir, "/data/app", pkg).unwrap_err().errno, Errno::EACCES);
}
'''
        with tempfile.TemporaryDirectory(prefix="kitsune-package-lookup-") as directory:
            path = Path(directory)
            (path / "test.rs").write_text(harness + lookup + main)
            result = subprocess.run([sys.executable, str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                                     str(path / "test.rs"), "-o", str(path / "test")],
                                    capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stdout + result.stderr)
            subprocess.run([str(path / "test")], check=True, timeout=10)

    @unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                         "Requires configured ONDK")
    def test_only_complete_package_inventories_can_prune_policies(self):
        package = (ROOT / "native/src/core/package.rs").read_text()
        database = (ROOT / "native/src/core/su/db.rs").read_text()
        daemon = (ROOT / "native/src/core/daemon.rs").read_text()
        ids = daemon[daemon.index("pub const AID_APP_START"):daemon.index("#[derive(Default)]\npub struct MagiskD")]
        scan = package[package.index("    pub fn get_app_no_list("):].split("\n    }", 1)[0] + "\n    }"
        snapshot = database[database.index("#[derive(Default)]\nstruct UidList"):database.index("impl MagiskD {")]
        prune = database[database.index("    pub fn prune_su_access("):database.index("    pub fn uid_granted_root(")]
        # Script directory reads and record SQL writes. Both production methods run
        # unchanged, including the second profile check before the first deletion.
        harness = r'''
#![allow(non_camel_case_types)]
use std::cell::RefCell;
use std::collections::{BTreeSet, VecDeque};
type LoggedResult<T> = Result<T, Box<dyn std::error::Error>>;
macro_rules! log_err { ($($msg:tt)*) => { Err(format!($($msg)*).into()) }; }
thread_local! { static MARKERS: RefCell<Vec<String>> = const { RefCell::new(Vec::new()) }; }
macro_rules! info {
    ($($msg:tt)*) => { MARKERS.with(|markers| markers.borrow_mut().push(format!($($msg)*))) };
}
mod cstr { pub type buf = String; }
mod libc { pub type mode_t = u32; }
struct SFlag;
impl SFlag {
    const S_IFDIR: u32 = 0o040000;
    fn from_bits_truncate(mode: u32) -> u32 { mode & 0o170000 }
}
#[derive(Default)]
struct BitSet(BTreeSet<usize>);
impl BitSet {
    fn new() -> Self { Self::default() }
    fn insert(&mut self, value: usize) { self.0.insert(value); }
    fn contains(&self, value: usize) -> bool { self.0.contains(&value) }
}
struct Stat { st_uid: u32, st_mode: u32 }
#[derive(Default)]
struct Entry {
    name: String, children: Option<Vec<Entry>>, link: Option<&'static str>, stat: Option<Stat>,
}
impl Entry {
    fn name(&self) -> &String { &self.name }
    fn is_symlink(&self) -> bool { self.link.is_some() }
    fn read_link(&self, out: &mut String) -> LoggedResult<()> {
        *out = self.link.ok_or("readlinkat")?.into();
        Ok(())
    }
    fn open_as_dir(self) -> LoggedResult<Directory> { Directory::open(self.children) }
    fn get_stat(&self) -> LoggedResult<&Stat> { Ok(self.stat.as_ref().ok_or("fstatat")?) }
}
struct Directory(VecDeque<Entry>);
impl Directory {
    fn open(entries: Option<Vec<Entry>>) -> LoggedResult<Self> {
        Ok(Self(entries.ok_or("EACCES")?.into()))
    }
    fn read(&mut self) -> LoggedResult<Option<Entry>> {
        let e = self.0.pop_front();
        if e.as_ref().is_some_and(|e| e.name == "read-error") { return Err("EIO".into()); }
        Ok(e)
    }
}
fn entry(name: &str) -> Entry { Entry { name: name.into(), ..Default::default() } }
fn app(uid: u32) -> Entry {
    Entry { stat: Some(Stat { st_uid: uid, st_mode: 0o040700 }), ..entry("app") }
}
fn user(name: &str, children: Vec<Entry>) -> Entry {
    Entry { children: Some(children), ..entry(name) }
}
fn legacy(target: &'static str) -> Entry { Entry { link: Some(target), ..entry("0") } }
// Only a trusted Android 6 primary-user link can open this fixture.
macro_rules! cstr { ("/data/data") => { Some(vec![app(10000)]) }; }

struct Integer(i64);
struct DbValues([String; 6]);
impl DbValues {
    fn get_text(&self, i: i32) -> &str { &self.0[i as usize] }
}
trait SqlTable { fn on_row(&mut self, columns: &[String], values: &DbValues); }
struct Query(bool);
impl Query {
    fn sql_result(self) -> Self { self }
    fn log(self) -> LoggedResult<()> { if self.0 { Ok(()) } else { Err("SQL error".into()) } }
}
struct Cache(RefCell<bool>);
impl Cache {
    fn lock(&self) -> std::cell::RefMut<'_, bool> { self.0.borrow_mut() }
}
struct MagiskD {
    sdk_int: i32, root: RefCell<Option<Vec<Entry>>>, deleted: RefCell<Vec<i64>>,
    app_inventory_time: std::sync::OnceLock<std::time::Duration>,
    cached_su_info: Cache, fail_at: Option<usize>, attempts: std::cell::Cell<usize>, malformed: bool,
}
fn policy(uid: i64) -> [i64; 6] { [uid, 2, 4_294_967_360, 0, 1, 8_589_934_592 + uid] }
impl MagiskD {
    fn new(sdk_int: i32, entries: Option<Vec<Entry>>) -> Self {
        Self { sdk_int, root: RefCell::new(entries), deleted: RefCell::default(),
               app_inventory_time: Default::default(),
               cached_su_info: Cache(RefCell::new(true)), fail_at: None, attempts: Default::default(),
               malformed: false }
    }
    fn app_data_dir(&self) -> Option<Vec<Entry>> {
        assert!(self.cached_su_info.0.try_borrow_mut().is_ok());
        self.root.take()
    }
    fn db_exec_with_rows(&self, sql: &str, _: &[Integer], rows: &mut UidList) -> Query {
        assert!(sql.ends_with("END, policy, until, logging, notification, rowid FROM policies"));
        for uid in [0, 2000, 9999, 10002, 10000, 10007, 19999, 20000, 1010002, 1010007] {
            let mut row = DbValues(policy(uid).map(|v| v.to_string()));
            if self.malformed && uid == 1010007 { row.0[2].clear(); }
            rows.on_row(&[], &row);
        }
        Query(self.fail_at != Some(0))
    }
    fn db_exec(&self, sql: &str, args: &[Integer]) -> Query {
        assert!(sql.starts_with("DELETE FROM policies WHERE uid=? AND policy=?"));
        assert!(self.cached_su_info.0.try_borrow_mut().is_err());
        let uid = args[0].0;
        assert!(args.iter().map(|v| v.0).eq(policy(uid)));
        self.attempts.set(self.attempts.get() + 1);
        if self.fail_at == Some(self.attempts.get()) { return Query(false); }
        self.deleted.borrow_mut().push(uid);
        Query(true)
    }
'''
        cases = r'''
}
fn check(sdk: i32, entries: Option<Vec<Entry>>, expected: &[i64]) {
    let daemon = MagiskD::new(sdk, entries);
    daemon.prune_su_access(None);
    assert_eq!(daemon.deleted.take(), expected);
    assert_eq!(*daemon.cached_su_info.lock(), expected.is_empty());
}
fn main() {
    let primary = || user("0", vec![app(10000)]);
    let secondary = || user("10", vec![app(1010007), app(1010007), app(1019999)]);
    let incomplete = MagiskD::new(35, None);
    incomplete.prune_su_access(Some(&incomplete.app_inventory_time));
    assert!(incomplete.app_inventory_time.get().is_none());
    assert_eq!(MARKERS.with(|m| m.take()), ["timing: app_inventory start"]);
    let complete = MagiskD::new(35, Some(vec![primary(), secondary()]));
    complete.prune_su_access(Some(&complete.app_inventory_time));
    let events = MARKERS.with(|m| m.take());
    assert_eq!(events.len(), 2);
    assert_eq!(events[0], "timing: app_inventory start");
    let elapsed = events[1].strip_prefix("timing: app_inventory end us=").unwrap().parse::<u64>().unwrap();
    assert_eq!(u128::from(elapsed), complete.app_inventory_time.get().unwrap().as_micros());
    // The first scan failed. A later, successful non-boot scan cannot fill in its time.
    incomplete.root.replace(Some(vec![primary(), secondary()]));
    incomplete.prune_su_access(None);
    assert_eq!(incomplete.deleted.take(), &[10002, 1010002]);
    assert!(incomplete.app_inventory_time.get().is_none());
    assert!(MARKERS.with(|m| m.take()).is_empty());
    // Complete inventory, duplicate/shared ID, app ID present only in user 10,
    // both boundaries of the app range, and a stale row in each profile.
    let stale = &[10002, 1010002];
    check(35, Some(vec![entry("metadata"), primary(), secondary()]), stale);
    check(23, Some(vec![primary(), secondary()]), stale);
    for target in ["/data/data", "/data/data/"] {
        check(23, Some(vec![legacy(target), secondary()]), stale);
    }
    // A failed SELECT or malformed final row must not publish a partial snapshot.
    for malformed in [false, true] {
        let mut daemon = MagiskD::new(35, Some(vec![primary(), secondary()]));
        daemon.malformed = malformed;
        if !malformed { daemon.fail_at = Some(0); }
        daemon.prune_su_access(None);
        assert!(daemon.deleted.borrow().is_empty());
        assert!(*daemon.cached_su_info.lock());
    }
    for failed_statement in [1, 2] {
        let mut daemon = MagiskD::new(35, Some(vec![primary(), secondary()]));
        daemon.fail_at = Some(failed_statement);
        daemon.prune_su_access(None);
        assert_eq!(daemon.attempts.get(), failed_statement);
        assert_eq!(daemon.deleted.take(), &stale[..failed_statement - 1]);
        assert!(!*daemon.cached_su_info.lock());
    }
    check(23, Some(vec![legacy("/other"), secondary()]), &[]);
    check(35, Some(vec![legacy("/data/data"), secondary()]), &[]);
    check(35, None, &[]);
    for partial in [
        vec![], vec![primary()], vec![secondary()], vec![primary(), entry("10")],
        vec![primary(), user("10", vec![])], vec![primary(), user("10", vec![app(10007)])],
        vec![primary(), secondary(), entry("read-error")],
        vec![primary(), user("10", vec![app(1010007), entry("read-error")])],
        vec![primary(), user("10", vec![app(1010007), entry("missing-stat")])],
    ] {
        check(35, Some(partial), &[]);
    }
}
'''
        with tempfile.TemporaryDirectory(prefix="kitsune-package-inventory-") as directory:
            source = Path(directory) / "inventory.rs"
            source.write_text(harness + scan + prune + cases + snapshot + ids)
            exe = source.with_suffix("")
            result = subprocess.run([sys.executable, str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                                     str(source), "-o", str(exe)], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            subprocess.run([str(exe)], check=True, timeout=10)

    def test_pruning_requires_the_same_policy_snapshot(self):
        source = (ROOT / "native/src/core/su/db.rs").read_text()
        prune = source[source.index("    pub fn prune_su_access("):source.index("    pub fn uid_granted_root(")]
        select, delete = re.findall(r'"((?:SELECT|DELETE) [^"]+)"', prune.replace("\\\n", ""))
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE policies(uid INT PRIMARY KEY, policy INT, until INT, logging INT, notification INT)")
            original = (10002, 2, 4_294_967_360, 0, 1)
            db.execute("INSERT INTO policies VALUES (?, ?, ?, ?, ?)", original)
            snapshot = db.execute(select).fetchone()
            self.assertEqual(original, snapshot[:5])
            for column, value in (("policy", 1), ("until", 64), ("logging", 1), ("notification", 0)):
                with self.subTest(column=column):
                    db.execute("SAVEPOINT edit")
                    db.execute(f"UPDATE policies SET {column}=?", (value,))
                    self.assertEqual(0, db.execute(delete, snapshot).rowcount)
                    db.execute("ROLLBACK TO edit")
                    db.execute("RELEASE edit")
            # A replace can carry the same values while allocating a fresh row.
            db.execute("INSERT OR REPLACE INTO policies VALUES (?, ?, ?, ?, ?)", original)
            self.assertEqual(0, db.execute(delete, snapshot).rowcount)
            current = db.execute(select).fetchone()
            self.assertEqual(1, db.execute(delete, current).rowcount)
            for invalid in (None, "not a timestamp", -1):
                db.execute("INSERT OR REPLACE INTO policies VALUES (10002, 2, ?, 0, 1)", (invalid,))
                self.assertIsNone(db.execute(select).fetchone()[0])
