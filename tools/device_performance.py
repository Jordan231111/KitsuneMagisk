#!/usr/bin/env python3
"""Sample the stock manager and existing boot markers on one disposable Android device."""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import subprocess
import tempfile
import time
import uuid
import zipfile

PACKAGE = json.loads((Path(__file__).resolve().parents[1] / "kitsune-build.json").read_text())["application_id"]
ACTIVITY = PACKAGE + "/com.topjohnwu.magisk.ui.MainActivity"
BOOT_TAG = "boot_progress_enable_screen"
MEMORY_DELAY_S = 2
HOOK_FILTER = r"^mount_test: (exec \[boot-completed\.sh\]|boot-completed\.sh (status=[0-9]+|timed out))"
TIMING_FILTER = r"^timing: (module_apply|app_inventory) "


def screen_enable_ms(log: str) -> int | None:
    events = re.findall(rf"^I/{BOOT_TAG}\([ \t]*\d+\):[ \t]*(\d+)[ \t]*$", log, re.MULTILINE)
    return int(events[0]) if len(events) == 1 else None


def mount_test_ms(log: str) -> int | None:
    # Monotonic threadtime has three fractional digits. Pair only this fixture's
    # successful, unambiguous invocation by the same boot-hook worker.
    entries = re.findall(
        r"^\s*(\d+)\.(\d{3})\s+(\d+)\s+(\d+)\s+[IW]\s+Magisk\s*:\s*mount_test: "
        r"(exec \[boot-completed\.sh\]|boot-completed\.sh (?:status=\d+|timed out))\s*$",
        log, re.MULTILINE,
    )
    if len(entries) != 2:
        return None
    start, end = entries
    if (start[2:4] != end[2:4] or start[4] != "exec [boot-completed.sh]"
            or end[4] != "boot-completed.sh status=0"):
        return None
    duration = (int(end[0]) - int(start[0])) * 1000 + int(end[1]) - int(start[1])
    return duration if duration >= 0 else None


def boot_timing_us(log: str, operation: str) -> int | None:
    # Only the native clock measures the operation. Log timestamps establish
    # ordering, and the process and worker IDs disambiguate the two records.
    records = re.findall(
        rf"^[ \t]*(\d+)\.(\d{{3}})[ \t]+(\d+)[ \t]+(\d+)[ \t]+I[ \t]+Magisk[ \t]*:"
        rf"[ \t]*timing: {re.escape(operation)} ([^\r\n]*)$", log, re.MULTILINE,
    )
    if not records:
        return None
    summary = re.fullmatch(r"at_boot_complete us=([0-9]{1,20})", records[-1][4])
    if summary:
        final = records.pop()
        if not records:
            return int(summary[1])
        if (final[2] != records[-1][2] or
                (int(final[0]), int(final[1])) < (int(records[-1][0]), int(records[-1][1]))):
            return None
    if len(records) != 2:
        return None
    start, end = records
    if start[4] != "start" or start[2:4] != end[2:4]:
        return None
    if (int(end[0]), int(end[1])) < (int(start[0]), int(start[1])):
        return None
    duration = re.fullmatch(r"end us=([0-9]{1,20})", end[4])
    if not duration or (summary and summary[1] != duration[1]):
        return None
    return int(duration[1])


def same_build(build: dict, daemon_json: str) -> bool:
    try:
        daemon = json.loads(daemon_json)
    except ValueError:
        return False
    keys = ("application_id", "build_id", "source_commit", "app_version_code", "variant",
            "protocol_version", "compat_version_code")
    return (isinstance(daemon, dict) and build.get("source_dirty") is False
            and daemon.get("source_dirty") is False
            and all(build.get(key) is not None and build[key] == daemon.get(key) for key in keys))


def launch_ms(output: str) -> int:
    fields = dict(line.split(": ", 1) for line in output.splitlines() if ": " in line)
    # Legacy am omits LaunchState, but confirms the process stop for -S.
    cold = fields["LaunchState"] == "COLD" if "LaunchState" in fields else fields.get("Stopping") == PACKAGE
    if (fields.get("Status") != "ok" or fields.get("Activity") != ACTIVITY
            or not cold or not fields.get("TotalTime", "").isdigit()):
        raise ValueError("Activity Manager did not confirm a cold manager launch: " + output)
    return int(fields["TotalTime"])


def manager_pss_kib(output: str) -> int | None:
    processes = re.findall(r"^\*\* MEMINFO in pid \d+ \[([^\]]+)\] \*\*$", output, re.MULTILINE)
    if processes != [PACKAGE]:
        return None
    match = re.search(r"^\s*TOTAL PSS:\s*(\d+)\b", output, re.MULTILINE)
    if not match:  # Older Android versions only have the detailed table.
        match = re.search(r"^\s*TOTAL\s+(\d+)[ \t]+\d+", output, re.MULTILINE)
    return int(match[1]) if match else None


def file_hash(source: Path) -> str:
    digest = hashlib.sha256()
    with source.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def capture(adb: str, serial: str, runs: int) -> dict:
    command = [adb, "-s", serial]

    def shell(*args: str, optional: bool = False) -> str:
        result = subprocess.run([*command, "shell", shlex.join(args)], capture_output=True,
                                text=True, errors="replace", timeout=60, check=not optional)
        return result.stdout.strip() if result.returncode == 0 else ""

    if runs < 1 or shell("getprop", "sys.boot_completed") != "1":
        raise ValueError("positive run count and a booted device required")
    user = shell("am", "get-current-user")
    if not user.isdigit():
        raise ValueError("cannot identify foreground Android user")
    boot_path = "/proc/sys/kernel/random/boot_id"
    boot_id = str(uuid.UUID(shell("cat", boot_path)))
    # This project distributes one standalone APK. Capture the installed bytes
    # so a local build or a different artifact with the same code cannot be substituted.
    # Legacy pm path defaults to user 0 and has no --user option.
    pm_path = ("pm", "path", PACKAGE) if user == "0" else ("pm", "path", "--user", user, PACKAGE)
    apk_path = shell(*pm_path)
    if not re.fullmatch(r"package:/[^\r\n]+/base\.apk", apk_path):
        raise ValueError("stock manager standalone APK is missing or split")
    path = apk_path.removeprefix("package:")
    api = int(shell("getprop", "ro.build.version.sdk"))
    legacy = api in (23, 24, 25)
    size = shell("stat", "-c", "%s", path)
    if not re.fullmatch(r"[1-9][0-9]*", size):
        raise ValueError("cannot determine installed manager APK size")

    def read_legacy(destination: Path) -> None:
        # Android 7 can refuse adb pull for a shell-readable APK, and
        # a successful exec-out can still end early.
        with destination.open("xb") as out:
            subprocess.run([*command, "exec-out", "cat", shlex.quote(path)],
                           stdout=out, stderr=subprocess.PIPE, check=True, timeout=60)

    with tempfile.TemporaryDirectory(prefix="kitsune-performance-") as directory:
        local = Path(directory) / "base.apk"
        if legacy:
            read_legacy(local)
        else:
            subprocess.run([*command, "pull", path, str(local)], capture_output=True, check=True, timeout=60)
        if local.stat().st_size != int(size) or shell("stat", "-c", "%s", path) != size:
            raise ValueError("installed and pulled manager APK sizes differ")
        apk_sha256 = file_hash(local)
        # Older Android images may lack sha256sum. A failed or incomplete
        # checksum command must never count as evidence of its absence.
        missing = legacy and shell("sh", "-c", "command -v sha256sum || echo missing") == "missing"
        if missing:
            second = local.with_name("verification.apk")
            read_legacy(second)
            if second.stat().st_size != int(size) or file_hash(second) != apk_sha256:
                raise ValueError("legacy manager APK reads differ")
        else:
            checksum = shell("sha256sum", path)
            if not re.fullmatch(rf"{apk_sha256}[ \t]+{re.escape(path)}", checksum):
                raise ValueError("installed and pulled manager APK SHA-256 differ")
        with zipfile.ZipFile(local) as apk:
            build = json.loads(apk.read("assets/build-info.json"))
    if build["application_id"] != PACKAGE:
        raise ValueError("installed build does not identify the stock manager")

    page = shell("getconf", "PAGESIZE", optional=True)
    guest = {"fingerprint": shell("getprop", "ro.build.fingerprint"),
             "api": api, "abi": shell("getprop", "ro.product.cpu.abi"),
             "page_size_bytes": int(page) if page.isdigit() else None, "boot_id": boot_id, "user": int(user)}
    boot_log = shell("logcat", "-d", "-b", "events", "-v", "brief", BOOT_TAG + ":I", "*:S", optional=True)
    hook_log = shell("logcat", "-d", "-b", "main", "-v", "threadtime", "-v", "monotonic",
                     "-e", HOOK_FILTER, "Magisk:I", "*:S", optional=True)
    timing_log = shell("logcat", "-d", "-b", "main", "-v", "threadtime", "-v", "monotonic",
                       "-e", TIMING_FILTER, "Magisk:I", "*:S", optional=True)
    timing_owner = ""
    if "timing: " in timing_log:
        pid = shell("pidof", "magiskd", optional=True)
        writers = re.findall(
            r"^[ \t]*\d+\.\d{3}[ \t]+(\d+)[ \t]+\d+[ \t]+I[ \t]+Magisk[ \t]*:[ \t]*timing: ",
            timing_log, re.MULTILINE,
        )
        if (pid.isdecimal() and set(writers) == {pid}
                and same_build(build, shell("magisk", "--daemon-version-json", optional=True))):
            timing_owner = pid
    samples = []
    for _ in range(runs):
        duration = launch_ms(shell("am", "start", "-S", "-W", "--user", user, "-a", "android.intent.action.MAIN",
                                   "-c", "android.intent.category.LAUNCHER", "-n", ACTIVITY))
        time.sleep(MEMORY_DELAY_S)
        pss = manager_pss_kib(shell("dumpsys", "meminfo", PACKAGE, optional=True))
        samples.append({"cold_launch_ms": duration, "main_process_pss_kib": pss})
    if shell("cat", boot_path) != boot_id or shell(*pm_path) != apk_path or shell("am", "get-current-user") != user:
        raise ValueError("boot, installed manager or foreground user changed while sampling")
    if not timing_owner or shell("pidof", "magiskd", optional=True) != timing_owner:
        timing_log = ""
    return {"schema": 1, "guest": guest, "apk_sha256": apk_sha256,
            "build": {key: build[key] for key in ("application_id", "app_version_code", "variant",
                                                   "source_commit", "source_dirty")},
            "screen_enable_ms": screen_enable_ms(boot_log), "mount_test_boot_completed_ms": mount_test_ms(hook_log),
            "module_apply_us": boot_timing_us(timing_log, "module_apply"),
            "app_inventory_us": boot_timing_us(timing_log, "app_inventory"),
            "memory_delay_s": MEMORY_DELAY_S, "manager_samples": samples}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--serial", required=True)
    parser.add_argument("--runs", type=int, default=3, help="number of process-cold manager launches (default 3)")
    args = parser.parse_args()
    try:
        print(json.dumps(capture(args.adb, args.serial, args.runs), indent=2))
    except (OSError, subprocess.SubprocessError, ValueError, KeyError, zipfile.BadZipFile) as error:
        parser.exit(1, str(error) + "\n")


if __name__ == "__main__":
    main()
