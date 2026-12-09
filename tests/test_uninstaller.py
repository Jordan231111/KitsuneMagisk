"""Exercise the boot restoration phase of Complete Uninstall on disposable files."""

import gzip
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
RAMDISKS = ("ramdisk.cpio", "vendor_ramdisk/init_boot.cpio", "vendor_ramdisk/ramdisk.cpio")


class UninstallTest(unittest.TestCase):
    def run_restore(self, ramdisk, backup="missing", fail="", empty=False, companion=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "partition").write_bytes(b"installed")
            (root / "boot.img.gz").write_bytes(gzip.compress(b"stock image"))
            if fail == "dtbo":
                (root / "dtbo.img.gz").write_bytes(gzip.compress(b"stock dtbo"))
            if companion:
                (root / "dtb.img.gz").write_bytes(gzip.compress(b"stock dtb"))
                path = root / "dtbo.img.gz"
                if companion == "symlink":
                    path.symlink_to(root / "boot.img.gz")
                elif companion == "dangling":
                    path.symlink_to(root / "absent")
                elif companion == "fifo":
                    os.mkfifo(path)
                elif companion == "directory":
                    path.mkdir()
                elif companion == "truncated":
                    path.write_bytes(gzip.compress(b"incomplete")[:-4])
                elif companion == "empty":
                    path.write_bytes(gzip.compress(b""))
                elif companion == "valid":
                    path.write_bytes(gzip.compress(b"stock dtbo"))
            tool = root / "magiskboot"
            tool.write_text("""#!/bin/sh
case "$1" in
  unpack)
    mkdir -p vendor_ramdisk
    echo patched > "$RAMDISK_FIXTURE"
    [ "$FAIL" != unpack ] || exit 127
    [ "$FAIL" != sign ] || exit 2
    case "$RAMDISK_FIXTURE" in vendor_ramdisk/*) exit 3;; esac ;;
  cpio)
    [ "$2" = "$RAMDISK_FIXTURE" ] && [ -e "$2" ] || exit 127
    case "$3" in
      test) [ "$FAIL" != classify ] || exit 3; exit 1 ;;
      'exists .backup/.magisk') exit 0 ;;
      'extract .backup/.magisk config.orig')
        [ "$FAIL" != extract ] || exit 1
        echo SHA1=fixture > config.orig ;;
      restore) [ "$FAIL" != restore ] || exit 1; echo restored > "$2" ;;
      'ls -r') [ "$FAIL" != list ] || exit 1; [ "$EMPTY" = yes ] || echo fstab ;;
      *) exit 127 ;;
    esac ;;
  repack)
    [ "$FAIL" != repack ] || exit 1
    if [ "$RAMDISK_FIXTURE" = ramdisk.cpio ] && [ "$EMPTY" = yes ]; then
      [ ! -e ramdisk.cpio ] || exit 1
    else
      [ "$(cat "$RAMDISK_FIXTURE")" = restored ] || exit 1
    fi
    echo repacked > new-boot.img ;;
  *) exit 127 ;;
esac
""")
            tool.chmod(0o700)
            # Run the shipped detection, selection, restore, repack and flash calls.
            # Stop before device cleanup. Only the native and partition interfaces are mocked.
            source = (ROOT / "scripts/uninstaller.sh").read_text()
            start = source.index("CHROMEOS=false")
            end = source.index("if $BOOTMODE; then", start)
            shell = r'''
. "$UTIL"
ui_print() { echo "$1"; }
abort() { echo "$1"; exit 1; }
dos2unix() { tr -d '\r'; }
find_stock_backup() {
  [ "$1" = fixture ] || exit 3
  case "$BACKUP" in valid) pwd;; invalid) return 2;; missing) return 1;; esac
}
flash_image() {
  echo "FLASH $2"
  [ "$FAIL" != flash ] || return 1
  [ "$FAIL:$2" != dtbo:dtbo-partition ] || return 1
  case "$1" in *.gz) gzip -dc "$1" > "$2";; *) cp "$1" "$2";; esac
}
find_block() { echo "$1-partition"; }
sign_chromeos() { [ "$FAIL" != sign ]; }
BOOTIMAGE=partition
'''
            result = subprocess.run(
                ["bash", "-c", shell + source[start:end]], cwd=root,
                env={**os.environ, "UTIL": str(ROOT / "scripts/util_functions.sh"),
                     "RAMDISK_FIXTURE": ramdisk, "FAIL": fail, "BACKUP": backup,
                     "EMPTY": "yes" if empty else "no"},
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, timeout=10,
            )
            return result, (root / "partition").read_bytes()

    def test_verified_image_and_internal_recovery_for_each_ramdisk(self):
        for ramdisk in RAMDISKS:
            for backup, expected in (("valid", b"stock image"), ("missing", b"repacked\n")):
                with self.subTest(ramdisk=ramdisk, backup=backup):
                    result, restored = self.run_restore(ramdisk, backup)
                    self.assertEqual(result.returncode, 0, result.stdout)
                    self.assertEqual(restored, expected)

    def test_empty_top_level_and_vendor_table_fragments(self):
        for ramdisk in RAMDISKS:
            with self.subTest(ramdisk=ramdisk):
                result, restored = self.run_restore(ramdisk, empty=True)
                self.assertEqual(result.returncode, 0, result.stdout)
                self.assertEqual(restored, b"repacked\n")

    def test_invalid_companion_refuses_before_any_partition_write(self):
        for kind in ("symlink", "dangling", "fifo", "directory", "truncated", "empty"):
            with self.subTest(kind=kind):
                result, image = self.run_restore(RAMDISKS[1], backup="valid", companion=kind)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertIn("Invalid stock dtbo backup", result.stdout)
                self.assertNotIn("FLASH ", result.stdout)
                self.assertEqual(image, b"installed")

    def test_stock_boot_is_written_after_verified_companions(self):
        result, image = self.run_restore(RAMDISKS[1], backup="valid", companion="valid")
        self.assertEqual(result.returncode, 0, result.stdout)
        flashes = [line for line in result.stdout.splitlines() if line.startswith("FLASH ")]
        self.assertEqual(flashes, ["FLASH dtb-partition", "FLASH dtbo-partition", "FLASH partition"])
        self.assertEqual(image, b"stock image")

    def test_failure_stops_before_cleanup(self):
        for fail in ("unpack", "classify", "extract", "restore", "list", "repack", "sign", "flash"):
            with self.subTest(fail=fail):
                result, image = self.run_restore(RAMDISKS[0], fail=fail)
                self.assertNotEqual(result.returncode, 0, result.stdout)
                self.assertEqual(image, b"installed")
        result, image = self.run_restore(RAMDISKS[1], backup="invalid")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(image, b"installed")
        result, image = self.run_restore(RAMDISKS[1], backup="valid", fail="dtbo")
        self.assertNotEqual(result.returncode, 0, result.stdout)
        self.assertEqual(image, b"installed")
