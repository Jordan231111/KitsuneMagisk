"""Exercise stock-image backup and recovery failures with ordinary files."""

import gzip
import hashlib
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[1]


class BootBackupTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory(prefix="kitsune-stock-")
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.data = self.root / "data"
        self.cache = self.root / "cache"
        self.runtime = self.data / "adb/magisk"
        self.runtime.mkdir(parents=True)
        self.cache.mkdir()
        for script in ("util_functions.sh", "app_functions.sh", "boot_patch.sh"):
            source = (ROOT / "scripts" / script).read_text()
            (self.root / script).write_text(source.replace("/data", str(self.data)).replace("/cache", str(self.cache)))

    def shell(self, command="run_migrations", **env):
        # Use the host gzip and cp. Their failure paths deliberately leave an
        # incomplete output, as a full destination filesystem can do.
        program = r'''
. ./app_functions.sh
. ./util_functions.sh
# Pass the directory to Python on fd 3. Its stdin must not be a directory.
flock() { "$PYTHON" -c 'import fcntl; fcntl.flock(3, fcntl.LOCK_EX)' 3<&"$2" </dev/null; }
fsync() {
  [ "${FAIL_SYNC:-0}" = 0 ] || return 1
  "$PYTHON" -c 'import os,sys
for path in sys.argv[1:]:
    fd = os.open(path, os.O_RDONLY)
    os.fsync(fd)
    os.close(fd)' "$@"
}
is_mounted() { [ "$1" = "$CACHE" ]; }
mv() {
  # Android 10 Toybox has -f but does not accept -T (including -Tf).
  case "$1" in -*T*) echo "mv: Unknown option ${1#-}" >&2; return 1;; esac
  moves=$((moves + 1))
  if [ "${CREATE_DIRECTORY_AT_RENAME:-0}" = 1 ]; then mkdir stock_boot.img || return 1; fi
  [ "$moves" != "${FAIL_RENAME_AT:-0}" ] && command mv "$@"
}
if ! command -v sha1sum >/dev/null; then sha1sum() { shasum -a 1 "$@"; }; fi
cp() {
  if [ "${FAIL_COPY:-0}" = 1 ]; then printf partial > "$2"; return 1; fi
  command cp "$@"
}
gzip() {
  if [ "$1" = -t ]; then echo "gzip: Unknown option t" >&2; return 1; fi
  if [ "$1" = -9c ]; then
    attempts=$((attempts + 1))
    if [ "$attempts" = "${FAIL_GZIP_AT:-0}" ]; then printf partial; return 1; fi
  fi
  command gzip "$@"
}
copy_preinit_files() { touch preinit-called; return "${PREINIT_STATUS:-0}"; }
''' + command + "\n"
        return subprocess.run(
            ["bash", "-c", program], cwd=self.root, capture_output=True, text=True,
            env=dict(os.environ, BOOTMODE="true", CACHE=str(self.cache), PYTHON=sys.executable, **env), timeout=10,
        )

    def backup_dir(self, content, root=None):
        return (root or self.data) / ("magisk_backup_" + hashlib.sha1(content).hexdigest())

    def assert_success(self, result):
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)

    def test_raw_set_and_multiple_legacy_backups(self):
        original = self.root / "read only image"
        original.write_bytes(b"raw boot")
        original.chmod(0o444)
        os.link(original, self.runtime / "stock_boot.img")
        for name in ("dtb", "dtbo", "dtbs"):
            (self.runtime / f"stock_{name}.img").write_bytes(name.encode())
        for index, directory in enumerate((self.data, self.runtime, self.runtime)):
            raw = f"legacy {index}".encode()
            filename = f"stock_boot_{hashlib.sha1(raw).hexdigest()}.img.gz"
            (directory / filename).write_bytes(gzip.compress(raw))
        self.assert_success(self.shell())
        directory = self.backup_dir(b"raw boot")
        for name in ("boot", "dtb", "dtbo", "dtbs"):
            expected = b"raw boot" if name == "boot" else name.encode()
            self.assertEqual(gzip.decompress((directory / f"{name}.img.gz").read_bytes()), expected)
        for index in range(3):
            raw = f"legacy {index}".encode()
            self.assertEqual(gzip.decompress((self.backup_dir(raw) / "boot.img.gz").read_bytes()), raw)
        self.assertEqual(original.read_bytes(), b"raw boot")
        self.assertEqual(list(self.runtime.glob("stock_*")), [])
        self.assertEqual(list(self.data.glob("stock_*")), [])
        self.assertTrue((self.root / "preinit-called").exists())

    def test_failed_multi_image_backup_preserves_originals_and_prior_archives(self):
        (self.runtime / "stock_boot.img").write_bytes(b"boot")
        (self.runtime / "stock_dtb.img").write_bytes(b"new dtb")
        directory = self.backup_dir(b"boot")
        directory.mkdir()
        previous = {"boot.img.gz": gzip.compress(b"boot"), "dtb.img.gz": gzip.compress(b"old dtb")}
        for name, contents in previous.items():
            (directory / name).write_bytes(contents)
        for fault in ({"FAIL_GZIP_AT": "2"}, {"FAIL_SYNC": "1"}, {"FAIL_RENAME_AT": "2"}):
            with self.subTest(fault=fault):
                self.assertNotEqual(self.shell(**fault).returncode, 0)
                self.assertEqual((self.runtime / "stock_boot.img").read_bytes(), b"boot")
                self.assertEqual((self.runtime / "stock_dtb.img").read_bytes(), b"new dtb")
                self.assertEqual({p.name: p.read_bytes() for p in directory.iterdir()}, previous)
                self.assertFalse((self.root / "preinit-called").exists())
        self.assert_success(self.shell())
        self.assertEqual(gzip.decompress((directory / "dtb.img.gz").read_bytes()), b"new dtb")
        self.assertFalse((self.runtime / "stock_boot.img").exists())

    def test_existing_archive_directory_is_preserved_and_raw_image_kept(self):
        raw = self.runtime / "stock_boot.img"
        raw.write_bytes(b"boot")
        target = self.backup_dir(b"boot")
        target.mkdir()
        conflict = target / "boot.img.gz"
        conflict.mkdir()
        self.assertNotEqual(self.shell().returncode, 0)
        self.assertEqual(list(conflict.iterdir()), [])
        self.assertEqual(list(target.iterdir()), [conflict])
        self.assertEqual(raw.read_bytes(), b"boot")

    def test_invalid_dtbo_archive_preserves_inputs_and_published_backup(self):
        raw = self.runtime / "stock_boot.img"
        raw.write_bytes(b"boot")
        self.assert_success(self.shell())
        target = self.backup_dir(b"boot")
        published = target / "dtbo.img.gz"
        previous = gzip.compress(b"old dtbo")
        published.write_bytes(previous)
        incoming = self.root / "dtbo.img.gz"
        archive = gzip.compress(b"new dtbo")
        wrong_crc = bytearray(archive)
        wrong_crc[-8] ^= 1
        for damaged in (wrong_crc, archive[:-4], b"plain bytes"):
            with self.subTest(damaged=damaged):
                incoming.write_bytes(damaged)
                raw.write_bytes(b"boot")
                result = self.shell('publish_stock_backup "$TARGET" dtbo.img.gz "$MAGISKBIN/stock_boot.img"',
                                    TARGET=str(target), MAGISKBIN=str(self.runtime))
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(incoming.read_bytes(), damaged)
                self.assertEqual(raw.read_bytes(), b"boot")
                self.assertEqual(published.read_bytes(), previous)
        # Android 10's gzip -dc copies non-gzip input verbatim with status 0.
        result = self.shell('gzip() { cat; }; stock_gzip_contents dtbo.img.gz')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")

    def test_legacy_copy_and_integrity_failures_preserve_both_copies(self):
        digest = hashlib.sha1(b"boot").hexdigest()
        directory = self.backup_dir(b"boot")
        directory.mkdir()
        archive = directory / "boot.img.gz"
        good = gzip.compress(b"boot")
        archive.write_bytes(good)
        legacy = self.runtime / f"stock_boot_{digest}.img.gz"
        for content, fault in ((good, {"FAIL_COPY": "1"}), (good[:-5], {}), (gzip.compress(b"other"), {})):
            with self.subTest(fault=fault, size=len(content)):
                legacy.write_bytes(content)
                self.assertNotEqual(self.shell(**fault).returncode, 0)
                self.assertEqual(legacy.read_bytes(), content)
                self.assertEqual(archive.read_bytes(), good)
                self.assertEqual(list(directory.iterdir()), [archive])
        legacy.write_bytes(good)
        self.assert_success(self.shell())
        self.assertFalse(legacy.exists())

    def test_direct_install_fails_before_writing_target(self):
        incoming = self.root / "install"
        incoming.mkdir()
        (incoming / "stock_boot.img").write_bytes(b"boot")
        target = self.root / "partition"
        target.write_bytes(b"boot")
        result = self.shell('flash_image() { echo changed > "$2"; }\n'
                            'fix_env() { touch runtime-replaced; }\n'
                            'direct_install "$PWD/install" "$PWD/partition"', FAIL_GZIP_AT="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(target.read_bytes(), b"boot")
        self.assertEqual((incoming / "stock_boot.img").read_bytes(), b"boot")
        self.assertFalse(self.backup_dir(b"boot").exists())
        self.assertFalse((self.root / "runtime-replaced").exists())

    def direct_install(self, **env):
        return self.shell(r'''
flash_image() { command cp "$1" "$2"; }
fix_env() { migrate_stock_backups --preserve "$MAGISKBIN" "$1" && rm -rf "$MAGISKBIN" "$1"; }
direct_install "$PWD/install" "$PWD/partition"
''', **env)

    def test_direct_install_stops_before_ota_if_mapped_preinit_refresh_fails(self):
        runtime = self.root / "runtime"
        for mapped in (False, True):
            with self.subTest(mapped=mapped):
                if mapped:
                    (runtime / ".magisk/preinit").mkdir(parents=True)
                result = self.shell(r'''
MAGISKTMP="$PWD/runtime"
migrate_stock_backups() { return 0; }
flash_image() { touch image-written; }
fix_env() { return 0; }
post_ota() { touch switched; }
direct_install "$PWD/install" "$PWD/partition" && post_ota _b
''', PREINIT_STATUS="1")
                self.assertTrue((self.root / "image-written").exists())
                self.assertEqual(result.returncode == 0, not mapped)
                self.assertEqual((self.root / "switched").exists(), not mapped)
                if mapped:
                    self.assertIn("pre-init refresh failed", result.stdout)
                else:
                    (self.root / "switched").unlink()
                (self.root / "image-written").unlink()

    def test_direct_install_keeps_unrelated_damaged_backups(self):
        incoming = self.root / "install"
        incoming.mkdir()
        raw = b"current stock"
        digest = hashlib.sha1(raw).hexdigest()
        (incoming / "stock_boot.id").write_text(f"0 {digest}\n")
        (incoming / "stock_boot.img").write_bytes(raw)
        (incoming / "new-boot.img").write_bytes(b"patched")
        (self.root / "partition").write_bytes(raw)
        canonical = self.backup_dir(raw)
        canonical.mkdir()
        archive = canonical / "boot.img.gz"
        archive.write_bytes(gzip.compress(raw))
        previous_inode = archive.stat().st_ino
        unrelated = f"stock_boot_{hashlib.sha1(b'old').hexdigest()}.img.gz"
        damaged = self.data / unrelated
        damaged.write_bytes(b"truncated")
        wrong = gzip.compress(b"digest mismatch")
        (self.runtime / unrelated).write_bytes(wrong)
        cached = self.backup_dir(b"another slot", self.cache)
        cached.mkdir()
        (cached / "boot.img.gz").write_bytes(b"bad archive")

        result = self.direct_install(FAIL_GZIP_AT="1")
        self.assert_success(result)
        self.assertIn("manual inspection", result.stdout)
        self.assertEqual((self.root / "partition").read_bytes(), b"patched")
        self.assertEqual(damaged.read_bytes(), b"truncated")
        self.assertEqual((cached / "boot.img.gz").read_bytes(), b"bad archive")
        self.assertEqual([p.read_bytes() for p in self.data.glob(f"magisk_unmigrated_*/{unrelated}")], [wrong])
        self.assertEqual(archive.stat().st_ino, previous_inode)

    def test_repatch_checks_its_own_recorded_backup(self):
        target = self.root / "partition"
        incoming = self.root / "install"
        incoming.mkdir()
        target.write_bytes(b"previously patched")
        (incoming / "new-boot.img").write_bytes(b"repatched")
        digest = hashlib.sha1(b"other slot stock").hexdigest()
        marker = incoming / "stock_boot.id"
        marker.write_text(f"0 {digest}\n")
        self.assertNotEqual(self.direct_install().returncode, 0)
        self.assertEqual(target.read_bytes(), b"previously patched")
        marker.write_text(f"1 {digest}\n")
        saved = self.data / f"magisk_backup_{digest}"
        saved.mkdir()
        canonical = saved / "boot.img.gz"
        canonical.write_bytes(gzip.compress(b"wrong image"))
        self.assertNotEqual(self.direct_install().returncode, 0)
        self.assertEqual(target.read_bytes(), b"previously patched")
        canonical.unlink()
        saved.rmdir()
        claimed = self.runtime / f"stock_boot_{digest}.img.gz"
        claimed.write_bytes(b"damaged")
        for _ in range(2):
            self.assert_success(self.shell("run_migrations --scan"))
            self.assertNotEqual(self.direct_install().returncode, 0)
            self.assertEqual(target.read_bytes(), b"previously patched")
            self.assertEqual(claimed.read_bytes(), b"damaged")
        # Old patched images can legitimately have only an internal ramdisk backup.
        claimed.unlink()
        self.assert_success(self.direct_install())
        self.assertEqual(target.read_bytes(), b"repatched")

    def test_untrusted_backup_entries_are_never_opened(self):
        pipe = self.root / "pipe"
        os.mkfifo(pipe)
        legacy = self.runtime / "stock_boot.img.gz"
        legacy.symlink_to(pipe)
        special = self.runtime / "stock_boot.stale.gz"
        os.mkfifo(special)
        self.assert_success(self.shell('migrate_stock_backups --preserve "$MAGISKBIN"'))
        saved_link, = self.data.glob(f"magisk_unmigrated_*/{legacy.name}")
        saved_fifo, = self.data.glob(f"magisk_unmigrated_*/{special.name}")
        self.assertEqual(saved_link.readlink(), pipe)
        self.assertTrue(saved_fifo.is_fifo())
        incoming = self.root / "install"
        incoming.mkdir()
        (incoming / "new-boot.img").write_bytes(b"patched")
        target = self.root / "partition"
        target.write_bytes(b"stock")
        for name in ("stock_boot.img", "stock_boot.id"):
            with self.subTest(name=name):
                link = incoming / name
                link.symlink_to(pipe)
                self.assertNotEqual(self.direct_install().returncode, 0)
                self.assertEqual(link.readlink(), pipe)
                self.assertEqual(target.read_bytes(), b"stock")
                link.unlink()

    def test_recovery_cache_backup_migrates_after_data_is_available(self):
        runtime = self.cache / "data_adb/magisk"
        runtime.mkdir(parents=True)
        (runtime / "stock_boot.img").write_bytes(b"boot")
        (runtime / "stock_dtbo.img").write_bytes(b"dtbo")
        self.assert_success(self.shell('migrate_stock_backups "$CACHE/data_adb/magisk"', DATA="false"))
        cached = self.backup_dir(b"boot", self.cache)
        archives = {p.name: p.read_bytes() for p in cached.iterdir()}
        self.assertEqual(set(archives), {"boot.img.gz", "dtbo.img.gz"})
        self.assertFalse(self.backup_dir(b"boot").exists())
        self.assertNotEqual(self.shell(FAIL_COPY="1").returncode, 0)
        self.assertEqual({p.name: p.read_bytes() for p in cached.iterdir()}, archives)
        self.assert_success(self.shell())
        self.assertEqual({p.name: p.read_bytes() for p in self.backup_dir(b"boot").iterdir()}, archives)
        self.assertFalse(cached.exists())

    def test_capture_read_error_preserves_previous_stock_copy(self):
        (self.root / "stock_boot.img").write_bytes(b"previous")
        (self.root / "input.img").write_bytes(b"new stock")
        magiskboot = self.root / "magiskboot"
        magiskboot.write_text("#!/bin/sh\nexit 0\n")
        magiskboot.chmod(0o700)
        result = self.shell(r'''
SOURCEDMODE=true
abort() { echo "$1"; exit 1; }
cat() { if [ "$1" = input.img ]; then printf partial; return 1; fi; command cat "$@"; }
. ./boot_patch.sh input.img
''')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Cannot save stock boot image", result.stdout)
        self.assertEqual((self.root / "stock_boot.img").read_bytes(), b"previous")
        self.assertEqual(list(self.root.glob(".stock_boot.*")), [])

    def test_stock_capture_uses_old_android_mv_and_refuses_directories(self):
        data = b"stock boot contents"
        (self.root / "input.img").write_bytes(data)
        backup = self.root / "stock_boot.img"
        backup.write_bytes(b"previous")
        previous = self.root / "previous"
        os.link(backup, previous)
        magiskboot = self.root / "magiskboot"
        magiskboot.write_text("""#!/bin/sh
if [ "$1" = sha1 ]; then
  "$PYTHON" -c 'import hashlib, pathlib, sys; print(hashlib.sha1(pathlib.Path(sys.argv[1]).read_bytes()).hexdigest())' "$2"
fi
""")
        magiskboot.chmod(0o700)
        patch = r'''
SOURCEDMODE=true
BOOTMODE=false
ui_print() { :; }
abort() { echo "$1"; exit 1; }
. ./boot_patch.sh input.img
'''
        self.assertNotEqual(self.shell(patch, FAIL_RENAME_AT="1").returncode, 0)
        self.assertEqual(backup.read_bytes(), b"previous")
        self.assertTrue(backup.samefile(previous))
        self.assertEqual(list(self.root.glob(".stock_boot.*")), [])
        self.assert_success(self.shell(patch))
        self.assertEqual(backup.read_bytes(), data)
        self.assertEqual(backup.stat().st_mode & 0o777, 0o600)
        self.assertEqual(previous.read_bytes(), b"previous")
        self.assertEqual(list(self.root.glob(".stock_boot.*")), [])
        self.assertFalse((self.root / "stock_boot.id").exists())
        direct = patch.replace(". ./boot_patch.sh input.img", ". ./boot_patch.sh input.img --direct")
        self.assert_success(self.shell(direct))
        self.assertEqual((self.root / "stock_boot.id").read_text(), f"0 {hashlib.sha1(data).hexdigest()}\n")
        backup.unlink()
        directory = self.root / "directory"
        directory.mkdir()
        for symlink in (False, True):
            with self.subTest(symlink=symlink):
                if symlink:
                    backup.symlink_to(directory, target_is_directory=True)
                else:
                    backup.mkdir()
                conflict = backup / "sentinel"
                conflict.write_bytes(b"keep")
                result = self.shell(patch)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn("Cannot save stock boot image", result.stdout)
                self.assertEqual(list(backup.iterdir()), [conflict])
                self.assertEqual(conflict.read_bytes(), b"keep")
                self.assertEqual(list(self.root.glob(".stock_boot.*")), [])
                conflict.unlink()
                if symlink:
                    backup.unlink()
                else:
                    backup.rmdir()
        # The destination can become a directory after the shell's type check.
        result = self.shell(patch, CREATE_DIRECTORY_AT_RENAME="1")
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("Cannot save stock boot image", result.stdout)
        self.assertEqual(list(backup.iterdir()), [])
        self.assertEqual(list(self.root.glob(".stock_boot.*")), [])

    def test_restore_requires_the_expected_boot_content(self):
        digest = hashlib.sha1(b"boot").hexdigest()
        command = 'grep_prop() { echo "$DIGEST"; }\n' \
                  'flash_image() { gzip -dc < "$1" > "$2"; }\nrestore_imgs partition'
        target = self.root / "partition"
        target.write_bytes(b"installed")
        data = self.backup_dir(b"boot")
        data.mkdir()
        (data / "boot.img.gz").write_bytes(gzip.compress(b"different image"))
        for candidate in (digest, "../alternate"):
            self.assertNotEqual(self.shell(command, DIGEST=candidate).returncode, 0)
            self.assertEqual(target.read_bytes(), b"installed")
        self.assertEqual(self.shell('find_stock_backup "$DIGEST"', DIGEST=digest).returncode, 2)
        self.assertEqual(self.shell('find_stock_backup ""').returncode, 1)
        cached = self.backup_dir(b"boot", self.cache)
        cached.mkdir()
        (cached / "boot.img.gz").write_bytes(gzip.compress(b"boot"))
        self.assert_success(self.shell(command, DIGEST=digest))
        self.assertEqual(target.read_bytes(), b"boot")


if __name__ == "__main__":
    unittest.main()
