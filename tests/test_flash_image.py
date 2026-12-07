"""Exercise the ordinary installer image writer on bounded regular-file fixtures."""

import gzip
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]
HARNESS = r'''
BOOTMODE=true
. "$1"
function [ {
  case "$1:$2" in
    "-b:$TARGET") builtin [ "$KIND" = block ]; return ;;
    "-c:$TARGET") builtin [ "$KIND" = nand ]; return ;;
  esac
  builtin [ "$@"
}
blockdev() {
  case "$1" in
    --getsize64) echo "$CAPACITY" ;;
    --getro) if [[ $FAULT = readonly ]]; then echo 1; else echo 0; fi ;;
    --setrw) return 1 ;;
  esac
}
cat() {
  case "$FAULT" in
    short) head -c 5; return 0 ;;
    read) head -c 5; return 1 ;;
  esac
  command cat "$@"
}
dd() {
  [[ $FAULT != write ]] || return 1
  command "$DD" "$@"
}
flash_eraseall() { [[ $FAULT != erase ]] && : > "$1"; }
nandwrite() { [[ $1 = -p && $3 = - && $FAULT != nand ]] && command cat > "$2"; }
flash_image "$IMAGE" "$TARGET"
'''


class FlashImageTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.work = Path(temporary.name)
        self.script = self.work / "functions.sh"
        source = (ROOT / "scripts/util_functions.sh").read_text()
        self.harness = HARNESS
        if sys.platform == "darwin":
            source = source.replace("/proc/self/fd/", "/dev/fd/")
            # Darwin exposes the descriptor offset through lseek rather than Linux fdinfo.
            self.harness = r'''
awk() {
  if [[ $2 = /proc/self/fdinfo/9 ]]; then
    "$PYTHON" -c 'import os; print(os.lseek(9, 0, os.SEEK_CUR))'
  else command awk "$@"; fi
}
stat() { /usr/bin/stat -Lf %z "$3"; }
''' + self.harness
        self.script.write_text(source)
        self.image = self.work / "boot 'image"
        self.target = self.work / "destination"
        self.payload = b"boot image data" * 17
        self.original = b"x" * 1029
        self.target.write_bytes(self.original)

    def flash(self, kind="block", fault="", capacity=None):
        env = dict(os.environ, IMAGE=str(self.image), TARGET=str(self.target), KIND=kind,
                   FAULT=fault, CAPACITY=str(len(self.original) if capacity is None else capacity),
                   DD=shutil.which("gdd") or "dd", PYTHON=sys.executable)
        return subprocess.run(["bash", "-c", self.harness, "flash-test", str(self.script)],
                              env=env, capture_output=True, text=True, timeout=10).returncode

    def test_raw_and_gzip_fill_exact_capacity(self):
        for compressed in (False, True):
            with self.subTest(compressed=compressed):
                if compressed:
                    self.image = self.image.with_suffix(".gz")
                self.image.write_bytes(gzip.compress(self.payload) if compressed else self.payload)
                self.target.write_bytes(self.original)
                self.assertEqual(0, self.flash())
                self.assertEqual(self.payload.ljust(len(self.original), b"\0"), self.target.read_bytes())
                self.assertEqual(0, self.flash(kind="file"))
                self.assertEqual(self.payload, self.target.read_bytes())

    def test_invalid_gzip_or_expanded_overflow_preserves_target(self):
        self.image = self.image.with_suffix(".gz")
        valid = gzip.compress(self.payload + self.original)
        bad_crc = bytearray(valid)
        bad_crc[-8] ^= 1
        for archive in (valid[:-4], bad_crc):
            self.image.write_bytes(archive)
            for kind in ("block", "nand", "file"):
                self.assertEqual(3, self.flash(kind=kind))
                self.assertEqual(self.original, self.target.read_bytes())
        self.image.write_bytes(valid)
        self.assertEqual(1, self.flash())
        self.assertEqual(self.original, self.target.read_bytes())

    def test_read_write_and_short_output_fail(self):
        self.image.write_bytes(self.payload)
        self.assertEqual(2, self.flash(fault="readonly"))
        self.assertEqual(self.original, self.target.read_bytes())
        for fault in ("short", "read", "write"):
            with self.subTest(fault=fault):
                self.target.write_bytes(self.original)
                self.assertEqual(3, self.flash(fault=fault))
        self.assertEqual(3, self.flash(kind="nand", fault="erase"))
        self.assertEqual(3, self.flash(kind="nand", fault="nand"))
        self.assertEqual(0, self.flash(kind="nand"))
        self.assertEqual(self.payload, self.target.read_bytes())

    def test_invalid_source_and_destination_are_rejected(self):
        self.assertEqual(3, self.flash())
        self.image.touch()
        self.assertEqual(3, self.flash())
        self.assertEqual(self.original, self.target.read_bytes())
        self.image.write_bytes(self.payload)
        self.target.unlink()
        self.assertEqual(3, self.flash(kind="file"))
        self.assertFalse(self.target.exists())
        self.target.symlink_to(self.image)
        self.assertEqual(3, self.flash(kind="file"))
        self.assertEqual(self.payload, self.image.read_bytes())

    def test_installers_stop_before_cleanup_after_write_failure(self):
        image = self.work / "new-boot.img"
        image.write_bytes(self.payload)
        (self.work / "boot_patch.sh").touch()
        for function, script in (("direct_install", "app_functions.sh"),
                                 ("install_magisk", "util_functions.sh")):
            shell = r'''
BOOTMODE=true
. "$1"
MAGISKBIN=$2
BOOTIMAGE=$2/destination
migrate_stock_backups() { :; }
flash_image() { return 3; }
abort() { echo "$1"; exit 1; }
"$3" "$2" "$BOOTIMAGE"
'''
            with self.subTest(function=function):
                result = subprocess.run(["bash", "-c", shell, "caller-test",
                                         str(ROOT / "scripts" / script), str(self.work), function],
                                        capture_output=True, text=True, timeout=10)
                self.assertNotEqual(0, result.returncode)
                self.assertIn("Could not write", result.stdout)
                self.assertEqual(self.payload, image.read_bytes())
