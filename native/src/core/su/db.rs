use crate::daemon::{
    AID_APP_END, AID_APP_START, AID_ROOT, AID_SHELL, MagiskD, to_app_id, to_user_id,
};
use crate::db::DbArg::Integer;
use crate::db::{MultiuserMode, RootAccess, SqlTable, SqliteResult, SqliteReturn};
use crate::ffi::{DbValues, SuPolicy};
use base::{ResultExt, info};

impl Default for SuPolicy {
    fn default() -> Self {
        SuPolicy::Query
    }
}

pub struct RootSettings {
    pub policy: SuPolicy,
    pub permanent: bool,
    pub log: bool,
    pub notify: bool,
}

impl Default for RootSettings {
    fn default() -> Self {
        RootSettings {
            policy: SuPolicy::Query,
            permanent: false,
            log: true,
            notify: true,
        }
    }
}

impl SqlTable for RootSettings {
    fn on_row(&mut self, columns: &[String], values: &DbValues) {
        for (i, column) in columns.iter().enumerate() {
            let val = values.get_int(i as i32);
            match column.as_str() {
                "policy" => self.policy.repr = val,
                "permanent" => self.permanent = val == 1,
                "logging" => self.log = val != 0,
                "notification" => self.notify = val != 0,
                _ => {}
            }
        }
    }
}

#[derive(Default)]
struct UidList {
    // Keep the SELECT and DELETE binding order identical, including the row identity.
    rows: Vec<[i64; 6]>,
    incomplete: bool,
}

impl SqlTable for UidList {
    fn on_row(&mut self, _: &[String], values: &DbValues) {
        // get_int truncates the SQLite expiry and rowid to 32 bits. NULL reads as empty text.
        let mut row = [0; 6];
        for (index, field) in row.iter_mut().enumerate() {
            let Ok(value) = values.get_text(index as i32).parse::<i64>() else {
                self.incomplete = true;
                return;
            };
            *field = value;
        }
        self.rows.push(row);
    }
}

impl MagiskD {
    pub fn get_root_settings(&self, uid: i32, settings: &mut RootSettings) -> SqliteResult<()> {
        self.db_exec_with_rows(
            "SELECT policy, logging, notification, until=0 AS permanent FROM policies \
             WHERE uid=? AND typeof(policy)='integer' AND policy BETWEEN 0 AND 3 \
             AND typeof(until)='integer' AND (until=0 OR until>strftime('%s', 'now'))",
            &[Integer(uid as i64)],
            settings,
        )
        .sql_result()
    }

    pub fn prune_su_access(&self, timing: Option<&std::sync::OnceLock<std::time::Duration>>) {
        let mut list = UidList::default();
        if self
            .db_exec_with_rows(
                // A malformed row yields a NULL first column, invalidating the whole scan.
                "SELECT CASE WHEN typeof(uid)='integer' AND uid>=0 \
                 AND typeof(until)='integer' AND until>=0 AND policy IN (0,1,2,3) \
                 AND logging IN (0,1) AND notification IN (0,1) THEN uid END, \
                 policy, until, logging, notification, rowid FROM policies",
                &[],
                &mut list,
            )
            .sql_result()
            .log()
            .is_err()
        {
            return;
        }

        if list.incomplete || list.rows.is_empty() {
            return;
        }
        // A later rescan must never supply a missing boot measurement.
        let sample = timing.map(|slot| {
            info!("timing: app_inventory start");
            (slot, std::time::Instant::now())
        });
        let Ok((app_list, users)) = self.get_app_no_list() else {
            return;
        };
        if let Some((slot, start)) = sample {
            let elapsed = start.elapsed();
            slot.set(elapsed).ok();
            info!("timing: app_inventory end us={}", elapsed.as_micros());
        }
        let mut stale = Vec::new();

        for row in list.rows {
            let Ok(uid) = i32::try_from(row[0]) else {
                return;
            };
            let app_id = to_app_id(uid);
            if (AID_APP_START..=AID_APP_END).contains(&app_id) {
                // A profile can be missing from the directory listing entirely.
                // Check every policy before deleting anything, including owner rows.
                if !users.contains(&to_user_id(uid)) {
                    return;
                }
                let app_no = app_id - AID_APP_START;
                if !app_list.contains(app_no as usize) {
                    stale.push(row);
                }
            }
        }

        for row in stale {
            // Serialize each deletion with cache publication, never with the directory scan.
            // An edit or replacement since the snapshot must survive this cleanup.
            let result = {
                let mut cached = self.cached_su_info.lock();
                let status = self.db_exec(
                    "DELETE FROM policies WHERE uid=? AND policy=? AND until=? \
                     AND logging=? AND notification=? AND rowid=?",
                    &row.map(Integer),
                );
                *cached = Default::default();
                status
            };
            if result.sql_result().log().is_err() {
                break;
            }
        }
    }

    pub fn uid_granted_root(&self, mut uid: i32) -> bool {
        if uid == AID_ROOT {
            return true;
        }

        let cfg = match self.get_db_settings().log() {
            Ok(cfg) => cfg,
            Err(_) => return false,
        };

        // Check user root access settings
        match cfg.root_access {
            RootAccess::Disabled => return false,
            RootAccess::AppsOnly if uid == AID_SHELL => return false,
            RootAccess::AdbOnly if uid != AID_SHELL => return false,
            _ => {}
        }

        // Check multiuser settings
        match cfg.multiuser_mode {
            MultiuserMode::OwnerOnly if to_user_id(uid) != 0 => return false,
            MultiuserMode::OwnerManaged => uid = to_app_id(uid),
            _ => {}
        }

        let mut settings = RootSettings::default();
        self.get_root_settings(uid, &mut settings).log().is_ok()
            && settings.policy == SuPolicy::Allow
    }
}
