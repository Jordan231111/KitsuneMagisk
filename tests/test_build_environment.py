import io
import os
import re
import shlex
import tarfile
import subprocess
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

import build
from scripts import env


class BuildEnvironmentTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        args = mock.patch.object(build, "args", SimpleNamespace(verbose=0), create=True)
        self.addCleanup(args.stop)
        args.start()

    def test_riscv_static_tools_remain_opt_in(self):
        self.assertEqual(build.support_abis["riscv64"], "riscv64-linux-android")
        self.assertEqual(build.default_abis, {"armeabi-v7a", "arm64-v8a", "x86", "x86_64"})
        for release in (False, True):
            cmd = ["build.py", *(["-r"] if release else []), "-c", "riscv.prop",
                   "native", "magiskboot", "magiskinit"]
            with self.subTest(release=release), mock.patch.object(build.sys, "argv", cmd):
                args = build.parse_args()
                self.assertIs(args.func, build.build_native)
                self.assertEqual(args.release, release)
                self.assertEqual(args.config, "riscv.prop")
                self.assertEqual(args.targets, ["magiskboot", "magiskinit"])

    def test_avd_image_name_stays_one_argument_on_the_guest(self):
        for windows in (False, True):
            for name in ("ramdisk.img", "Sam's boot (2).img", "試験版 & update.img", "OTA $5.img"):
                with self.subTest(windows=windows, name=name):
                    source, output = self.root / name, self.root / "updated image.img"
                    adb = Path("adb.exe" if windows else "adb")
                    args = SimpleNamespace(image=source, output=output, verbose=0)
                    with mock.patch.object(build, "args", args), mock.patch.object(build, "is_windows", windows), \
                            mock.patch.object(build, "adb_path", return_value=adb), \
                            mock.patch.object(build, "push_files"), mock.patch.object(build, "header"), \
                            mock.patch.object(subprocess, "run", return_value=SimpleNamespace(returncode=0)) as run:
                        build.patch_avd_file()
                    push, invoke, pull = run.call_args_list
                    remote = f"/data/local/tmp/{name}"
                    self.assertEqual(push.args[0], [adb, "push", source, "/data/local/tmp"])
                    self.assertEqual(invoke.args[0][:2], [adb, "shell"])
                    self.assertEqual(shlex.split(" ".join(invoke.args[0][2:])),
                                     ["sh", "/data/local/tmp/host_patch.sh", remote])
                    self.assertEqual(pull.args[0], [adb, "pull", remote + ".magisk", output])
                    for call in run.call_args_list:
                        self.assertFalse(call.kwargs.get("shell", False))

    def test_single_manager_build_commands(self):
        for action, handler in (("app", build.build_app), ("stub", build.build_stub),
                                ("test", build.build_test), ("all", build.build_all)):
            with self.subTest(action=action), mock.patch.object(build.sys, "argv", ["build.py", action]):
                self.assertIs(build.parse_args().func, handler)
        with mock.patch.object(build.sys, "argv", ["build.py", "app-legacy"]), \
                mock.patch.object(build.sys, "stderr", io.StringIO()), self.assertRaises(SystemExit) as rejected:
            build.parse_args()
        self.assertEqual(2, rejected.exception.code)

    def test_gradle_recovery_commands_match_the_wrapper(self):
        setup = Path(build.__file__).parent / "app/build-logic/src/main/java/Setup.kt"
        commands = re.findall(r'\./build\.py [^"\n]+', setup.read_text(encoding="utf-8"))
        builds = set()
        for command in commands:
            with self.subTest(command=command), mock.patch.object(build.sys, "argv", shlex.split(command)):
                args = build.parse_args()
                builds.add((args.func, args.release))
                if args.func is build.build_all:
                    self.assertEqual("/path/to/profile.json", args.config)
        self.assertTrue({
            (build.build_native, False), (build.build_native, True), (build.build_all, True)
        }.issubset(builds))

    def test_properties_split_only_on_the_first_equals(self):
        props = self.root / "test.prop"
        props.write_text(" # comment\nkey = a=b== \nempty=\n=value\nbroken\n")
        self.assertEqual({"key": "a=b=="}, build.parse_props(props))

    def test_ide_generation_prefers_64_bit_and_resolves_explicit_aliases(self):
        for requested, configured, selected in (
            (None, {"arm32", "x64"}, "x86_64"),
            (None, {"arm32", "x86"}, "armeabi-v7a"),
            ("arm", build.default_abis, "armeabi-v7a"),
            ("x64", build.default_abis, "x86_64"),
        ):
            with self.subTest(abi=requested, configured=configured), mock.patch.dict(os.environ), \
                    mock.patch.object(build, "build_abis", create=True), mock.patch.object(build, "ensure_cargo"), \
                    mock.patch.object(build, "dump_flags_native"), mock.patch.object(build, "dump_flags_app"), \
                    mock.patch.object(build.os, "chdir"), mock.patch.object(build, "rm_rf"), \
                    mock.patch.object(build, "run_ndk_build"), mock.patch.object(build, "execv") as run:
                build.set_build_abis(configured)
                build.args.abi = requested
                build.gen_ide()
                self.assertEqual(list(build.build_abis), [selected])
                run.assert_called_once_with(["cargo", "check", "--locked", "--target", build.support_abis[selected]])

    def test_failed_file_operations_stop_the_build(self):
        target = self.root / "stale"
        target.write_bytes(b"old")
        for op in (build.mv, build.cp):
            with self.subTest(op=op), self.assertRaises(SystemExit):
                op(self.root / "missing", target)
            self.assertEqual(b"old", target.read_bytes())

    def test_cleanup_unlinks_file_and_symlink_without_following_it(self):
        directory = self.root / "real"
        directory.mkdir()
        old = directory / "artifact"
        old.touch()
        link = self.root / "link"
        link.symlink_to(directory, target_is_directory=True)
        build.rm_rf(link)
        self.assertFalse(link.is_symlink())
        self.assertTrue(old.exists())
        build.rm_rf(old)
        build.rm_rf(old)
        self.assertFalse(old.exists())

    def test_clean_propagates_gradle_failure(self):
        build.args.targets = ["app"]
        with mock.patch.object(build, "paths", return_value=SimpleNamespace(gradlew="gradlew")), \
                mock.patch.object(build, "ensure_jdk"), mock.patch.object(build.os, "chdir"), \
                mock.patch.object(build, "execv", return_value=SimpleNamespace(returncode=9)), \
                self.assertRaises(SystemExit) as failure:
            build.cleanup()
        self.assertEqual(9, failure.exception.code)

    def test_sdk_adb_and_path_fallback(self):
        sdk_adb = self.root / "adb"
        self.addCleanup(build.adb_path.cache_clear)
        with mock.patch.dict(os.environ, ANDROID_HOME=str(self.root)), \
                mock.patch.object(build, "paths", return_value=SimpleNamespace(adb=sdk_adb)), \
                mock.patch.object(build.shutil, "which", return_value="/other/adb"):
            sdk_adb.touch()
            build.adb_path.cache_clear()
            self.assertEqual(sdk_adb, build.adb_path())
            sdk_adb.unlink()
            build.adb_path.cache_clear()
            self.assertEqual(Path("/other/adb"), build.adb_path())

    def test_jdk_version_and_failed_probe(self):
        for code, output, ok in ((0, "javac 21.0.1", True), (0, "javac 25", True),
                                 (0, "javac 17.0.1", False), (0, "", False), (1, "javac 25", False)):
            with self.subTest(output=output, code=code), mock.patch.dict(os.environ, {}, clear=True), \
                    mock.patch.object(subprocess, "run", return_value=SimpleNamespace(returncode=code, stdout=output)):
                if ok:
                    env.ensure_jdk.__wrapped__()
                else:
                    with self.assertRaises(SystemExit):
                        env.ensure_jdk.__wrapped__()

    def test_ondk_discovery_ignores_files_and_rejects_ambiguous_hosts(self):
        prebuilt = self.root / "toolchains/llvm/prebuilt"
        prebuilt.mkdir(parents=True)
        (prebuilt / ".DS_Store").touch()
        (self.root / "ONDK_VERSION").write_text(env.ondk_version)
        paths = SimpleNamespace(ndk=self.root)
        with mock.patch.object(env, "paths", return_value=paths), mock.patch.object(build, "paths", return_value=paths), \
                mock.patch.dict(os.environ), mock.patch.object(env.shutil, "which", return_value=None):
            with self.assertRaises(SystemExit):
                env.ensure_toolchain.__wrapped__()
            tools = prebuilt / "host" / "bin"
            tools.parent.mkdir()
            with self.assertRaises(SystemExit):
                env.ensure_toolchain.__wrapped__()
            tools.mkdir()
            ar = tools / f"llvm-ar{env.EXE_EXT}"
            ar.touch()
            env.ensure_toolchain.__wrapped__()
            self.assertEqual(os.environ["AR_aarch64_linux_android"], str(ar))
            self.assertEqual(build.llvm_tool("llvm-ar"), ar)
            (prebuilt / "other" / "bin").mkdir(parents=True)
            with self.assertRaises(SystemExit):
                env.ensure_toolchain.__wrapped__()
            with self.assertRaises(SystemExit):
                build.llvm_tool("llvm-ar")

    def test_optimized_python_still_checks_ondk_version(self):
        ndk = self.root / "ndk/magisk"
        (ndk / "toolchains/llvm/prebuilt/host/bin").mkdir(parents=True)
        (ndk / "ONDK_VERSION").write_text("wrong version")
        result = subprocess.run(
            [build.sys.executable, "-B", "-O", "-c", "from scripts.env import ensure_toolchain; ensure_toolchain()"],
            cwd=build.repo_root, env={**os.environ, "ANDROID_HOME": str(self.root)}, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 1)
        self.assertIn("build.py ndk", result.stdout)

    def test_ondk_updates_only_after_a_complete_download(self):
        ndk = self.root / "ndk" / "magisk"
        ndk.mkdir(parents=True)
        original = ndk / "original"
        original.touch()
        archive = io.BytesIO()
        with tarfile.open(mode="w:xz", fileobj=archive) as tar:
            version = env.ondk_version.encode()
            info = tarfile.TarInfo(f"ondk-{env.ondk_version}/ONDK_VERSION")
            info.size = len(version)
            tar.addfile(info, io.BytesIO(version))
        data = archive.getvalue()

        def install(payload, headers):
            response = io.BytesIO(payload)
            response.headers = headers
            with mock.patch.object(build, "paths", return_value=SimpleNamespace(ndk=ndk)), \
                    mock.patch.object(build.urllib.request, "urlopen", return_value=response):
                build.setup_ndk()

        with self.assertRaises(EOFError):
            install(data[:-4], {})
        self.assertTrue(original.exists())
        with self.assertRaises(SystemExit):
            install(data, {"Content-Length": str(len(data) + 1)})
        self.assertTrue(original.exists())
        install(data, {})
        self.assertEqual(env.ondk_version, (ndk / "ONDK_VERSION").read_text())
        self.assertEqual([ndk], list(ndk.parent.iterdir()))

    def test_clippy_respects_global_and_local_profile_flags(self):
        for flags, profiles in (
            (["clippy"], [False, True]),
            (["clippy", "-d"], [False]),
            (["clippy", "-r"], [True]),
            (["-r", "clippy"], [True]),
            (["-r", "clippy", "-d"], [False, True]),
        ):
            with self.subTest(flags=flags), mock.patch.object(build.sys, "argv", ["build.py", *flags, "--abi", "x64"]), \
                    mock.patch.object(build, "build_abis", create=True), mock.patch.object(build, "force_out"), \
                    mock.patch.object(build, "ensure_cargo"), mock.patch.object(build.os, "chdir"), \
                    mock.patch.object(build, "execv") as run:
                build.args = build.parse_args()
                build.args.func()
                expected = ["cargo", "clippy", "--locked", "--no-deps", "--target", "x86_64-linux-android"]
                self.assertEqual(run.call_args_list, [
                    mock.call(expected + (["--release"] if release else [])) for release in profiles
                ])

    def test_host_library_tests_match_the_binary_profile(self):
        host = "x86_64-unknown-linux-gnu"
        for release in (False, True):
            cmd = ["build.py", *(["-r"] if release else []), "host", "--test"]
            with self.subTest(release=release), mock.patch.object(build.sys, "argv", cmd), \
                    mock.patch.object(build, "os_name", "linux"), mock.patch.object(build, "ensure_cargo"), \
                    mock.patch.object(build, "dump_flags_native"), mock.patch.object(build.os, "chdir"), \
                    mock.patch.object(subprocess, "check_output", return_value=f"host: {host}"), \
                    mock.patch.dict(build.config, outdir=self.root), mock.patch.object(build, "execv") as run, \
                    mock.patch.object(build.shutil, "copy2", side_effect=lambda src, dst: dst.touch()):
                build.args = build.parse_args()
                build.args.func()
                binary, tests = (call.args[0] for call in run.call_args_list)
                self.assertEqual(binary[:2], ["cargo", "build"])
                self.assertEqual(tests[:2], ["cargo", "test"])
                self.assertIn("--lib", tests)
                self.assertIn("-Zpanic-abort-tests", tests)
                for command in (binary, tests):
                    self.assertEqual("--release" in command, release)
                    self.assertIn("--locked", command)
                    self.assertEqual(command[command.index("--target") + 1], host)

    def test_progress_reports_known_and_unknown_sizes_only_on_terminals(self):
        for size, tty, expected in (("4", True, "100.0%"), ("", True, "MiB"), ("4", False, "")):
            stream = io.BytesIO(b"data")
            stream.headers = {"Content-Length": size}
            output = io.StringIO()
            with mock.patch.object(build.sys, "stdout", output), mock.patch.object(output, "isatty", return_value=tty):
                progress = build.ProgressStream(stream)
                self.assertEqual(b"data", progress.read())
                self.assertEqual(4, progress.read_bytes)
            if tty:
                self.assertIn(expected, output.getvalue())
            else:
                self.assertEqual("", output.getvalue())
