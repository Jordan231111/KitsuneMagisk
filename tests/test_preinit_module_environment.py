"""Check installer shell descriptors and the pre-init budget parser."""

import os
from pathlib import Path
import re
import shlex
import shutil
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]


class PreinitModuleEnvironmentTest(unittest.TestCase):
    def test_external_locks_inherit_only_the_selected_descriptor(self):
        # Bash inherits exec descriptors by default. Android mksh needs an
        # explicit redirection on the child, scoped to that command alone.
        for script, expected in (
            ("app_functions.sh", ["0<&9", "0<&9"]),
            ("util_functions.sh", ["0<&8", "1>&9", "1>&8", "1>&9"]),
            ("system_mode_transaction.sh", ["9>&9", "9>&9"]),
        ):
            source = (ROOT / "scripts" / script).read_text()
            calls = re.findall(r"\bflock -[xnu] (\d+)([^\n]*)", source)
            with self.subTest(script=script):
                self.assertEqual(len(calls), len(expected))
                for (fd, arguments), redirect in zip(calls, expected):
                    self.assertEqual(fd, redirect[0])
                    self.assertRegex(arguments, rf"^\s+{re.escape(redirect)}(?:[;\s]|$)")

    def test_external_readers_keep_the_pinned_receipt_and_archive(self):
        app = (ROOT / "scripts/app_functions.sh").read_text()
        util = (ROOT / "scripts/util_functions.sh").read_text()
        readers = [line for line in app.splitlines()
                   if re.search(r"\b(?:stat|tail) .*?/proc/self/fd/7", line)]
        self.assertEqual(len(readers), 3)
        archive = [line for line in util.splitlines() if '"$archive"' in line]
        self.assertEqual(len(archive), 6)
        for line in readers + archive:
            with self.subTest(command=line):
                self.assertIn(" 7<&7", line)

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


if __name__ == "__main__":
    unittest.main()
