"""Run the production package lookup with a disappearing directory entry."""
from pathlib import Path
import os
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class PackageLookupTest(unittest.TestCase):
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
mod cstr { pub type buf = String; }
macro_rules! cstr { ($s:literal) => { $s }; }
#[derive(Debug, PartialEq, Clone, Copy)]
enum Errno { ENOENT, EACCES }
#[derive(Debug)]
struct Error { errno: Errno }
struct Entry { name: String, child: Result<Directory, Error> }
impl Entry {
    fn name(&self) -> &str { &self.name }
    fn is_dir(&self) -> bool { true }
    fn resolve_path(&self, buf: &mut String) -> LoggedResult<()> {
        *buf = format!("/data/app/{}", self.name);
        Ok(())
    }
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
    assert_eq!(find_apk_path_in(&mut dir, pkg).unwrap(),
               format!("/data/app/{pkg}-token/base.apk"));
    // Pre-Android 11 layout and exact package-prefix boundaries.
    let mut dir = Directory::new(vec![entry(pkg, vec![]),
        entry(&format!("{pkg}.other-token"), vec![]), entry(&format!("{pkg}-legacy"), vec![])]);
    assert_eq!(find_apk_path_in(&mut dir, pkg).unwrap(),
               format!("/data/app/{pkg}-legacy/base.apk"));
    let mut dir = Directory::new(vec![missing(Errno::ENOENT)]);
    assert!(find_apk_path_in(&mut dir, pkg).unwrap().is_empty());
    // A failed scan must remain an error, not a claim that the manager is absent.
    let mut dir = Directory::new(vec![missing(Errno::EACCES), manager()]);
    assert_eq!(find_apk_path_in(&mut dir, pkg).unwrap_err().errno, Errno::EACCES);
}
'''
        with tempfile.TemporaryDirectory(prefix="kitsune-package-lookup-") as directory:
            path = Path(directory)
            (path / "test.rs").write_text(harness + lookup + main)
            result = subprocess.run([str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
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
        prune = database[database.index("    pub fn prune_su_access("):database.index("    pub fn uid_granted_root(")]
        # Script directory reads and record SQL writes. Both production methods run
        # unchanged, including the second profile check before the first deletion.
        harness = r'''
#![allow(non_camel_case_types)]
use std::cell::RefCell;
use std::collections::{BTreeSet, VecDeque};
type LoggedResult<T> = Result<T, Box<dyn std::error::Error>>;
macro_rules! log_err { ($($msg:tt)*) => { Err(format!($($msg)*).into()) }; }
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
struct UidList(Vec<i32>);
struct Query;
impl Query {
    fn sql_result(self) -> Self { self }
    fn log(self) -> LoggedResult<()> { Ok(()) }
}
struct MagiskD {
    sdk_int: i32, root: RefCell<Option<Vec<Entry>>>, deleted: RefCell<Vec<i64>>,
}
impl MagiskD {
    fn app_data_dir(&self) -> Option<Vec<Entry>> { self.root.take() }
    fn db_exec_with_rows(&self, sql: &str, _: &[Integer], rows: &mut UidList) -> Query {
        assert_eq!(sql, "SELECT uid FROM policies");
        rows.0 = vec![0, 2000, 9999, 10002, 10000, 10007, 19999, 20000, 1010002, 1010007];
        Query
    }
    fn db_exec(&self, sql: &str, args: &[Integer]) {
        assert_eq!(sql, "DELETE FROM policies WHERE uid=?");
        self.deleted.borrow_mut().push(args[0].0);
    }
'''
        cases = r'''
}
fn check(sdk: i32, entries: Option<Vec<Entry>>, expected: &[i64]) {
    let daemon = MagiskD { sdk_int: sdk, root: RefCell::new(entries), deleted: RefCell::default() };
    daemon.prune_su_access();
    assert_eq!(daemon.deleted.take(), expected);
}
fn main() {
    let primary = || user("0", vec![app(10000)]);
    let secondary = || user("10", vec![app(1010007), app(1010007), app(1019999)]);
    // Complete inventory, duplicate/shared ID, app ID present only in user 10,
    // both boundaries of the app range, and a stale row in each profile.
    let stale = &[10002, 1010002];
    check(35, Some(vec![entry("metadata"), primary(), secondary()]), stale);
    check(23, Some(vec![primary(), secondary()]), stale);
    for target in ["/data/data", "/data/data/"] {
        check(23, Some(vec![legacy(target), secondary()]), stale);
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
            source.write_text(harness + scan + prune + cases + ids)
            exe = source.with_suffix("")
            result = subprocess.run([str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                                     str(source), "-o", str(exe)], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)
            subprocess.run([str(exe)], check=True, timeout=10)
