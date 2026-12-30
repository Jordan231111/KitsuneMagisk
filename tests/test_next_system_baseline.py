import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tarfile
import tempfile
import time
from types import SimpleNamespace
import unittest
from unittest import mock
import zipfile

import build
import tools.next_system_baseline as baseline

from tools.next_system_baseline import (
    BaselineError,
    cargo_lock_packages,
    read_manifest,
    verify_fixture_contract,
    verify_dependency_contract,
)


class NextSystemManifestTest(unittest.TestCase):
    def test_legacy_update_root_is_unique_and_matches_the_source(self):
        name = "assets/isrg-root-x1.der"
        expected = read_manifest(Path("docs/next-system-pr16.json"))["legacy_update_root_sha256"]
        cert = Path("app/shared/src/main", name).read_bytes()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "app.apk"
            for data in ([], [b"substitute"], [cert, cert], [cert]):
                with self.subTest(entries=len(data), original=data == [cert]):
                    with zipfile.ZipFile(path, "w") as archive:
                        for i, part in enumerate(data):
                            if i == 0:
                                archive.writestr(name, part)
                            else:
                                with self.assertWarns(UserWarning):
                                    archive.writestr(name, part)
                    with zipfile.ZipFile(path) as archive:
                        if data == [cert]:
                            baseline.verify_legacy_https_asset(archive, expected)
                        else:
                            with self.assertRaises(BaselineError):
                                baseline.verify_legacy_https_asset(archive, expected)

    def test_sdk_tools_use_host_launchers_and_numeric_versions(self):
        with tempfile.TemporaryDirectory(prefix="Android SDK ") as directory:
            sdk = Path(directory)
            for version in ("36.0.9", "36.0.10"):
                folder = sdk / "build-tools" / version
                folder.mkdir(parents=True)
                for tool in ("aapt", "aapt.exe", "apksigner", "apksigner.bat"):
                    (folder / tool).touch()
            # A partially installed newer component must not mask usable tools.
            (sdk / "build-tools/37.0.0/aapt.exe").mkdir(parents=True)
            with mock.patch.dict(os.environ, ANDROID_HOME=directory):
                for host, aapt, signer in (("win32", "aapt.exe", "apksigner.bat"),
                                           ("linux", "aapt", "apksigner")):
                    with self.subTest(host=host), mock.patch.object(sys, "platform", host):
                        self.assertEqual(baseline.find_build_tool("aapt", None), folder / aapt)
                        self.assertEqual(baseline.find_build_tool("apksigner", None), folder / signer)
                override = sdk / "custom launcher"
                override.touch()
                self.assertEqual(baseline.find_build_tool("aapt", override), override)
                with self.assertRaises(BaselineError):
                    baseline.find_build_tool("aapt", sdk / "missing")

    def test_r8_test_symbols_match_dex_and_mapping_body(self):
        with tempfile.TemporaryDirectory() as directory:
            apk, mapping = Path(directory, "test-debug.apk"), Path(directory, "mapping.txt")
            body = b"example.Fixture -> a:\n"
            # Optimized manager builds can have a distinct map ID and body digest.
            identity = "1" * 64
            digest = hashlib.sha256(body).hexdigest()
            other = "0" * 64
            header = f"# pg_map_id: {identity}\n# pg_map_hash: SHA-256 {digest}\n".encode()
            mapping.write_bytes(header + body)

            def package(*ids):
                with zipfile.ZipFile(apk, "w") as archive:
                    archive.writestr("assets/other.dex", "r8-map-id-" + identity)
                    for index, value in enumerate(ids):
                        archive.writestr("classes" + (str(index + 1) if index else "") + ".dex",
                                         "r8-map-id-" + value)

            for ids in ((), (other,), (identity, other), (digest,)):
                package(*ids)
                with self.assertRaisesRegex(BaselineError, "test APK"):
                    baseline.verify_test_mapping(apk, mapping)
            package(identity)
            self.assertEqual(identity, baseline.verify_test_mapping(apk, mapping))
            for invalid in (body, header + header + body, header + b"changed",
                            b"# pg_map_id: " + identity.encode() + b"\n" + header + body, header.replace(
                    identity.encode(), other.encode(), 1) + body):
                mapping.write_bytes(invalid)
                with self.assertRaisesRegex(BaselineError, "mapping"):
                    baseline.verify_test_mapping(apk, mapping)

    def test_release_requires_the_same_features_and_install_scripts_as_debug(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            debug, release = root / "debug.apk", root / "release.apk"

            def write(apk, capabilities, files):
                with zipfile.ZipFile(apk, "w") as archive:
                    archive.writestr("assets/build-info.json", json.dumps({
                        "build_id": apk.stem, "capabilities": capabilities}))
                    archive.writestr("assets/util_functions.sh", f"KITSUNE_BUILD_ID='{apk.stem}'\n")
                    for name, data in files.items():
                        archive.writestr(name, data)

            caps = ["kitsune.system-mode.direct.v1"]
            files = {"assets/installer.sh": "install", "lib/arm64-v8a/libtool.so": "native"}
            write(debug, caps, files)
            write(release, caps, {**files, "assets/dexopt/baseline.prof": "profile"})
            self.assertEqual(baseline.verify_variant_parity(debug, release)["capabilities"], caps)
            for features, contents, expected in (
                ([], files, "capabilities"),
                (caps, {"assets/installer.sh": "install"}, "libtool.so"),
                (caps, {**files, "assets/installer.sh": "exit 1"}, "installer.sh"),
            ):
                with self.subTest(expected=expected):
                    write(release, features, contents)
                    with self.assertRaisesRegex(BaselineError, expected):
                        baseline.verify_variant_parity(debug, release)

    @unittest.skipUnless(sys.platform == "linux", "Requires Linux proc cmdline")
    def test_busybox_handoff_preserves_arguments_and_status(self):
        source = Path("scripts/util_functions.sh").read_text()
        start = source.index("  export ASH_STANDALONE=1", source.index("ensure_bb()"))
        end = source.index("\n}", start)
        with tempfile.TemporaryDirectory(prefix="kitsune-arguments-") as temporary:
            root = Path(temporary)
            # Bash implements the NUL-delimited read used by BusyBox ash.
            busybox = root / "busybox"
            busybox.write_text('#!/bin/sh\nshift\nexec /bin/bash "$@"\n')
            busybox.chmod(0o755)
            script = root / "script one's test.sh"
            script.write_text(
                'bb=$KITSUNE_TEST_BB\nif [ "${ASH_STANDALONE:-}" != 1 ]; then\n'
                + source[start:end] + '\nfi\nprintf "%s\\0" "$@"\nexit 37\n'
            )
            arguments = ["one space", "one's quote", 'double"quote', "back\\slash",
                         "", "line\nend", "*wildcard*", "--option", "$(literal)"]
            env = os.environ | {"KITSUNE_TEST_BB": str(busybox), "ASH_STANDALONE": ""}
            result = subprocess.run(["sh", str(script), *arguments], env=env,
                                    capture_output=True, timeout=10)
            self.assertEqual(result.returncode, 37, result.stderr)
            self.assertEqual(result.stdout, b"\0".join(a.encode() for a in arguments) + b"\0")

    def test_patched_ramdisk_keeps_sdk_profiles_without_owning_them(self):
        source = Path("scripts/avd.sh").read_text()
        start = source.index('  image_dir=$(mktemp ')
        end = source.index("  local build=", start)
        cleanup_start = source.index("cleanup() {")
        cleanup_end = source.index("\n}\n", cleanup_start) + 3
        with tempfile.TemporaryDirectory(prefix="kitsune-sdk-data-") as temporary:
            root = Path(temporary)
            sdk = root / "SDK with spaces"
            profile = sdk / "data/misc/modem_simulator/iccprofile_for_sim0.xml"
            profile.parent.mkdir(parents=True)
            profile.write_text("original modem profile")
            ramdisk = sdk / "ramdisk.img"
            ramdisk.write_bytes(b"original ramdisk")
            script = ('ramdisk=$1; test_dir=$2; owned_avd=; stop_emulator() { :; }\n'
                      + source[start:end]
                      + 'printf "%s\n" "$image_dir"\n'
                      + 'cat "$image_dir/data/misc/modem_simulator/iccprofile_for_sim0.xml"\n'
                      + source[cleanup_start:cleanup_end] + '\ncleanup\n')
            result = subprocess.run(["bash", "-c", script, "profiles", str(ramdisk), str(root)],
                                    capture_output=True, text=True, timeout=10)
            self.assertEqual(result.returncode, 0, result.stderr)
            image_dir, content = result.stdout.splitlines()
            self.assertEqual(content, "original modem profile")
            self.assertFalse(Path(image_dir).exists())
            self.assertEqual(profile.read_text(), "original modem profile")
            self.assertEqual(ramdisk.read_bytes(), b"original ramdisk")

    def test_futility_checkout_preserves_binary_bytes(self):
        path = "tools/futility"
        raw = subprocess.check_output(["git", "hash-object", "--no-filters", path])
        normalized = subprocess.check_output(["git", "hash-object", f"--path={path}", path])
        self.assertEqual(raw, normalized)
        self.assertEqual(raw, subprocess.check_output(["git", "rev-parse", f"HEAD:{path}"]))

    def test_zygisk_reads_platform_properties_without_resetprop_mappings(self):
        source = Path("native/src/core/zygisk/hook.cpp").read_text()
        start = source.index("static string native_bridge_property()")
        end = source.index("\n}\n", start) + 3
        program = r"""
#include <cassert>
#include <cstdint>
#include <cstring>
#include <string>
using namespace std;
#define NBPROP "ro.dalvik.vm.native.bridge"
#define PROP_VALUE_MAX 92
#define RTLD_DEFAULT nullptr
struct prop_info {};
static prop_info info;
static string property;
static bool present = true, modern = true, legacy = true, failed = false;
static int callback_reads = 0, legacy_reads = 0;
static const prop_info *__system_property_find(const char *name) {
    assert(string(name) == NBPROP);
    return present ? &info : nullptr;
}
static void read_property(const prop_info *p,
        void (*callback)(void *, const char *, const char *, uint32_t), void *cookie) {
    assert(p == &info);
    ++callback_reads;
    callback(cookie, NBPROP, property.c_str(), 0);
}
static int get_property(const char *name, char *buffer) {
    assert(string(name) == NBPROP && property.size() < PROP_VALUE_MAX);
    ++legacy_reads;
    if (failed) return -1;
    strcpy(buffer, property.c_str());
    return property.size();
}
static void *dlsym(void *, const char *name) {
    if (string(name) == "__system_property_read_callback")
        return modern ? reinterpret_cast<void *>(read_property) : nullptr;
    assert(string(name) == "__system_property_get");
    return legacy ? reinterpret_cast<void *>(get_property) : nullptr;
}
""" + source[start:end] + r"""
int main() {
    property = string(256, 'a');
    assert(native_bridge_property() == property);
    assert(callback_reads == 1 && legacy_reads == 0);
    modern = false;
    property = "libhoudini.so";
    assert(native_bridge_property() == property);
    assert(callback_reads == 1 && legacy_reads == 1);
    present = false;
    assert(native_bridge_property().empty());
    assert(callback_reads == 1 && legacy_reads == 1);
    present = true;
    failed = true;
    assert(native_bridge_property().empty());
    legacy = false;
    assert(native_bridge_property().empty());
}
"""
        with tempfile.TemporaryDirectory(prefix="kitsune-property-read-") as temporary:
            root = Path(temporary)
            cpp, binary = root / "property.cpp", root / "property"
            cpp.write_text(program)
            subprocess.run(["c++", "-std=c++20", "-O2", str(cpp), "-o", str(binary)],
                           check=True, capture_output=True, text=True)
            subprocess.run([str(binary)], check=True, timeout=15)

    def test_unloader_waits_for_specialization_and_releases_context_once(self):
        source = Path("native/src/core/zygisk/hook.cpp").read_text()
        start = source.index("DCL_HOOK_FUNC(static int, pthread_attr_destroy,")
        end = source.index("\n}\n", start) + 3
        program = r"""
#include <cassert>
#include <pthread.h>
#include <utility>
static int tid = 1, pid = 1, calls = 0, restores = 0, deleted = 0, unloaded = 0;
#define gettid() tid
#define getpid() pid
#define ZLOGV(...) ((void)0)
#define DCL_HOOK_FUNC(ret, name, ...) ret new_##name(__VA_ARGS__)
struct HookContext {
    bool should_unmap = false;
    bool can_restore = true;
    void *self_handle = reinterpret_cast<void *>(42);
    void restore_plt_hook() { ++restores; should_unmap = can_restore; }
    ~HookContext() { ++deleted; }
};
static HookContext *g_hook;
static int old_pthread_attr_destroy(pthread_attr_t *) { ++calls; return 19; }
static int dlclose(void *handle) { assert(handle == reinterpret_cast<void *>(42)); ++unloaded; return 0; }
""" + source[start:end] + r"""
int main() {
    g_hook = new HookContext;
    assert(new_pthread_attr_destroy(nullptr) == 19);
    assert(g_hook && restores == 0 && deleted == 0);
    g_hook->should_unmap = true;
    tid = 2;
    assert(new_pthread_attr_destroy(nullptr) == 19);
    assert(g_hook && restores == 0 && deleted == 0);
    tid = 1;
    g_hook->can_restore = false;
    assert(new_pthread_attr_destroy(nullptr) == 19);
    assert(!g_hook && restores == 1 && deleted == 1 && unloaded == 0);
    assert(new_pthread_attr_destroy(nullptr) == 19);
    assert(deleted == 1);
    g_hook = new HookContext;
    g_hook->should_unmap = true;
    assert(new_pthread_attr_destroy(nullptr) == 0);
    assert(!g_hook && restores == 2 && deleted == 2 && unloaded == 1);
    assert(calls == 5);
}
"""
        with tempfile.TemporaryDirectory(prefix="kitsune-unloader-") as temporary:
            root = Path(temporary)
            cpp, binary = root / "unloader.cpp", root / "unloader"
            cpp.write_text(program)
            subprocess.run(["c++", "-std=c++20", "-O2", str(cpp), "-o", str(binary)],
                           check=True, capture_output=True, text=True)
            subprocess.run([str(binary)], check=True, timeout=15)

    def test_zygote_name_copy_stops_at_guard_pages(self):
        source = Path("native/src/core/zygisk/hook.cpp").read_text()
        start = source.index("DCL_HOOK_FUNC(static size_t, legacy_strlcpy,")
        end = source.index("\n}\n", start) + 3
        function = source[start:end]
        program = """
#include <algorithm>
#include <cassert>
#include <cstddef>
#include <cstring>
#include <sys/mman.h>
#include <unistd.h>
#define DCL_HOOK_FUNC(ret, name, ...) ret new_##name(__VA_ARGS__)
""" + function + r"""
int main() {
    const size_t page = static_cast<size_t>(sysconf(_SC_PAGESIZE));
    auto allocate = [page] {
        auto p = static_cast<char *>(mmap(nullptr, page * 2, PROT_READ | PROT_WRITE,
                                          MAP_PRIVATE | MAP_ANON, -1, 0));
        assert(p != MAP_FAILED);
        assert(mprotect(p + page, page, PROT_NONE) == 0);
        return p;
    };
    char *source = allocate();
    char *destination = allocate();
    for (size_t length = 0; length < 256; ++length) {
        char *src = source + page - length - 1;
        memset(src, 'x', length);
        src[length] = '\0';
        assert(new_legacy_strlcpy(nullptr, src, 0) == length);
        for (size_t capacity = 1; capacity < 272; ++capacity) {
            char *dst = destination + page - capacity;
            memset(dst - 1, '#', capacity + 1);
            assert(new_legacy_strlcpy(dst, src, capacity) == length);
            const size_t copied = std::min(length, capacity - 1);
            for (size_t i = 0; i < copied; ++i) assert(dst[i] == 'x');
            assert(dst[copied] == '\0');
            assert(dst[-1] == '#');
            for (size_t i = copied + 1; i < capacity; ++i) assert(dst[i] == '#');
        }
    }
    assert(munmap(source, page * 2) == 0);
    assert(munmap(destination, page * 2) == 0);
}
"""
        with tempfile.TemporaryDirectory(prefix="kitsune-strlcpy-guard-") as temporary:
            root = Path(temporary)
            cpp = root / "guard.cpp"
            binary = root / "guard"
            cpp.write_text(program)
            subprocess.run(["c++", "-std=c++20", "-O2", str(cpp), "-o", str(binary)],
                           check=True, capture_output=True, text=True)
            subprocess.run([str(binary)], check=True, timeout=15)

    def test_git_source_state_is_checked_and_build_races_remove_artifact(self):
        commit = "a" * 40
        clean_output = f"# branch.oid {commit}\n# branch.head next-system\n"
        clean = subprocess.CompletedProcess(
            ["git", "status"], 0, clean_output, ""
        )
        dirty = subprocess.CompletedProcess(
            ["git", "status"], 0, clean_output + "1 .M N... 100644 100644 "
            + f"100644 {commit} {commit} build.py\n", ""
        )
        failed = subprocess.CompletedProcess(
            ["git", "status"], 128, "", "not a repository"
        )
        with (mock.patch.object(build.subprocess, "run", return_value=clean),
              mock.patch.object(build.build_info, "source_state", return_value={"source_digest": "digest"})):
            self.assertEqual((commit, clean_output + "digest"), build.git_source_state())
        with (mock.patch.object(build.subprocess, "run", return_value=dirty),
              mock.patch.object(build.build_info, "source_state", return_value={"source_digest": "digest"})):
            self.assertNotEqual((commit, clean_output + "digest"), build.git_source_state())
        with mock.patch.object(build.subprocess, "run", return_value=failed):
            with self.assertRaisesRegex(RuntimeError, "not a repository"):
                build.git_source_state()

        source = Path("app/apk/build/outputs/apk/debug/apk-debug.apk")
        target = Path("out/app-debug.apk")
        with (
            mock.patch.object(
                build, "git_source_state", return_value=(commit, "changed")
            ),
            mock.patch.object(build, "rm") as remove,
            mock.patch.object(build, "error", side_effect=SystemExit(1)),
        ):
            with self.assertRaises(SystemExit):
                build.verify_source_state((commit, clean_output), source, target)
        self.assertEqual([mock.call(source), mock.call(target)], remove.call_args_list)

    def test_repository_build_caches_do_not_dirty_source_identity(self):
        patterns = Path(".gitignore").read_text(encoding="utf-8").splitlines()
        self.assertIn("/.gradle/", patterns)
        self.assertIn("/.sccache/", patterns)
        self.assertIn("__pycache__/", patterns)
        self.assertIn("*.py[cod]", patterns)

    def test_artifact_version_is_bound_to_current_head(self):
        commit = "12345678" + "a" * 32
        with mock.patch.object(baseline, "run", return_value=f"{commit}\n"):
            self.assertEqual(
                "30.7-kitsune-next.12345678",
                baseline.expected_source_version(Path(".")),
            )
        with mock.patch.object(baseline, "run", return_value="not-a-commit\n"):
            with self.assertRaisesRegex(BaselineError, "current source commit"):
                baseline.expected_source_version(Path("."))

    def test_daemon_identity_accepts_complete_rust_and_legacy_strings(self):
        for version in (b"31.0", b"31.0-kitsune-next.01234567",
                        b"0.1.0-kitsune.01234567", b"0.1.0-dev-kitsune.01234567-dirty",
                        b"0.1.0-rc.1-kitsune.98c637c8", b"0.1.0-rc.1-kitsune.98c637c8-dirty"):
            mode = version + b":MAGISK:R"
            full = version + b"(31000)"
            expected = (version.decode(), 31000, "R")
            with self.subTest(version=version, representation="legacy"):
                self.assertEqual(expected, baseline.parse_daemon_identity(mode + b"\0" + full + b"\0"))
            for elf_class, width in ((1, 4), (2, 8)):
                with self.subTest(version=version, elf_class=elf_class):
                    data = (b"\x7fELF" + bytes((elf_class, 1)) + b"\0" * 10
                            + len(mode).to_bytes(width, "little") + mode + b"/next-literal\0"
                            + len(full).to_bytes(width, "little") + full + b"/another-literal\0")
                    self.assertEqual(expected, baseline.parse_daemon_identity(data))

    def test_daemon_identity_rejects_partial_ambiguous_and_inconsistent_strings(self):
        version = b"0.1.0-rc.1-kitsune.11223344"
        mode = version + b":MAGISK:R"
        full = version + b"(31000)"
        prefix = b"\x7fELF\x01\x01" + b"\0" * 10
        good = len(mode).to_bytes(4, "little") + mode + b"/next-literal\0"
        bad = (len(mode) + 1).to_bytes(4, "little") + mode + b"X\0"
        for content in (bad + full + b"\0", good + full + b"extra\0",
                        good + version + b":MAGISK:D\0" + full + b"\0",
                        good + full.replace(b"rc.1", b"rc.2") + b"\0"):
            with self.subTest(content=content), self.assertRaises(BaselineError):
                baseline.parse_daemon_identity(prefix + content)

    def test_zygisk_fixture_contract_is_exact_and_exclusive(self):
        resident = b"resident\0"
        unload = b"unload\0"
        verify_fixture_contract(b"prefix" + resident + b"suffix", resident, (resident, unload))
        for payload in (
            b"missing",
            resident + resident,
            resident + unload,
            unload,
        ):
            with self.subTest(payload=payload), self.assertRaises(BaselineError):
                verify_fixture_contract(payload, resident, (resident, unload))

    def test_transaction_directory_requires_both_acknowledgement_and_exit_status(self):
        probe = r'''
source scripts/test_common.sh
adb() {
    test "$1" = shell || return 99
    actual=$(bash -c "$2") || return 98
    case "$PROBE_REPLY" in
        real) printf '%s\n' "$actual" ;;
        crlf) printf '%s\r\n' "$actual" ;;
        extra) printf '%s\nother\n' "$actual" ;;
        *) printf '%s' "$PROBE_REPLY" ;;
    esac
    return "$PROBE_CODE"
}
create_transaction_fixture_dir "$1"
'''
        for reply, code, expected in (
            ("real", 0, 0), ("crlf", 0, 0), ("", 0, 1), ("other", 0, 1),
            ("extra", 0, 1), ("real", 255, 255), ("", 255, 255), ("", 13, 13),
        ):
            with self.subTest(reply=reply, code=code), tempfile.TemporaryDirectory() as root:
                directory = Path(root).resolve() / "fixture"
                result = subprocess.run(
                    ["bash", "-c", probe, "test", str(directory)], cwd=baseline.ROOT,
                    env=dict(os.environ, PROBE_REPLY=reply, PROBE_CODE=str(code)), capture_output=True,
                )
                self.assertEqual(result.returncode, expected, result.stderr)
                self.assertEqual(directory.stat().st_mode & 0o777, 0o700)

    def test_instrumentation_variants_use_distinct_output_paths(self):
        for release, variant in ((False, "debug"), (True, "release")):
            with self.subTest(variant=variant):
                fake_args = SimpleNamespace(release=release)
                target = Path("out") / f"test-{variant}.apk"
                with (
                    mock.patch.object(build, "args", fake_args, create=True),
                    mock.patch.object(build, "config", {"outdir": Path("out")}),
                    mock.patch.object(build, "header"),
                    mock.patch.object(
                        build, "remove_test_native_cache"
                    ) as remove_tree,
                    mock.patch.object(
                        build, "build_apk", return_value=target
                    ) as build_apk,
                    mock.patch.object(build, "cp") as copy_apk,
                ):
                    build.build_test()

                build_apk.assert_called_once_with(":test", f"test-{variant}.apk")
                self.assertEqual(
                    [
                        mock.call(Path("app/test/.cxx")),
                        mock.call(Path("app/test/build/intermediates/cxx")),
                    ],
                    remove_tree.call_args_list,
                )
                copy_apk.assert_called_once_with(target, Path("out/test.apk"))
                self.assertEqual(release, fake_args.release)

    def test_partial_native_build_cleans_only_selected_elfs(self):
        with (
            mock.patch.object(build, "args", SimpleNamespace(verbose=0), create=True),
            mock.patch.object(build, "build_abis", {"arm64-v8a": "aarch64-linux-android"}, create=True),
            mock.patch.object(build, "run_ndk_build"),
            mock.patch.object(build, "collect_ndk_build"),
            mock.patch.object(build, "ensure_cargo"),
            mock.patch.object(build, "execv") as execute,
        ):
            build.build_cpp_src({"magiskpolicy"})

        execute.assert_called_once()
        command = execute.call_args.args[0]
        self.assertEqual(command[command.index("--") + 1:], [Path("native/out/arm64-v8a/magiskpolicy")])

    def test_test_native_cache_cleanup_is_absent_safe_and_link_safe(self):
        with tempfile.TemporaryDirectory() as directory, mock.patch.object(
            build,
            "args",
            SimpleNamespace(verbose=0),
            create=True,
        ):
            root = Path(directory)
            missing = root / "missing"
            build.remove_test_native_cache(missing)

            generated = root / "generated"
            generated.mkdir()
            (generated / "object.o").write_bytes(b"generated")
            build.remove_test_native_cache(generated)
            self.assertFalse(generated.exists())

            target = root / "target"
            target.mkdir()
            redirected = root / "redirected"
            redirected.symlink_to(target, target_is_directory=True)
            with mock.patch.object(
                build,
                "error",
                side_effect=SystemExit(1),
            ), self.assertRaises(SystemExit):
                build.remove_test_native_cache(redirected)
            self.assertTrue(target.is_dir())

    def test_manager_build_targets_the_final_output_path(self):
        for release, variant in ((False, "debug"), (True, "release")):
            with self.subTest(variant=variant):
                fake_args = SimpleNamespace(release=release)
                target = Path("out") / f"app-{variant}.apk"
                with (
                    mock.patch.object(build, "args", fake_args, create=True),
                    mock.patch.object(build, "config", {"outdir": Path("out")}),
                    mock.patch.object(build, "header"),
                    mock.patch.object(
                        build, "build_apk", return_value=target
                    ) as build_apk,
                    mock.patch.object(build, "export_stub") as export_stub,
                    mock.patch.object(build, "rm") as remove_output,
                ):
                    build.build_app()
                build_apk.assert_called_once_with(":apk", f"app-{variant}.apk")
                remove_output.assert_called_once_with(
                    Path("out") / f"stub-{variant}.apk"
                )
                export_stub.assert_called_once_with(
                    target, Path("out") / f"stub-{variant}.apk"
                )

    def test_manager_exports_the_exact_embedded_stub_fail_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            manager = root / "manager.apk"
            target = root / "stub.apk"
            with zipfile.ZipFile(manager, "w") as archive:
                archive.writestr("assets/stub.apk", b"exact-stub")
            with mock.patch.object(build, "vprint"):
                build.export_stub(manager, target)
            self.assertEqual(b"exact-stub", target.read_bytes())

            missing = root / "missing.apk"
            with zipfile.ZipFile(missing, "w") as archive:
                archive.writestr("assets/not-stub.apk", b"wrong")
            with (
                mock.patch.object(build, "vprint"),
                mock.patch.object(build, "error", side_effect=SystemExit(1)),
            ):
                with self.assertRaises(SystemExit):
                    build.export_stub(missing, target)
            self.assertFalse(target.exists())

    def test_avd_offline_mode_uses_the_resolved_ramdisk_path(self):
        source = Path("scripts/avd.sh").read_text(encoding="utf-8")
        setup = source[source.index("setup_emu()") : source.index("launch_emulator()")]
        self.assertIn("local installed_ramdisk=$3", setup)
        self.assertIn('setup_emu "$avd_pkg" "$ver" "$ramdisk"', source)
        self.assertNotIn("${avd_pkg//;", source)

    def test_avd_boot_wait_bounds_shell_transport_and_recovers_it(self):
        source = Path("scripts/avd.sh").read_text(encoding="utf-8")
        waiter = source[
            source.index("start_boot_waiter()") : source.index("validate_emu_port()")
        ]
        self.assertIn("subprocess.TimeoutExpired", waiter)
        self.assertIn('run_adb(["reconnect"], False)', waiter)
        self.assertIn('"ANDROID_SERIAL"', waiter)
        self.assertIn("os.killpg(process_group, signal.SIGKILL)", waiter)
        self.assertIn("start_new_session=True", waiter)
        self.assertIn("pending_signal", waiter)
        self.assertIn("wait_process_group_gone", waiter)
        self.assertIn('["shell", "pm", "path", "android"]', waiter)
        self.assertNotIn("adb wait-for-device", waiter)

    def test_avd_android_10_waits_for_the_prior_composer_client(self):
        source = Path("scripts/avd.sh").read_text(encoding="utf-8")
        waiter = source.split("<<'PYSTOP'\n", 1)[1].split("\nPYSTOP\n", 1)[0]
        sf = "12-15 16:34:59.069  1750  2042 I SurfaceFlinger: Boot is finished (5727 ms)\n"
        hal = ("12-15 16:34:53.047  1736  1736 I ServiceManagement: Registered "
               "android.hardware.graphics.composer@2.1::IComposer/default (start delay of 208ms)\n")
        fallback = "12-15 16:34:56.100  1736  1782 W EmuHWC2 : No layers, exit, buffer 0x0\n"
        request = ("12-15 16:35:08.085     0     0 I init    : Received control message "
                   "'stop' for 'surfaceflinger' from pid: 3257 (stop)\n")
        signal = ("12-15 16:35:08.088     0     0 I init    : Sending signal 9 to service "
                  "'surfaceflinger' (pid 1750) process group...\n")
        begin = "12-15 16:35:09.759  1736  1906 D ComposerHal: destroying composer client\n"
        done = "12-15 16:35:09.760  1736  1906 D ComposerHal: removed composer client\n"
        restart = "12-15 16:35:08.326  3269  3269 I SurfaceFlinger: SurfaceFlinger is starting\n"
        stop = request + signal
        full = stop + begin + done

        zygote = request.replace("surfaceflinger", "zygote").replace("08.085", "08.080")
        services = ("activity", "activity_task", "package", "display", "window",
                    "power", "permission", "input", "SurfaceFlinger")
        notices = [
            f"12-15 16:35:09.775  1635  1635 I ServiceManager: service '{service}' died\n"
            for service in services
        ]
        retired = zygote + "".join(notices)

        def run(logs, *, api="29", cold=hal + sf, boot="first", binder=retired, stream=None,
                captured="first", properties=""):
            elapsed = 0
            calls = []
            previous = iter(logs)

            def sleep(seconds):
                nonlocal elapsed
                elapsed += seconds

            def query(command, **options):
                self.assertEqual(command[:3], ["adb", "-s", "fixture"])
                self.assertLessEqual(options["timeout"], min(5, 30 - elapsed))
                calls.append(command[3])
                if command[3] == "logcat":
                    self.assertEqual(command[4:9], ["-d", "-b", "all", "-v", "threadtime"])
                    self.assertEqual(command[9:13], ["-v", "year", "-v", "usec"])
                    self.assertIn("ServiceManager:I", command)
                    output = binder + next(previous, "")
                elif command[3:] == ["shell", "cat", "/proc/sys/kernel/random/boot_id"]:
                    output = boot
                else:
                    self.assertIn("getprop init.svc.surfaceflinger", command[4])
                    output = "stopped\n\nstopped\n" + ("running\n" if len(calls) == 1 else "stopped\n")
                return subprocess.CompletedProcess(command, 0, output)

            paths = {"cold.log": cold, "cold.id": captured, "emulator.log": stream, "cold.properties": properties}
            args = ["-", "fixture", api, "first", "cold.log", "emulator.log" if stream is not None else ""]
            with mock.patch.object(sys, "argv", args), \
                    mock.patch.object(Path, "read_text", lambda path, **kwargs: paths[str(path)]), \
                    mock.patch.object(time, "monotonic", side_effect=lambda: elapsed), \
                    mock.patch.object(time, "sleep", side_effect=sleep), \
                    mock.patch.object(subprocess, "run", side_effect=query):
                exec(waiter, {})
            return calls

        # Stopped services alone are insufficient. Keep polling through a partial pair.
        for baseline in (hal + sf, fallback + sf):
            self.assertEqual(run([stop, stop + begin, full], cold=baseline),
                             ["shell", "shell", "logcat", "shell", "logcat", "shell", "logcat", "shell"])
        # API 29 x86 delivered destroy, request, removal, signal on #84.
        # Exercise every interleaving that preserves each producer's order.
        released = done.replace("09.760", "09.759")
        for first in range(3):
            for second in range(first + 1, 4):
                lines = [begin, released]
                lines.insert(first, request)
                lines.insert(second, signal)
                with self.subTest(first=first, second=second):
                    self.assertEqual(run([begin + released, "".join(lines)]).count("logcat"), 2)
        year_boundary = (
            request.replace("12-15 16:35:08.085", "2026-12-31 23:59:59.999990") +
            signal.replace("12-15 16:35:08.088", "2026-12-31 23:59:59.999991") +
            begin.replace("12-15 16:35:09.759", "2027-01-01 00:00:00.000052") +
            done.replace("12-15 16:35:09.760", "2027-01-01 00:00:00.000053")
        )
        year_retired = retired.replace("12-15 16:35:08.080", "2026-12-31 23:59:59.000001").replace(
            "12-15 16:35:09.775", "2027-01-01 00:00:00.000060")
        self.assertEqual(run([year_boundary], binder=year_retired).count("logcat"), 1)
        # Composer removal can precede ServiceManager by over a second. Log
        # delivery order across producers is irrelevant, but ownership is not.
        self.assertEqual(run([full, zygote + full + "".join(notices[1:]), retired + full],
                             binder="").count("logcat"), 3)
        for absent in [zygote, *notices]:
            with self.subTest(absent=absent), self.assertRaises(SystemExit):
                run([full], binder=retired.replace(absent, ""))
        for wrong in (retired + zygote, retired + notices[0],
                      retired.replace("1635  1635", "1636  1636", 1),
                      retired.replace("1635  1635", "1635  1636", 1),
                      retired.replace("09.775", "08.079", 1),
                      retired.replace(notices[-1], notices[-1].replace("09.775", "08.081")),
                      retired + zygote.replace("'stop'", "'start'")):
            with self.subTest(wrong=wrong), self.assertRaises(SystemExit):
                run([full], binder=wrong)
        for api in ("23", "28"):
            self.assertEqual(run([], api=api, cold=""), ["shell", "shell"])
        for baseline in (sf, hal, hal + sf + sf, hal + sf + fallback.replace("1736", "1777")):
            with self.subTest(cold=baseline), self.assertRaises(SystemExit):
                run([full], cold=baseline)
        # On #96 the guest retained the boot marker but lost all HAL messages.
        self.assertEqual(run([full], cold=sf, stream=hal + sf).count("logcat"), 1)
        self.assertEqual(run([full], cold=hal + sf, stream="").count("logcat"), 1)
        for stream in ("", hal, sf, hal + sf + sf, hal + hal + sf, fallback + sf,
                       hal + sf.replace("5727", "5728"), hal + sf.replace("2042", "2043"),
                       hal + sf.replace("59.069", "59.070"), hal + sf.replace("1750", "1751"),
                       hal.replace("53.047", "59.070") + sf, hal.replace("1736", "1750") + sf,
                       hal.replace("1736", "1751", 1) + sf, hal + fallback.replace("1736", "1777") + sf):
            with self.subTest(stream=stream), self.assertRaises(SystemExit):
                run([full], cold=sf, stream=stream)
        with self.assertRaisesRegex(SystemExit, "boot changed"):
            run([full], cold=sf, stream=hal + sf, captured="different")
        with self.assertRaisesRegex(SystemExit, "boot changed"):
            run([full], cold=sf, stream=hal + sf, boot="different")
        with self.assertRaisesRegex(SystemExit, "composer teardown"):
            run([full.replace("1736", "1740")], cold=sf, stream=hal + sf)
        with self.assertRaises(SystemExit):
            run([full], cold=sf + hal + fallback.replace("1736", "1777"), stream=hal + sf)
        # The retry kept registration and startup, but lost the boot finish line.
        start = "12-15 16:34:53.105  1750  1750 I SurfaceFlinger: SurfaceFlinger is starting\n"
        stream = hal + start + sf
        self.assertEqual(run([full], cold=hal + start, stream=stream).count("logcat"), 1)
        for cold in (hal, start, hal + start + start, hal + start.replace("1750", "1751"),
                     hal + start.replace("53.105", "53.106"), fallback + start,
                     hal.replace("53.047", "53.046") + start):
            with self.subTest(cold=cold), self.assertRaises(SystemExit):
                run([full], cold=cold, stream=stream)
        for bad_stream in (hal + sf, stream + start, stream + sf, hal + start,
                           hal + start + sf.replace("1750", "1752"), hal + start + sf.replace("59.069", "53.102")):
            with self.subTest(stream=bad_stream), self.assertRaises(SystemExit):
                run([full], cold=hal + start, stream=bad_stream)
        # #99 had an empty emulator file. Event 60110 and the pre-stop
        # properties corroborate the completed boot of the original display.
        complete = "12-15 16:34:59.069  1750  2042 I sf_stop_bootanim: 12878\n"
        state = ("[ro.build.version.sdk]: [29]\n[sys.boot_completed]: [1]\n"
                 "[init.svc.surfaceflinger]: [running]\n[service.bootanim.exit]: [1]\n"
                 "[init.svc.bootanim]: [stopped]\n")
        captured = hal + start + complete
        self.assertEqual(run([full], cold=captured, stream="", properties=state).count("logcat"), 1)
        for bad in (hal + start, fallback + start + complete, captured + complete, captured + start,
                    captured + hal, captured.replace("12878", "0"), captured.replace("12878", "n/a"),
                    captured.replace("59.069", "53.100"), hal + start + complete.replace("1750", "1749"),
                    hal + start.replace("1750", "1736") + complete.replace("1750", "1736")):
            with self.subTest(cold=bad), self.assertRaises(SystemExit):
                run([full], cold=bad, stream="", properties=state)
        for line in state.splitlines():
            with self.subTest(line=line), self.assertRaises(SystemExit):
                run([full], cold=captured, stream="", properties=state.replace(line, ""))
        with self.assertRaises(SystemExit):
            run([full], cold=captured, stream="", properties=state + "[sys.boot_completed]: [0]\n")
        with self.assertRaisesRegex(SystemExit, "boot changed"):
            run([full], cold=captured, stream="", properties=state, captured="different")
        with self.assertRaisesRegex(SystemExit, "boot changed"):
            run([full], cold=captured, stream="", properties=state, boot="different")
        with self.assertRaises(SystemExit):
            run([full], cold=captured, stream=stream.replace("1750", "1770"), properties=state)
        with self.assertRaises(SystemExit):
            run([stop + begin], cold=captured, stream="", properties=state)
        for bad in ("", stop + begin, stop + done, done + full, full + done, stop + full,
                    signal + begin + done, request + begin + done, request + full,
                    full.replace("1750", "1751"), full.replace("1736", "1740"),
                    stop + begin + done.replace("1906", "1910"), stop + restart + begin + done,
                    stop + done + begin, signal + request + begin + done,
                    full.replace("09.759", "08.087"), full.replace("09.760", "09.758"),
                    full.replace("08.085", "08.090"), full.replace("09.759", "08.088")):
            with self.subTest(log=bad), self.assertRaises(SystemExit):
                run([bad])
        with self.assertRaisesRegex(SystemExit, "boot changed"):
            run([full], boot="different")

    def test_avd_waiter_connects_the_owned_transport_and_checks_the_framework_package(self):
        source = Path("scripts/avd.sh").read_text(encoding="utf-8")
        waiter = source.split("start_boot_waiter() {", 1)[1].split("<<'PY' &\n", 1)[1].split("\nPY\n", 1)[0]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fake_adb = root / "adb"
            fake_adb.write_text("""#!/usr/bin/env python3
import os
from pathlib import Path
import sys
marker = Path(os.environ['CONNECTED_MARKER'])
args = sys.argv[3:]
if args == ['connect', '127.0.0.1:5557']:
    marker.touch()
    print('connected')
elif not marker.exists():
    raise SystemExit(1)
elif args == ['exec-out', 'getprop', 'sys.boot_completed']:
    print('1')
elif args == ['shell', 'pm', 'path', 'android']:
    if os.environ['TEST_API'] != '23':
        raise SystemExit(1)
    print('package:/system/framework/framework-res.apk')
elif args == ['shell', 'dumpsys', 'package', 'android']:
    if os.environ['TEST_API'] not in ('24', '25', '26', '27'):
        raise SystemExit(1)
    partial = marker.with_suffix('.partial')
    print('Packages:')
    print('  Package [android] (a123):')
    print('    codePath=/system/framework/framework-res.apk')
    print('    User 10: ceDataInode=5 installed=true hidden=false')
    if partial.exists():
        print('    User 0: ceDataInode=42 installed=true hidden=false suspended=false')
        marker.with_suffix('.exact').touch()
    print('  Package [android.overlay] (a124):')
    print('    User 0: ceDataInode=6 installed=true hidden=false')
    partial.touch()
elif args == ['shell', 'cmd', 'package', 'list', 'packages', '-f', '--user', '0', 'android']:
    if int(os.environ['TEST_API']) < 28:
        raise SystemExit(1)
    partial = marker.with_suffix('.partial')
    print('package:/system/app/Settings.apk=com.android.settings')
    print('package:/=android')
    print('package:=android')
    print('package:/system/app/Other.apk=android.overlay')
    if partial.exists():
        print('package:/system/framework/framework-res.apk=android')
        marker.with_suffix('.exact').touch()
    partial.touch()
else:
    raise SystemExit(1)
""")
            fake_adb.chmod(0o700)
            env = dict(os.environ, ANDROID_SERIAL="127.0.0.1:5557",
                       PATH=str(root) + os.pathsep + os.environ["PATH"])
            for api in ("23", "24", "28"):
                with self.subTest(api=api):
                    marker = root / f"connected-{api}"
                    result = subprocess.run([sys.executable, "-c", waiter, api],
                                            env=dict(env, TEST_API=api, CONNECTED_MARKER=str(marker)),
                                            capture_output=True, text=True, timeout=15)
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertTrue(marker.exists())
                    self.assertEqual(marker.with_suffix(".exact").exists(), api != "23")

    def test_android_7_and_8_framework_dump_requires_one_active_installed_system_user_record(self):
        source = Path("scripts/avd.sh").read_text(encoding="utf-8")
        waiter = source.split("start_boot_waiter() {", 1)[1].split("<<'PY' &\n", 1)[1]
        setup = waiter.split("\nactive = None", 1)[0]
        valid = ("Packages:\n  Package [android] (e5246b1):\n"
                 "    codePath=/system/framework/framework-res.apk\n"
                 "    User 0: ceDataInode=98628 installed=true hidden=false suspended=false\n")
        for api in (24, 25, 26, 27):
            with mock.patch.dict(os.environ, ANDROID_SERIAL="emulator-5556"), \
                    mock.patch.object(sys, "argv", ["-", str(api)]):
                namespace = {}
                exec(setup, namespace)
            self.assertEqual(["shell", "dumpsys", "package", "android"], namespace["package_query"])
            ready = namespace["framework_ready"]
            self.assertTrue(ready(valid))
            self.assertTrue(ready(valid.replace("\n", "\r\n")))
            for original, replacement in [
                ("Packages:", "Hidden system packages:"), ("[android]", "[android.overlay]"),
                ("User 0:", "User 10:"), ("installed=true", "installed=false"),
                ("hidden=false", "hidden=true"), ("/system/framework/framework-res.apk", "/"),
                ("    User 0:", "Shared users:\n    User 0:"),
                ("    User 0:", "  Package [other] (fff):\n    User 0:"),
            ]:
                with self.subTest(api=api, replacement=replacement):
                    self.assertFalse(ready(valid.replace(original, replacement)))
            self.assertFalse(ready(valid.split("User 0:")[0]))

    def test_avd_boot_waiter_reaps_a_hung_adb_process_group(self):
        source = Path("scripts/avd.sh").read_text(encoding="utf-8")
        waiter = source[
            source.index("start_boot_waiter()") : source.index("validate_emu_port()")
        ]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb_pid_file = root / "adb.pid"
            adb_child_pid_file = root / "adb-child.pid"
            waiter_pid_file = root / "waiter.pid"
            fake_adb = root / "adb"
            fake_adb.write_text(
                """#!/usr/bin/env python3
import os
from pathlib import Path
import signal
import time

def publish_pid(path):
    destination = Path(path)
    temporary = destination.with_name(destination.name + ".new")
    temporary.write_text(str(os.getpid()), encoding="ascii")
    os.replace(temporary, destination)

def stop(_signum, _frame):
    raise SystemExit(0)

for handled in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
    signal.signal(handled, stop)
child = os.fork()
if child == 0:
    publish_pid(os.environ["FAKE_ADB_CHILD_PID"])
else:
    publish_pid(os.environ["FAKE_ADB_PID"])
while True:
    time.sleep(1)
""",
                encoding="utf-8",
            )
            fake_adb.chmod(0o700)
            runner = root / "runner.sh"
            runner.write_text(
                "#!/bin/bash\nset -eu\n"
                + waiter
                + '\nstart_boot_waiter 24\nprintf "%s\\n" "$wait_pid" '
                + '>"$WAITER_PID_FILE"\n'
                + 'wait "$wait_pid"\n',
                encoding="utf-8",
            )
            runner.chmod(0o700)
            env = os.environ.copy()
            env.update(
                {
                    "ANDROID_SERIAL": "emulator-5556",
                    "FAKE_ADB_CHILD_PID": str(adb_child_pid_file),
                    "FAKE_ADB_PID": str(adb_pid_file),
                    "PATH": f"{root}{os.pathsep}{env['PATH']}",
                    "WAITER_PID_FILE": str(waiter_pid_file),
                }
            )
            process = None
            waiter_pid = None
            adb_pid = None
            adb_child_pid = None

            def read_pid(path):
                try:
                    return int(path.read_text(encoding="ascii"))
                except (OSError, ValueError):
                    return None

            try:
                process = subprocess.Popen(
                    [str(runner)],
                    env=env,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.PIPE,
                    text=True,
                    start_new_session=True,
                )
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline:
                    if waiter_pid is None:
                        waiter_pid = read_pid(waiter_pid_file)
                    if adb_pid is None:
                        adb_pid = read_pid(adb_pid_file)
                    if adb_child_pid is None:
                        adb_child_pid = read_pid(adb_child_pid_file)
                    if None not in (waiter_pid, adb_pid, adb_child_pid):
                        break
                    if process.poll() is not None:
                        break
                    time.sleep(0.01)
                self.assertIsNotNone(waiter_pid, "boot waiter did not start")
                self.assertIsNotNone(adb_pid, "fake adb did not start")
                self.assertIsNotNone(adb_child_pid, "fake adb child did not start")
                assert waiter_pid is not None
                assert adb_pid is not None
                assert adb_child_pid is not None
                os.kill(waiter_pid, signal.SIGTERM)
                process.communicate(timeout=5)
                deadline = time.monotonic() + 2
                while time.monotonic() < deadline:
                    try:
                        os.kill(adb_pid, 0)
                        os.kill(adb_child_pid, 0)
                    except ProcessLookupError:
                        break
                    time.sleep(0.01)
                with self.assertRaises(ProcessLookupError):
                    os.kill(adb_pid, 0)
                with self.assertRaises(ProcessLookupError):
                    os.kill(adb_child_pid, 0)
            finally:
                if waiter_pid is None:
                    waiter_pid = read_pid(waiter_pid_file)
                if adb_pid is None:
                    adb_pid = read_pid(adb_pid_file)
                if adb_child_pid is None:
                    adb_child_pid = read_pid(adb_child_pid_file)
                if adb_pid is not None:
                    try:
                        os.killpg(adb_pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                for pid in (waiter_pid, adb_pid, adb_child_pid):
                    if pid is None:
                        continue
                    try:
                        os.kill(pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                if process is not None and process.poll() is None:
                    try:
                        os.killpg(process.pid, signal.SIGKILL)
                    except ProcessLookupError:
                        pass
                    process.communicate(timeout=2)

    def test_compiler_archive_tracks_native_files_and_gitlinks(self):
        action = Path(".github/actions/setup/action.yml").read_text()
        # The two-profile native checks need their own budget. A single APK
        # profile must never fall through to the single-ABI limit.
        self.assertIn("SCCACHE_CACHE_SIZE: ${{ inputs.cache-prefix == 'native-' && '2G' || "
                      "(inputs.is-asset-build == 'true' || inputs.cache-prefix == 'debug-') "
                      "&& '1G' || '300M' }}", action)
        begin = action.index("      run: |", action.index("id: compiler-inputs"))
        end = action.index("    - name: Cache sccache", begin)
        script = action[begin:end].split("\n", 1)[1]
        key = "key: ${{ inputs.cache-prefix }}sccache-${{ runner.os }}-${{ runner.arch }}-"
        self.assertEqual(2, action.count(key + "${{ steps.compiler-inputs.outputs.digest }}"))
        self.assertIn('".github/actions/setup/**"', Path(".github/workflows/build.yml").read_text())
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            output = root / "cache-key"

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=root, text=True).strip()

            def fingerprint():
                git("-c", "user.name=Fixture", "-c", "user.email=test@example.invalid",
                    "-c", "commit.gpgsign=false", "-c", "core.hooksPath=/dev/null",
                    "commit", "-qm", "cache fixture")
                output.write_text("")
                subprocess.run(["bash", "-c", script], cwd=root, check=True,
                               env=dict(os.environ, GITHUB_OUTPUT=str(output)))
                value = output.read_text().strip()
                self.assertRegex(value, r"^digest=[0-9a-f]{40,64}$")
                return value

            git("init", "-q")
            for name in ["native/src/core.rs", "app/manager.kt", "build.py"]:
                (root / name).parent.mkdir(parents=True, exist_ok=True)
                (root / name).write_text("first")
                git("add", name)
            initial = fingerprint()
            ref = git("rev-parse", "HEAD")
            (root / "app/manager.kt").write_text("second")
            git("add", "app/manager.kt")
            self.assertEqual(initial, fingerprint())
            for name in ["native/src/core.rs", "build.py"]:
                (root / name).write_text("second")
                git("add", name)
                updated = fingerprint()
                self.assertNotEqual(initial, updated)
                initial = updated
            for revision in [ref, git("rev-parse", "HEAD")]:
                git("update-index", "--add", "--cacheinfo", "160000", revision, "native/external/lib")
                updated = fingerprint()
                self.assertNotEqual(initial, updated)
                initial = updated

    def test_avd_snapshots_failed_guest_without_replacing_result(self):
        source = Path("scripts/avd.sh").read_text()
        reader = source[source.index("test_error()"):source.index("start_boot_waiter()")]
        script = reader + """
print_error() { :; }
cleanup() { echo cleanup; }
test_dir="$1"
trap test_error EXIT
exit 124
"""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb = root / "adb"
            adb.write_text("""#!/bin/sh
echo "$@"
case "$*" in *"activity activities") exit 9;; esac
""")
            adb.chmod(0o700)
            env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}",
                       ANDROID_SERIAL="emulator-5558", AVD_TEST_LOG="1")
            run = subprocess.run(["bash", "-c", script, "fixture", directory], env=env,
                                 text=True, capture_output=True, timeout=10)
            self.assertEqual(124, run.returncode)
            self.assertIn("cleanup", run.stdout)
            for name in ("logcat", "anr", "window"):
                content = (root / f"{name}-failure.log").read_text()
                self.assertIn("-s emulator-5558", content)
            self.assertIn("exit status 9", content)
            self.assertIn("-s emulator-5558 shell dumpsys window windows", content)
            self.assertIn("-s emulator-5558 shell dumpsys activity processes", content)
            self.assertIn("-s emulator-5558 logcat -d -b events -s am_anr am_crash", content)
            self.assertIn("-s emulator-5558 shell cat /proc/loadavg", content)
            workflow = Path(".github/workflows/build.yml").read_text()
            self.assertEqual(2, workflow.count("window-failure.log"))

    def test_avd_keeps_separate_graphics_ordering_without_raw_messages(self):
        source = Path("scripts/avd.sh").read_text()
        helper = source[source.index("capture_boot_graphics() {"):source.index("capture_stock_controls() {")]
        boot = "f1b49763-deb0-4133-982b-a1b9a618b28a"
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            output = root / "reports"
            log = root / "logcat.log"
            log.write_text(
                "12-15 16:36:33.802  1774  1774 I Zygote  : ...preloaded 7590 classes in 128ms.\n"
                "12-15 16:36:33.935  1774  1774 D libEGL  : loaded /vendor/lib/egl/libEGL_swiftshader.so\n"
                "12-15 16:36:34.024  1774  1774 D libEGL  : loaded /vendor/lib/egl/libGLESv2_emulation.so\n"
                "12-15 16:36:34.031  1828  1828 I qemu-props: connected to 'boot-properties' qemud service.\n"
                "12-15 16:36:34.047  1814  1814 D HostConnection: New Host Connection established 0xabcdef\n"
                "12-15 16:36:34.054  1813  1813 D HostConnection: New Host Connection established 0xaaaaaa\n"
                "12-15 16:36:34.266  1839  1839 I SurfaceFlinger: SurfaceFlinger is starting\n"
                "12-15 16:36:34.400  1839  1839 D libEGL  : loaded /vendor/lib/egl/private-app.so\n")
            env = dict(os.environ, AVD_TEST_LOG="1", AVD_QUALIFICATION_DIR=str(output),
                       gpu_mode="swiftshader", prior_boot_id=boot, logcat_log=str(log), ANDROID_SERIAL="")

            def run(api, phase):
                subprocess.run(["bash", "-euc", helper + '\ncapture_boot_graphics debug "$1"', "test", phase],
                               env=dict(env, api_major=api), check=True)

            run("28", "setup")
            self.assertFalse(output.exists())
            run("29", "setup")
            log.write_text("")
            run("29", "restarted")
            setup = json.loads((output / "graphics-debug-setup.log").read_text())
            self.assertEqual(setup["boot"], boot)
            self.assertEqual(setup["renderer"], "swiftshader")
            self.assertFalse(setup["limit_reached"])
            self.assertEqual([event[2] for event in setup["events"]], [
                "classes_loaded", "EGL_swiftshader", "GLESv2_emulation",
                "properties_connected", "first_host_connection", "display_start"])
            self.assertEqual(setup["events"][4], ["16:36:34.047", 1814, "first_host_connection"])
            self.assertEqual(setup["source"], "emulator")
            self.assertFalse(setup["partial"])
            self.assertEqual(setup["preload_drivers"], [
                dict(pid=1774, classes_loaded="16:36:33.802", EGL="swiftshader",
                     GLESv2="emulation", egl_gles2_mismatch=True)])
            empty = json.loads((output / "graphics-debug-restarted.log").read_text())
            self.assertEqual(empty["events"], [])
            self.assertEqual(empty["preload_drivers"], [])
            self.assertEqual(empty["source"], "unavailable")
            self.assertTrue(empty["partial"])

            log.write_text(
                "12-25 14:59:53.824 1777 1777 I Zygote : ...preloaded 7590 classes in 142ms.\n"
                "12-25 14:59:53.924 1777 1777 D libEGL : Emulator has host GPU support, qemu.gles is set to 1.\n"
                "12-25 14:59:53.950 1777 1777 D libEGL : loaded /vendor/lib/egl/libEGL_swiftshader.so\n"
                "12-25 14:59:54.014 0 0 I init : processing action (boot) from (/vendor/etc/init/hw/init.ranchu.rc:50)\n"
                "12-25 14:59:54.040 1832 1832 D libEGL : loaded /vendor/lib/egl/libGLESv2_emulation.so\n"
                "12-25 15:00:00.234 3174 3174 I Zygote : ...preloaded 7590 classes in 163ms.\n"
                "12-25 15:00:00.300 3174 3174 D libEGL : loaded /vendor/lib/egl/libEGL_emulation.so\n"
                "12-25 15:00:00.310 3174 3174 D libEGL : loaded /vendor/lib/egl/libGLESv2_emulation.so\n")
            run("29", "restarted")
            restarted = json.loads((output / "graphics-debug-restarted.log").read_text())
            first, second = restarted["preload_drivers"]
            self.assertEqual(first["probe"], "14:59:53.924")
            self.assertIn(["14:59:54.014", 0, "ranchu_boot"], restarted["events"])
            self.assertIsNone(first["egl_gles2_mismatch"])
            self.assertIs(second["egl_gles2_mismatch"], False)

    def test_avd_guest_graphics_snapshot_requires_an_empty_trace_and_the_same_boot(self):
        source = Path("scripts/avd.sh").read_text()
        script = source.split("<<'PYGRAPHICS'\n", 1)[1].split("\nPYGRAPHICS\n", 1)[0]
        boot = "f1b49763-deb0-4133-982b-a1b9a618b28a"
        owner = "12-15 16:36:34.047  1814  1814 D HostConnection: New Host Connection established 0xabcdef\n"
        load = "12-15 16:36:34.054  1774  1774 D libEGL  : loaded /vendor/lib64/egl/libEGL_emulation.so\n"
        snapshot = owner + owner + load + "12-15 16:36:34.100  1774  1774 I libEGL : private text\n"
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            log = root / "emulator.log"
            report = root / "graphics-release-restarted.log"
            args = ["-", str(log), directory, boot, "swiftshader", "release", "restarted"]

            def run(host, responses):
                log.write_text(host)
                report.unlink(missing_ok=True)
                with mock.patch.object(sys, "argv", args), \
                        mock.patch.dict(os.environ, ANDROID_SERIAL="emulator-5580"), \
                        mock.patch.object(subprocess, "check_output", side_effect=responses) as adb:
                    exec(script, {})
                for call in adb.call_args_list:
                    self.assertEqual(call.args[0][:3], ["adb", "-s", "emulator-5580"])
                    self.assertLessEqual(call.kwargs["timeout"], 5)
                return json.loads(report.read_text()), [call.args[0][3:] for call in adb.call_args_list]

            partial, commands = run(load, [])
            self.assertEqual(commands, [])
            self.assertEqual(partial["source"], "emulator")
            self.assertTrue(partial["partial"])
            guest, commands = run("truncated", [boot + "\n", snapshot, boot])
            self.assertEqual(commands[0], ["exec-out", "cat", "/proc/sys/kernel/random/boot_id"])
            self.assertEqual(commands[2], commands[0])
            self.assertEqual(commands[1], ["logcat", "-d", "-b", "all", "-v", "threadtime",
                                           "Zygote:I", "qemu-props:I", "SurfaceFlinger:I",
                                           "HostConnection:D", "libEGL:D", "init:I", "*:S"])
            self.assertEqual(guest["source"], "guest")
            self.assertTrue(guest["partial"])
            self.assertEqual(guest["missing_markers"], ["classes_loaded", "display_start", "properties_connected"])
            self.assertEqual([e[2] for e in guest["events"]], ["first_host_connection", "EGL_emulation"])
            self.assertNotIn("private text", report.read_text())
            self.assertNotIn("abcdef", report.read_text())
            capped, _ = run("", [boot, load * 150, boot])
            self.assertEqual(len(capped["events"]), 128)
            self.assertTrue(capped["limit_reached"])
            for output in ("bad record", subprocess.CalledProcessError(1, "adb"),
                           subprocess.TimeoutExpired("adb", 5), OSError("missing adb")):
                empty, _ = run("", [boot, output, boot])
                self.assertEqual(empty["source"], "unavailable")
                self.assertEqual(empty["events"], [])
            for values in (["other"], [boot, snapshot, "other"]):
                with self.assertRaisesRegex(SystemExit, "Guest changed"):
                    run("", values)
                self.assertFalse(report.exists())

    def test_avd_restart_requires_matching_console_and_flushed_userdata(self):
        source = Path("scripts/avd.sh").read_text()
        stop = source[source.index("stop_emulator()"):source.index("cleanup()")]
        script = stop.split("<<'PY'\n")[1].split("\nPY\n")[0]
        self.assertIn('stop_emulator preserve\n  launch_emulator "-ramdisk', source)
        with tempfile.TemporaryDirectory() as directory:
            adb = Path(directory) / "adb"
            adb.write_text("""#!/bin/sh
echo "$*" >> "$LOG"
case "$*" in
    "-s emulator-5556 emu avd name") echo "$GUEST" ;;
    "-s 127.0.0.1:5557 exec-out cat /proc/sys/kernel/random/boot_id") echo "$BOOT" ;;
    "-s 127.0.0.1:5557 shell sync") exit "$SYNC" ;;
    "-s emulator-5556 emu kill") exit 0 ;;
    *) exit 9 ;;
esac
""")
            adb.chmod(0o700)
            log = Path(directory) / "log"
            serial = "127.0.0.1:5557"
            for guest, transport, boot, sync, ok in (
                ("other", serial, "first", 0, False),
                ("owned", "127.0.0.1:5559", "first", 0, False),
                ("owned", serial, "second", 0, False),
                ("owned", serial, "first", 1, False),
                ("owned", serial, "first", 0, True),
            ):
                log.write_text("")
                result = subprocess.run([sys.executable, "-", "5556", "owned", "preserve", "first"],
                                        input=script, capture_output=True, text=True,
                                        env=dict(os.environ, PATH=directory, GUEST=guest, ANDROID_SERIAL=transport,
                                                 BOOT=boot, SYNC=str(sync), LOG=str(log)))
                with self.subTest(guest=guest, transport=transport, boot=boot, sync=sync):
                    self.assertEqual(result.returncode == 0, ok, result.stderr)
                    self.assertEqual("shell sync" in log.read_text(), ok or sync == 1)
                    self.assertEqual("emu kill" in log.read_text(), ok)

    def test_avd_checks_each_boot_before_instrumentation_and_shutdown(self):
        source = Path("scripts/avd.sh").read_text()
        test_emu = source[source.index("test_emu()"):source.index("capture_stock_controls()")]
        runner = ". scripts/test_common.sh\n" + test_emu + r"""
launch_emulator() {
    if [[ "$1" == -wipe-data* ]]; then export PHASE=setup; else export PHASE=test; fi
}
stop_emulator() { echo stop; }
am_instrument() {
    case "$PHASE" in setup|test) echo "$PHASE"; PHASE=$PHASE-end ;; esac
}
run_transaction_fixtures() { :; }
run_root_stress() { echo stress; }
test_emu debug
"""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "update-fixtures").mkdir()
            (root / "update-fixtures/valid.json").touch()
            adb = root / "adb"
            adb.write_text("""#!/bin/sh
case "$*" in
    "-s fixture logcat -d -b all -v threadtime")
        if [ "$FAIL" = "$PHASE-log" ]; then exit 7; fi
        echo "$PHASE" ;;
    "-s fixture logcat -d -b crash -v threadtime")
        if [ "$FAIL" = "$PHASE" ]; then echo 'Fatal signal 11 (SIGSEGV) in tid 2432 (RenderThread)'; fi ;;
    "shell "*|"install "*|"push "*) ;;
    *) exit 9 ;;
esac
""")
            adb.chmod(0o700)
            boot = root / "native-boot.log"
            for fail, status, steps, snapshot in (
                ("setup-log", 7, [], ""),
                ("setup", 1, [], "setup"),
                ("setup-end", 1, ["setup"], "setup"),
                ("test-log", 7, ["setup", "stop"], ""),
                ("test", 1, ["setup", "stop"], "test"),
                ("test-end", 1, ["setup", "stop", "test", "stress"], "test"),
                ("", 0, ["setup", "stop", "test", "stress", "stop"], "test"),
            ):
                with self.subTest(fail=fail):
                    boot.write_text("prior boot")
                    env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}", ANDROID_SERIAL="fixture",
                               MAGISK_OUT_DIR=directory, AVD_BOOT_FIXTURES="", AVD_QUALIFICATION_DIR="",
                               AVD_EXPECT_API="", AVD_EXPECT_PAGE_SIZE="", CF_HOME="", FAIL=fail)
                    result = subprocess.run(["bash", "-ec", runner], env=env, capture_output=True,
                                            text=True, timeout=10)
                    self.assertEqual(status, result.returncode, result.stdout + result.stderr)
                    markers = {"setup", "stop", "test", "stress"}
                    self.assertEqual(steps, [line for line in result.stdout.splitlines() if line in markers])
                    self.assertEqual(snapshot, boot.read_text().strip())

    def test_native_crash_gate_rejects_crashes_and_unreadable_logs(self):
        source = Path("scripts/test_common.sh").read_text()
        script = source[source.index("assert_no_native_crashes()") : source.index("run_root_stress_batch()")]
        with tempfile.TemporaryDirectory(prefix="kitsune-crash-gate-") as temporary:
            root = Path(temporary)
            adb = root / "adb"
            adb.write_text("#!/usr/bin/env python3\nimport os, sys\n"
                           "assert sys.argv[1:] == ['-s', 'pinned-test', 'logcat', '-d', '-b', 'crash', '-v', 'threadtime']\n"
                           "print(os.environ['TEST_CRASH_LOG'])\n"
                           "raise SystemExit(int(os.environ['TEST_ADB_STATUS']))\n")
            adb.chmod(0o700)
            for log, adb_status, expected in (
                ("", 0, 0), ("FATAL EXCEPTION: main", 0, 0),
                ("Fatal signal 11 (SIGSEGV), code 1", 0, 1),
                ("Fatal signal 6 (SIGABRT), code -1", 0, 1),
                ("Fatal signal 31 (SIGSYS), code 1", 0, 1),
                ("E AndroidRuntime: Process: io.github.jordan231111.magisk, PID: 3730", 0, 1),
                ("E AndroidRuntime: Process: io.github.jordan231111.magisk.test, PID: 987", 0, 1),
                ("E AndroidRuntime: Process: io.github.jordan231111.magisk:worker, PID: 123", 0, 1),
                ("E AndroidRuntime: Process: another.app, PID: 987", 0, 0),
                ("logcat unavailable", 7, 7),
            ):
                with self.subTest(log=log):
                    env = dict(os.environ, PATH=f"{root}:{os.environ['PATH']}",
                               ANDROID_SERIAL="pinned-test", MAGISK_OUT_DIR=str(root), TEST_CRASH_LOG=log,
                               TEST_ADB_STATUS=str(adb_status))
                    result = subprocess.run(["bash", "-c", script + "\nassert_no_native_crashes"],
                                            env=env, capture_output=True, text=True, timeout=20)
                    self.assertEqual(expected, result.returncode, result.stdout + result.stderr)

    def test_stock_crash_exception_requires_identity_timing_and_recovery(self):
        source = Path("scripts/test_common.sh").read_text()
        script = source[source.index("assert_no_native_crashes()") : source.index("run_root_stress_batch()")]
        media = ("09-10 00:00:01.000  100  100 F libc : Fatal signal 6 (SIGABRT), in tid 100 (mediaextractor)\n"
                 "Build fingerprint: 'Android/sdk_phone_x86_64/generic_x86_64:7.0/NYC/4174735:userdebug/test-keys'\n"
                 "/system/lib/libminijail.so (log_sigsys_handler+85)\n")
        denied_sleep = "09-10 00:00:00.999  100  100 E media.extractor : libminijail: blocked syscall: nanosleep\n"
        media_x86 = media.replace("sdk_phone_x86_64/generic_x86_64", "sdk_phone_x86/generic_x86")
        graphics = ("09-10 00:00:01.000  100  100 F libc : Fatal signal 6 (SIGABRT), in tid 100 (surfaceflinger)\n"
                    "Build fingerprint: 'Android/sdk_phone_x86_64/generic_x86_64:9/PSR1.180720.012/4923214:userdebug/test-keys'\n"
                    "/system/bin/surfaceflinger\nFailed HIDL return status not checked: DEAD_OBJECT\n"
                    "Composer::getActiveConfig\n")
        with tempfile.TemporaryDirectory(prefix="kitsune-stock-crash-") as temporary:
            root = Path(temporary)
            adb = root / "adb"
            adb.write_text("#!/usr/bin/env python3\nimport os, sys\n"
                           "if sys.argv[3:5] == ['logcat', '-d']:\n"
                           " print(os.environ['TEST_CRASH_LOG'])\n"
                           "else:\n"
                           " assert sys.argv[3:6] == ['shell', 'service', 'check']\n"
                           " print('Service: found' if os.environ['TEST_RECOVERED']=='1' else 'Service: not found')\n")
            adb.chmod(0o700)
            cases = [
                (media, denied_sleep + media, True, 0),
                (media_x86, denied_sleep + media_x86, True, 0),
                (media_x86, denied_sleep + media_x86, False, 1),
                (graphics, graphics, True, 0),
                (media, media, True, 1),
                (media, denied_sleep + media, False, 1),
                (graphics, "", True, 1),
                (graphics.replace("00:00:01", "00:00:02"), graphics, True, 1),
                (graphics.replace("4923214", "unreviewed"), graphics, True, 1),
                (graphics.replace("DEAD_OBJECT", "other failure"), graphics, True, 1),
                (media.replace("mediaextractor", "magisk"), denied_sleep + media, True, 1),
            ]
            for crash, boot, recovered, expected in cases:
                with self.subTest(crash=crash, boot=boot, recovered=recovered):
                    (root / "native-boot.log").write_text(boot)
                    env = os.environ | {"PATH": f"{root}:{os.environ['PATH']}",
                        "ANDROID_SERIAL": "pinned-test", "MAGISK_OUT_DIR": str(root),
                        "TEST_CRASH_LOG": crash, "TEST_RECOVERED": str(int(recovered))}
                    result = subprocess.run(["bash", "-c", script + "\nassert_no_native_crashes"],
                                            env=env, capture_output=True, text=True, timeout=20)
                    self.assertEqual(expected, result.returncode, result.stdout + result.stderr)

    def test_avd_root_stress_is_timeout_bounded_and_checks_orphans(self):
        source = Path("scripts/test_common.sh").read_text(encoding="utf-8")
        self.assertIn("subprocess.TimeoutExpired", source)
        self.assertIn("AVD_INSTRUMENT_TIMEOUT", source)
        self.assertIn("AVD_STRESS_REQUEST_TIMEOUT", source)
        self.assertIn("assert_no_stale_su", source)
        self.assertIn("Stale MagiskSU process remained", source)
        self.assertNotIn(
            'run_root_stress_batch "$parallel" "$request_timeout" | tr', source
        )
        self.assertIn('raw=$(adb shell', source)
        self.assertIn('"$process/stat"', source)
        self.assertIn('unable-to-read-ppid', source)
        self.assertIn('init_daemon_count=$((init_daemon_count + 1))', source)
        self.assertGreaterEqual(source.count("__kitsune_avd_su_stress__"), 2)
        scanner = source[
            source.index("assert_no_stale_su()") : source.index("run_root_stress()")
        ]
        self.assertNotIn("awk", scanner)

    def test_root_stress_uses_the_running_version_and_detects_change(self):
        source = Path("scripts/test_common.sh").read_text()
        runner = source[source.index("run_root_stress()"):] + """
print_title() { :; }
print_error() { echo "$1" >&2; }
run_root_stress_batch() { printf 'uid=0\\nuid=0\\n'; }
assert_no_stale_su() { return 0; }
run_root_stress
"""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            adb = root / "adb"
            adb.write_text("""#!/bin/sh
if [ -f "$TEST_VERSION_READ" ]; then
  echo "$TEST_LATER_VERSION"
else
  : >"$TEST_VERSION_READ"
  echo "$TEST_INITIAL_VERSION"
fi
""")
            adb.chmod(0o755)
            for initial, later, expected in [("31000", "31000", 0),
                                              ("31000", "31001", 1),
                                              ("", "31000", 1)]:
                with self.subTest(initial=initial, later=later):
                    marker = root / "version-read"
                    marker.unlink(missing_ok=True)
                    env = os.environ | {"PATH": f"{root}:{os.environ['PATH']}",
                        "AVD_STRESS_ITERATIONS": "1", "AVD_STRESS_PARALLEL": "2",
                        "TEST_VERSION_READ": str(marker),
                        "TEST_INITIAL_VERSION": initial, "TEST_LATER_VERSION": later}
                    result = subprocess.run(["bash", "-c", runner], env=env,
                                            capture_output=True, text=True, timeout=10)
                    self.assertEqual(expected, result.returncode, result.stdout + result.stderr)

    def test_instrumentation_requires_results_for_every_requested_class(self):
        def report(*methods):
            lines = []
            for name, method, code in methods:
                for status in (1, code):
                    lines.extend((f"INSTRUMENTATION_STATUS: class=com.topjohnwu.magisk.test.{name}",
                                  f"INSTRUMENTATION_STATUS: test={method}",
                                  f"INSTRUMENTATION_STATUS: numtests={len(methods)}",
                                  f"INSTRUMENTATION_STATUS_CODE: {status}"))
            lines.extend((f"OK ({len(methods)} tests)", "", "INSTRUMENTATION_CODE: -1"))
            return "\r\n".join(lines)

        first = ("First", "method", 0)
        single = report(first)
        pair = report(first, ("Second", "method", 0))
        optional = report(first, ("First", "optional", -4))
        with tempfile.TemporaryDirectory() as directory:
            adb = Path(directory) / "adb"
            adb.write_text('#!/bin/sh\nprintf "%s\\n" "$OUTPUT"\nexit "$STATUS"\n')
            adb.chmod(0o700)
            for selector, output, status, expected in (
                (".First#method", single, 0, 0),
                (".First,.Second", pair, 0, 0),
                (".First", optional, 0, 0),
                (".First#missing", report(), 0, 1),
                (".First#wrong", single, 0, 1),
                (".First,.Second", single, 0, 1),
                (".First#optional", optional, 0, 1),
                (".First", report(("First", "method", -2)), 0, 1),
                (".First", single.replace("OK (1", "OK (2"), 0, 1),
                (".First", single.replace("INSTRUMENTATION_STATUS_CODE: 0", ""), 0, 1),
                (".First", single.replace("INSTRUMENTATION_STATUS_CODE: 1", ""), 0, 1),
                (".First", f"{single}\nFAILURES!!!", 0, 1),
                (".First", single, 7, 7),
            ):
                with self.subTest(selector=selector, output=output, status=status):
                    records = Path(directory) / "evidence" / "instrumentation.jsonl"
                    records.unlink(missing_ok=True)
                    env = dict(os.environ, ANDROID_SERIAL="fixture", OUTPUT=output,
                               AVD_QUALIFICATION_DIR=str(records.parent), KITSUNE_TEST_VARIANT="debug",
                               STATUS=str(status), PATH=f"{directory}:{os.environ['PATH']}")
                    result = subprocess.run(
                        ["bash", "-ec", 'source scripts/test_common.sh; am_instrument "$1" runner',
                         "bash", selector], env=env, capture_output=True, text=True, timeout=10,
                    )
                    self.assertEqual(expected, result.returncode, result.stdout + result.stderr)
                    self.assertEqual(records.exists(), expected == 0)
                    if not expected and output == optional:
                        record = json.loads(records.read_text())
                        self.assertEqual("debug", record["variant"])
                        self.assertEqual(["com.topjohnwu.magisk.test.First#method"], record["passed"])
                        self.assertEqual(["com.topjohnwu.magisk.test.First#optional"], record["unmet"])

    def test_bootstrap_checks_require_the_selected_disposable_mumu_boot(self):
        with tempfile.TemporaryDirectory() as directory:
            adb = Path(directory) / "adb"
            adb.write_text("""#!/bin/sh
if [ "$4" = cat ]; then echo "$CURRENT"; exit; fi
[ "$5" = instrument ] && [ "${14}" = disposableMuMuBoot ] && [ "${15}" = "$CURRENT" ] || exit 9
echo 'INSTRUMENTATION_STATUS: class=com.topjohnwu.magisk.test.BootstrapAuthorizationTest'
echo 'INSTRUMENTATION_STATUS: test=missingPayloadDeniesNewRequest'
echo 'INSTRUMENTATION_STATUS: numtests=1'
echo 'INSTRUMENTATION_STATUS_CODE: 1'
echo 'INSTRUMENTATION_STATUS: class=com.topjohnwu.magisk.test.BootstrapAuthorizationTest'
echo 'INSTRUMENTATION_STATUS: test=missingPayloadDeniesNewRequest'
echo 'INSTRUMENTATION_STATUS: numtests=1'
echo 'INSTRUMENTATION_STATUS_CODE: 0'
echo 'OK (1 test)'
echo 'INSTRUMENTATION_CODE: -1'
""")
            adb.chmod(0o700)
            boot = "33333333-1111-4444-aaaa-111111111111"
            for port, current, ok in ((26688, boot, True), (26721, boot, True), (26657, boot, False),
                                      (26722, boot, False), (26689, boot.upper(), False)):
                env = dict(os.environ, ANDROID_SERIAL=f"127.0.0.1:{port}", CURRENT=current,
                           MUMU_TEST_BOOT_ID=boot, PATH=f"{directory}:{os.environ['PATH']}")
                result = subprocess.run(
                    ["bash", "-ec", "source scripts/test_common.sh; run_instrumentation "
                     ".BootstrapAuthorizationTest#missingPayloadDeniesNewRequest runner"],
                    env=env, capture_output=True, text=True, timeout=10)
                with self.subTest(port=port, current=current):
                    self.assertEqual(result.returncode == 0, ok, result.stderr)

    def test_instrumentation_pins_the_foreground_profile(self):
        with tempfile.TemporaryDirectory() as directory:
            adb = Path(directory) / "adb"
            adb.write_text("""#!/bin/sh
if [ "$5" = get-current-user ]; then echo 10; exit; fi
[ "$5" = instrument ] && [ "$8" = --user ] && [ "$9" = 10 ] || exit 9
echo 'INSTRUMENTATION_STATUS: class=com.topjohnwu.magisk.test.First'
echo 'INSTRUMENTATION_STATUS: test=method'
echo 'INSTRUMENTATION_STATUS: numtests=1'
echo 'INSTRUMENTATION_STATUS_CODE: 1'
echo 'INSTRUMENTATION_STATUS: class=com.topjohnwu.magisk.test.First'
echo 'INSTRUMENTATION_STATUS: test=method'
echo 'INSTRUMENTATION_STATUS: numtests=1'
echo 'INSTRUMENTATION_STATUS_CODE: 0'
echo 'OK (1 test)'
echo 'INSTRUMENTATION_CODE: -1'
""")
            adb.chmod(0o700)
            for user, status in (("10", 0), ("11", 1), ("-1", 1), ("all", 1)):
                env = dict(os.environ, ANDROID_SERIAL="fixture", AVD_INSTRUMENT_USER=user,
                           PATH=f"{directory}:{os.environ['PATH']}")
                result = subprocess.run(
                    ["bash", "-ec", "source scripts/test_common.sh; run_instrumentation .First runner"],
                    env=env, capture_output=True, text=True, timeout=10,
                )
                self.assertEqual(status, result.returncode, result.stdout + result.stderr)

    def test_instrumentation_timeout_preserves_adb_failure_status(self):
        source = Path("scripts/test_common.sh").read_text(encoding="utf-8")
        runner = source[
            source.index("run_instrumentation()") : source.index("wait_for_pm()")
        ]
        self.assertIn("subprocess.TimeoutExpired", runner)
        self.assertIn('"adb", "-s", serial', runner)
        self.assertIn('raw=$(run_instrumentation "$1" "$2")', runner)
        self.assertNotIn("am instrument -w", runner)

        cuttlefish = Path("scripts/cuttlefish.sh").read_text(encoding="utf-8")
        self.assertIn("preexisting_serials=$(list_adb_serials)", cuttlefish)
        self.assertIn('pin_new_adb_serial "$preexisting_serials"', cuttlefish)
        self.assertIn('fields[0] not in baseline', cuttlefish)
        self.assertIn('getprop", "ro.hardware"', cuttlefish)
        self.assertIn('export ANDROID_SERIAL="$serial"', cuttlefish)
        self.assertIn('adb -s "$serial" get-state', cuttlefish)
        self.assertNotIn("ANDROID_SERIAL= adb wait-for-device", cuttlefish)

    def test_cuttlefish_rejects_changed_host_package_before_install(self):
        source = Path("scripts/cuttlefish.sh").read_text().split('if [[ -z "${CF_HOME:-}" ]]; then')[0]
        with tempfile.TemporaryDirectory() as directory:
            runner = source + r'''
cd "$TEST_DIR"
curl() { printf 'wrong package' > "${!#}"; }
sudo() { touch invoked-sudo; return 1; }
setup_env
'''
            result = subprocess.run(["bash", "-c", runner], env=dict(os.environ, TEST_DIR=directory),
                                    text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((Path(directory) / "invoked-sudo").exists())

    def test_cuttlefish_qualified_download_verifies_both_archives_before_replacing_home(self):
        source = Path("scripts/cuttlefish.sh").read_text().split('if [[ -z "${CF_HOME:-}" ]]; then')[0]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            host = root / "fixture.tar.gz"
            image = root / "fixture.zip"
            (root / "host-tool").write_bytes(b"test host tool")
            with tarfile.open(host, "w:gz") as archive:
                archive.add(root / "host-tool", arcname="host-tool")
            with zipfile.ZipFile(image, "w") as archive:
                archive.writestr("init_boot.img", b"test stock image")
            env = dict(os.environ, TEST_DIR=directory, CF_HOME=str(root / "cf home"),
                       AVD_QUALIFICATION_DIR=str(root / "evidence"),
                       HOST_SHA=hashlib.sha256(host.read_bytes()).hexdigest(),
                       IMAGE_SHA=hashlib.sha256(image.read_bytes()).hexdigest())
            runner = source + r'''
cd "$TEST_DIR"
cvd_host_sha=$HOST_SHA
cvd_image_sha=$IMAGE_SHA
curl() {
    case "$4" in
        https://ci.android.com/builds/submitted/16644040/aosp_cf_x86_64_only_phone-userdebug/latest/raw/cvd-host_package.tar.gz)
            cp fixture.tar.gz "$6" ;;
        https://ci.android.com/builds/submitted/16644040/aosp_cf_x86_64_only_phone-userdebug/latest/raw/aosp_cf_x86_64_only_phone-img-16644040.zip)
            cp fixture.zip "$6" ;;
        *) return 2 ;;
    esac
}
download_cf
'''
            result = subprocess.run(["bash", "-c", runner], env=env, text=True, capture_output=True)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertTrue((root / "cf home/host-tool").is_file())
            self.assertEqual((root / "cf home/init_boot.img").read_bytes(), b"test stock image")
            evidence = (root / "evidence/cuttlefish-archives.txt").read_text()
            self.assertIn("build_id=16644040", evidence)
            self.assertIn(env["HOST_SHA"], evidence)
            self.assertIn(env["IMAGE_SHA"], evidence)
            marker = root / "cf home/keep"
            marker.touch()
            result = subprocess.run(["bash", "-c", runner], env=env, text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn("must be a new or empty directory", result.stderr)
            self.assertTrue(marker.exists())
            for artifact in (host, image):
                original = artifact.read_bytes()
                artifact.write_bytes(original + b"changed")
                result = subprocess.run(["bash", "-c", runner], env=env, text=True, capture_output=True)
                self.assertNotEqual(result.returncode, 0)
                self.assertTrue(marker.exists())
                artifact.write_bytes(original)

    def test_cuttlefish_named_group_lifecycle(self):
        source = Path("scripts/cuttlefish.sh").read_text()
        functions, dispatch = source.split('if [[ -z "${CF_HOME:-}" ]]; then', 1)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            builder = root / "build.py"
            builder.write_text("#!/bin/sh\nexit 0\n")
            builder.chmod(0o700)
            runner = functions + r'''
cd "$CVD_TEST_DIR"
timeout() { shift; "$@"; }
cvd() {
    [[ "$ANDROID_HOST_OUT" == "$CF_HOME" && "$ANDROID_PRODUCT_OUT" == "$CF_HOME" ]] || exit 2
    printf '%s\t' "$@" >> commands
    printf '\n' >> commands
}
list_adb_serials() { :; }
pin_new_adb_serial() { :; }
adb() {
    if [[ "$*" == 'exec-out cat /proc/sys/kernel/random/boot_id' ]]; then
        grep -c $'\tstart' commands
    fi
}
run_setup() { :; }
am_instrument() { printf '%s\n' "$1" >> tests; }
assert_no_native_crashes() { printf '%s\tcheck-setup\n' "--group_name=$cvd_group" >> commands; }
run_tests() { return "$FAIL_TESTS"; }
''' + 'if [[ -z "${CF_HOME:-}" ]]; then' + dispatch
            for fail in (False, True):
                with self.subTest(fail=fail):
                    log = root / "commands"
                    log.unlink(missing_ok=True)
                    env = dict(os.environ, CF_HOME=str(root / "host images"),
                               CVD_TEST_DIR=directory, FAIL_TESTS=str(int(fail)),
                               AVD_QUALIFICATION_DIR="")
                    result = subprocess.run(["bash", "-c", runner, "harness", "test"],
                                            env=env, capture_output=True, text=True, timeout=10)
                    self.assertEqual(int(fail), result.returncode, result.stderr)
                    calls = [line.rstrip("\t").split("\t") for line in log.read_text().splitlines()]
                    self.assertEqual({calls[0][0]}, {call[0] for call in calls})
                    self.assertRegex(calls[0][0], r"^--group_name=kitsune_[0-9]+_[0-9]+$")
                    cycle = ["stop", "start", "check-setup", "stop", "start"]
                    global_read = ["stop", "start", "check-setup", "check-setup"]
                    expected = ["create", *cycle, "bugreport", "rm"] if fail else [
                        "create", *cycle, *global_read, *cycle, *global_read, "rm"
                    ]
                    if not fail:
                        self.assertEqual((root / "tests").read_text().splitlines(), [
                            ".Environment#testDirectInstallCuttlefish",
                            ".Environment#prepareGlobalEarlyReader",
                            ".Environment#testGlobalEarlyApplicationRead",
                        ] * 2)
                    self.assertEqual(expected, [call[1] for call in calls])
                    self.assertIn(f"--host_path={env['CF_HOME']}", calls[0])
                    self.assertIn(f"--product_path={env['CF_HOME']}", calls[0])
                    boots = [call[2:] for call in calls if call[1] in ("create", "start")]
                    for index, args in enumerate(boots):
                        self.assertIn("--daemon=true", args)
                        self.assertEqual(index % 3 == 1 or index == 0, "-resume=false" in args)
                        self.assertEqual(index > 0, f"-init_boot_image={root}/magisk_patched.img" in args)

    def test_cuttlefish_waits_for_a_new_verified_transport(self):
        source = Path("scripts/cuttlefish.sh").read_text(encoding="utf-8")
        functions = source[
            source.index("list_adb_serials()") : source.index("setup_env()")
        ]
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fake_adb = root / "adb"
            count_file = root / "count"
            log_file = root / "commands.log"
            fake_adb.write_text(
                """#!/usr/bin/env python3
import os
from pathlib import Path
import sys

arguments = sys.argv[1:]
log = Path(os.environ["FAKE_ADB_LOG"])
with log.open("a", encoding="utf-8") as stream:
    stream.write(" ".join(arguments) + "\\n")
if arguments[:2] == ["-s", "127.0.0.1:16384"]:
    raise SystemExit(9)
if arguments == ["devices"]:
    if os.environ.get("FAKE_ADB_HANG_BASELINE") == "1" and not Path(
        os.environ["FAKE_ADB_COUNT"]
    ).exists():
        import time
        time.sleep(60)
    counter = Path(os.environ["FAKE_ADB_COUNT"])
    count = int(counter.read_text(encoding="ascii")) + 1 if counter.exists() else 1
    counter.write_text(str(count), encoding="ascii")
    print("List of devices attached")
    print("127.0.0.1:16384\tdevice")
    if count >= 3 and os.environ.get("FAKE_ADB_NEVER_NEW") != "1":
        print("cvd-01\tdevice")
    else:
        print("cvd-01\toffline")
    raise SystemExit(0)
if arguments == ["-s", "cvd-01", "shell", "getprop", "ro.hardware"]:
    print("cutf_cvm")
    raise SystemExit(7 if os.environ.get("FAKE_ADB_PROPERTY_NONZERO") == "1" else 0)
if arguments == ["-s", "cvd-01", "shell", "getprop", "ro.product.name"]:
    print("aosp_cf_x86_64_only_phone")
    raise SystemExit(0)
if arguments == ["-s", "cvd-01", "get-state"]:
    print("device")
    raise SystemExit(8 if os.environ.get("FAKE_ADB_STATE_NONZERO") == "1" else 0)
raise SystemExit(2)
""",
                encoding="utf-8",
            )
            fake_adb.chmod(0o700)
            runner = root / "runner.sh"
            runner.write_text(
                "#!/bin/bash\nset -eu\nboot_timeout=${BOOT_TIMEOUT:-5}\n"
                + functions
                + '\nbaseline=$(list_adb_serials)\n'
                + 'pin_new_adb_serial "$baseline"\n'
                + 'printf "%s\\n" "$ANDROID_SERIAL"\n',
                encoding="utf-8",
            )
            runner.chmod(0o700)
            env = os.environ.copy()
            env.update(
                {
                    "FAKE_ADB_COUNT": str(count_file),
                    "FAKE_ADB_LOG": str(log_file),
                    "PATH": f"{root}{os.pathsep}{env['PATH']}",
                }
            )
            result = subprocess.run(
                [str(runner)],
                check=False,
                env=env,
                stdout=subprocess.PIPE,
                stderr=subprocess.PIPE,
                text=True,
                timeout=5,
            )
            self.assertEqual(
                0,
                result.returncode,
                result.stdout
                + "\n"
                + result.stderr
                + "\n"
                + (log_file.read_text(encoding="utf-8") if log_file.exists() else "")
                + "\n"
                + runner.read_text(encoding="utf-8"),
            )
            self.assertEqual("cvd-01", result.stdout.strip())
            commands = log_file.read_text(encoding="utf-8")
            self.assertNotIn("-s 127.0.0.1:16384", commands)
            self.assertIn("-s cvd-01 shell getprop ro.hardware", commands)

            for extra_environment in (
                {"BOOT_TIMEOUT": "1", "FAKE_ADB_NEVER_NEW": "1"},
                {"BOOT_TIMEOUT": "3", "FAKE_ADB_PROPERTY_NONZERO": "1"},
                {"BOOT_TIMEOUT": "3", "FAKE_ADB_STATE_NONZERO": "1"},
                {
                    "BOOT_TIMEOUT": "1",
                    "CVD_ADB_COMMAND_TIMEOUT": "0.2",
                    "FAKE_ADB_HANG_BASELINE": "1",
                },
            ):
                if count_file.exists():
                    count_file.unlink()
                if log_file.exists():
                    log_file.unlink()
                failure_environment = env | extra_environment
                started = time.monotonic()
                result = subprocess.run(
                    [str(runner)],
                    check=False,
                    env=failure_environment,
                    stdout=subprocess.PIPE,
                    stderr=subprocess.PIPE,
                    text=True,
                    timeout=6,
                )
                self.assertNotEqual(0, result.returncode, extra_environment)
                self.assertLess(time.monotonic() - started, 6)
                commands = (
                    log_file.read_text(encoding="utf-8")
                    if log_file.exists()
                    else ""
                )
                self.assertNotIn("-s 127.0.0.1:16384", commands)

    def test_artifact_verifier_requires_standalone_stub_parity(self):
        source = Path("tools/next_system_baseline.py").read_text(encoding="utf-8")
        self.assertIn("def inspect_stub_apk(", source)
        self.assertIn('archive.read("assets/stub.apk")', source)
        self.assertIn('outdir / "stub-debug.apk"', source)
        self.assertIn('outdir / "stub-release.apk"', source)
        self.assertIn('"stub_payloads_and_signers_match": True', source)

    def test_gradle_identity_uses_exact_git_dirty_status(self):
        plugin = Path("app/build-logic/src/main/java/Plugin.kt").read_text(
            encoding="utf-8"
        )
        self.assertIn(
            '"status", "--porcelain=v1", "--untracked-files=normal"',
            Path("tools/build_info.py").read_text(),
        )
        self.assertIn("check(generator.waitFor() == 0)", plugin)
        self.assertIn('findProperty("expectedSourceCommit")', plugin)
        self.assertNotIn('findProperty("sourceDirty")', plugin)

    def test_build_cargo_propagates_offline_failure_status(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "native" / "src").mkdir(parents=True)
            failure = subprocess.CompletedProcess(
                ["cargo", "metadata", "--offline"], 37
            )
            original_cwd = Path.cwd()
            try:
                os.chdir(root)
                with (
                    mock.patch.object(
                        build,
                        "args",
                        SimpleNamespace(
                            commands=["--", "metadata", "--offline"], verbose=0
                        ),
                        create=True,
                    ),
                    mock.patch.object(build, "ensure_cargo"),
                    mock.patch.object(
                        build, "llvm_tool", return_value=Path("/ondk/bin/clang")
                    ),
                    mock.patch.object(
                        build, "rust_sysroot", Path("/ondk/rust"), create=True
                    ),
                    mock.patch.object(build.subprocess, "run", return_value=failure) as execute,
                ):
                    with self.assertRaises(SystemExit) as raised:
                        build.cargo_cli()
            finally:
                os.chdir(original_cwd)

            self.assertEqual(raised.exception.code, 37)
            self.assertEqual(execute.call_args.args[0], ["cargo", "metadata", "--offline"])

    def test_manifest_extension_deep_merges_maps_and_replaces_lists(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "base.json").write_text(
                json.dumps(
                    {
                        "schema": 1,
                        "identity": {"name": "base", "code": 7},
                        "paths": ["base"],
                    }
                ),
                encoding="utf-8",
            )
            (root / "child.json").write_text(
                json.dumps(
                    {
                        "schema": 1,
                        "extends": "base.json",
                        "identity": {"name": "child"},
                        "paths": ["child"],
                    }
                ),
                encoding="utf-8",
            )

            manifest = read_manifest(root / "child.json")

            self.assertEqual(manifest["identity"], {"name": "child", "code": 7})
            self.assertEqual(manifest["paths"], ["child"])

    def test_manifest_extension_cycle_fails_closed(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "a.json").write_text(
                json.dumps({"schema": 1, "extends": "b.json"}), encoding="utf-8"
            )
            (root / "b.json").write_text(
                json.dumps({"schema": 1, "extends": "a.json"}), encoding="utf-8"
            )

            with self.assertRaisesRegex(BaselineError, "inheritance cycle"):
                read_manifest(root / "a.json")

    def test_dependency_contract_requires_and_forbids_exact_versions(self):
        contract = {
            "dependency_contract": {
                "required": [{"name": "safe", "version": "2.0.0"}],
                "forbidden": [{"name": "unsafe", "version": "1.0.0"}],
            }
        }
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            lock = root / "native" / "src" / "Cargo.lock"
            lock.parent.mkdir(parents=True)
            lock.write_text(
                'version = 4\n\n[[package]]\nname = "safe"\nversion = "2.0.0"\n',
                encoding="utf-8",
            )

            result = verify_dependency_contract(root, contract)

            self.assertTrue(result["enforced"])
            self.assertEqual(cargo_lock_packages(lock), {("safe", "2.0.0")})
            lock.write_text(
                lock.read_text(encoding="utf-8")
                + '\n[[package]]\nname = "unsafe"\nversion = "1.0.0"\n',
                encoding="utf-8",
            )
            with self.assertRaisesRegex(BaselineError, "present_forbidden"):
                verify_dependency_contract(root, contract)


if __name__ == "__main__":
    unittest.main()
