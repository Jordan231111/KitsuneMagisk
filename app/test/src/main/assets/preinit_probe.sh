#!/system/bin/sh
# Run the packaged snapshot writer in a private fixture, under Android mksh.
set -eu
ROOT=$1
BB=$2
export ROOT BB
export PATH="$ROOT/bin:$PATH"
MAGISKTMP=$ROOT/runtime
MAGISKBIN=$ROOT/adb/magisk
export MAGISKTMP
ui_print() { printf '%s\n' "$*"; }
. "$ROOT/functions.sh"

mkdir -p "$ROOT/bin" "$ROOT/adb/modules/demo" "$ROOT/storage" "$MAGISKTMP/.magisk"
ln -s "$BB" "$ROOT/bin/stat"
ln -s "$BB" "$ROOT/bin/sha256sum"
command -v flock >/dev/null || ln -s "$BB" "$ROOT/bin/flock"
ln -s "$ROOT/storage" "$MAGISKTMP/.magisk/preinit"
printf '2\n' > "$MAGISKTMP/.magisk/early-mount-api"
printf '# harmless policy fixture\n' > "$ROOT/adb/modules/demo/sepolicy.rule"
state=$ROOT/storage/kitsune-v2

# Exercise the manager's startup scan on a lock-only snapshot from #115.
mkdir "$state"
: > "$state/lock"
run_migrations --scan
test -L "$state/current"
test ! -e "$state/disabled"
grep -qF '# harmless policy fixture' "$state/current/sepolicy.rule"
(cd "$state/current" && sha256sum -c manifest)
first=$(readlink "$state/current")
test -s "$ROOT/storage/sepolicy.rule"

# In Safe Mode the old policy is inhibited and the module is disabled.
touch "$state/disabled" "$ROOT/adb/modules/demo/disable"
run_migrations --scan
test ! -s "$state/current/sepolicy.rule"
test -f "$ROOT/adb/modules/demo/disable"
test ! -e "$state/disabled"
test "$(readlink "$state/previous")" = "$first"
first=$(readlink "$state/current")

# A failed refresh after explicit re-enablement preserves the recovery point.
rm "$ROOT/adb/modules/demo/disable"
if (cp() { return 1; }; mkdir -p "$ROOT/adb/modules/demo/early-mount/system/etc";
    printf 'id=demo\n' > "$ROOT/adb/modules/demo/module.prop";
    printf 'fixture\n' > "$ROOT/adb/modules/demo/early-mount/system/etc/probe";
    copy_preinit_files); then
  echo 'Injected copy failure unexpectedly succeeded'
  exit 1
fi
test "$(readlink "$state/current")" = "$first"
test -f "$state/disabled"

# A retry publishes a complete replacement and clears the inhibition marker.
copy_preinit_files
second=$(readlink "$state/current")
test "$second" != "$first"
test "$(readlink "$state/previous")" = "$first"
test ! -e "$state/disabled"
grep -qF '# harmless policy fixture' "$state/current/sepolicy.rule"
(cd "$state/current" && sha256sum -c manifest)

# Recovery must honor the user's disabled module and preserve its source files.
touch "$ROOT/adb/modules/demo/disable"
copy_preinit_files
test ! -s "$state/current/sepolicy.rule"
test ! -e "$state/current/modules/demo"
test -f "$ROOT/adb/modules/demo/sepolicy.rule"
test -f "$ROOT/adb/modules/demo/disable"
test ! -e "$state/disabled"

# Simulate inactive-slot activation and boot confirmation entirely in the
# fixture. Never call a host or guest boot controller.
cat > "$ROOT/controller.sh" <<'EOF'
fixture_bootctl() {
  case "$1" in
    hal-info) return 0 ;;
    get-current-slot) echo "$CURRENT_SLOT" ;;
    set-active-boot-slot)
      [ "${SET_ERROR:-0}" = 0 ] || return 1
      echo "$2" > "$ROOT/activated" ;;
    mark-boot-successful) echo "$CURRENT_SLOT" > "$ROOT/marked" ;;
    *) return 1 ;;
  esac
}
EOF
. "$ROOT/controller.sh"
export CURRENT_SLOT=0
hook="$ROOT/adb/post-fs-data.d/post_ota.sh"
if post_ota _a; then exit 1; fi
test ! -e "$ROOT/activated"
mkdir -p "$ROOT/adb/post-fs-data.d"
echo 'previous' > "$hook"
# Android may forbid hard links in the app cache. Explicitly test that
# losing the rollback link leaves the old hook and active slot intact.
if (ln() { return 1; }; post_ota _b); then exit 1; fi
test "$(cat "$hook")" = previous
test ! -e "$ROOT/activated"
rm "$hook"
if (export SET_ERROR=1; post_ota _b); then exit 1; fi
test ! -e "$hook"
test ! -e "$ROOT/activated"
post_ota _b
test "$(stat -c %a "$hook")" = 755
test "$(cat "$ROOT/activated")" = 1
/system/bin/sh -c '. "$ROOT/controller.sh"; . "$0"' "$hook"
test ! -e "$ROOT/marked"
test ! -e "$hook"
post_ota _b
CURRENT_SLOT=1 /system/bin/sh -c '. "$ROOT/controller.sh"; . "$0"' "$hook"
test "$(cat "$ROOT/marked")" = 1
test ! -e "$hook"

# Descriptors belong to the lock command, not unrelated background children.
exec 9>"$state/lock"
flock -x 1 1>&9
if flock -n 0 <"$state/lock"; then exit 1; fi
sleep 2 &
worker=$!
exec 9>&-
flock -n 0 <"$state/lock"
wait "$worker"
echo 'PASS preinit recovery, disabled modules, OTA and lock lifetime'
