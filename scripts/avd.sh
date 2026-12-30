#!/usr/bin/env bash

set -e
. scripts/test_common.sh

gpu_mode="${AVD_GPU_MODE:-swiftshader_indirect}"
case "$gpu_mode" in
  auto|host|software|swiftshader|swangle|swiftshader_indirect) ;;
  *) print_error "! Unsupported AVD graphics mode"; exit 1 ;;
esac
emu_args_base="-no-window -no-audio -no-boot-anim -gpu $gpu_mode -no-snapshot -cores $core_count"
log_args=(-show-kernel -logcat '*:V')
emu_args=
emu_pid=
wait_pid=
owned_avd=
prior_boot_id=

avd_name="${MAGISK_AVD_NAME:-magisk-test}"
# Emulator 37.2+ accepts only even console ports in 5554..5584. MuMu uses the
# 5554/5555 pair on this Mac, so keep the disposable project lane on the next
# valid pair while still allowing callers to select another isolated port.
emu_port="${MAGISK_AVD_PORT:-5556}"
test_dir="${MAGISK_TEST_DIR:-.}"
image_dir=
vendor_fixture_dir=
vendor_fixture_record=
debug_image=
release_image=
kernel_log="${AVD_KERNEL_LOG:-$test_dir/kernel.log}"
logcat_log="${AVD_LOGCAT_LOG:-$test_dir/logcat.log}"

atd_min_api=30
atd_max_api=36
huge_ram_min_api=26

case $(uname -m) in
  'arm64'|'aarch64')
    if [ -n "${FORCE_32_BIT:-}" ]; then
      echo "! ARM32 is not supported"
      exit 1
    fi
    arch=arm64-v8a
    ;;
  *)
    if [ -n "${FORCE_32_BIT:-}" ]; then
      arch=x86
    else
      arch=x86_64
    fi
    ;;
esac

stop_emulator() {
  if [ -z "$emu_pid" ]; then
    return
  fi
  if kill -0 "$emu_pid" >/dev/null 2>&1; then
    # Console commands use emulator-N. After adbd restarts, only the TCP
    # transport checked by the boot waiter and adb_root may have reconnected.
    python3 - "$emu_port" "$avd_name" "${1:-}" "$prior_boot_id" <<'PY'
import os
import subprocess
import sys

command = ["adb", "-s", f"emulator-{sys.argv[1]}"]
try:
    result = subprocess.run(command + ["emu", "avd", "name"],
                            capture_output=True, text=True, timeout=5)
    names = result.stdout.splitlines()
    if result.returncode or not names or names[0].strip() != sys.argv[2]:
        raise RuntimeError("AVD console identity changed")
    serial = os.environ.get("ANDROID_SERIAL")
    if serial != f"127.0.0.1:{int(sys.argv[1]) + 1}" or not sys.argv[4]:
        raise RuntimeError("Missing verified AVD transport")
    guest = ["adb", "-s", serial]
    boot = subprocess.check_output(guest + ["exec-out", "cat", "/proc/sys/kernel/random/boot_id"],
                                   text=True, timeout=5).strip()
    if boot != sys.argv[4]:
        raise RuntimeError("AVD boot changed before sync")
    subprocess.run(guest + ["shell", "sync"], check=True, timeout=10)
    subprocess.run(command + ["emu", "kill"], check=True, capture_output=True, timeout=5)
except (OSError, RuntimeError, subprocess.SubprocessError) as error:
    # Cleanup may still terminate our own process. Never reuse unflushed userdata.
    if sys.argv[3] == "preserve":
        raise SystemExit(f"Cannot safely restart {sys.argv[2]}: {error}")
PY
    local count=0
    while kill -0 "$emu_pid" >/dev/null 2>&1 && [ "$count" -lt 30 ]; do
      sleep 1
      count=$((count + 1))
    done
    if kill -0 "$emu_pid" >/dev/null 2>&1; then
      kill -TERM "$emu_pid" >/dev/null 2>&1 || true
    fi
  fi
  wait "$emu_pid" 2>/dev/null || true
  emu_pid=
}

cleanup() {
  stop_emulator
  if [ -n "$image_dir" ]; then
    rm -rf "$image_dir"
    image_dir=
  fi
  if [ -n "$vendor_fixture_dir" ]; then
    rm -rf "$vendor_fixture_dir"
    vendor_fixture_dir=
  fi
  if [ -n "$owned_avd" ]; then
    "$avd" delete avd -n "$avd_name" >/dev/null 2>&1 || true
    owned_avd=
  fi
}

test_error() {
  local status=$?
  trap - EXIT
  set +e
  print_error "! An error occurred"
  if [ -n "${AVD_TEST_LOG:-}" ] && [ -n "${ANDROID_SERIAL:-}" ]; then
    python3 - "$ANDROID_SERIAL" "$test_dir/logcat-failure.log" <<'PY'
from pathlib import Path
import subprocess
import sys

try:
    with Path(sys.argv[2]).open("w") as log:
        subprocess.run(["adb", "-s", sys.argv[1], "logcat", "-d", "-b", "all", "-v", "threadtime"],
                       stdout=log, stderr=subprocess.STDOUT, timeout=10)
except (OSError, subprocess.TimeoutExpired):
    pass

# Capture launcher and manager state before shutting down the failed guest.
# A stalled transition may not produce an ANR trace. A failed dumpsys must
# neither suppress the other diagnostics nor replace the original exit code.
try:
    with Path(sys.argv[2]).with_name("window-failure.log").open("w") as log:
        # A System UI startup ANR can leave both the crash buffer and lastanr empty.
        for args in (("logcat", "-d", "-b", "events", "-s", "am_anr", "am_crash"),
                     ("shell", "dumpsys", "activity", "activities"),
                     ("shell", "dumpsys", "window", "windows"),
                     ("shell", "dumpsys", "activity", "processes"),
                     ("shell", "cat", "/proc/loadavg")):
            print(*args, file=log, flush=True)
            try:
                subprocess.run(["adb", "-s", sys.argv[1], *args],
                               stdout=log, stderr=subprocess.STDOUT, timeout=5, check=True)
            except (OSError, subprocess.SubprocessError) as e:
                print(e, file=log, flush=True)
except OSError as e:
    print(e, file=sys.stderr)

# These are disposable SDK guests. Preserve Android's own ANR stacks when
# a system dialog obscures a test, without changing or dismissing that dialog.
try:
    with Path(sys.argv[2]).with_name("anr-failure.log").open("w") as log:
        subprocess.run(["adb", "-s", sys.argv[1], "shell", "cat /data/anr/*"],
                       stdout=log, stderr=subprocess.STDOUT, timeout=10)
except (OSError, subprocess.TimeoutExpired):
    pass
PY
  fi
  if [ -n "$wait_pid" ]; then
    kill "$wait_pid" >/dev/null 2>&1 || true
    wait "$wait_pid" 2>/dev/null || true
    wait_pid=
  fi
  cleanup
  if [ "$status" -eq 0 ]; then
    status=1
  fi
  exit "$status"
}

start_boot_waiter() {
  python3 - "$1" <<'PY' &
import os
import re
import signal
import subprocess
import sys
import time

serial = os.environ.get("ANDROID_SERIAL")
if not serial:
    raise SystemExit(2)
adb = ["adb", "-s", serial]
# On Android 7 and 8, both the Java pm client and the native cmd client have
# recorded Binder shutdown crashes (#43). dumpsys reads the same framework
# package state without starting the cmd client's Binder thread pool.
api = int(sys.argv[1])
if 24 <= api <= 27:
    package_query = ["shell", "dumpsys", "package", "android"]
elif api >= 28:
    package_query = ["shell", "cmd", "package", "list", "packages", "-f", "--user", "0", "android"]
else:
    package_query = ["shell", "pm", "path", "android"]


def framework_ready(output):
    lines = output.splitlines()
    if not 24 <= api <= 27:
        pattern = r"package:/.+=android" if api >= 28 else r"package:/.+"
        return any(re.fullmatch(pattern, line) for line in lines)

    # Ignore permissions, shared users and any disabled package record. Require
    # the path and user state in the same active package block, even on a retry.
    packages = framework = path = False
    for line in lines:
        if not line.strip():
            continue
        if not line.startswith(" "):
            packages = line == "Packages:"
            framework = path = False
        elif packages and not line.startswith("    "):
            framework = line.startswith("  Package [android] (")
            path = False
        elif framework:
            if re.fullmatch(r"    codePath=/\S+", line):
                path = True
            elif path and line.startswith("    User 0: "):
                return "installed=true" in line.split() and "hidden=false" in line.split()
    return False


active = None
spawning = False
pending_signal = None


def process_group_exists(process_group):
    try:
        os.killpg(process_group, 0)
    except ProcessLookupError:
        return False
    except PermissionError:
        return True
    return True


def wait_process_group_gone(process_group, timeout):
    deadline = time.monotonic() + timeout
    while process_group_exists(process_group):
        if time.monotonic() >= deadline:
            return False
        time.sleep(0.01)
    return True


def stop_active():
    global active
    process = active
    if process is None:
        return True
    process_group = process.pid
    try:
        os.killpg(process_group, signal.SIGTERM)
    except ProcessLookupError:
        pass
    try:
        process.communicate(timeout=2)
    except subprocess.TimeoutExpired:
        pass
    if process_group_exists(process_group):
        try:
            os.killpg(process_group, signal.SIGKILL)
        except ProcessLookupError:
            pass
    if process.poll() is None:
        try:
            process.communicate(timeout=2)
        except subprocess.TimeoutExpired:
            try:
                process.kill()
            except ProcessLookupError:
                pass
            try:
                process.communicate(timeout=2)
            except subprocess.TimeoutExpired:
                active = None
                return False
    group_gone = wait_process_group_gone(process_group, 2)
    active = None
    return group_gone


def stop_waiter(signum, _frame):
    global pending_signal
    if spawning and active is None:
        pending_signal = signum
        return
    if not stop_active():
        raise SystemExit(125)
    raise SystemExit(128 + signum)


for handled_signal in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
    signal.signal(handled_signal, stop_waiter)


def run_adb(arguments, capture):
    global active, pending_signal, spawning
    spawning = True
    try:
        process = subprocess.Popen(
            [*adb, *arguments],
            stdout=subprocess.PIPE if capture else subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            text=True,
            start_new_session=True,
        )
    except OSError:
        spawning = False
        if pending_signal is not None:
            signum = pending_signal
            pending_signal = None
            raise SystemExit(128 + signum)
        raise SystemExit(2)
    active = process
    spawning = False
    if pending_signal is not None:
        signum = pending_signal
        pending_signal = None
        stop_waiter(signum, None)
    try:
        stdout, _ = process.communicate(timeout=10)
    except subprocess.TimeoutExpired:
        if not stop_active():
            raise SystemExit(125)
        return None
    if process_group_exists(process.pid):
        if not stop_active():
            raise SystemExit(125)
        return None
    active = None
    return process.returncode, stdout


while True:
    # Reconnecting cannot rediscover a transport that ADB has forgotten after
    # a previous QEMU process exited. Connect the owned listener explicitly.
    if serial.startswith("127.0.0.1:"):
        run_adb(["connect", serial], False)
    result = run_adb(["exec-out", "getprop", "sys.boot_completed"], True)
    if result is not None and result[0] == 0:
        if result[1].strip("\r\n") == "1":
            framework = run_adb(package_query, True)
            if (
                framework is not None
                and framework[0] == 0
                and framework_ready(framework[1])
            ):
                time.sleep(5)
                raise SystemExit(0)
            if framework is None or framework[0] != 0:
                run_adb(["reconnect"], False)
    else:
        run_adb(["reconnect"], False)
    time.sleep(2)
PY
  wait_pid=$!
}

validate_emu_port() {
  case "$emu_port" in
    *[!0-9]*|'') print_error "! Invalid AVD console port '$emu_port'"; return 1 ;;
  esac
  if [ "$emu_port" -lt 5554 ] || [ "$emu_port" -gt 5584 ] || [ $((emu_port % 2)) -ne 0 ]; then
    print_error "! AVD console port must be even and in 5554..5584"
    return 1
  fi
}

# Bash 3.2 has no `wait -n` or `wait -p`; poll only the two child PIDs we own.
wait_emu() {
  start_boot_waiter "$api_major"
  local started now status
  started=$(python3 -c 'import time; print(int(time.monotonic()))')

  while kill -0 "$wait_pid" >/dev/null 2>&1; do
    if ! kill -0 "$emu_pid" >/dev/null 2>&1; then
      kill "$wait_pid" >/dev/null 2>&1 || true
      wait "$wait_pid" 2>/dev/null || true
      wait_pid=
      return 1
    fi
    now=$(python3 -c 'import time; print(int(time.monotonic()))')
    if [ $((now - started)) -ge "$boot_timeout" ]; then
      kill "$wait_pid" >/dev/null 2>&1 || true
      wait "$wait_pid" 2>/dev/null || true
      wait_pid=
      return 124
    fi
    sleep 1
  done

  set +e
  wait "$wait_pid"
  status=$?
  set -e
  wait_pid=
  return "$status"
}

dump_vars() {
  local val name
  for name in "$@" emu_args; do
    eval val=\$$name
    echo "$name=\"$val\";"
  done
}

resolve_vars() {
  set +x
  local arg_list="$1"
  local ver=$2
  local type=$3

  local api
  case $ver in
    TiramisuPrivacySandbox) api=33 ;;
    UpsideDownCakePrivacySandbox) api=34 ;;
    VanillaIceCream) api=35 ;;
    Baklava) api=36 ;;
    CinnamonBun) api=37 ;;
    *CANARY) api=10000 ;;
    *)
      if [[ $ver =~ ^[0-9]+([.][0-9]+)?$ ]]; then
        api=$ver
      else
        print_error "! Unknown system image version '$ver'"
        exit 1
      fi
      ;;
  esac

  local api_major=${api%%.*}
  if [ -z "$type" ]; then
    if [ "$api_major" -ge "$atd_min_api" ] && [ "$api_major" -le "$atd_max_api" ]; then
      type='aosp_atd'
    elif [ "$api_major" -gt "$atd_max_api" ]; then
      type='google_apis'
    else
      type='default'
    fi
  fi

  local memory
  if [ "$api_major" -lt "$huge_ram_min_api" ]; then
    memory=3072
  else
    memory=8192
  fi
  emu_args="$emu_args_base -memory $memory -partition-size 2048"

  local avd_pkg="system-images;android-$ver;$type;$arch"
  local sys_img_dir="$ANDROID_HOME/system-images/android-$ver/$type/$arch"
  local ramdisk="$sys_img_dir/ramdisk.img"

  dump_vars $arg_list
}

dl_emu() {
  local avd_pkg=$1
  yes | "$sdk" --licenses >/dev/null 2>&1
  "$sdk" --channel=3 platform-tools emulator "$avd_pkg"
}

setup_emu() {
  local avd_pkg=$1
  local ver=$2
  local installed_ramdisk=$3
  if [ -z "${AVD_TEST_SKIP_DOWNLOAD:-}" ]; then
    dl_emu "$avd_pkg"
  else
    [ -x "$emu" ] && [ -x "$avd" ] && [ -f "$installed_ramdisk" ] || {
      print_error "! Offline AVD inputs are incomplete for $avd_pkg"
      return 1
    }
  fi
  mkdir -p "$ANDROID_AVD_HOME" "$test_dir"
  if [ -e "$ANDROID_AVD_HOME/$avd_name.ini" ] || [ -d "$ANDROID_AVD_HOME/$avd_name.avd" ]; then
    print_error "! Refusing to replace existing AVD '$avd_name'"
    return 1
  fi
  owned_avd=1
  local profile=()
  if [ -n "${MAGISK_AVD_DEVICE:-}" ]; then
    profile=(--device "$MAGISK_AVD_DEVICE")
  fi
  echo no | "$avd" create avd -f -n "$avd_name" -k "$avd_pkg" "${profile[@]}"

  # avdmanager is outdated, it might not set the proper target.
  local ini="$ANDROID_AVD_HOME/$avd_name.ini"
  sed "s:^[[:space:]]*target[[:space:]]*=.*:target=android-$ver:g" "$ini" > "$ini.new"
  mv "$ini.new" "$ini"

  if [ "${AVD_API28_COMPOSER_FIXTURE:-0}" = 1 ]; then
    [ "$avd_pkg" = 'system-images;android-28;google_apis;x86_64' ] || {
      print_error "! Composer fixture requires the pinned API28 x86_64 image"
      return 1
    }
    vendor_fixture_dir=$(mktemp -d "$test_dir/.magisk-api28-vendor.XXXXXX")
    vendor_fixture_dir=$(cd "$vendor_fixture_dir" && pwd -P)
    vendor_fixture_record="${AVD_QUALIFICATION_DIR:-$test_dir}/api28-composer-fixture.json"
    python3 tools/avd_composer_fixture.py create \
      --input "${installed_ramdisk%/*}/vendor.img" \
      --output "$vendor_fixture_dir/vendor.img" --record "$vendor_fixture_record"
    # The QEMU drive layer resolves the AVD's vendor image independently of
    # the -vendor option. Bind the owned runtime path before the first boot.
    local vendor_runtime="$ANDROID_AVD_HOME/$avd_name.avd/vendor-qemu.img"
    [ ! -e "$vendor_runtime" ] && [ ! -L "$vendor_runtime" ] || return 1
    ln -s "$vendor_fixture_dir/vendor.img" "$vendor_runtime"
  fi
}

launch_emulator() {
  local image_args=$1
  if [ -n "${AVD_TEST_LOG:-}" ]; then
    rm -f "$kernel_log" "$logcat_log"
    "$emu" "@$avd_name" $emu_args "${log_args[@]}" -logcat-output "$logcat_log" \
      $image_args >"$kernel_log" 2>&1 &
  else
    "$emu" "@$avd_name" $emu_args $image_args >/dev/null 2>&1 &
  fi
  emu_pid=$!
  wait_emu || return $?
  prior_boot_id=$(python3 - "$avd_name" "$prior_boot_id" <<'PY'
import os
import subprocess
import sys
import uuid

expected, previous = sys.argv[1:]
adb = ["adb", "-s", os.environ["ANDROID_SERIAL"], "exec-out"]
def read(*args):
    return subprocess.check_output(adb + list(args), text=True, timeout=10).strip("\r\n")
name = read("getprop", "ro.boot.qemu.avd_name")
if not name:
    name = read("getprop", "ro.kernel.qemu.avd_name")
boot = read("cat", "/proc/sys/kernel/random/boot_id")
if name != expected or str(uuid.UUID(boot)) != boot or boot == previous:
    raise SystemExit("New boot identity does not match the owned AVD")
print(boot)
PY
  )
  if [ -n "$vendor_fixture_record" ]; then
    python3 tools/avd_composer_fixture.py verify-guest --record "$vendor_fixture_record" \
      --serial "$ANDROID_SERIAL" --boot-id "$prior_boot_id"
  fi
  if [ "${AVD_DISABLE_STORE_UPDATES:-0}" = 1 ]; then
    # Each variant wipes userdata, so restore this test setting on every boot.
    # Play Services updates kill dependent hidden-manager test processes.
    printf 'boot=%s\n' "$prior_boot_id" >> "$test_dir/store-updater-state.txt"
    adb shell pm disable-user --user 0 com.android.vending \
      >> "$test_dir/store-updater-state.txt"
    adb shell pm list packages -d --user 0 | tr -d '\r' | \
      grep -Fx 'package:com.android.vending' >> "$test_dir/store-updater-state.txt"
  fi
}

test_emu() {
  local variant=$1
  local image
  if [ "$variant" = debug ]; then
    image=$debug_image
  else
    image=$release_image
  fi

  # Each signer/variant gets clean userdata; reboot coverage happens inside the lane.
  launch_emulator "-wipe-data -ramdisk $image -feature -SystemAsRoot"
  capture_boot_graphics "$variant" setup
  run_setup "$variant"
  if [ -n "${AVD_QUALIFICATION_DIR:-}" ]; then
    python3 tools/device_qualification.py capture --serial "$ANDROID_SERIAL" \
      --apk "$MAGISK_OUT_DIR/app-$variant.apk" --phase setup \
      --output "$AVD_QUALIFICATION_DIR/$avd_name-$variant.json"
  fi
  if [ -n "${AVD_BOOT_FIXTURES:-}" ]; then
    python3 tools/boot_qualification.py --serial "$ANDROID_SERIAL" --ordinary-file \
      --apk "$MAGISK_OUT_DIR/app-$variant.apk" \
      --output "$test_dir/boot-fixtures-$variant.json"
  fi

  # Restart the owned process, preserving userdata and the patched boot image.
  assert_no_native_crashes
  stop_emulator preserve
  launch_emulator "-ramdisk $image -feature -SystemAsRoot"
  capture_boot_graphics "$variant" restarted
  run_tests
  if [ "${AVD_BOOT_FIXTURES:-0}" = 1 ]; then
    python3 tools/property_qualification.py --serial "$ANDROID_SERIAL" \
      --apk "$MAGISK_OUT_DIR/app-$variant.apk" \
      --output "$test_dir/property-fixtures-$variant.json"
    assert_no_native_crashes
  fi
  if [ -n "${AVD_QUALIFICATION_DIR:-}" ]; then
    python3 tools/device_qualification.py capture --serial "$ANDROID_SERIAL" \
      --apk "$MAGISK_OUT_DIR/app-$variant.apk" --phase accepted \
      --output "$AVD_QUALIFICATION_DIR/$avd_name-$variant.json"
  fi
  stop_emulator
}

# launch_emulator replaces the continuous log on every boot. Save comparable
# startup events for successful and failed API 29 boots before instrumentation.
capture_boot_graphics() {
  [ "${api_major:-}" = 29 ] && [ -n "${AVD_TEST_LOG:-}" ] &&
    [ -n "${AVD_QUALIFICATION_DIR:-}" ] || return 0
  python3 - "$logcat_log" "$AVD_QUALIFICATION_DIR" "$prior_boot_id" "$gpu_mode" "$1" "$2" <<'PYGRAPHICS'
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import uuid

source, directory, boot, renderer, variant, phase = sys.argv[1:]
if variant not in ("debug", "release") or phase not in ("setup", "restarted"):
    raise SystemExit("Invalid graphics capture phase")
header = re.compile(r"^\d\d-\d\d (\d\d:\d\d:\d\d\.\d{3})\s+(\d+)\s+\d+\s+[DIW] (\S+?)\s*: (.*)$")
library = re.compile(r"loaded /vendor/lib(?:64)?/egl/lib(EGL|GLESv1_CM|GLESv2)_(emulation|swiftshader)\.so$")


def read_events(stream):
    events = []
    first_connection = False
    for line in stream:
        match = header.match(line)
        if not match:
            continue
        at, pid, tag, message = match.groups()
        if tag == "Zygote" and message.startswith("...preloaded ") and " classes in " in message:
            event = "classes_loaded"
        elif tag == "libEGL" and message.startswith("Emulator has host GPU support,"):
            event = "egl_probe"
        elif tag == "init" and message.startswith(
                "processing action (boot) from (/vendor/etc/init/hw/init.ranchu.rc:"):
            event = "ranchu_boot"
        elif tag == "qemu-props" and message.startswith("connected to 'boot-properties'"):
            event = "properties_connected"
        elif tag == "SurfaceFlinger" and message == "SurfaceFlinger is starting":
            event = "display_start"
        elif tag == "HostConnection" and "New Host Connection established" in message and not first_connection:
            first_connection = True
            event = "first_host_connection"
        elif tag == "libEGL" and (driver := library.fullmatch(message)):
            event = "_".join(driver.groups())
        else:
            continue
        # Never copy full log lines, addresses or package names into the report.
        events.append([at, int(pid), event])
        if len(events) == 128:
            break
    return events


def preload_drivers(events):
    # A Zygote restart gets its own driver set. A later SurfaceFlinger or
    # application load must never supply a missing part of the preload.
    groups = {}
    for at, pid, event in events:
        if event == "classes_loaded":
            groups[pid] = {"pid": pid, "classes_loaded": at}
        elif pid in groups:
            if event == "egl_probe":
                groups[pid].setdefault("probe", at)
            elif event.startswith(("EGL_", "GLESv1_CM_", "GLESv2_")):
                kind, driver = event.rsplit("_", 1)
                groups[pid].setdefault(kind, driver)
    for group in groups.values():
        egl, gles = group.get("EGL"), group.get("GLESv2")
        group["egl_gles2_mismatch"] = (egl != gles) if egl and gles else None
    return list(groups.values())


def guest_events(serial):
    # launch_emulator verified this boot before capture. Check both sides of
    # the dump as the transport may be re-used for the next cold boot.
    def query(*args):
        return subprocess.check_output(["adb", "-s", serial, *args], text=True,
                                       errors="replace", stderr=subprocess.DEVNULL, timeout=5)

    def check_boot():
        if query("exec-out", "cat", "/proc/sys/kernel/random/boot_id").strip() != boot:
            raise SystemExit("Guest changed during graphics capture")

    try:
        check_boot()
        log = query("logcat", "-d", "-b", "all", "-v", "threadtime", "Zygote:I", "qemu-props:I",
                    "SurfaceFlinger:I", "HostConnection:D", "libEGL:D", "init:I", "*:S")
        check_boot()
    except (OSError, subprocess.SubprocessError):
        return []
    return read_events(log.splitlines())


with Path(source).open(errors="replace") as stream:
    events = read_events(stream)
origin = "emulator"
if not events:
    # The circular guest buffer can miss the earliest records. Never let
    # later guest messages replace or reorder even a partial emulator trace.
    serial = os.environ.get("ANDROID_SERIAL")
    events = guest_events(serial) if serial else []
    origin = "guest" if events else "unavailable"
markers = {"classes_loaded", "properties_connected", "display_start", "first_host_connection"}
missing = sorted(markers.difference(event[2] for event in events))
path = Path(directory) / f"graphics-{variant}-{phase}.log"
path.parent.mkdir(parents=True, exist_ok=True)
path.write_text(json.dumps(dict(boot=str(uuid.UUID(boot)), renderer=renderer, events=events,
                                preload_drivers=preload_drivers(events),
                                source=origin, missing_markers=missing,
                                partial=origin != "emulator" or bool(missing) or len(events) == 128,
                                limit_reached=len(events) == 128), indent=2) + "\n")
PYGRAPHICS
}

capture_stock_controls() {
  local count=${AVD_STOCK_BOOT_COUNT:-0} index=1 directory="$test_dir/stock-controls"
  case "$count" in 0) return ;; [1-8]) ;; *) return 1 ;; esac
  mkdir -p "$directory"
  local stock_uid restore_adb
  stock_uid=$(adb exec-out id -u) || return 1
  stock_uid=$(printf '%s' "$stock_uid" | tr -d '\r')
  case "$stock_uid" in
    0) restore_adb=root ;;
    2000) restore_adb=unroot ;;
    *) print_error "! Unexpected stock ADB identity: $stock_uid"; return 1 ;;
  esac
  printf '{"schema":1,"initial_uid":%s,"restore_action":"%s"}\n' \
    "$stock_uid" "$restore_adb" > "$directory/adb-identity.json"
  python3 - "$1" > "$directory/ramdisk.sha256" <<'PYHASH'
import hashlib
from pathlib import Path
import sys
print(hashlib.sha256(Path(sys.argv[1]).read_bytes()).hexdigest())
PYHASH
  if [ "${AVD_STOCK_PROVISIONING_BARRIER:-0}" = 1 ]; then
    # Android 6 delays this PackageManager write for ten seconds. Boot completion
    # alone does not prove SdkSetup's disabled component survived to disk.
    python3 tools/adb_root.py --serial "$ANDROID_SERIAL" root > "$directory/provisioning-adb.txt"
    python3 - "$ANDROID_SERIAL" "$directory/provisioning.json" <<'PYPROVISION'
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import time
import xml.etree.ElementTree as ET

command = ["adb", "-s", sys.argv[1], "exec-out", "cat",
           "/data/system/users/0/package-restrictions.xml"]
started = time.monotonic()
while time.monotonic() - started < 45:
    try:
        result = subprocess.run(command, capture_output=True, timeout=5)
        if result.returncode == 0:
            document = ET.fromstring(result.stdout)
            package = next((p for p in document.findall("pkg")
                            if p.get("name") == "com.android.sdksetup"), None)
            if package is not None and any(
                    item.get("name") == "com.android.sdksetup.DefaultActivity"
                    for item in package.findall("disabled-components/item")):
                Path(sys.argv[2]).write_text(json.dumps({
                    "schema": 1, "sdk_setup_disabled_on_disk": True,
                    "package_restrictions_sha256": hashlib.sha256(result.stdout).hexdigest(),
                    "wait_seconds": round(time.monotonic() - started, 3),
                }, indent=2) + "\n")
                break
    except (subprocess.TimeoutExpired, ET.ParseError):
        pass
    time.sleep(0.2)
else:
    raise SystemExit("SDK setup state was not persisted before stock shutdown")
PYPROVISION
    if [ "$stock_uid" != 0 ]; then
      python3 tools/adb_root.py --serial "$ANDROID_SERIAL" unroot >> "$directory/provisioning-adb.txt"
    fi
  fi
  while [ "$index" -le "$count" ]; do
    adb shell getprop > "$directory/boot-$index.properties"
    adb shell cat /proc/sys/kernel/random/boot_id > "$directory/boot-$index.id"
    if [ "${AVD_STOCK_AM_ITERATIONS:-0}" != 0 ]; then
      # Compare ART command startup/shutdown before installing any Magisk code.
      python3 tools/adb_root.py --serial "$ANDROID_SERIAL" root > "$directory/boot-$index-am-root.txt"
      python3 - "$ANDROID_SERIAL" "$AVD_STOCK_AM_ITERATIONS" \
        "$directory/boot-$index-am.json" <<'PYAM'
import json
from pathlib import Path
import subprocess
import sys

serial, raw_count, output = sys.argv[1:]
count = int(raw_count)
if not 1 <= count <= 100:
    raise SystemExit("Invalid stock AM control count")
command = ["adb", "-s", serial, "shell",
           "CLASSPATH=/system/framework/am.jar /system/bin/app_process "
           "/system/bin com.android.commands.am.Am help"]
results = []
try:
    for index in range(count):
        result = subprocess.run(command, capture_output=True, text=True, timeout=30)
        results.append({"iteration": index + 1, "exit_code": result.returncode,
                        "stderr": result.stderr[-4096:]})
        if result.returncode:
            raise SystemExit("Stock app_process control failed")
finally:
    Path(output).write_text(json.dumps(results, indent=2) + "\n")
PYAM
      adb logcat -d -b crash -v threadtime > "$directory/boot-$index-am.crash"
      assert_no_native_crashes
      python3 tools/adb_root.py --serial "$ANDROID_SERIAL" "$restore_adb" >> "$directory/boot-$index-am-root.txt"
    fi
    adb logcat -d -b all -v threadtime > "$directory/boot-$index.log"
    adb logcat -d -b crash -v threadtime > "$directory/boot-$index.crash"
    if [ -n "$vendor_fixture_record" ]; then
      assert_no_native_crashes
    fi
    if [ "${AVD_STOCK_FRAMEWORK_RESTART:-0}" = 1 ]; then
      # Exercise the stock graphics service across a framework restart, too.
      # Retain the preceding untouched cold-boot logs separately. No Magisk
      # payload or patched image has been installed at this point.
      python3 tools/adb_root.py --serial "$ANDROID_SERIAL" root > "$directory/boot-$index-framework.txt"
      adb shell setprop sys.boot_completed 0
      adb shell stop
      # Android 10 can retain both the old composer client and stale Binder
      # services after init reports that the framework has stopped.
      python3 - "$ANDROID_SERIAL" "$api_major" "$prior_boot_id" "$directory/boot-$index.log" \
        "${AVD_TEST_LOG:+$logcat_log}" <<'PYSTOP'
from pathlib import Path
import re
import subprocess
import sys
import time


def graphics_events(log):
    return re.findall(r"^((?:\d{4}-)?\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}(?:\d{3})?)"
                      r"\s+(\d+)\s+(\d+) ([DIW] \w+)\s*: (.*)$",
                      log, re.M)


def registration(tag, message):
    return tag == "I ServiceManagement" and message.startswith(
        "Registered android.hardware.graphics.composer@2.1::IComposer/default ")


def display_owners(events):
    # Registration can rotate out on the first boot. EmuHWC2 is emitted
    # by the same HAL. Require one owner in the pre-stop capture.
    sf, hal = [], set()
    for event in events:
        stamp, pid, tid, tag, message = event
        if tag == "I SurfaceFlinger" and message.startswith("Boot is finished ("):
            sf.append(event)
        if (registration(tag, message)
                or tag == "W EmuHWC2" and message.startswith("No layers, exit,")):
            hal.add(pid)
    return sf, hal


def startup(events):
    return [e for e in events if e[3:] == ("I SurfaceFlinger", "SurfaceFlinger is starting")]


def completed_display(cold, cold_log, hal):
    # Android 10 SurfaceFlinger::bootFinished emits event 60110 after requesting
    # boot animation exit. The events buffer can outlive the normal log line.
    finished = [e for e in cold if e[3] == "I sf_stop_bootanim"]
    starts = startup(cold)
    registrations = [e for e in cold if registration(e[3], e[4])]
    if len(finished) != 1 or len(starts) != 1 or len(registrations) != 1:
        raise SystemExit("Missing or repeated stock display events")
    start, done, registered = starts[0], finished[0], registrations[0]
    if (not re.fullmatch(r"[1-9][0-9]*", done[4]) or start[1] != start[2] or
            start[1] != done[1] or done[1] in hal or registered[1] != registered[2] or
            max(start[0], registered[0]) >= done[0]):
        raise SystemExit("Unmatched stock display events")
    properties = cold_log.with_suffix(".properties").read_text(errors="replace").splitlines()
    for key, value in (("ro.build.version.sdk", "29"), ("sys.boot_completed", "1"),
                       ("init.svc.surfaceflinger", "running"), ("service.bootanim.exit", "1"),
                       ("init.svc.bootanim", "stopped")):
        prefix = f"[{key}]: "
        if [line for line in properties if line.startswith(prefix)] != [f"{prefix}[{value}]"]:
            raise SystemExit(f"Unconfirmed stock display state for {key}")
    return done[1], registered[1]


def graphics_identity(cold_log, continuous, boot):
    cold = graphics_events(cold_log.read_text(errors="replace"))
    sf, hal = display_owners(cold)
    if continuous and ((len(sf) == 1 and not hal) or (not sf and len(hal) == 1)):
        # launch_emulator starts a fresh stream per boot. Match the complete
        # event retained by both sources before recovering the missing one.
        if cold_log.with_suffix(".id").read_text().strip() != boot:
            raise SystemExit("Stock boot changed before composer capture")
        stream = Path(continuous).read_text(errors="replace")
        if not sf and not stream:
            display, composer = completed_display(cold, cold_log, hal)
            print(f"Stock boot {boot} matched SurfaceFlinger {display} to composer {composer} "
                  "through sf_stop_bootanim and completed boot state")
            return display, composer
        events = graphics_events(stream)
        recorded, owners = display_owners(events)
        registrations = [event for event in events if registration(event[3], event[4])]
        if (len(recorded) != 1 or len(owners) != 1 or recorded[0][1] in owners or len(registrations) != 1 or
                registrations[0][0] >= recorded[0][0] or registrations[0][1] != registrations[0][2]):
            raise SystemExit("Unmatched stock composer registration")
        if sf:
            if recorded != sf:
                raise SystemExit("Unmatched SurfaceFlinger boot completion")
        else:
            starts = startup(cold)
            if (owners != hal or registrations != [e for e in cold if registration(e[3], e[4])] or
                    len(starts) != 1 or starts != startup(events) or starts[0][1] != recorded[0][1] or
                    starts[0][0] >= recorded[0][0]):
                raise SystemExit("Unmatched SurfaceFlinger startup")
        sf, hal = recorded, owners
        print(f"Stock boot {boot} matched SurfaceFlinger {sf[0][1]} at {sf[0][0]} "
              f"to composer {registrations[0][1]} at {registrations[0][0]} in the emulator log")
    if len(sf) != 1 or len(hal) != 1 or sf[0][1] in hal:
        raise SystemExit("Cannot identify the stock SurfaceFlinger and composer")
    return sf[0][1], hal.pop()


def client_removed(log, sf, hal):
    # Logcat can interleave kernel and userspace messages out of order.
    # Keep each producer's order and compare their original timestamps.
    request = signal = destroy = removed = None
    display_starts = []
    worker = None
    for stamp, pid, tid, tag, message in graphics_events(log):
        if tag == "I init" and message.startswith("Received control message 'stop' for 'surfaceflinger' "):
            if request or signal:
                raise SystemExit("Repeated stock SurfaceFlinger stop")
            request = stamp
        elif tag == "I init" and message.startswith("Sending signal 9 to service 'surfaceflinger' "):
            expected = f"Sending signal 9 to service 'surfaceflinger' (pid {sf}) process group..."
            if signal or message != expected:
                raise SystemExit("Unexpected stock SurfaceFlinger stop")
            signal = stamp
        elif tag == "D ComposerHal" and message in ("destroying composer client", "removed composer client"):
            if removed or pid != hal:
                raise SystemExit("Unexpected stock composer teardown")
            if message == "destroying composer client" and worker is None:
                destroy = stamp
                worker = tid
            elif message == "removed composer client" and worker == tid:
                removed = stamp
            else:
                raise SystemExit("Ambiguous stock composer teardown")
        elif tag == "I SurfaceFlinger" and message == "SurfaceFlinger is starting":
            display_starts.append(stamp)
    if request and any(start >= request for start in display_starts):
        raise SystemExit("SurfaceFlinger restarted during stock teardown")
    if not all((request, signal, destroy, removed)):
        return False
    if not request <= signal < destroy <= removed:
        raise SystemExit("Stock composer lifetime does not match the requested stop")
    return True


def framework_removed(log):
    # Restarting while the old activity service is still registered can
    # strand the new system_server with a dead Binder. Require the same
    # ServiceManager that retired SurfaceFlinger to release the core services.
    required = {"activity", "activity_task", "package", "display", "window",
                "power", "permission", "input", "SurfaceFlinger"}
    stops, deaths = {}, {}
    owner = None
    for stamp, pid, tid, tag, message in graphics_events(log):
        if tag == "I init":
            control = re.match(r"Received control message '(stop|start)' for '(zygote|surfaceflinger)' ", message)
            if not control:
                continue
            action, service = control.groups()
            if service in stops:
                raise SystemExit("Repeated stock framework stop or premature restart")
            if action == "stop":
                stops[service] = stamp
        elif tag == "I ServiceManager":
            match = re.fullmatch(r"service '([^']+)' died", message)
            if not match or match[1] not in required:
                continue
            if pid != tid or (owner is not None and owner != pid) or match[1] in deaths:
                raise SystemExit("Ambiguous stock framework service removal")
            owner = pid
            deaths[match[1]] = stamp
    if len(stops) != 2 or deaths.keys() != required:
        return False
    if (stops["zygote"] > min(deaths.values()) or
            stops["surfaceflinger"] > deaths["SurfaceFlinger"]):
        raise SystemExit("Stale stock framework service removal")
    return True


serial, api, boot, cold_log, continuous = sys.argv[1:]
adb = ["adb", "-s", serial]
deadline = time.monotonic() + 30
graphics = graphics_identity(Path(cold_log), continuous, boot) if api == "29" else None


def probe(*args):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise SystemExit("Stock framework stop deadline exceeded")
    return subprocess.run([*adb, *args], capture_output=True, text=True,
                          errors="replace", timeout=min(5, remaining))


while time.monotonic() < deadline:
    result = probe("shell", "getprop init.svc.zygote; getprop init.svc.zygote_secondary; "
                   "getprop init.svc.surfaceflinger; getprop init.svc.netd")
    states = result.stdout.replace("\r", "").splitlines()
    if result.returncode == 0 and len(states) == 4 and states[0] == "stopped" \
            and all(state in ("", "stopped") for state in states[1:]):
        if not graphics:
            break
        log = probe("logcat", "-d", "-b", "all", "-v", "threadtime", "-v", "year", "-v", "usec",
                    "init:I", "SurfaceFlinger:I", "ComposerHal:D", "ServiceManager:I", "*:S")
        if log.returncode == 0 and client_removed(log.stdout, *graphics) and framework_removed(log.stdout):
            current = probe("shell", "cat", "/proc/sys/kernel/random/boot_id")
            if current.returncode or current.stdout.strip() != boot:
                raise SystemExit("Stock boot changed during composer teardown")
            break
    time.sleep(min(0.2, max(0, deadline - time.monotonic())))
else:
    raise SystemExit("Stock framework services, Binder registrations or composer client did not stop")
PYSTOP
      adb shell start
      wait_emu
      adb shell am start -W -a android.settings.DISPLAY_SETTINGS \
        >> "$directory/boot-$index-framework.txt"
      sleep 3
      adb shell input keyevent KEYCODE_HOME
      adb shell dumpsys display > "$directory/boot-$index-display.txt"
      adb logcat -d -b all -v threadtime > "$directory/boot-$index-framework.log"
      adb logcat -d -b crash -v threadtime > "$directory/boot-$index-framework.crash"
      if [ -n "$vendor_fixture_record" ]; then
        assert_no_native_crashes
      fi
      # Some legacy SDK images start with root adbd. Restore that observed
      # identity instead of claiming they can become an ordinary shell.
      python3 tools/adb_root.py --serial "$ANDROID_SERIAL" "$restore_adb" >> "$directory/boot-$index-framework.txt"
    fi
    if [ "$index" -lt "$count" ]; then
      stop_emulator preserve
      launch_emulator ""
    fi
    index=$((index + 1))
  done
}

test_main() {
  local ver api_major avd_pkg ramdisk
  eval "$(resolve_vars 'ver api_major avd_pkg ramdisk' "$1" "${2:-}")"

  validate_emu_port
  emu_args="$emu_args -port $emu_port"
  export ANDROID_SERIAL="127.0.0.1:$((emu_port + 1))"
  setup_emu "$avd_pkg" "$ver" "$ramdisk"
  adb start-server >/dev/null

  print_title "* Launching $avd_pkg"
  launch_emulator ""
  capture_stock_controls "$ramdisk"

  # The emulator resolves modem profiles beside the selected ramdisk.
  # Preserve that SDK layout without writing into the shared system image.
  image_dir=$(mktemp -d "$test_dir/.magisk-ramdisk.XXXXXX")
  debug_image="$image_dir/magisk_debug.img"
  release_image="$image_dir/magisk_release.img"
  if [ -d "${ramdisk%/*}/data" ]; then
    ln -s "$(cd "${ramdisk%/*}/data" && pwd -P)" "$image_dir/data"
  fi

  local build=(./build.py)
  if [ -n "${MAGISK_BUILD_CONFIG:-}" ]; then
    build+=( -c "$MAGISK_BUILD_CONFIG" )
  fi
  if [ -z "${AVD_TEST_SKIP_DEBUG:-}" ]; then
    "${build[@]}" -v avd_patch "$ramdisk" "$debug_image"
  fi
  if [ -z "${AVD_TEST_SKIP_RELEASE:-}" ]; then
    "${build[@]}" -vr avd_patch "$ramdisk" "$release_image"
  fi
  stop_emulator

  if [ -z "${AVD_TEST_SKIP_DEBUG:-}" ]; then
    print_title "* Testing $avd_pkg (debug)"
    test_emu debug
  fi
  if [ -z "${AVD_TEST_SKIP_RELEASE:-}" ]; then
    print_title "* Testing $avd_pkg (release)"
    test_emu release
  fi
  cleanup
}

run_main() {
  local ver avd_pkg ramdisk
  eval "$(resolve_vars 'ver avd_pkg ramdisk' "$1" "${2:-}")"
  validate_emu_port
  emu_args="$emu_args -port $emu_port"
  export ANDROID_SERIAL="127.0.0.1:$((emu_port + 1))"
  setup_emu "$avd_pkg" "$ver" "$ramdisk"
  print_title "* Launching $avd_pkg"
  "$emu" "@$avd_name" $emu_args
  cleanup
}

dl_main() {
  local avd_pkg
  eval "$(resolve_vars 'avd_pkg' "$1" "${2:-}")"
  print_title "* Downloading $avd_pkg"
  dl_emu "$avd_pkg"
}

case "${1:-}" in
  recovery-test)
    # Dedicated 7.6 GB network fixture, 19.2 GB inflated. Leave the regular
    # instrumentation budget and every other app-test case unchanged.
    : "${ANDROID_SERIAL:?Select a disposable guest by serial}"
    instrument_timeout="${AVD_RECOVERY_TIMEOUT:-1800}"
    run_instrumentation '.FirmwareArchiveTest#testRecoveryGptProcessor' \
      "$MAGISK_TEST_PACKAGE/com.topjohnwu.magisk.test.AppTestRunner"
    assert_no_native_crashes
    ;;
  app-test)
    # Keep the selected installation intact. Reinstalling another signer here
    # can leave a broadcast pending for the removed UID on Android 15.
    : "${ANDROID_SERIAL:?Select a disposable guest by serial}"
    runner="$MAGISK_TEST_PACKAGE/com.topjohnwu.magisk.test.AppTestRunner"
    run_instrumentation '.FirmwareInputTest' "$runner"
    for method in testFactoryZipExtraction testOtaZipExtraction testTarProcessor; do
      run_instrumentation ".FirmwareArchiveTest#$method" "$runner"
    done
    assert_no_native_crashes
    ;;
  test)
    shift
    trap test_error EXIT
    set -x
    test_main "$@"
    ;;
  run)
    shift
    trap cleanup EXIT
    run_main "$@"
    ;;
  dl)
    shift
    dl_main "$@"
    ;;
  *)
    print_error "Unknown argument '${1:-}'"
    exit 1
    ;;
esac

trap - EXIT
