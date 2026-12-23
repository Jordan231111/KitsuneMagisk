"""Run the real pre-init budget parser after module installers change IFS."""

import os
from pathlib import Path
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class PreinitModuleEnvironmentTest(unittest.TestCase):
    def run_budget(self, size, separator):
        source = (ROOT / "scripts/util_functions.sh").read_text()
        start = source.index("copy_preinit_files() (")
        header = source[start:source.index("  # Serialize manager", start)]
        start = source.index("  local sizes totals", start)
        body = source[start:source.index("  space=$(df ", start)]
        with tempfile.TemporaryDirectory(prefix="kitsune-module-env-") as directory:
            root = Path(directory)
            policy = root / "modules/demo/sepolicy.rule"
            policy.parent.mkdir(parents=True)
            with policy.open("wb") as stream:
                stream.truncate(size)
            program = (
                'ui_print() { printf "%s\\n" "$*"; }\n'
                'stat() { ' + shlex.quote(sys.executable) +
                ' -c \'import os,sys; print(os.stat(sys.argv[1]).st_size)\' "$3"; }\n'
                'EARLY=false\n' + header + body +
                '  printf "accepted:%s:%s\\n" "$bytes" "$entries"\n)\n'
                'IFS="$MODULE_IFS"\ncopy_preinit_files\n'
            ).replace("/data/adb", str(root))
            return subprocess.run([shutil.which("bash") or "/bin/bash", "-c", program], capture_output=True, text=True,
                                  env=dict(os.environ, MODULE_IFS=separator), timeout=5)

    def test_normal_policy_after_newline_only_module_installer(self):
        for separator in (" \t\n", "\n"):
            with self.subTest(separator=repr(separator)):
                result = self.run_budget(790, separator)
                self.assertEqual(0, result.returncode, result.stdout + result.stderr)
                self.assertIn("accepted:790:1", result.stdout)

    def test_sparse_oversize_policy_still_rejected(self):
        result = self.run_budget(33554433, "\n")
        self.assertNotEqual(0, result.returncode)
        self.assertIn("exceeds the snapshot budget", result.stdout)

    def test_missing_or_untrusted_runtime_never_creates_a_state_directory(self):
        source = (ROOT / "scripts/util_functions.sh").read_text()
        functions = source[source.index("has_module_runtime()"):source.index("set_perm()")]
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            runtime = root / "debug_ramdisk"
            runtime.mkdir()
            other = root / "other"
            (other / ".magisk").mkdir(parents=True)
            config = root / "adb/magisk/config"
            config.parent.mkdir(parents=True)
            config.write_text("SYSTEMMODE=true\n")
            script = (functions.replace("/debug_ramdisk", str(runtime))
                      .replace("/sbin", str(root / "sbin"))
                      .replace("/data/adb", str(root / "adb")))
            script += """
ui_print() { echo "$1"; }
mkdir() { echo "unexpected mkdir $*"; return 1; }
"""
            for value in (None, "", "/", ".", str(other), str(runtime)):
                with self.subTest(runtime=value):
                    env = dict(os.environ)
                    env.pop("MAGISKTMP", None)
                    if value is not None:
                        env["MAGISKTMP"] = value
                    result = subprocess.run(["bash", "-c", script + "copy_preinit_files"], cwd=root, env=env,
                                            capture_output=True, text=True, timeout=5)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn("runtime directory unavailable", result.stdout)
                    self.assertNotIn("unexpected mkdir", result.stdout)
            def valid_runtime():
                result = subprocess.run(["bash", "-c", script + 'has_module_runtime "$MAGISKTMP"'],
                                        env=dict(os.environ, MAGISKTMP=str(runtime)), timeout=5)
                return result.returncode == 0

            (runtime / ".magisk").symlink_to(other / ".magisk", target_is_directory=True)
            self.assertTrue(valid_runtime())
            (runtime / ".magisk").unlink()
            (runtime / ".magisk").symlink_to("/", target_is_directory=True)
            self.assertFalse(valid_runtime())
            (runtime / ".magisk").unlink()
            (runtime / ".magisk").mkdir()
            self.assertTrue(valid_runtime())
            (runtime / ".magisk").rmdir()
            runtime.rmdir()
            runtime.symlink_to(other, target_is_directory=True)
            self.assertTrue(valid_runtime())

    def test_flock_descriptors_avoid_exec_for_mksh(self):
        for rel in ("scripts/util_functions.sh", "scripts/app_functions.sh"):
            text = (ROOT / rel).read_text()
            for fd in ("7", "8", "9"):
                self.assertNotRegex(
                    text,
                    rf"exec\s+{fd}[<>][^\n]*\n?\s*flock\s+-x\s+{fd}\b",
                    f"{rel} opens fd {fd} via exec before external flock (FD_CLOEXEC in mksh)",
                )
                self.assertNotRegex(
                    text,
                    rf"exec\s+{fd}[<>][^\n]*&&\s*flock\s+-x\s+{fd}\b",
                    f"{rel} opens fd {fd} via exec before external flock (FD_CLOEXEC in mksh)",
                )

    def test_copy_preinit_files_passes_open_lock_fd_to_external_flock(self):
        source = (ROOT / "scripts/util_functions.sh").read_text()
        functions = source[source.index("has_module_runtime()"):source.index("set_perm()")]
        with tempfile.TemporaryDirectory(prefix="kitsune-flock-fd-") as temporary:
            root = Path(temporary)
            runtime = root / "debug_ramdisk"
            preinit_target = root / "preinit"
            preinit_target.mkdir()
            (runtime / ".magisk").mkdir(parents=True)
            (runtime / ".magisk/preinit").symlink_to(preinit_target, target_is_directory=True)
            (runtime / ".magisk/early-mount-api").write_text("2\n")
            adb = root / "adb"
            (adb / "modules").mkdir(parents=True)
            bin_dir = root / "bin"
            bin_dir.mkdir()
            flock_bin = bin_dir / "flock"
            flock_bin.write_text(
                f"#!{sys.executable}\n"
                "import os, sys\n"
                "fd = int(sys.argv[2])\n"
                "os.fstat(fd)\n"
                "print(f'flock_fd_ok:{fd}')\n"
                "sys.exit(42)\n"
            )
            flock_bin.chmod(0o755)
            script = (functions.replace("/debug_ramdisk", str(runtime))
                      .replace("/sbin", str(root / "sbin"))
                      .replace("/data/adb", str(adb)))
            script += 'ui_print() { printf "%s\\n" "$*"; }\ncopy_preinit_files\n'
            env = dict(os.environ, MAGISKTMP=str(runtime), PATH=f"{bin_dir}:{os.environ.get('PATH', '')}")
            result = subprocess.run(
                [shutil.which("bash") or "/bin/bash", "-c", script],
                capture_output=True, text=True, env=env, timeout=5,
            )
            self.assertIn("flock_fd_ok:9", result.stdout, result.stdout + result.stderr)
            self.assertEqual(1, result.returncode, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
