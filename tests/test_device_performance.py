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

    def test_boot_timings_require_an_unambiguous_worker_and_completed_operation(self):
        start = "  4.912  551  562 I Magisk  : timing: module_apply start"
        end = "  4.915  551  562 I Magisk  : timing: module_apply end us=2288"
        pair = start + "\n" + end
        scan = pair.replace("module_apply", "app_inventory").replace("2288", "0")
        self.assertEqual(perf.boot_timing_us(pair + "\n" + scan, "module_apply"), 2288)
        self.assertEqual(perf.boot_timing_us(pair + "\n" + scan, "app_inventory"), 0)
        for log in ("", start, end, end + "\n" + start, pair + "\n" + pair, scan,
                    start + "\n" + end.replace("562", "563"),
                    start + "\n" + end.replace("551", "552"),
                    pair.replace("4.915", "4.911"), pair.replace("2288", "-1"),
                    pair.replace("end us=2288", "failed"), pair.replace("2288", "1 extra")):
            with self.subTest(log=log):
                self.assertIsNone(perf.boot_timing_us(log, "module_apply"))

    def test_boot_completion_repeats_only_one_consistent_measurement(self):
        start = "  4.912  551  562 I Magisk  : timing: module_apply start"
        end = "  4.915  551  562 I Magisk  : timing: module_apply end us=2288"
        summary = " 14.922  551  580 I Magisk  : timing: module_apply at_boot_complete us=2288"
        pair = start + "\n" + end + "\n"
        self.assertEqual(perf.boot_timing_us(summary, "module_apply"), 2288)
        self.assertEqual(perf.boot_timing_us(pair + summary, "module_apply"), 2288)
        for log in (start + "\n" + summary, end + "\n" + summary, summary + "\n" + summary,
                    pair + summary.replace("2288", "0"), pair + summary.replace("551", "552"),
                    pair + summary.replace("14.922", "1.000"), pair + summary + " other"):
            with self.subTest(log=log):
                self.assertIsNone(perf.boot_timing_us(log, "module_apply"))

    def test_boot_timings_require_matching_clean_manager_and_daemon(self):
        build = dict(application_id=perf.PACKAGE, build_id="a" * 64, source_commit="b" * 40,
                     app_version_code=31026, variant="release", protocol_version=1,
                     compat_version_code=31000, source_dirty=False)
        self.assertTrue(perf.same_build(build, json.dumps(build)))
        for key in build:
            self.assertFalse(perf.same_build(build, json.dumps({**build, key: None})))
        for value in ("", "bad json", "[]", "null", "{}"):
            self.assertFalse(perf.same_build(build, value))
        dirty = dict(build, source_dirty=True)
        self.assertFalse(perf.same_build(dirty, json.dumps(dirty)))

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
        self.identity = dict(self.build, build_id="a" * 64, protocol_version=1, compat_version_code=31000)
        with zipfile.ZipFile(data, "w") as apk:
            apk.writestr("assets/build-info.json", json.dumps(self.identity))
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
        self.timing_log = ""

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
        elif args[0] == "pidof":
            self.assertEqual(args[1:], ["magiskd"])
            value = next(self.pids)
        elif args[0] == "magisk":
            self.assertEqual(args[1:], ["--daemon-version-json"])
            value = json.dumps(self.daemon)
        elif args[0] == "logcat" and perf.TIMING_FILTER in args:
            value = self.timing_log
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

    def test_capture_requires_a_single_matching_live_daemon_for_both_boot_metrics(self):
        lines = ("14.412  501  507 I Magisk  : timing: module_apply at_boot_complete us=882\n"
                 "14.412  501  507 I Magisk  : timing: app_inventory at_boot_complete us=0")

        def sample(log=lines, pids=("501", "501"), daemon=self.identity):
            self.timing_log = log
            self.pids = iter(pids)
            self.daemon = daemon
            self.sizes = [str(len(self.pulled))] * 2
            self.launched = False
            result = self.capture()
            return result["module_apply_us"], result["app_inventory_us"]

        self.assertEqual(sample(), (882, 0))
        for invalid in (sample(lines.replace("501", "702", 1)), sample(pids=("702",)),
                        sample(pids=("501", "702")), sample(pids=("501 702",)),
                        sample(daemon=dict(self.identity, source_commit="b" * 40))):
            self.assertEqual(invalid, (None, None))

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

    def test_short_second_legacy_read_is_rejected(self):
        self.api, self.probe, self.checksum = "23", "missing", None
        self.second_read = self.pulled[:-1]
        with self.assertRaisesRegex(ValueError, "reads differ"):
            self.capture()
        self.assertFalse(self.launched)

    def test_legacy_checksum_probe_must_explicitly_report_absence(self):
        self.api, self.probe, self.checksum = "25", "", None
        with self.assertRaises(subprocess.CalledProcessError):
            self.capture()
        self.assertEqual(len(self.legacy_reads), 1)
        self.assertFalse(self.launched)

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
