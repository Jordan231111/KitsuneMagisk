import hashlib
import io
import json
from pathlib import Path
import shlex
import subprocess
import unittest
from unittest import mock
import zipfile

from tools import device_performance as perf


class DevicePerformanceTest(unittest.TestCase):
    def test_screen_enable_requires_one_event_from_this_boot(self):
        event = "I/boot_progress_enable_screen(  635): 19283"
        self.assertEqual(perf.screen_enable_ms(event), 19283)
        self.assertIsNone(perf.screen_enable_ms("--------- beginning of events"))
        self.assertIsNone(perf.screen_enable_ms(event + "\n" + event))

    def test_hook_requires_one_successful_pair_from_same_worker(self):
        start = " 64.999 1001 1001 I Magisk  : mount_test: exec [boot-completed.sh]"
        end = " 65.011 1001 1001 I Magisk  : mount_test: boot-completed.sh status=0"
        self.assertEqual(perf.mount_test_ms(start + "\n" + end), 12)
        self.assertEqual(perf.mount_test_ms(start + "\n" + end.replace("65.011", "64.999")), 0)
        for other in (end, start, end + "\n" + start, start + "\n" + end + "\n" + end,
                      start + "\n" + end.replace("status=0", "status=1"),
                      start + "\n" + end.replace("1001", "1002"),
                      start + "\n" + end.replace("status=0", "timed out") + "\n" + end):
            with self.subTest(log=other):
                self.assertIsNone(perf.mount_test_ms(other))

    def test_manager_pss_requires_single_manager_process(self):
        header = f"** MEMINFO in pid 3102 [{perf.PACKAGE}] **\n"
        self.assertEqual(perf.manager_pss_kib(header + " TOTAL PSS: 46625   TOTAL RSS: 213568"), 46625)
        self.assertEqual(perf.manager_pss_kib(header + "    TOTAL  16424   1500   800"), 16424)
        self.assertIsNone(perf.manager_pss_kib("No process found"))
        self.assertIsNone(perf.manager_pss_kib(header + header + " TOTAL PSS: 1234"))

    def test_reject_warm_redirected_and_failed_launches(self):
        result = f"Status: ok\nLaunchState: COLD\nActivity: {perf.ACTIVITY}\nTotalTime: 1070\nComplete"
        self.assertEqual(perf.launch_ms(result), 1070)
        self.assertEqual(perf.launch_ms(result.replace("LaunchState: COLD", "Stopping: " + perf.PACKAGE)), 1070)
        for old, new in (("COLD", "HOT"), (perf.ACTIVITY, "android/.ResolverActivity"),
                         ("Status: ok", "Status: timeout"), ("TotalTime:", "WaitTime:"),
                         ("LaunchState: COLD", "")):
            with self.subTest(old=old), self.assertRaises(ValueError):
                perf.launch_ms(result.replace(old, new))


class ManagerCaptureTest(unittest.TestCase):
    path = "/data/app/~~encoded==/manager/base.apk"
    boot_id = "11208cae-d717-4468-8300-f2cfd55514d7"

    def setUp(self):
        data = io.BytesIO()
        self.build = {"application_id": perf.PACKAGE, "app_version_code": 31025, "source_dirty": False,
                      "variant": "release", "source_commit": "d" * 40}
        with zipfile.ZipFile(data, "w") as apk:
            apk.writestr("assets/build-info.json", json.dumps(self.build))
        self.pulled = data.getvalue()
        self.sha256 = hashlib.sha256(self.pulled).hexdigest()
        self.user = "0"
        self.api = "37"
        self.probe = "/system/bin/sha256sum"
        self.checksum = self.sha256 + "  " + self.path
        self.sizes = [str(len(self.pulled))] * 2
        self.after = {}
        self.launched = False
        self.pull_count = 0
        self.legacy_reads = []
        self.second_read = None

    def adb(self, command, **kwargs):
        self.assertEqual(command[:3], ["adb", "-s", "fixture"])
        self.assertEqual(kwargs["timeout"], 60)
        if command[3] == "exec-out":
            self.assertIn(self.api, ("23", "24", "25"))
            self.assertEqual(command[4:], ["cat", shlex.quote(self.path)])
            self.assertTrue(kwargs["check"])
            out = kwargs["stdout"]
            self.addCleanup(lambda: self.assertFalse(Path(out.name).parent.exists()))
            out.write(self.second_read if self.legacy_reads and self.second_read is not None else self.pulled)
            self.legacy_reads.append(out.name)
            return subprocess.CompletedProcess(command, 0)
        if command[3] == "pull":
            self.pull_count += 1
            self.assertEqual(command[4], self.path)
            self.assertTrue(kwargs["check"])
            destination = Path(command[5])
            self.addCleanup(lambda: self.assertFalse(destination.parent.exists()))
            if self.pulled is None:
                raise subprocess.CalledProcessError(1, command)
            destination.write_bytes(self.pulled)
            return subprocess.CompletedProcess(command, 0)
        self.assertEqual(command[3], "shell")
        args = shlex.split(command[4])
        if args[0] == "getprop":
            value = {"sys.boot_completed": "1", "ro.build.version.sdk": self.api,
                     "ro.product.cpu.abi": "arm64-v8a", "ro.build.fingerprint": "fixture"}[args[1]]
        elif args[0] == "pm":
            scope = [] if self.user == "0" else ["--user", self.user]
            self.assertEqual(args, ["pm", "path", *scope, perf.PACKAGE])
            value = "package:" + self.path
        elif args[0] == "stat":
            self.assertEqual(args, ["stat", "-c", "%s", self.path])
            value = self.sizes.pop(0)
        elif args[0] == "sh":
            self.assertIn("command -v sha256sum", args[2])
            value = self.probe
        elif args[0] == "sha256sum":
            self.assertEqual(args[1:], [self.path])
            self.assertTrue(kwargs["check"])
            if self.checksum is None:
                raise subprocess.CalledProcessError(1, command)
            value = self.checksum
        elif args[:2] == ["am", "start"]:
            self.assertEqual(args[args.index("--user") + 1], self.user)
            self.launched = True
            value = f"Status: ok\nLaunchState: COLD\nActivity: {perf.ACTIVITY}\nTotalTime: 1070"
        else:
            value = {"cat": self.boot_id, "am": self.user, "logcat": "", "getconf": "16384",
                     "dumpsys": "No process found"}[args[0]]
        if self.launched and args[:2] != ["am", "start"]:
            value = self.after.get(args[0], value)
        return subprocess.CompletedProcess(command, 0, value, "")

    def capture(self):
        with mock.patch.object(perf.subprocess, "run", side_effect=self.adb), \
                mock.patch.object(perf.time, "sleep"):
            return perf.capture("adb", "fixture", 1)

    def test_capture_checks_the_foreground_users_apk(self):
        self.user = "10"
        result = self.capture()
        self.assertEqual(self.pull_count, 1)
        self.assertEqual(result["guest"]["user"], 10)
        self.assertEqual(result["apk_sha256"], self.sha256)
        self.assertEqual(result["build"], self.build)
        self.assertEqual(result["manager_samples"][0]["cold_launch_ms"], 1070)
        self.assertEqual(self.sizes, [])

    def test_failed_pull_stops_before_launch(self):
        self.pulled = None
        with self.assertRaises(subprocess.CalledProcessError):
            self.capture()
        self.assertFalse(self.launched)

    def test_short_successful_pull_is_rejected_before_launch(self):
        self.pulled = self.pulled[:-1]
        with self.assertRaisesRegex(ValueError, "sizes differ"):
            self.capture()
        self.assertFalse(self.launched)

    def test_changed_device_size_is_rejected(self):
        self.sizes[1] = str(len(self.pulled) + 1)
        with self.assertRaisesRegex(ValueError, "sizes differ"):
            self.capture()

    def test_equal_length_mismatch_is_rejected_before_launch(self):
        self.checksum = "0" * 64 + "  " + self.path
        with self.assertRaisesRegex(ValueError, "SHA-256 differ"):
            self.capture()
        self.assertFalse(self.launched)

    def test_android_7_without_sha256sum_requires_verified_size(self):
        self.api, self.probe, self.checksum = "24", "missing", None
        self.assertEqual(self.capture()["apk_sha256"], self.sha256)
        self.assertEqual(self.sizes, [])

        self.assertEqual(len(self.legacy_reads), 2)
        self.assertEqual(self.pull_count, 0)

    def test_legacy_streams_must_match_even_when_sizes_match(self):
        self.api, self.probe, self.checksum = "24", "missing", None
        self.second_read = b"x" + self.pulled[1:]
        with self.assertRaisesRegex(ValueError, "reads differ"):
            self.capture()
        self.assertFalse(self.launched)

    def test_short_android_7_pull_is_rejected_even_without_sha256sum(self):
        self.api, self.probe, self.checksum = "24", "missing", None
        self.pulled = self.pulled[:-1]
        with self.assertRaisesRegex(ValueError, "sizes differ"):
            self.capture()

    def test_incomplete_checksum_output_is_rejected(self):
        self.api, self.checksum = "24", ""
        with self.assertRaisesRegex(ValueError, "SHA-256 differ"):
            self.capture()

    def test_android_7_must_not_ignore_checksum_failure(self):
        self.api, self.checksum = "24", None
        with self.assertRaises(subprocess.CalledProcessError):
            self.capture()

    def test_modern_android_requires_a_device_checksum(self):
        self.probe, self.checksum = "missing", None
        with self.assertRaises(subprocess.CalledProcessError):
            self.capture()

    def test_capture_rejects_cross_boot_results(self):
        self.after["cat"] = "9083a4cd-b67c-4a46-a818-ca9b0592dd30"
        with self.assertRaisesRegex(ValueError, "changed while sampling"):
            self.capture()

    def test_capture_rejects_changed_user(self):
        self.after["am"] = "10"
        with self.assertRaisesRegex(ValueError, "changed while sampling"):
            self.capture()

    def test_capture_rejects_replaced_apk(self):
        self.after["pm"] = "package:/data/app/new/base.apk"
        with self.assertRaisesRegex(ValueError, "changed while sampling"):
            self.capture()
