import io
import json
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

    def test_capture_requires_a_single_matching_live_daemon_for_both_boot_metrics(self):
        build = dict(application_id=perf.PACKAGE, build_id="a" * 64, source_commit="b" * 40,
                     app_version_code=31026, variant="release", protocol_version=1,
                     compat_version_code=31000, source_dirty=False)
        apk = io.BytesIO()
        with zipfile.ZipFile(apk, "w") as archive:
            archive.writestr("assets/build-info.json", json.dumps(build))
        lines = ("14.412  501  507 I Magisk  : timing: module_apply at_boot_complete us=882\n"
                 "14.412  501  507 I Magisk  : timing: app_inventory at_boot_complete us=0")

        def sample(log=lines, pids=("501", "501"), daemon=build):
            remaining = iter(pids)

            def run(command, **kwargs):
                args = shlex.split(command[4])
                if args[0] == "getprop":
                    value = {"sys.boot_completed": "1", "ro.build.version.sdk": "35",
                             "ro.product.cpu.abi": "arm64-v8a", "ro.build.fingerprint": "fixture"}[args[1]]
                elif args[:2] == ["am", "start"]:
                    value = f"Status: ok\nLaunchState: COLD\nActivity: {perf.ACTIVITY}\nTotalTime: 1070"
                elif args[0] == "pidof":
                    value = next(remaining)
                elif args[0] == "logcat":
                    value = log if perf.TIMING_FILTER in args else ""
                else:
                    value = {"am": "0", "cat": "11208cae-d717-4468-8300-f2cfd55514d7",
                             "pm": "package:/data/app/manager/base.apk", "getconf": "4096",
                             "magisk": json.dumps(daemon), "dumpsys": ""}[args[0]]
                return subprocess.CompletedProcess(command, 0, value, "")

            with mock.patch.object(perf.subprocess, "run", side_effect=run), \
                    mock.patch.object(perf.subprocess, "check_output", return_value=apk.getvalue()), \
                    mock.patch.object(perf.time, "sleep"):
                result = perf.capture("adb", "fixture", 1)
            return result["module_apply_us"], result["app_inventory_us"]

        self.assertEqual(sample(), (882, 0))
        for invalid in (sample(lines.replace("501", "702", 1)), sample(pids=("702",)),
                        sample(pids=("501", "702")), sample(pids=("501 702",)),
                        sample(daemon=dict(build, source_commit="d" * 40))):
            self.assertEqual(invalid, (None, None))

    def test_capture_rejects_cross_boot_results(self):
        data = io.BytesIO()
        build = {"application_id": perf.PACKAGE, "app_version_code": 31025, "source_dirty": False,
                 "variant": "release", "source_commit": "d" * 40}
        with zipfile.ZipFile(data, "w") as apk:
            apk.writestr("assets/build-info.json", json.dumps(build))
        boot_id = "11208cae-d717-4468-8300-f2cfd55514d7"
        boots = iter([boot_id, "9083a4cd-b67c-4a46-a818-ca9b0592dd30"])

        def run(command, **kwargs):
            self.assertEqual(command[:4], ["adb", "-s", "fixture", "shell"])
            args = shlex.split(command[4])
            if args[0] == "getprop":
                value = {"sys.boot_completed": "1", "ro.build.version.sdk": "37",
                         "ro.product.cpu.abi": "arm64-v8a", "ro.build.fingerprint": "fixture"}[args[1]]
            elif args[0] == "cat":
                value = next(boots)
            elif args[:2] == ["am", "start"]:
                value = f"Status: ok\nLaunchState: COLD\nActivity: {perf.ACTIVITY}\nTotalTime: 1070"
            else:
                value = {"am": "0", "pm": "package:/data/app/~~encoded==/manager/base.apk", "logcat": "",
                         "getconf": "16384", "dumpsys": "No process found"}[args[0]]
            return subprocess.CompletedProcess(command, 0, value, "")

        with mock.patch.object(perf.subprocess, "run", side_effect=run), \
                mock.patch.object(perf.subprocess, "check_output", return_value=data.getvalue()) as read_apk, \
                mock.patch.object(perf.time, "sleep"):
            with self.assertRaisesRegex(ValueError, "changed while sampling"):
                perf.capture("adb", "fixture", 1)
            read_apk.assert_called_once_with(
                ["adb", "-s", "fixture", "exec-out", "cat", "/data/app/~~encoded==/manager/base.apk"], timeout=60)
