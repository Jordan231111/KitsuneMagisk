"""Classify independent compression headers with the production Rust detector."""
from pathlib import Path
import bz2
import gzip
import lzma
import os
import struct
import subprocess
import tempfile
import textwrap
import unittest
from unittest import mock
import zlib

from tools.boot_qualification import Runner

ROOT = Path(__file__).resolve().parents[1]


class XzReferenceTest(unittest.TestCase):
    def test_each_filter_selects_its_decoder_before_reading_candidate_data(self):
        expected = {10: b"Kitsune XZ ARM64\n", 11: b"Kitsune XZ RISC-V\n"}
        runner = Runner("unused", "unused", ROOT, ROOT)
        for unsupported in (set(), {10}, {11}, {10, 11}):
            def system(data):
                if data[14] in unsupported:
                    raise lzma.LZMAError("unsupported filter")
                return expected[data[14]]

            def reference(data):
                return expected[data[14]]

            with self.subTest(unsupported=unsupported), \
                    mock.patch.object(lzma, "decompress", system), \
                    mock.patch.object(runner, "embedded_xz_decoder", return_value=reference) as build:
                selected = runner.xz_decoders()
                self.assertEqual(set(selected), set(expected))
                self.assertEqual(build.call_count, int(bool(unsupported)))
                for code in expected:
                    self.assertIs(selected[code], reference if code in unsupported else system)

    def test_incorrect_control_or_damaged_candidate_fails(self):
        runner = Runner("unused", "unused", ROOT, ROOT)
        with mock.patch.object(runner, "embedded_xz_decoder") as build:
            with mock.patch.object(lzma, "decompress", return_value=b"wrong"):
                with self.assertRaisesRegex(RuntimeError, "ARM64"):
                    runner.xz_decoders()
            with mock.patch.object(lzma, "decompress", side_effect=[
                    b"Kitsune XZ ARM64\n", b"Kitsune XZ RISC-V\n", lzma.LZMAError("truncated")]):
                selected = runner.xz_decoders()
                with self.assertRaises(lzma.LZMAError):
                    selected[10](b"damaged")
            build.assert_not_called()
            build.return_value = lambda data: b"broken"
            with mock.patch.object(lzma, "decompress", side_effect=lzma.LZMAError("unsupported")):
                with self.assertRaisesRegex(RuntimeError, "ARM64"):
                    runner.xz_decoders()


@unittest.skipUnless((Path(os.environ.get("ANDROID_HOME", "")) / "ndk/magisk/ONDK_VERSION").is_file(),
                     "Requires configured ONDK")
class BootFormatTest(unittest.TestCase):
    def test_repack_preserves_existing_output_when_mapping_is_unavailable(self):
        # Use the production open, mapping and publish blocks with a tiny file.
        # Only the mapping result is supplied by the test. Do not rely on a
        # machine-specific address space limit to force a failed mapping.
        source = (ROOT / "native/src/boot/bootimg.cpp").read_text()
        repack = source[source.index("void repack("):source.index("\nvoid cleanup()")]
        stage = repack[repack.index("    // Do not truncate"):repack.index("    // Copy non-standard headers")]
        mapping = repack[repack.index("    // Map output image"):repack.index("    // MTK headers")]
        publish = repack[repack.index("#ifdef __ANDROID__\n    const bool synced"):]
        program = r"""
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <fcntl.h>
#include <string>
#include <sys/stat.h>
#include <unistd.h>
using namespace std;
constexpr int RETURN_ERROR = 1;
static string mode;
struct mmap_data {
    size_t extent;
    mmap_data(int, size_t bytes, bool) : extent(bytes) {}
    size_t size() const { return mode == "short" ? extent - 1 : extent; }
    const void *data() const { return mode == "missing" ? nullptr : this; }
};
int main(int argc, char **argv) {
    mode = argv[1];
    const string src_img = "input", out_img = "output";
    struct { string map; } boot{"image"};
    struct { unsigned eof; } off{5};
""" + stage + r"""
    if (mode != "empty" && write(fd, "image", 5) != 5) return 98;
""" + mapping + r"""
    if (!out.data() || out.size() != 5) return 99;
""" + publish
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            harness = root / "repack.cpp"
            harness.write_text(program)
            binary = root / "repack"
            subprocess.run(["c++", "-std=c++17", str(harness), "-o", str(binary)], check=True, timeout=60)
            original, previous = root / "input", root / "output"
            original.write_bytes(b"stock")
            for case in ("empty", "missing", "short", "valid"):
                with self.subTest(case=case):
                    previous.write_bytes(b"previous")
                    result = subprocess.run([str(binary), case], cwd=root, capture_output=True, timeout=10)
                    self.assertEqual(result.returncode, 0 if case == "valid" else 1, result.stderr)
                    self.assertEqual(original.read_bytes(), b"stock")
                    self.assertEqual(previous.read_bytes(), b"image" if case == "valid" else b"previous")
                    self.assertEqual(list(root.glob("output.repack-*")), [])

    @classmethod
    def setUpClass(cls):
        cls.directory = tempfile.TemporaryDirectory(prefix="kitsune-boot-format-")
        cls.work = Path(cls.directory.name)
        source = (ROOT / "native/src/boot/format.rs").read_text()
        source = source[source.index("const CHROMEOS_MAGIC"):]
        bridge = (ROOT / "native/src/boot/lib.rs").read_text()
        start = bridge.index("    enum FileFormat {")
        enum = textwrap.dedent(bridge[start:bridge.index("\n    }", start) + 6])
        enum = enum.replace("enum FileFormat", "pub enum FileFormat", 1)
        harness = "#![allow(dead_code, non_camel_case_types)]\n"
        harness += "mod ffi { #[derive(Debug)]\n" + enum + "\n}\nuse ffi::FileFormat;\n"
        harness += "pub enum FilterType { BcjX86, BcjArmThumb, BcjArm64, BcjRiscv, BcjArm }\n"
        harness += source + r'''
fn main() -> std::io::Result<()> {
    let path = std::env::args().nth(1)
        .ok_or_else(|| std::io::Error::other("input required"))?;
    println!("{:?}", check_fmt(&std::fs::read(path)?));
    Ok(())
}
'''
        (cls.work / "format.rs").write_text(harness)
        result = subprocess.run([str(ROOT / "scripts/env.py"), "rustc", "--edition=2024",
                                 str(cls.work / "format.rs"), "-o", str(cls.work / "format")],
                                capture_output=True, text=True)
        if result.returncode:
            cls.directory.cleanup()
            raise RuntimeError(result.stdout + result.stderr)

    @classmethod
    def tearDownClass(cls):
        cls.directory.cleanup()

    def classify(self, data):
        path = self.work / "input"
        path.write_bytes(data)
        return subprocess.check_output([str(self.work / "format"), str(path)],
                                       text=True, timeout=10).strip()

    def test_standard_streams_including_empty_input(self):
        for name, compress in (("GZIP", gzip.compress), ("XZ", lzma.compress),
                               ("BZIP2", bz2.compress)):
            for data in (b"", b"kernel fixture" * 100):
                with self.subTest(format=name, empty=not data):
                    self.assertEqual(name, self.classify(compress(data)))

    def test_xz_flags_and_crc_use_independent_oracle(self):
        for check in (0, 1, 4, 10):
            flags = bytes((0, check))
            header = b"\xfd7zXZ\0" + flags + struct.pack("<I", zlib.crc32(flags))
            self.assertEqual("XZ", self.classify(header))
            invalid = bytearray(header)
            invalid[8] ^= 1
            self.assertNotEqual("XZ", self.classify(invalid))
        for flags in (b"\x01\x00", b"\x00\x10", b"\x00\x02"):
            header = b"\xfd7zXZ\0" + flags + struct.pack("<I", zlib.crc32(flags))
            self.assertNotEqual("XZ", self.classify(header))

    def test_short_or_invalid_headers_do_not_match(self):
        cases = [("GZIP", b"\x1f\x8b"), ("XZ", b"\xfd7zXZ\0"),
                 ("BZIP2", b"BZh"), ("BZIP2", b"BZh0\x31\x41\x59\x26\x53\x59"),
                 ("LZOP", b"\x89LZOinvalid")]
        invalid_gzip = bytearray(gzip.compress(b"fixture"))
        invalid_gzip[3] |= 0x20
        cases.append(("GZIP", invalid_gzip))
        for kind, data in cases:
            with self.subTest(format=kind, data=data):
                self.assertNotEqual(kind, self.classify(data))
        self.assertEqual("UNKNOWN", self.classify(b""))

    def test_legacy_gzip_requires_the_same_header_as_standard_gzip(self):
        header = gzip.compress(b"fixture", mtime=0)[:10]
        for magic in (b"\x1f\x9e", b"\x1f\x8b"):
            with self.subTest(magic=magic):
                valid = magic + header[2:]
                self.assertEqual("GZIP", self.classify(valid))
                for length in range(2, len(valid)):
                    self.assertEqual("UNKNOWN", self.classify(valid[:length]))
                self.assertEqual("UNKNOWN", self.classify(magic + b"\x07" + valid[3:]))
                for flag in (0x20, 0x40, 0x80):
                    self.assertEqual("UNKNOWN", self.classify(valid[:3] + bytes([flag]) + valid[4:]))
