import os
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

    def test_properties_split_only_on_the_first_equals(self):
        props = self.root / "test.prop"
        props.write_text(" # comment\nkey = a=b== \nempty=\n=value\nbroken\n")
        self.assertEqual({"key": "a=b=="}, build.parse_props(props))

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
