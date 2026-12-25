use super::connect::SuAppContext;
use super::db::RootSettings;
use crate::daemon::{AID_ROOT, AID_SHELL, MagiskD, to_app_id, to_user_id};
use crate::db::{DbSettings, MultiuserMode, RootAccess};
use crate::ffi::{SuPolicy, SuRequest, exec_root_shell};
use crate::logging::{android_logging, fork_with_logging_lock};
use crate::socket::IpcRead;
use base::{
    LibcReturn, LoggedResult, ResultExt, WriteExt, debug, error, exit_on_error, libc, warn,
};
use nix::errno::Errno;
use std::os::fd::IntoRawFd;
use std::os::unix::net::{UCred, UnixStream};
use std::sync::Arc;
use std::time::{Duration, Instant};

#[allow(unused_imports)]
use std::os::fd::AsRawFd;
use std::sync::nonpoison::Mutex;

const DEFAULT_SHELL: &str = "/system/bin/sh";

impl Default for SuRequest {
    fn default() -> Self {
        SuRequest {
            target_uid: AID_ROOT,
            target_pid: -1,
            login: false,
            keep_env: false,
            drop_cap: false,
            shell: DEFAULT_SHELL.to_string(),
            command: "".to_string(),
            context: "".to_string(),
            gids: vec![],
        }
    }
}

pub struct SuInfo {
    pub(super) uid: i32,
    pub(super) eval_uid: i32,
    pub(super) mgr_pkg: String,
    pub(super) mgr_uid: i32,
    pub(super) cfg: DbSettings,
    access: Mutex<AccessInfo>,
}

struct AccessInfo {
    settings: RootSettings,
    timestamp: Instant,
}

impl Default for SuInfo {
    fn default() -> Self {
        SuInfo {
            uid: -1,
            eval_uid: -1,
            cfg: Default::default(),
            mgr_pkg: Default::default(),
            mgr_uid: -1,
            access: Default::default(),
        }
    }
}

impl Default for AccessInfo {
    fn default() -> Self {
        AccessInfo {
            settings: Default::default(),
            timestamp: Instant::now(),
        }
    }
}

impl SuInfo {
    fn allow(uid: i32) -> SuInfo {
        let access = RootSettings {
            policy: SuPolicy::Allow,
            permanent: true,
            log: false,
            notify: false,
        };
        SuInfo {
            uid,
            access: Mutex::new(AccessInfo::new(access)),
            ..Default::default()
        }
    }

    fn deny(uid: i32) -> SuInfo {
        let access = RootSettings {
            policy: SuPolicy::Deny,
            permanent: true,
            log: false,
            notify: false,
        };
        SuInfo {
            uid,
            access: Mutex::new(AccessInfo::new(access)),
            ..Default::default()
        }
    }
}

impl AccessInfo {
    fn new(settings: RootSettings) -> AccessInfo {
        AccessInfo {
            settings,
            timestamp: Instant::now(),
        }
    }

    fn is_fresh(&self) -> bool {
        // Re-read expiring rows on every request. Refreshing the idle timer
        // must never extend a grant across its absolute SQLite deadline.
        self.settings.permanent
            && self.settings.policy != SuPolicy::Query
            && self.timestamp.elapsed() < Duration::from_secs(3)
    }

    fn refresh(&mut self) {
        self.timestamp = Instant::now();
    }
}

impl MagiskD {
    pub fn su_daemon_handler(&self, mut client: UnixStream, cred: UCred) {
        debug!(
            "su: request from uid=[{}], pid=[{}], client=[{}]",
            cred.uid,
            cred.pid.unwrap_or(-1),
            client.as_raw_fd()
        );

        let mut req = match client.read_decodable::<SuRequest>().log() {
            Ok(req) => req,
            Err(_) => {
                warn!("su: remote process probably died, abort");
                client.write_pod(&SuPolicy::Deny.repr).ok();
                return;
            }
        };

        let info = self.get_su_info(cred.uid as i32);
        {
            let mut access = info.access.lock();

            // Talk to su manager
            let mut app = SuAppContext {
                daemon: self,
                client: &client,
                cred,
                request: &req,
                info: &info,
                settings: &mut access.settings,
                sdk_int: self.sdk_int(),
            };
            let prompted = app.settings.policy == SuPolicy::Query;
            app.connect_app();

            // Before unlocking, refresh the timestamp
            access.refresh();

            if access.settings.policy == SuPolicy::Restrict {
                req.drop_cap = true;
            }

            if access.settings.policy != SuPolicy::Allow
                && access.settings.policy != SuPolicy::Restrict
            {
                warn!("su: request rejected ({})", info.uid);
                client.write_pod(&SuPolicy::Deny.repr).ok();
                return;
            }
            if prompted {
                // A one-time grant must never become a three-second cached grant.
                // Persisted consent is reloaded through the ordinary database path.
                access.settings.permanent = false;
            }
        }

        // At this point, the root access is granted.
        // Fork a child root process and monitor its exit value.
        let child = fork_with_logging_lock();
        if child == 0 {
            // Never reacquire the daemon pipe logger between fork and exec.
            // The child is single-threaded, and logcat remains available for
            // setup diagnostics without touching the inherited Arc/Mutex.
            android_logging();
            debug!("su: fork handler");

            // Abort upon any error occurred
            exit_on_error(true);

            // ack
            client.write_pod(&0).ok();

            exec_root_shell(
                client.into_raw_fd(),
                cred.pid.unwrap_or(-1),
                &mut req,
                info.cfg.mnt_ns,
            );
            return;
        }
        if child < 0 {
            error!("su: fork failed, abort");
            return;
        }

        // Wait result
        debug!("su: waiting child pid=[{}]", child);
        let mut status = 0;
        let code = loop {
            match unsafe { libc::waitpid(child, &mut status, 0) }.check_err() {
                Err(Errno::EINTR) => continue,
                Err(_) | Ok(0) => break -1,
                Ok(_) => {}
            }
            if libc::WIFEXITED(status) {
                break libc::WEXITSTATUS(status);
            }
            // Match shell status instead of reporting a killed command as success.
            if libc::WIFSIGNALED(status) {
                break 128 + libc::WTERMSIG(status);
            }
        };
        debug!("su: return code=[{}]", code);
        client.write_pod(&code).ok();
    }

    fn get_su_info(&self, uid: i32) -> Arc<SuInfo> {
        // Apply the live allowlist before the policy cache. A removal must revoke
        // a cached grant immediately, including callers with an absolute su path.
        if !crate::ffi::sulist_allows_uid(uid) {
            return Arc::new(SuInfo::deny(uid));
        }
        if uid == AID_ROOT {
            return Arc::new(SuInfo::allow(AID_ROOT));
        }

        // A CLI edit can invalidate the entry while another client is waiting
        // on a prompt. Never wait for consent under the publication lock.
        let previous = self.cached_su_info.lock().clone();
        // Only a database policy has an evaluated UID. Manager authorization
        // is derived from the current APK and must be checked on every request.
        // Do not keep a bootstrap denial alive after a valid payload returns.
        let fresh =
            previous.uid == uid && previous.eval_uid >= 0 && previous.access.lock().is_fresh();
        let mut cached = self.cached_su_info.lock();
        if fresh && Arc::ptr_eq(&previous, &cached) {
            return previous;
        }

        let info = self.build_su_info(uid);
        *cached = info.clone();
        info
    }

    #[cfg(feature = "su-check-db")]
    fn build_su_info(&self, uid: i32) -> Arc<SuInfo> {
        let result = || -> LoggedResult<Arc<SuInfo>> {
            let cfg = self.get_db_settings()?;

            // Check multiuser settings
            let eval_uid = match cfg.multiuser_mode {
                MultiuserMode::OwnerOnly => {
                    if to_user_id(uid) != 0 {
                        return Ok(Arc::new(SuInfo::deny(uid)));
                    }
                    uid
                }
                MultiuserMode::OwnerManaged => to_app_id(uid),
                _ => uid,
            };

            let mut access = RootSettings::default();
            self.get_root_settings(eval_uid, &mut access)?;

            // We need to talk to the manager, get the app info
            let (mgr_uid, mgr_pkg) =
                if access.policy == SuPolicy::Query || access.log || access.notify {
                    self.get_manager(to_user_id(eval_uid), true)
                } else {
                    (-1, String::new())
                };

            // A matching app ID in another profile is not this user's manager.
            if self.is_headless && mgr_uid >= 0 && to_user_id(mgr_uid) != to_user_id(uid) {
                return Ok(Arc::new(SuInfo::deny(uid)));
            }
            if to_app_id(uid) == to_app_id(mgr_uid) {
                return Ok(Arc::new(SuInfo::allow(uid)));
            }

            // Check su access settings
            match cfg.root_access {
                RootAccess::Disabled => {
                    warn!("Root access is disabled!");
                    return Ok(Arc::new(SuInfo::deny(uid)));
                }
                RootAccess::AdbOnly if uid != AID_SHELL => {
                    warn!("Root access limited to ADB only!");
                    return Ok(Arc::new(SuInfo::deny(uid)));
                }
                RootAccess::AppsOnly if uid == AID_SHELL => {
                    warn!("Root access is disabled for ADB!");
                    return Ok(Arc::new(SuInfo::deny(uid)));
                }
                _ => {}
            };

            // A headless system account has no person to answer a prompt.
            if access.policy == SuPolicy::Query
                && (mgr_uid < 0 || (self.is_headless && to_user_id(uid) == 0))
            {
                return Ok(Arc::new(SuInfo::deny(uid)));
            }

            // Finally, the SuInfo
            Ok(Arc::new(SuInfo {
                uid,
                eval_uid,
                mgr_pkg,
                mgr_uid,
                cfg,
                access: Mutex::new(AccessInfo::new(access)),
            }))
        }();

        result.unwrap_or(Arc::new(SuInfo::deny(uid)))
    }

    #[cfg(not(feature = "su-check-db"))]
    fn build_su_info(&self, uid: i32) -> Arc<SuInfo> {
        Arc::new(SuInfo::allow(uid))
    }
}
