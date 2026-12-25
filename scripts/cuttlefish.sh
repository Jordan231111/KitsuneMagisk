#!/usr/bin/env bash

set -xe
. scripts/test_common.sh

cvd_args=(--daemon=true -enable_sandbox=false -memory_mb=8192 -report_anonymous_usage_stats=n "-cpus=$core_count")
# Guest software rendering can block the UI during headless Compose tests.
cvd_args+=(-gpu_mode=gfxstream_guest_angle_host_swiftshader)
cvd_group="kitsune_$$_$RANDOM"
cvd_build=16644040
cvd_device=aosp_cf_x86_64_only_phone
cvd_host_sha=ec02c8e23985b37d9769732bf8bed992f10d851f40f7a835cf97128888900ecc
cvd_image_sha=eccdb248e171af6cb98711a6f2fbd5e5017e9c3a6e82337580181bbd4bb2c41b
cvd_base_sha=16d426cf1e070a08129e20f5d14a79105843e0c854c5e9926b30770835a0f945

cleanup() {
  print_error "! An error occurred"
  run_cvd bugreport "--output=$PWD/cvd-host-bugreport.zip" || true
  run_cvd rm || true
  rm -f magisk_patched.img*
}

run_cvd() {
  ANDROID_HOST_OUT="$CF_HOME" ANDROID_PRODUCT_OUT="$CF_HOME" \
    timeout "$boot_timeout" cvd "--group_name=$cvd_group" "$@" </dev/null
}

list_adb_serials() {
  python3 - <<'PY'
import os
import subprocess

environment = os.environ.copy()
environment.pop("ANDROID_SERIAL", None)
try:
    timeout = float(environment.get("CVD_ADB_COMMAND_TIMEOUT", "10"))
except ValueError:
    raise SystemExit(2)
if timeout <= 0:
    raise SystemExit(2)
try:
    result = subprocess.run(
        ["adb", "devices"],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.DEVNULL,
        text=True,
        timeout=timeout,
        env=environment,
    )
except subprocess.TimeoutExpired:
    raise SystemExit(124)
if result.returncode != 0:
    raise SystemExit(result.returncode)
for line in result.stdout.splitlines()[1:]:
    fields = line.split()
    if len(fields) >= 2 and fields[1] == "device":
        print(fields[0])
PY
}

pin_new_adb_serial() {
  local baseline=$1 serial state
  serial=$(python3 - "$boot_timeout" "$baseline" <<'PY'
import os
import subprocess
import sys
import time

timeout = int(sys.argv[1])
baseline = set(sys.argv[2].splitlines())
environment = os.environ.copy()
environment.pop("ANDROID_SERIAL", None)
deadline = time.monotonic() + timeout
try:
    command_timeout = float(environment.get("CVD_ADB_COMMAND_TIMEOUT", "10"))
except ValueError:
    raise SystemExit(2)
if command_timeout <= 0:
    raise SystemExit(2)


def run_adb(arguments):
    try:
        return subprocess.run(
            ["adb", *arguments],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            text=True,
            timeout=min(command_timeout, max(0.1, deadline - time.monotonic())),
            env=environment,
        )
    except subprocess.TimeoutExpired:
        return None


while time.monotonic() < deadline:
    result = run_adb(["devices"])
    if result is None or result.returncode != 0:
        time.sleep(1)
        continue
    online = []
    for line in result.stdout.splitlines()[1:]:
        fields = line.split()
        if len(fields) >= 2 and fields[1] == "device" and fields[0] not in baseline:
            online.append(fields[0])
    if len(online) > 1:
        print("multiple new online ADB transports appeared", file=sys.stderr)
        raise SystemExit(3)
    if len(online) == 1:
        serial = online[0]
        hardware_result = run_adb(["-s", serial, "shell", "getprop", "ro.hardware"])
        product_result = run_adb(
            ["-s", serial, "shell", "getprop", "ro.product.name"]
        )
        if (
            hardware_result is None
            or product_result is None
            or hardware_result.returncode != 0
            or product_result.returncode != 0
        ):
            time.sleep(1)
            continue
        hardware = hardware_result.stdout.strip().lower()
        product = product_result.stdout.strip().lower()
        if not hardware or not product:
            time.sleep(1)
            continue
        if not (
            ("cutf" in hardware or "vsoc" in hardware)
            and ("_cf_" in product or product.startswith("aosp_cf"))
        ):
            print(
                f"new ADB transport {serial} is not Cuttlefish: "
                f"hardware={hardware!r}, product={product!r}",
                file=sys.stderr,
            )
            raise SystemExit(4)
        print(serial)
        raise SystemExit(0)
    time.sleep(1)
print("no new Cuttlefish ADB transport appeared", file=sys.stderr)
raise SystemExit(124)
PY
  ) || {
    print_error "! Cuttlefish ADB target did not appear safely"
    return 1
  }
  case "$serial" in
    ""|unknown|offline|*[![:alnum:].:_-]*)
      print_error "! Invalid Cuttlefish ADB serial '$serial'"
      return 1
      ;;
  esac
  state=$(adb -s "$serial" get-state 2>/dev/null) || {
    print_error "! Cannot validate Cuttlefish ADB serial '$serial'"
    return 1
  }
  if [ "$state" != device ]; then
    print_error "! Cannot validate Cuttlefish ADB serial '$serial'"
    return 1
  fi
  export ANDROID_SERIAL="$serial"
}

setup_env() {
  local package=cuttlefish-base_1.2.0_amd64.deb
  local url="https://github.com/topjohnwu/magisk-files/releases/download/files/$package"
  curl -fLsS --retry 3 "$url" -o "$package"
  printf '%s  %s\n' "$cvd_base_sha" "$package" | sha256sum -c - || return 1
  sudo apt-get update
  sudo apt-get install -y "./$package"
  [[ $(dpkg-query -W -f='${Version}' cuttlefish-base) == 1.2.0 ]]
  if [[ -n "${AVD_QUALIFICATION_DIR:-}" ]]; then
    mkdir -p "$AVD_QUALIFICATION_DIR"
    printf 'version=1.2.0\nurl=%s\nsha256=%s\n' "$url" "$cvd_base_sha" > "$AVD_QUALIFICATION_DIR/cuttlefish-base.txt"
  fi
  rm -f "$package"
  sudo usermod -aG kvm,cvdnetwork,render "$USER"
  yes | "$sdk" --licenses > /dev/null
  "$sdk" --channel=3 platform-tools
  adb kill-server
  adb start-server
}

download_cf() (
  local ref=${1:-$cvd_build} device=${2:-$cvd_device}
  local target="${device}-userdebug" build_id="$ref"
  if [[ ! $ref =~ ^[0-9]+$ ]]; then
    # Explicit branches remain available for exploratory runs.
    build_id=$(curl -fLsS "https://ci.android.com/builds/branches/$ref/status.json" |
      jq -er --arg target "$target" '.targets[] | select(.name == $target) | .last_known_good_build')
  fi
  [[ $build_id =~ ^[0-9]+$ ]]
  if [[ $build_id == "$cvd_build" && $device != "$cvd_device" ]]; then
    print_error "! No qualified archive digests for $device at $build_id"
    return 1
  fi
  local base="https://ci.android.com/builds/submitted/$build_id/$target/latest/raw"
  local image_url="$base/$device-img-$build_id.zip" host_url="$base/cvd-host_package.tar.gz"
  local downloads
  downloads=$(mktemp -d)
  trap 'rm -rf -- "$downloads"' EXIT
  print_title "* Download $target ($build_id) images"
  curl -fLsS --retry 3 "$image_url" -o "$downloads/aosp_cf_phone-img.zip"
  curl -fLsS --retry 3 "$host_url" -o "$downloads/cvd-host_package.tar.gz"
  if [[ $build_id == "$cvd_build" ]]; then
    printf '%s  %s\n' "$cvd_host_sha" "$downloads/cvd-host_package.tar.gz" \
      "$cvd_image_sha" "$downloads/aosp_cf_phone-img.zip" | sha256sum -c - || return 1
  fi
  if [[ -n "${AVD_QUALIFICATION_DIR:-}" ]]; then
    mkdir -p "$AVD_QUALIFICATION_DIR"
    {
      printf 'target=%s\nbuild_id=%s\nhost_url=%s\nimage_url=%s\n' "$target" "$build_id" "$host_url" "$image_url"
      (cd "$downloads" && sha256sum cvd-host_package.tar.gz aosp_cf_phone-img.zip)
    } > "$AVD_QUALIFICATION_DIR/cuttlefish-archives.txt"
  fi
  python3 - "$CF_HOME" "$downloads" <<'PY'
import subprocess
import sys
import tempfile
from pathlib import Path

destination = Path(sys.argv[1]).absolute()
downloads = Path(sys.argv[2]).absolute()
if destination.is_symlink() or (destination.exists() and
        (not destination.is_dir() or any(destination.iterdir()))):
    raise SystemExit(f"Cuttlefish destination must be a new or empty directory: {destination}")
destination.parent.mkdir(parents=True, exist_ok=True)
with tempfile.TemporaryDirectory(prefix=".cvd-extract-", dir=destination.parent) as stage:
    contents = Path(stage) / "images"
    contents.mkdir()
    subprocess.run(["tar", "-xf", downloads / "cvd-host_package.tar.gz", "-C", contents], check=True)
    subprocess.run(["unzip", "-q", downloads / "aosp_cf_phone-img.zip", "-d", contents], check=True)
    # A concurrent populated destination also makes this atomic directory rename fail.
    contents.rename(destination)
PY
)

test_cf() {
  local variant=$1

  run_cvd stop

  print_title "* Testing $variant builds"
  run_cvd start "${cvd_args[@]}" "-init_boot_image=$PWD/magisk_patched.img" -resume=false
  adb wait-for-device
  run_setup $variant
  am_instrument '.Environment#testDirectInstallCuttlefish' \
    "$MAGISK_TEST_PACKAGE/com.topjohnwu.magisk.test.AppTestRunner"
  if [ -n "${AVD_QUALIFICATION_DIR:-}" ]; then
    python3 tools/device_qualification.py capture --serial "$ANDROID_SERIAL" \
      --apk "$MAGISK_OUT_DIR/app-$variant.apk" --phase setup \
      --output "$AVD_QUALIFICATION_DIR/cuttlefish-$variant.json"
  fi

  adb shell sync
  assert_no_native_crashes
  run_cvd stop

  run_cvd start "${cvd_args[@]}" "-init_boot_image=$PWD/magisk_patched.img"
  adb wait-for-device
  run_tests
  if [ -n "${AVD_QUALIFICATION_DIR:-}" ]; then
    python3 tools/device_qualification.py capture --serial "$ANDROID_SERIAL" \
      --apk "$MAGISK_OUT_DIR/app-$variant.apk" --phase accepted \
      --output "$AVD_QUALIFICATION_DIR/cuttlefish-$variant.json"
  fi

  # The ordinary hosts module takes precedence after boot. Isolate the
  # global reader in a fresh boot before this disposable guest is reset.
  local runner="$MAGISK_TEST_PACKAGE/com.topjohnwu.magisk.test.AppTestRunner"
  local before after
  before=$(adb exec-out cat /proc/sys/kernel/random/boot_id)
  am_instrument '.Environment#prepareGlobalEarlyReader' "$runner"
  adb shell sync
  run_cvd stop
  run_cvd start "${cvd_args[@]}" "-init_boot_image=$PWD/magisk_patched.img"
  adb wait-for-device
  after=$(adb exec-out cat /proc/sys/kernel/random/boot_id)
  [[ -n "$before" && -n "$after" && "$before" != "$after" ]]
  assert_no_native_crashes --capture-boot
  am_instrument '.Environment#testGlobalEarlyApplicationRead' "$runner"
  assert_no_native_crashes
}

test_main() {
  local preexisting_serials
  preexisting_serials=$(list_adb_serials)

  # Launch stock cuttlefish
  run_cvd create "--host_path=$CF_HOME" "--product_path=$CF_HOME" "${cvd_args[@]}" -resume=false
  pin_new_adb_serial "$preexisting_serials"

  # Patch and test debug build
  ./build.py -v avd_patch "$CF_HOME/init_boot.img" magisk_patched.img
  test_cf debug

  # Patch and test release build
  ./build.py -vr avd_patch "$CF_HOME/init_boot.img" magisk_patched.img
  test_cf release

  # Cleanup
  run_cvd rm
  rm -f magisk_patched.img*
}

if [[ -z "${CF_HOME:-}" ]]; then
  print_error "! Environment variable CF_HOME is required"
  exit 1
fi

case "$1" in
  setup )
    setup_env
    ;;
  download )
    download_cf "${2:-}" "${3:-}"
    ;;
  test )
    trap cleanup EXIT
    test_main
    trap - EXIT
    ;;
  * )
    exit 1
    ;;
esac
