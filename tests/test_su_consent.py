"""Exercise the production consent parser and socket deadlines on the host."""
from pathlib import Path
import os
import re
import sqlite3
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class SuConsentTest(unittest.TestCase):
    @unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                         "Requires configured ONDK")
    def test_request_codec_requires_complete_fields(self):
        # Exercise the production string and list codecs in memory. Supply only
        # the native-endian integer primitive used by the Android file wrapper.
        source = (ROOT / "native/src/core/socket.rs").read_text()
        program = r'''
use std::io::{self, ErrorKind, Read, Write};
''' + source[source.index("pub trait Encodable"):source.index("macro_rules! impl_pod_encodable")] + r'''
impl Encodable for i32 {
    fn encode(&self, w: &mut impl Write) -> io::Result<()> {
        w.write_all(&self.to_ne_bytes())
    }
}
impl Decodable for i32 {
    fn decode(r: &mut impl Read) -> io::Result<i32> {
        let mut bytes = [0; 4];
        r.read_exact(&mut bytes)?;
        Ok(i32::from_ne_bytes(bytes))
    }
}
''' + source[source.index("macro_rules! impl_encodable_as_ref"):source.index("pub trait IpcRead")] + r'''
fn main() {
    let values = vec![String::new(), "two words".to_string(), "quoted 'value'".to_string()];
    let mut bytes = vec![];
    values.encode(&mut bytes).unwrap();
    assert_eq!(Vec::<String>::decode(&mut bytes.as_slice()).unwrap(), values);
    for cut in 0..bytes.len() {
        assert!(Vec::<String>::decode(&mut &bytes[..cut]).is_err());
    }
    let invalid = (-1i32).to_ne_bytes();
    assert_eq!(String::decode(&mut invalid.as_slice()).unwrap_err().kind(), ErrorKind::InvalidData);
    assert_eq!(Vec::<i32>::decode(&mut invalid.as_slice()).unwrap_err().kind(), ErrorKind::InvalidData);
}
'''
        with tempfile.TemporaryDirectory(prefix="kitsune-request-") as directory:
            path = Path(directory) / "request.rs"
            path.write_text(program)
            binary = path.with_suffix("")
            subprocess.run([sys.executable, str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                            str(path), "-o", str(binary)], check=True)
            subprocess.run([str(binary)], check=True, timeout=10)

    def test_protocol_one_keeps_the_public_beta_request_layout(self):
        # The 31026 client and daemon both use this ordered field layout.
        # An argv vector or field reorder would require a negotiated protocol.
        source = (ROOT / "native/src/core/lib.rs").read_text()
        fields = source.split("struct SuRequest {", 1)[1].split("}", 1)[0]
        self.assertEqual([line.strip() for line in fields.splitlines() if line.strip()], [
            "target_uid: i32,", "target_pid: i32,", "login: bool,", "keep_env: bool,",
            "drop_cap: bool,", "shell: String,", "command: String,", "context: String,",
            "gids: Vec<u32>,",
        ])

    @unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                         "Requires configured ONDK")
    def test_headless_mode_is_effective_only_while_headless(self):
        source = (ROOT / "native/src/core/db.rs").read_text()
        definition = source[source.index("pub enum MultiuserMode"):source.index("impl Default for MntNsMode")]
        program = "#[derive(Default, PartialEq, Debug, Clone, Copy)]\n" + definition + r"""
fn main() {
    use MultiuserMode::*;
    for saved in [OwnerOnly, OwnerManaged, User] {
        assert_eq!(saved.effective(false), saved);
        assert_eq!(saved.effective(true), User);
        assert_eq!(saved.effective(false), saved);
    }
    assert_eq!(MultiuserMode::default(), OwnerOnly);
}
"""
        with tempfile.TemporaryDirectory() as temp:
            path = Path(temp) / 'profiles.rs'
            path.write_text(program)
            exe = path.with_suffix('')
            subprocess.run([sys.executable, str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                            str(path), "-o", str(exe)], check=True, capture_output=True)
            subprocess.run([str(exe)], check=True, timeout=10)

    @unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                         "Requires configured ONDK")
    def test_cold_manager_launch_and_hung_child_cleanup(self):
        source = (ROOT / "native/src/core/su/connect.rs").read_text()
        function = source.split("fn wait_for_launcher(", 1)[1].split("\nimpl Extra", 1)[0]
        harness = r'''
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};
''' + "fn wait_for_launcher(" + function + r'''
#[cfg(test)]
mod tests {
    use super::*;
    fn worker(name: &str) -> Child {
        Command::new(std::env::current_exe().unwrap())
            .args(["--ignored", "--exact", name])
            .stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped())
            .spawn().unwrap()
    }
    #[test]
    fn cold_request_survives_the_old_three_second_limit() {
        let mut child = worker("tests::cold_framework");
        assert!(wait_for_launcher(&mut child, "request"));
        assert!(child.wait_with_output().unwrap().status.success());
    }
    #[test]
    fn hung_launcher_is_killed_and_reaped() {
        let mut child = worker("tests::hung_framework");
        let started = Instant::now();
        assert!(!wait_for_launcher(&mut child, "notify"));
        assert!(started.elapsed() < Duration::from_secs(6));
        assert!(!child.try_wait().unwrap().unwrap().success());
    }
    #[test]
    #[ignore]
    fn cold_framework() { std::thread::sleep(Duration::from_secs(4)); }
    #[test]
    #[ignore]
    fn hung_framework() { std::thread::sleep(Duration::from_secs(60)); }
}
'''
        with tempfile.TemporaryDirectory(prefix="kitsune-su-launch-") as directory:
            source = Path(directory) / "launcher.rs"
            source.write_text(harness)
            binary = Path(directory) / "launcher"
            subprocess.run([sys.executable, str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                            "--test", str(source), "-o", str(binary)],
                           check=True, capture_output=True)
            subprocess.run([str(binary)], check=True, capture_output=True, timeout=15)

    def test_only_valid_unexpired_policies_are_reusable(self):
        source = (ROOT / "native/src/core/su/db.rs").read_text()
        query = re.search(r'"(SELECT policy, logging, notification.*?)",', source, re.S)[1]
        query = query.replace("\\\n", "")
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE policies(uid INT PRIMARY KEY, policy INT, until INT, "
                       "logging INT, notification INT)")
            now = db.execute("SELECT CAST(strftime('%s','now') AS INTEGER)").fetchone()[0]

            def read(policy, until):
                db.execute("REPLACE INTO policies VALUES(99898,?,?,1,0)", (policy, until))
                return db.execute(query, (99898,)).fetchone()

            for policy in range(4):
                self.assertEqual((policy, 1, 0, 1), read(policy, 0))
                self.assertEqual((policy, 1, 0, 0), read(policy, now + 60))
                self.assertEqual((policy, 1, 0, 0), read(policy, 1 << 32))
            for invalid in (now, now - 1, -1, None, "", "invalid", b"time", now + 12.5):
                self.assertIsNone(read(2, invalid), invalid)
            for invalid in (-1, 4, None, "2oops", b"2", 2.5, (1 << 32) + 2):
                self.assertIsNone(read(invalid, 0), invalid)

    def test_persistence_preserves_flags_and_failed_writes(self):
        source = (ROOT / "native/src/core/su/connect.rs").read_text()
        match = re.search(r'"(INSERT OR REPLACE INTO policies.*?)",', source, re.S)
        self.assertIsNotNone(match)
        query = match[1].replace("\\\n", "")
        with sqlite3.connect(":memory:") as db:
            db.execute("CREATE TABLE policies(uid INTEGER PRIMARY KEY,policy INTEGER,until INTEGER,logging INTEGER,notification INTEGER)")
            db.execute(query, (17, 2, 0, 0, 17, 17))
            self.assertEqual((17, 2, 0, 1, 1), db.execute("SELECT * FROM policies").fetchone())
            db.execute("UPDATE policies SET logging=0,notification=0")
            db.execute(query, (17, 1, 600, 600, 17, 17))
            saved = db.execute("SELECT * FROM policies").fetchone()
            self.assertEqual((0, 0), saved[-2:])
            self.assertEqual(1, saved[1])
            db.execute("CREATE TRIGGER reject_consent BEFORE INSERT ON policies BEGIN SELECT RAISE(ABORT, 'blocked'); END")
            with self.assertRaises(sqlite3.DatabaseError):
                db.execute(query, (17, 2, 0, 0, 17, 17))
            self.assertEqual(saved, db.execute("SELECT * FROM policies").fetchone())

    @unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                         "Requires configured ONDK; also runs in the artifact build job")
    def test_consent_protocol(self):
        # The module has no Android dependencies; compile its exact production code.
        with tempfile.TemporaryDirectory(prefix="kitsune-su-consent-") as directory:
            source = Path(directory) / "consent.rs"
            source.write_text("mod consent {\n" +
                              (ROOT / "native/src/core/su/consent.rs").read_text() + "\n}")
            binary = Path(directory) / "consent"
            subprocess.run([sys.executable, str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                            "--test", str(source), "-o", str(binary)],
                           check=True, capture_output=True)
            subprocess.run([str(binary)], check=True, capture_output=True, timeout=10)
