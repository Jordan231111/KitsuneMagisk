"""Exercise the native guard against ordinary imports over managed state."""

import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


@unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(), "Requires ONDK")
class ManagedBootUpdateTest(unittest.TestCase):
    def test_charger_boot_mounts_legacy_system_root_before_launching_init(self):
        # Compile the real dispatch with inert stage handlers. PID 1 and the host
        # filesystem must never be used to exercise combinations of boot flags.
        source = (ROOT / "native/src/init/init.rs").read_text()
        start = source.index("        let argv1 =")
        end = source.index("        self.exec_init();", start)
        program = r'''
use std::ffi::{CStr, c_char};
struct Config {
    skip_initramfs: bool, force_normal_boot: bool, boot_mode: &'static CStr,
}
struct Init {
    config: Config, argv: *const *const c_char, recovery: bool, two_stage: bool, path: &'static str,
}
impl Init {
    fn second_stage(&mut self) { self.path = "second"; }
    fn legacy_system_as_root(&mut self) { self.path = "mount"; }
    fn recovery_or_charger(&mut self) { self.path = "restore"; }
    fn first_stage(&mut self) { self.path = "first"; }
    fn rootfs(&mut self) { self.path = "rootfs"; }
    fn check_two_stage(&self) -> bool { self.two_stage }
    fn dispatch(&mut self) {
        struct Path(bool);
        impl Path { fn exists(&self) -> bool { self.0 } }
        macro_rules! cstr { ($name:literal) => { Path(self.recovery) } }
''' + source[start:end] + r'''
    }
}
fn main() {
    for flags in 0u8..64 {
        let second = flags & 1 != 0;
        let legacy = flags & 2 != 0;
        let charging = flags & 4 != 0;
        let force = flags & 8 != 0;
        let recovery = flags & 16 != 0;
        let two_stage = flags & 32 != 0;
        let argv = [c"init".as_ptr(), if second { c"selinux_setup".as_ptr() } else { std::ptr::null() }];
        let config = Config {
            skip_initramfs: legacy, force_normal_boot: force,
            boot_mode: if charging { c"charger" } else { c"normal" },
        };
        let mut init = Init { config, argv: argv.as_ptr(), recovery, two_stage, path: "" };
        init.dispatch();
        let expected = match (second, legacy, charging, force, recovery, two_stage) {
            (true, ..) => "second",
            (_, true, ..) => "mount",
            (_, _, true, ..) => "restore",
            (_, _, _, true, ..) => "first",
            (_, _, _, _, true, _) => "restore",
            (_, _, _, _, _, true) => "first",
            _ => "rootfs",
        };
        assert_eq!(init.path, expected, "boot flags {flags:06b}");
    }
}
'''
        with tempfile.TemporaryDirectory() as tmp:
            fixture = Path(tmp) / "dispatch.rs"
            fixture.write_text(program)
            binary = fixture.with_suffix("")
            subprocess.run([str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                            str(fixture), "-o", str(binary)], check=True)
            run = subprocess.run([str(binary)], capture_output=True, text=True, timeout=10)
            self.assertEqual(0, run.returncode, run.stderr)

    def test_init_rc_selection_requires_the_file_not_just_the_directory(self):
        source = (ROOT / "native/src/init/rootdir.cpp").read_text()
        start = source.index("    bool p;\n    if (access(NEW_INITRC_DIR")
        end = source.index("\n    if (p) patch_fissiond", start)
        program = r'''
#include <cassert>
#include <filesystem>
#include <fstream>
#include <string>
#include <unistd.h>
namespace fs = std::filesystem;
fs::path root;
std::string selected;
int fixture_access(const char *path, int) {
    return fs::exists(root / fs::path(path).relative_path()) ? 0 : -1;
}
bool patch_rc_scripts(const char *path, const char *, bool) { selected=path; return true; }
#define access fixture_access
#define NEW_INITRC_DIR "/system/etc/init/hw"
#define INIT_RC "init.rc"
void select_init() {
    std::string tmp_dir="runtime";
''' + source[start:end] + r'''
}
int main(int argc, char **argv) {
    assert(argc==2); root=argv[1];
    fs::create_directories(root);
    std::ofstream(root/"init.rc") << "original init";
    select_init(); assert(selected=="/");
    fs::create_directories(root/"system/etc/init/hw");
    select_init(); assert(selected=="/");
    std::ofstream(root/"system/etc/init/hw/init.rc") << "modern init";
    select_init(); assert(selected==NEW_INITRC_DIR);
}
'''
        with tempfile.TemporaryDirectory(prefix="kitsune-init-path-") as temporary:
            root = Path(temporary)
            cpp, binary = root / "test.cpp", root / "test"
            cpp.write_text(program)
            subprocess.run([str(ROOT / "scripts/env.py"), "c++", "-std=c++20", str(cpp), "-o", str(binary)], check=True, capture_output=True)
            subprocess.run([str(binary), str(root / "fs")], check=True, capture_output=True, timeout=10)

    def test_existing_redirected_and_unreadable_receipts_protect_runtime(self):
        source = (ROOT / "native/src/core/bootstages.rs").read_text()
        start = source.index("fn managed_runtime()")
        end = source.index("\n}\n", start) + 2
        function = source[start:end].replace("fn managed_runtime()", "fn managed_runtime(root: &std::path::Path)")
        function = function.replace('"/data/adb/kitsune/system-mode/transaction.env"', 'root.join("receipt")')
        with tempfile.TemporaryDirectory(prefix="kitsune-boot-update-") as temporary:
            root = Path(temporary)
            program = root / "test.rs"
            program.write_text(function + r'''
fn main() {
    use std::fs;
    let root = std::path::PathBuf::from(std::env::args().nth(1).expect("root"));
    fs::create_dir(&root).expect("directory");
    assert!(!managed_runtime(&root));
    let receipt = root.join("receipt");
    fs::write(&receipt, "STATE=BOOT_VERIFIED\n").expect("receipt");
    assert!(managed_runtime(&root));
    fs::write(&receipt, "malformed").expect("receipt");
    assert!(managed_runtime(&root));
    fs::remove_file(&receipt).expect("remove");
    std::os::unix::fs::symlink("missing", &receipt).expect("symlink");
    assert!(managed_runtime(&root));
    fs::remove_file(&receipt).expect("remove");
    fs::create_dir(&receipt).expect("directory receipt");
    assert!(managed_runtime(&root));
    fs::remove_dir(&receipt).expect("remove");
    fs::remove_dir(&root).expect("remove");
    fs::write(&root, "not a directory").expect("invalid parent");
    assert!(managed_runtime(&root));
}
''')
            binary = root / "test"
            subprocess.run([str(ROOT / "scripts/env.py"), "rustc", "--edition=2024", str(program), "-o", str(binary)], check=True, capture_output=True)
            subprocess.run([str(binary), str(root / "fs")], check=True, capture_output=True, timeout=10)
