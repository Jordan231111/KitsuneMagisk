#!/usr/bin/env python3
"""Exercise host MagiskBoot or the APK binary on disposable image fixtures.

These are parser/patch/signing tests, not evidence that an OEM phone boots.
OpenSSL is an independent AVB1 signature oracle; no production keys are used.
"""

from __future__ import annotations

import argparse
import base64
import bz2
import gzip
import hashlib
import io
import json
import lzma
import os
import platform
from pathlib import Path
import shlex
import shutil
import struct
import subprocess
import sys
import tempfile
import uuid
import zipfile
import zlib


def digest(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def pad(data: bytes, alignment: int) -> bytes:
    return data + bytes(-len(data) % alignment)


def cpio(files: dict[str, bytes]) -> bytes:
    archive = b""
    for index, (name, data) in enumerate([*sorted(files.items()), ("TRAILER!!!", b"")]):
        filename = name.encode() + b"\0"
        fields = [index, 0o100750, 0, 0, 1, 0, len(data), 0, 0, 0, 0, len(filename), 0]
        archive += pad(b"070701" + b"".join(f"{n:08x}".encode() for n in fields) + filename, 4)
        archive += pad(data, 4)
    return archive


def dtb() -> bytes:
    # A nonempty FDT v17; MagiskBoot intentionally rejects empty-root false positives.
    model = b"Kitsune boot parser qualification fixture; no hardware identity\0"
    tree = struct.pack(">I", 1) + bytes(4)
    tree += struct.pack(">III", 3, len(model), 0) + pad(model, 4)
    tree += struct.pack(">II", 2, 9)
    strings = pad(b"model\0", 4)
    return struct.pack(">10I", 0xD00DFEED, 56 + len(tree) + len(strings), 56,
                       56 + len(tree), 40, 17, 16, 0, len(strings), len(tree)) + bytes(16) + tree + strings


def boot_image(version: int, kernel: bytes, ramdisk: bytes, *, vendor: bool = False) -> bytes:
    if vendor:
        header = b"VNDRBOOT" + struct.pack("<5I", version, 4096, 0, 0, len(ramdisk))
        header += bytes(2048) + struct.pack("<I", 0) + bytes(16)
        header += struct.pack("<IIQ", 2128 if version == 4 else 2112, 0, 0)
        if version == 4:
            table = struct.pack("<III", len(ramdisk), 0, 1) + b"init_boot".ljust(32, b"\0") + bytes(64)
            config = b"androidboot.test = \"fixture\"\n"
            header += struct.pack("<4I", len(table), 1, len(table), len(config))
            return pad(header, 4096) + pad(ramdisk, 4096) + pad(table, 4096) + pad(config, 4096)
        return pad(header, 4096) + pad(ramdisk, 4096)
    if version <= 2:
        header = b"ANDROID!" + struct.pack("<10I", len(kernel), 0, len(ramdisk), 0,
                                           0, 0, 0, 4096, version, 0) + bytes(1584)
        if version >= 1:
            header += struct.pack("<IQI", 0, 0, 1648 if version == 1 else 1660)
        if version == 2:
            header += struct.pack("<IQ", 0, 0)
    else:
        header = b"ANDROID!" + struct.pack("<9I", len(kernel), len(ramdisk), 0,
                                           1580 if version == 3 else 1584,
                                           0, 0, 0, 0, version) + bytes(1536)
        if version == 4:
            header += bytes(4)
    return pad(header, 4096) + pad(kernel, 4096) + pad(ramdisk, 4096)


def der(tag: int, value: bytes) -> bytes:
    length = len(value)
    encoded = bytes([length]) if length < 128 else (
        bytes([0x80 | ((length.bit_length() + 7) // 8)])
        + length.to_bytes((length.bit_length() + 7) // 8, "big")
    )
    return bytes([tag]) + encoded + value


def der_items(data: bytes) -> list[tuple[int, bytes, bytes]]:
    items = []
    pos = 0
    while pos < len(data):
        start = pos
        tag, size = data[pos:pos + 2]
        pos += 2
        if size & 128:
            count = size & 127
            if not 0 < count <= 4 or pos + count > len(data):
                raise ValueError("invalid fixture DER length")
            size = int.from_bytes(data[pos:pos + count], "big")
            pos += count
        end = pos + size
        if end > len(data):
            raise ValueError("truncated fixture DER")
        items.append((tag, data[pos:end], data[start:end]))
        pos = end
    return items


class Runner:
    def __init__(self, adb: str, serial: str, apk: Path, work: Path):
        self.adb = [adb, "-s", serial]
        self.apk = apk
        self.work = work
        self.guest = "/data/local/tmp/kitsune-boot-" + uuid.uuid4().hex
        self.checks: dict[str, str] = {}

    def run(self, command: list[str], *, ok: tuple[int, ...] = (0,)) -> bytes:
        result = subprocess.run(command, capture_output=True, timeout=90)
        if result.returncode not in ok:
            raise RuntimeError(f"{command[0]} failed ({result.returncode}): "
                               + (result.stdout + result.stderr).decode(errors="replace"))
        return result.stdout

    def shell(self, command: str, *, ok: tuple[int, ...] = (0,)) -> bytes:
        return self.run([*self.adb, "shell", command], ok=ok)

    def boot(self, *args: str, ok: tuple[int, ...] = (0,)) -> bytes:
        return self.shell(f"cd {self.guest} && ./magiskboot " + shlex.join(args), ok=ok)

    def put(self, name: str, data: bytes) -> None:
        file = self.work / name
        file.write_bytes(data)
        self.run([*self.adb, "push", str(file), f"{self.guest}/{name}"])

    def get(self, name: str) -> bytes:
        return self.run([*self.adb, "exec-out", "cat", f"{self.guest}/{name}"])

    def check(self, name: str, condition: bool) -> None:
        if not condition:
            raise RuntimeError(f"fixture failed: {name}")
        self.checks[name] = "passed"
        print(name + ": passed", flush=True)

    def module_archives(self) -> None:
        class StreamingOutput(io.BytesIO):
            def seek(self, *args):
                raise io.UnsupportedOperation("non-seekable ZIP output")

        sample = b"stored module fixture"
        for stream, form in ((io.BytesIO(), "seekable"), (StreamingOutput(), "descriptor")):
            with zipfile.ZipFile(stream, "w") as archive:
                archive.comment = b"x" * 65535
                archive.writestr("module.prop", b"id=sample\n", zipfile.ZIP_DEFLATED)
                archive.writestr("empty.txt", b"")
                with archive.open("data/first.txt", "w", force_zip64=True) as output:
                    output.write(sample)
                archive.writestr("data/other.txt", b"another stored entry")
            # Two independently stored entries with the same path must both be checked.
            data = stream.getvalue().replace(b"data/other.txt", b"data/first.txt")
            self.put("module.zip", data)
            self.boot("verify-module-zip", "module.zip")
            self.check(f"module-zip:{form}:valid", True)
            damaged = data.replace(sample, b"X" + sample[1:], 1)
            self.put("module.zip", damaged)
            self.boot("verify-module-zip", "module.zip", ok=(1,))
            self.check(f"module-zip:{form}:corrupt-stored-rejected", True)

        stream = io.BytesIO()
        with zipfile.ZipFile(stream, "w") as archive:
            archive.writestr("data.txt", sample)
        original = stream.getvalue()
        flags = original.index(b"PK\x01\x02") + 8
        for label, mask in (("encryption", 1), ("descriptor", 8)):
            damaged = bytearray(original)
            damaged[flags] ^= mask
            self.put("module.zip", damaged)
            self.boot("verify-module-zip", "module.zip", ok=(1,))
            self.check(f"module-zip:contradictory-{label}-flag", True)

        # Info-ZIP "zip -X -0 -P fixture" output. An optional encrypted member
        # has a plaintext CRC and a larger on-disk size due to its encryption header.
        optional = io.BytesIO(base64.b64decode(
            "UEsDBAoACQAAAK+0iF02D2yBGwAAAA8AAAAIAAAAb3B0aW9uYWztPz9TTeE3on/2bfTcN3Bx7xIA"
            "wOKpwaMb2y5QSwcINg9sgRsAAAAPAAAAUEsBAh4DCgAJAAAAr7SIXTYPbIEbAAAADwAAAAgAAAAA"
            "AAAAAAAAAKSBAAAAAG9wdGlvbmFsUEsFBgAAAAABAAEANgAAAFEAAAAAAA=="))
        with zipfile.ZipFile(optional, "a") as archive:
            assert archive.read("optional", pwd=b"fixture") == b"private fixture"
            archive.writestr("module.prop", b"id=sample\n")
        self.put("module.zip", optional.getvalue())
        self.boot("verify-module-zip", "module.zip")
        self.check("module-zip:optional-encrypted-member", True)

    def setup(self) -> None:
        abi = self.shell("getprop ro.product.cpu.abi").decode().strip()
        with zipfile.ZipFile(self.apk) as archive:
            self.shell(f"mkdir -m 700 {self.guest}")
            for name in ("magiskboot", "magiskinit", "magisk", "init-ld"):
                self.put(name, archive.read(f"lib/{abi}/lib{name}.so"))
            for name in ("stub.apk", "boot_patch.sh", "util_functions.sh"):
                self.put(name, archive.read(f"assets/{name}"))
        self.shell(f"chmod 755 {self.guest}/magiskboot")

    def signatures(self) -> None:
        image = boot_image(0, b"test-kernel", cpio({"init": b"original-init"}))
        length = len(image).to_bytes((len(image).bit_length() + 7) // 8, "big")
        if length[0] & 128:
            length = b"\0" + length
        attr = der(0x30, der(0x13, b"/boot") + der(2, length))
        algorithms = {
            "prime256v1": bytes.fromhex("300a06082a8648ce3d040302"),
            "secp384r1": bytes.fromhex("300a06082a8648ce3d040303"),
            "secp521r1": bytes.fromhex("300a06082a8648ce3d040304"),
            "rsa": bytes.fromhex("300d06092a864886f70d01010b0500"),
        }
        p256_key = b""
        for curve, hash_name in (("prime256v1", "sha256"), ("secp384r1", "sha384"),
                                  ("secp521r1", "sha512"), ("rsa", "sha256")):
            key, cert = self.work / "key.pem", self.work / "cert.pem"
            options = ["rsa:2048"] if curve == "rsa" else ["ec", "-pkeyopt", f"ec_paramgen_curve:{curve}"]
            cert_hash = "sha384" if hash_name == "sha256" else "sha256"
            self.run(["openssl", "req", "-new", "-x509", "-newkey", *options,
                      "-nodes", f"-{cert_hash}", "-keyout", str(key), "-out", str(cert),
                      "-days", "1", "-subj", "/CN=Kitsune disposable boot fixture"])
            pk8 = self.run(["openssl", "pkcs8", "-topk8", "-nocrypt", "-in", str(key), "-outform", "DER"])
            certificate = self.run(["openssl", "x509", "-in", str(cert), "-outform", "DER"])
            alg = algorithms[curve]
            if curve == "prime256v1":
                p256_key = pk8
            payload = self.work / "authenticated.bin"
            payload.write_bytes(image + attr)
            signature = self.run(["openssl", "dgst", f"-{hash_name}", "-sign", str(key), str(payload)])
            record = der(0x30, der(2, b"\1") + certificate + alg + attr + der(4, signature))
            self.put("reference.img", image + record)
            self.boot("verify", "reference.img")
            self.check(f"{curve}:verify-independent-signature", True)
            self.put("candidate.img", image)
            self.put("key.pk8", pk8)
            self.put("cert.pem", cert.read_bytes())
            self.boot("sign", "candidate.img", "/boot", "cert.pem", "key.pk8")
            signed = self.get("candidate.img")
            fields = der_items(der_items(signed[len(image):])[0][1])
            self.check(f"{curve}:algorithm-describes-image-not-issuer", fields[2][2] == alg)
            payload.write_bytes(image + fields[3][2])
            signature_path = self.work / "signature.bin"
            signature_path.write_bytes(fields[4][1])
            public = self.work / "public.pem"
            public.write_bytes(self.run(["openssl", "x509", "-in", str(cert), "-pubkey", "-noout"]))
            self.run(["openssl", "dgst", f"-{hash_name}", "-verify", str(public),
                      "-signature", str(signature_path), str(payload)])
            self.check(f"{curve}:independent-verification", True)
            self.put("corrupt.img", image[:4096] + bytes([image[4096] ^ 1]) + image[4097:] + record)
            self.boot("verify", "corrupt.img", ok=(1,))
            self.check(f"{curve}:tamper-rejected", True)
            for label, version, algorithm in (("version", 2, alg),
                    ("algorithm", 1, algorithms["secp521r1" if curve == "prime256v1" else "prime256v1"])):
                invalid = der(0x30, der(2, bytes([version])) + certificate + algorithm + attr + der(4, signature))
                self.put("invalid.img", image + invalid)
                self.boot("verify", "invalid.img", ok=(1,))
                self.check(f"{curve}:wrong-{label}-rejected", True)
            if curve == "secp521r1":
                self.put("mismatch.img", image)
                self.put("wrong.pk8", p256_key)
                self.boot("sign", "mismatch.img", "/boot", "cert.pem", "wrong.pk8", ok=(1,))
                self.check("mismatched-certificate:input-untouched", self.get("mismatch.img") == image)
            if curve != "rsa":
                integers = der_items(der_items(signature)[0][1])
                width = {"prime256v1": 32, "secp384r1": 48, "secp521r1": 66}[curve]
                raw = b"".join(int.from_bytes(i[1], "big").to_bytes(width, "big") for i in integers)
                invalid = der(0x30, der(2, b"\1") + certificate + alg + attr + der(4, raw))
                self.put("raw.img", image + invalid)
                self.boot("verify", "raw.img", ok=(1,))
                self.check(f"{curve}:nonstandard-raw-rejected", True)

    def ordinary_file(self) -> None:
        """Exercise the public ADB file route using only a disposable v4 fixture."""
        root = Path(__file__).resolve().parents[1]
        source = self.work / "firmware with 'quotes'.img"
        output = self.work / "separate output.img"
        original = boot_image(4, b"fixture-kernel", gzip.compress(cpio({"init": b"fixture"}), mtime=0))
        source.write_bytes(original)
        command = [sys.executable, str(root / "build.py"), "patch", "--apk",
                   str(self.apk.resolve()), str(source), str(output)]
        env = dict(os.environ, ANDROID_SERIAL=self.adb[-1])
        subprocess.run(command, cwd=root, env=env, check=True, timeout=120)
        self.check("ordinary-file:input-preserved", source.read_bytes() == original)
        result = output.read_bytes()
        self.check("ordinary-file:separate-image", result != original and result.startswith(b"ANDROID!"))
        # Reuse the path with a malformed input. Publication must preserve the
        # last usable file even if the Android command exits unsuccessfully.
        source.write_bytes(b"invalid image")
        failed = subprocess.run(command, cwd=root, env=env, capture_output=True, timeout=120)
        self.check("ordinary-file:retry-preserves-output",
                   failed.returncode != 0 and output.read_bytes() == result
                   and source.read_bytes() == b"invalid image")

    def patch_images(self) -> None:
        original_init = b"original-init-fixture\0/system/bin/init\0/init.real\0"
        ramdisk = gzip.compress(cpio({"init": original_init, "init.rc": b"on early-init\n"}), mtime=0)
        vivo = bytes.fromhex("0092CFC2C9CDDDDA00")
        patched_vivo = bytes.fromhex("0092CFC2C9CEC0DB00")
        cases = [(f"boot-v{v}", v, False, b"fixture-kernel") for v in range(5)]
        cases += [("init_boot-v4", 4, False, b""), ("vendor_boot-v3", 3, True, b""),
                  ("vendor_boot-v4", 4, True, b""),
                  ("vivo", 0, False, b"prefix" + vivo + b"suffix"),
                  ("samsung-proca", 0, False, b"prefixproca_config\0suffix")]
        for name, version, vendor, kernel in cases:
            self.boot("cleanup")
            image = boot_image(version, gzip.compress(kernel, mtime=0) if kernel else b"", ramdisk, vendor=vendor)
            self.put("stock.img", image)
            self.shell(f"cd {self.guest} && SOURCEDMODE=1; BOOTMODE=false; . ./util_functions.sh; "
                       "ui_print() { echo \"$*\"; }; abort() { echo \"$*\" >&2; exit 1; }; "
                       ". ./boot_patch.sh stock.img")
            patched = self.get("new-boot.img")
            self.check(f"{name}:source-preserved", self.get("stock.img") == image)
            self.boot("cleanup")
            self.boot("unpack", "new-boot.img", ok=(3,) if vendor else (0,))
            cpio_path = "vendor_ramdisk/init_boot.cpio" if vendor and version == 4 else "ramdisk.cpio"
            self.boot("cpio", cpio_path, "test", ok=(1,))
            self.boot("cpio", cpio_path, "restore", "extract init restored-init")
            self.check(f"{name}:original-init-restored", self.get("restored-init") == original_init)
            if kernel:
                expected = kernel.replace(vivo, patched_vivo).replace(b"proca_config\0", b"proca_magisk\0")
                self.check(f"{name}:kernel-bytes", self.get("kernel") == expected)
            self.check(f"{name}:patch-produced-image", image != patched)
        self.boot("cleanup")
        kernel = b"compressed-kernel-fixture" * 100
        compressed = gzip.compress(kernel, mtime=0)
        self.put("combined", compressed + dtb())
        self.boot("split", "-n", "combined")
        self.check("split-n:compressed-kernel-preserved", self.get("kernel") == compressed)
        self.check("split-n:dtb-preserved", self.get("kernel_dtb") == dtb())
        self.boot("split", "combined")
        self.check("split:kernel-decompressed", self.get("kernel") == kernel)

    def chromeos(self, *, packaged: bool = False) -> None:
        # The developer keyblock contains a little-endian RSA modulus following
        # the word count and n0inv. Verify both signatures with OpenSSL.
        block = (Path(__file__).resolve().parents[1] / "tools/keys/kernel.keyblock").read_bytes()
        offset, size, algorithm, _ = struct.unpack_from("<QQQQ", block, 80)
        key = block[80 + offset:80 + offset + size]
        self.check("chromeos:public-key", algorithm == 4 and struct.unpack_from("<I", key)[0] == 64)
        rsa = der(0x30, der(2, b"\0" + key[8:264][::-1]) + der(2, b"\x01\0\x01"))
        spki = der(0x30, bytes.fromhex("300d06092a864886f70d0101010500") + der(3, b"\0" + rsa))
        public = self.work / "developer.pem"
        public.write_bytes(b"-----BEGIN PUBLIC KEY-----\n" + base64.encodebytes(spki) +
                           b"-----END PUBLIC KEY-----\n")

        def verify(label: str, signed: bytes) -> None:
            self.check(f"chromeos:{label}:keyblock", signed.startswith(block))
            header = signed[len(block):65536]
            self.check(f"chromeos:{label}:header", struct.unpack_from("<Q", header)[0] == len(header)
                       and struct.unpack_from("<III", header, 32) == (2, 2, 1))
            for field, part, data in ((8, "preamble", header), (72, "body", signed[65536:])):
                relative, length, count = struct.unpack_from("<QQQ", header, field)
                signature = header[field + relative:field + relative + length]
                self.check(f"chromeos:{label}:{part}-size",
                           length == len(signature) == 256 and 0 < count <= len(data))
                payload = self.work / "signed-part"
                payload.write_bytes(data[:count])
                sig = self.work / "signature"
                sig.write_bytes(signature)
                self.run(["openssl", "dgst", "-sha256", "-verify", str(public),
                          "-signature", str(sig), str(payload)])
                self.check(f"chromeos:{label}:{part}-signature", True)

        self.boot("cleanup")
        image = boot_image(0, b"kernel-data", cpio({"init": b"original"}))
        self.put("unsigned.img", image)
        self.boot("sign-chromeos", "unsigned.img", "chrome.img")
        signed = self.get("chrome.img")
        verify("standalone", signed)
        self.check("chromeos:preserve-source", self.get("unsigned.img") == image)
        self.check("chromeos:blob-layout",
                   signed[65536:] == pad(image, 4096) + bytes(8192) + b"\n" + bytes(4095))
        self.boot("unpack", "chrome.img")
        self.boot("repack", "chrome.img", "chrome.img", ok=(1,))
        self.check("chromeos:same-output-unchanged", self.get("chrome.img") == signed)
        self.put("kernel", b"changed" * 1024)
        self.boot("repack", "chrome.img", "repacked.img")
        verify("repack", self.get("repacked.img"))
        self.boot("cleanup")
        self.boot("unpack", "repacked.img")
        self.check("chromeos:changed-kernel", self.get("kernel") == b"changed" * 1024)
        self.check("chromeos:preserve-signed-input", self.get("chrome.img") == signed)
        if packaged:
            self.boot("cleanup")
            # No standalone signer in the fixture. Run the shipped scripts on files only.
            helpers = """
                SOURCEDMODE=1
                BOOTMODE=false
                . ./util_functions.sh
                ui_print() { echo "$*"; }
                abort() { echo "$*" >&2; exit 1; }
                sign_chromeos() { abort "Unexpected second signing pass"; }
            """
            self.shell(f"cd {self.guest} || exit 1; " + helpers + ". ./boot_patch.sh chrome.img")
            patched = self.get("new-boot.img")
            verify("installer", patched)
            self.check("chromeos:installer-source", self.get("chrome.img") == signed)
            self.put("installed.img", patched)
            self.boot("cleanup")
            with zipfile.ZipFile(self.apk) as archive:
                script = archive.read("assets/uninstaller.sh").decode()
            start = script.index("BOOT_TARGET=$BOOTIMAGE")
            end = script.index("if $BOOTMODE; then", start)
            # Stop before system cleanup. The only accepted destination is the guest fixture.
            restore = """
                BOOTIMAGE=installed.img
                CHROMEOS=false
                find_stock_backup() { return 1; }
                flash_image() {
                    [ "$1" = new-boot.img ] && [ "$2" = installed.img ] || exit 1
                    cp "$1" restored.img
                }
            """
            self.shell(f"cd {self.guest} || exit 1; " + helpers + restore + script[start:end])
            verify("uninstall", self.get("restored.img"))
            self.check("chromeos:uninstall-source", self.get("installed.img") == patched)
            self.boot("cleanup")
            self.boot("unpack", "restored.img")
            self.boot("cpio", "ramdisk.cpio", "test")
            self.boot("cpio", "ramdisk.cpio", "extract init saved-init")
            self.check("chromeos:restored-init", self.get("saved-init") == b"original")
            self.check("chromeos:restored-kernel", self.get("kernel") == b"kernel-data")
            self.boot("cleanup")
        self.put("unsigned.img.tmp", b"existing")
        self.boot("sign-chromeos", "unsigned.img", ok=(1,))
        self.check("chromeos:staging-conflict", self.get("unsigned.img.tmp") == b"existing"
                   and self.get("unsigned.img") == image)
        self.put("short.img", b"CHROMEOS" + bytes(100))
        self.boot("unpack", "short.img", ok=(1,))
        self.check("chromeos:truncated-header", True)
        self.put("short-android.img", image[:4096 + 8])
        self.boot("unpack", "short-android.img", ok=(1,))
        self.check("android:declared-component-truncated", True)
        self.put("signed-avb.img", image)
        self.boot("sign-avb1", "signed-avb.img")
        self.boot("verify", "signed-avb.img")
        self.check("avb1:explicit-alias", True)

    def embedded_xz_decoder(self):
        # Build an isolated C reference decoder independent of the Rust codec.
        source = Path(__file__).resolve().parents[1] / "native/src/external/xz-embedded"
        work = self.work / "xz-reference"
        for folder in ("linux", "userspace"):
            shutil.copytree(source / folder, work / folder,
                            ignore=shutil.ignore_patterns("*.o", "xzminidec"))
        self.run(["make", "-C", str(work / "userspace"), "xzminidec"])
        decoder = work / "userspace/xzminidec"

        def decode(blob: bytes) -> bytes:
            return subprocess.run([str(decoder)], input=blob, stdout=subprocess.PIPE,
                                  check=True, timeout=30).stdout

        return decode

    def xz_decoders(self):
        # XZ Utils 5.8.4, one stream per architecture:
        # printf 'Kitsune XZ ARM64\n' | xz -T1 -Ccrc32 --arm64 --lzma2=dict=64KiB
        # printf 'Kitsune XZ RISC-V\n' | xz -T1 -Ccrc32 --riscv --lzma2=dict=64KiB
        controls = (
            (10, "ARM64", bytes.fromhex(
                "fd377a585a0000016922de3602010a0021010800a2d87ef10100104b69747375"
                "6e6520585a2041524d36340a00000000c5103081000125113e45c5a29042990d"
                "010000000001595a")),
            (11, "RISC-V", bytes.fromhex(
                "fd377a585a0000016922de3602010b0021010800070b223a0100114b69747375"
                "6e6520585a20524953432d560a0000005d87b760000126124747e1109042990d"
                "010000000001595a")),
        )
        # Select once, before any candidate bytes are read. A corrupt candidate
        # must fail with the selected decoder and never trigger a fallback.
        decoders = {}
        embedded = None
        for filter_id, name, probe in controls:
            decode = lzma.decompress
            try:
                decoded = decode(probe)
            except lzma.LZMAError:
                if embedded is None:
                    embedded = self.embedded_xz_decoder()
                decode = embedded
                decoded = decode(probe)
            if decoded != f"Kitsune XZ {name}\n".encode():
                raise RuntimeError(f"{name} reference decoder failed its control")
            print(f"{name} reference: {'XZ Embedded xzminidec' if decode is embedded else 'system liblzma'}")
            decoders[filter_id] = decode
        return decoders

    def xz_filters(self) -> None:
        decoders = self.xz_decoders()

        def elf(machine: int, byte_order: int) -> bytes:
            header = bytearray(64)
            header[:6] = b"\x7fELF\x02" + bytes([byte_order])
            header[18:20] = machine.to_bytes(2, "little" if byte_order == 1 else "big")
            return bytes(header)

        # XZ filter IDs are encoded as single-byte VLIs in these block headers.
        cases = {
            "x86": (elf(3, 1), 4),
            "x86_64": (elf(62, 1), 4),
            "thumb": (elf(40, 1), 8),
            "arm64-big-endian": (elf(183, 2), 10),
            "riscv": (elf(243, 1), 11),
            "arm64-kernel": (bytes(56) + b"ARM\x64", 10),
            "riscv-kernel": (bytes(48) + b"RSC\x05", 11),
            "arm-kernel": (b"\x00\x00\x00\xea" * 64, 7),
            "unknown-elf": (elf(0xffff, 1), 0x21),
            "data": (b"ordinary data", 0x21),
        }
        for label, (prefix, expected) in cases.items():
            data = prefix + bytes(range(256)) * 2048
            self.put("sample", data)
            self.boot("compress=xz", "sample", "sample.xz")
            encoded = self.get("sample.xz")
            flags = encoded[13]
            offset = 14
            for mask in (0x40, 0x80):
                if flags & mask:
                    while encoded[offset] & 0x80:
                        offset += 1
                    offset += 1
            self.check(f"xz:{label}:filter", encoded[offset] == expected)
            decode = decoders.get(expected, lzma.decompress)
            self.check(f"xz:{label}:independent-decode", decode(encoded) == data)
            self.boot("decompress", "sample.xz", "decoded")
            self.check(f"xz:{label}:round-trip", self.get("decoded") == self.get("sample") == data)

    def damaged_compression(self) -> None:
        ramdisk = cpio({"init": b"compression-fixture" * 100})
        formats = {"gzip": gzip.compress(ramdisk, mtime=0), "xz": lzma.compress(ramdisk),
                   "bzip2": bz2.compress(ramdisk)}
        for name, compressed in formats.items():
            damaged = compressed[:-8]
            for part in ("kernel", "ramdisk", "vendor-ramdisk"):
                self.boot("cleanup")
                image = boot_image(4 if part == "vendor-ramdisk" else 0,
                                   damaged if part == "kernel" else b"fixture-kernel",
                                   damaged if part != "kernel" else ramdisk,
                                   vendor=part == "vendor-ramdisk")
                self.put("damaged.img", image)
                self.boot("unpack", "damaged.img", ok=(1,))
                output = {"kernel": "kernel", "ramdisk": "ramdisk.cpio",
                          "vendor-ramdisk": "vendor_ramdisk/init_boot.cpio"}[part]
                self.shell(f"test ! -e {self.guest}/{output}")
                self.check(f"{name}:{part}:failure-removes-partial-output", True)
                self.check(f"{name}:{part}:damaged-input-unchanged", self.get("damaged.img") == image)
            self.boot("cleanup")
            self.put("damaged-combined", damaged + dtb())
            self.boot("split", "damaged-combined", ok=(1,))
            self.shell(f"test ! -e {self.guest}/kernel")
            self.check(f"{name}:split-removes-partial-kernel", True)

        for name, compressed in {"gzip": gzip.compress(b"", mtime=0),
                                 "xz": lzma.compress(b""), "bzip2": bz2.compress(b"")}.items():
            self.put("empty-compressed", compressed)
            self.boot("decompress", "empty-compressed", "empty-result")
            self.check(f"{name}:empty-stream-compatible", self.get("empty-result") == b"")

        self.boot("cleanup")
        self.put("output-error.img", boot_image(0, gzip.compress(b"fixture-kernel", mtime=0), ramdisk))
        self.shell(f"mkdir {self.guest}/kernel && echo retained > {self.guest}/kernel/sentinel")
        try:
            self.boot("unpack", "output-error.img", ok=(1,))
            self.check("unpack:output-open-failure-preserves-directory",
                       self.get("kernel/sentinel") == b"retained\n")
        finally:
            self.shell(f"rm -rf {self.guest}/kernel")

    def vendor_footers(self) -> None:
        self.boot("cleanup")
        for label, name in (("empty", None), ("unterminated", b"x" * 32), ("separator", b"sub/name")):
            malformed = bytearray(boot_image(4, b"", b"data" if name else b"", vendor=True))
            if name:
                malformed[8192 + 12:8192 + 44] = name.ljust(32, b"\0")
            else:
                struct.pack_into("<I", malformed, 4096, 1)
            self.put("bad-vendor.img", bytes(malformed))
            self.boot("unpack", "-n", "bad-vendor.img", ok=(1,))
            self.shell(f"test ! -e {self.guest}/vendor_ramdisk")
            self.check(f"vendor:reject-{label}-table", self.get("bad-vendor.img") == malformed)

        legacy = bytes.fromhex("02214c18") + struct.pack("<I", 0xfffffffc)
        self.put("legacy-block.img", boot_image(0, legacy, b""))
        self.boot("unpack", "-n", "legacy-block.img")
        self.check("legacy:oversized-block-keeps-raw-bytes", self.get("kernel") == legacy)
        self.boot("cleanup")
        image = boot_image(0, b"fixture-kernel", cpio({"init": b"fixture"}))
        signer = b"SignerVer02" + bytes(i % 251 for i in range(512 - len(b"SignerVer02")))
        self.put("samsung.img", image + b"SEANDROIDENFORCE" + signer)
        self.boot("unpack", "samsung.img")
        self.boot("repack", "samsung.img", "samsung-repacked.img")
        result = self.get("samsung-repacked.img")
        kernel_size = struct.unpack_from("<I", result, 8)[0]
        ramdisk_size = struct.unpack_from("<I", result, 16)[0]
        tail = 4096 + kernel_size + (-kernel_size % 4096) + ramdisk_size + (-ramdisk_size % 4096)
        self.check("samsung:SignerVer02-preserved",
                   result[tail:tail + 16 + 512] == b"SEANDROIDENFORCE" + signer)

        # An unsigned AVB2 fixture with one real hash descriptor. Repacking may
        # move vbmeta and grow the AOSP payload, but cannot re-sign that descriptor.
        self.boot("cleanup")
        def avb2(content: bytes, capacity: int) -> tuple[bytes, bytes]:
            body = struct.pack(">Q", len(content)) + b"sha256".ljust(32, b"\0")
            body += struct.pack(">4I", 4, 0, 32, 0) + bytes(60) + b"boot" + hashlib.sha256(content).digest()
            descriptor = struct.pack(">QQ", 2, len(body)) + body
            header = bytearray(256)
            struct.pack_into(">4sIIQQI", header, 0, b"AVB0", 1, 0, 0, len(pad(descriptor, 64)), 0)
            struct.pack_into(">QQ", header, 96, 0, len(descriptor))
            metadata = bytes(header) + pad(descriptor, 64)
            aligned = pad(content, 4096)
            footer = struct.pack(">4sIIQQQ", b"AVBf", 1, 0, len(content), len(aligned), len(metadata)) + bytes(28)
            padding = bytes(capacity - len(aligned) - len(metadata) - len(footer))
            return aligned + metadata + padding + footer, metadata

        partition_size = 128 * 1024
        partition, vbmeta = avb2(image, partition_size)
        larger = cpio({"init": b"fixture", "larger": bytes(12000)})
        grown_size = len(boot_image(0, b"fixture-kernel", larger))
        self.put("avb2.img", partition)
        self.boot("unpack", "avb2.img")
        self.put("ramdisk.cpio", larger)
        self.boot("repack", "avb2.img", "avb2-repacked.img")
        result = self.get("avb2-repacked.img")
        _, _, _, image_size, offset, size = struct.unpack_from(">4sIIQQQ", result, len(result) - 64)
        self.check("avb2:footer-tracks-grown-image", image_size > len(image))
        self.check("avb2:hash-descriptor-preserved", result[offset:offset + size] == vbmeta)
        self.check("avb2:source-preserved", self.get("avb2.img") == partition)

        # A larger payload would overlap the last byte of the unchanged metadata
        # with the footer. Leave both the input and the prior destination intact.
        tight, _ = avb2(image, grown_size + len(vbmeta) + 64 - 1)
        sentinel = b"previous output"
        self.boot("cleanup")
        self.put("tight.img", tight)
        self.put("tight-output.img", sentinel)
        self.boot("unpack", "tight.img")
        self.put("ramdisk.cpio", larger)
        self.boot("repack", "tight.img", "tight-output.img", ok=(1,))
        self.check("avb2:insufficient-room-preserves-source", self.get("tight.img") == tight)
        self.check("avb2:insufficient-room-preserves-output", self.get("tight-output.img") == sentinel)

        # DHTB can wrap the Android partition or be part of the measured content.
        # Check byte layout and descriptor preservation only, without signing keys.
        trailer = b"SEANDROIDENFORCE" + b"\xff" * 4
        payload = image + trailer
        wrapper = struct.pack("<4sI32s8xI460x", b"DHTB", 1, hashlib.sha256(payload).digest(), len(payload))
        for label, base in (("inner", len(wrapper)), ("whole", 0)):
            content = (wrapper + payload)[base:]
            data, metadata = avb2(content, partition_size)
            source = wrapper[:base] + data
            self.boot("cleanup")
            self.put("wrapped.img", source)
            self.boot("unpack", "wrapped.img")
            self.put("ramdisk.cpio", larger)
            self.boot("repack", "wrapped.img", "wrapped-output.img")
            result = self.get("wrapped-output.img")
            end = len(wrapper) + grown_size
            original_size = end + len(trailer) - base
            expected_offset = original_size + (-original_size % 4096)
            footer = struct.unpack_from(">4sIIQQQ", result, len(result) - 64)
            self.check(f"avb2:{label}:footer",
                       footer == (b"AVBf", 1, 0, original_size, expected_offset, len(metadata)))
            self.check(f"avb2:{label}:wrapper",
                       len(result) == len(source) and result[:8] == wrapper[:8]
                       and result[len(wrapper):len(wrapper) + 8] == b"ANDROID!"
                       and result[end:end + len(trailer)] == trailer)
            start = base + expected_offset
            self.check(f"avb2:{label}:descriptor-preserved",
                       result[start:start + len(metadata)] == metadata)
            self.check(f"avb2:{label}:source-preserved", self.get("wrapped.img") == source)

    def zero_payload(self) -> None:
        # Minimal v2 update_engine protobuf with no blob offsets for the ZERO
        # operation. The extent starts at block one and spans two blocks.
        extent = b"\x08\x01\x10\x02"
        operation = b"\x08\x06\x32" + bytes([len(extent)]) + extent
        partition = b"\x0a\x04boot\x42" + bytes([len(operation)]) + operation
        manifest = b"\x18\x80\x20\x6a" + bytes([len(partition)]) + partition
        payload = b"CrAU" + struct.pack(">QQI", 2, len(manifest), 1) + manifest + b"\x00"
        self.put("payload.bin", payload)
        self.boot("extract", "payload.bin", "boot", "zero.img")
        self.check("payload:zero-block-count", self.get("zero.img") == bytes(3 * 4096))
        self.check("payload:zero-unchanged", self.get("payload.bin") == payload)

    def zimage_payloads(self) -> None:
        payload = b"ARM32 compressed kernel fixture" * 100
        self.boot("cleanup")
        piggy = lzma.compress(payload) + struct.pack("<I", len(payload))
        head = bytearray(256)
        end = len(head) + len(piggy)
        struct.pack_into("<III", head, 0x24, 0x016F2818, 0, end + 64)
        struct.pack_into("<II", head, 0x34, 0x45454545, 128)
        struct.pack_into("<III", head, 128, 3, 0x5A534C4B, end - 4)
        struct.pack_into("<I", head, 192, end - 192 - 4)
        image = boot_image(0, bytes(head) + piggy + bytes(64), cpio({"init": b"fixture"}))
        self.put("xz-zimage.img", image)
        self.boot("unpack", "-n", "xz-zimage.img")
        self.check("zimage:xz:size-append", self.get("kernel") == piggy)
        self.boot("repack", "xz-zimage.img", "xz-repack.img")
        self.boot("cleanup")
        self.boot("unpack", "xz-repack.img")
        self.check("zimage:xz:repack", self.get("kernel") == payload)
        self.check("zimage:xz:unchanged", self.get("xz-zimage.img") == image)

        compressed = gzip.compress(payload, mtime=0)
        for start in (256, 257):
            self.boot("cleanup")
            end = start + len(compressed)
            head = bytearray(start)
            struct.pack_into("<III", head, 0x24, 0x016F2818, 0, end + 64)
            struct.pack_into("<II", head, 0x34, 0x45454545, 128)
            struct.pack_into("<III", head, 128, 3, 0x5A534C4B, end - 4)
            struct.pack_into("<I", head, 192, end - 192 - 4)
            # A known but non-compressed magic must not mask the actual payload.
            head[64:72] = b"ANDROID!"
            # Bad compression methods and reserved flag bits can occur before
            # a real gzip stream in both aligned and unaligned kernels.
            head[76:80] = bytes((0x1f, 0x9e, 0, 0))
            head[88:92] = bytes((0x1f, 0x9e, 8, 0x20))
            kernel = bytes(head) + compressed + bytes(64)
            image = boot_image(0, kernel, cpio({"init": b"fixture"}))
            self.put("zimage.img", image)
            self.boot("unpack", "zimage.img")
            self.check(f"zimage:{start}:finds-compressed-payload", self.get("kernel") == payload)
            resized = payload + b"resized kernel fixture"
            self.put("kernel", resized)
            self.boot("repack", "zimage.img", "zimage-repacked.img")
            result = self.get("zimage-repacked.img")
            size = struct.unpack_from("<I", result, 8)[0]
            kernel = result[4096:4096 + size]
            decoder = zlib.decompressobj(wbits=31)
            self.check(f"zimage:{start}:independent-gzip-round-trip",
                       decoder.decompress(kernel[start:]) == resized and decoder.eof)
            payload_end = len(kernel) - len(decoder.unused_data)
            self.check(f"zimage:{start}:exact-size-pointers",
                       struct.unpack_from("<I", kernel, 136)[0] == payload_end - 4
                       and struct.unpack_from("<I", kernel, 192)[0] == payload_end - 192 - 4)
            self.boot("cleanup")
            self.boot("unpack", "zimage-repacked.img")
            self.check(f"zimage:{start}:resized-round-trip", self.get("kernel") == resized)
            self.check(f"zimage:{start}:source-preserved", self.get("zimage.img") == image)


class HostRunner(Runner):
    """Use a private fixture directory separate from the OpenSSL reference files."""

    def __init__(self, binary: Path, work: Path):
        self.work = work
        self.directory = work / "images"
        self.directory.mkdir()
        self.guest = shlex.quote(str(self.directory))
        self.binary = binary.resolve(strict=True)
        self.checks = {}

    def shell(self, command: str, *, ok: tuple[int, ...] = (0,)) -> bytes:
        return self.run(["sh", "-c", command], ok=ok)

    def boot(self, *args: str, ok: tuple[int, ...] = (0,)) -> bytes:
        command = shlex.join([str(self.binary), *args])
        return self.shell(f"cd {self.guest} && {command}", ok=ok)

    def put(self, name: str, data: bytes) -> None:
        (self.directory / name).write_bytes(data)

    def get(self, name: str) -> bytes:
        return (self.directory / name).read_bytes()


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial")
    parser.add_argument("--ordinary-file", action="store_true", help="test the ADB file CLI on a disposable AVD")
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--host", type=Path, help="path to a native host MagiskBoot executable")
    target.add_argument("--apk", type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="kitsune-boot-fixtures-") as temp:
        if args.host is not None:
            if args.serial or args.ordinary_file:
                parser.error("--serial and --ordinary-file require --apk")
            runner = HostRunner(args.host, Path(temp))
            runner.module_archives()
            runner.signatures()
            runner.chromeos()
            runner.xz_filters()
            runner.damaged_compression()
            runner.vendor_footers()
            runner.zero_payload()
            runner.zimage_payloads()
            report = {"schema": 1, "kind": "host-boot-fixtures",
                      "binary_sha256": digest(args.host.read_bytes()),
                      "platform": platform.platform(), "checks": runner.checks,
                      "physical_boot_qualified": False}
            args.output.write_text(json.dumps(report, indent=2) + "\n")
            print(f"Passed {len(runner.checks)} host fixture checks")
            return
        if not args.serial:
            parser.error("--apk requires --serial")
        runner = Runner(args.adb, args.serial, args.apk, Path(temp))
        try:
            runner.setup()
            runner.module_archives()
            runner.signatures()
            runner.patch_images()
            if args.ordinary_file:
                runner.ordinary_file()
            runner.chromeos(packaged=True)
            runner.xz_filters()
            runner.damaged_compression()
            runner.vendor_footers()
            runner.zero_payload()
            runner.zimage_payloads()
            report = {"schema": 1, "kind": "synthetic-boot-fixtures", "apk_sha256": digest(args.apk.read_bytes()),
                      "fingerprint": runner.shell("getprop ro.build.fingerprint").decode().strip(),
                      "checks": runner.checks, "physical_boot_qualified": False}
            args.output.write_text(json.dumps(report, indent=2) + "\n")
            print(f"Passed {len(runner.checks)} boot fixture checks")
        finally:
            runner.shell(f"rm -rf {runner.guest}")


if __name__ == "__main__":
    main()
