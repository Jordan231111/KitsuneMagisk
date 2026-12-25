#!/system/bin/sh
# Run the packaged snapshot writer in a private fixture, under Android mksh.
set -eu
exec 2>&1
ROOT=$1
BB=$2
APK=$3
# Android 7 and 8 mksh writes here-documents to disk. Its default
# /data/local is not writable by the test shell.
export TMPDIR="$ROOT"
export ROOT BB
MAGISKTMP=$ROOT/runtime
MAGISKBIN=$ROOT/adb/magisk
export MAGISKTMP MAGISKBIN
ui_print() { printf '%s\n' "$*"; }

# Load the actual manager assets, mapping only the storage roots and boot
# controller to fixtures. Do not source either script's global initialization.
"$BB" unzip -p "$APK" assets/util_functions.sh > "$ROOT/util.sh"
"$BB" unzip -p "$APK" assets/app_functions.sh > "$ROOT/app.sh"
"$BB" sed -n '/^migrate_stock_backups()/,/^set_perm()/ {
  /^set_perm()/d
  s|/debug_ramdisk|$ROOT/runtime|g
  s|/data|$ROOT|g
  s|/cache|$ROOT/cache|g
  p
}' "$ROOT/util.sh" > "$ROOT/functions.sh"
"$BB" sed -n '/^check_ota_slot()/,/^adb_pm_install()/ {
  /^adb_pm_install()/d
  s|/data/adb|$ROOT/adb|g
  s|\$MAGISKBIN/bootctl|fixture_bootctl|g
  p
}' "$ROOT/app.sh" >> "$ROOT/functions.sh"
. "$ROOT/functions.sh"
"$BB" mkdir "$ROOT/bin"
for cmd in awk cat chmod cmp cp df find fsync grep ln mkdir mktemp mv readlink rm sha256sum stat sync touch xargs; do
  "$BB" ln -s "$BB" "$ROOT/bin/$cmd"
done
export PATH="$ROOT/bin:$PATH"
command -v flock >/dev/null || ln -s "$BB" "$ROOT/bin/flock"
case "$4" in
  direct) ;;
  wrapped) flock() { "$BB" flock "$@"; } ;;
  *) exit 1 ;;
esac
mkdir -p "$ROOT/adb/modules/demo" "$ROOT/storage" "$MAGISKTMP/.magisk"
ln -s "$ROOT/storage" "$MAGISKTMP/.magisk/preinit"
printf '2\n' > "$MAGISKTMP/.magisk/early-mount-api"
printf '%-281s\n' '# harmless policy fixture' > "$ROOT/adb/modules/demo/sepolicy.rule"
test "$(stat -c %s "$ROOT/adb/modules/demo/sepolicy.rule")" = 282
state=$ROOT/storage/kitsune-v2

# Replay the #115 Xiaomi 13 Ultra df output, without using real metadata.
cat > "$ROOT/space.sh" <<'EOF'
df() {
  printf '%s\n' 'Filesystem 1024-blocks Used Available Capacity Mounted' \
    '/dev/block/sda16 63488 48516 14972 77% /metadata'
}
EOF
mkdir "$state"
: > "$state/lock"
(. "$ROOT/space.sh"; run_migrations --scan)
test -L "$state/current"
test ! -e "$state/disabled"
grep -qF '# harmless policy fixture' "$state/current/sepolicy.rule"
(cd "$state/current" && sha256sum -c manifest)
first=$(readlink "$state/current")
test -s "$ROOT/storage/sepolicy.rule"

# A low-space startup scan must leave a working generation usable. An
# explicit module change must inhibit the old policy on the same failure.
(
  df() { printf '%s\n' 'Filesystem 1024-blocks Used Available Capacity Mounted' \
    'fixture 63488 63484 4 100% /metadata'; }
  if run_migrations --scan; then exit 1; fi
  test ! -e "$state/disabled"
  test "$(readlink "$state/current")" = "$first"
  (cd "$state/current" && sha256sum -c manifest)
  touch "$ROOT/adb/modules/demo/disable"
  if copy_preinit_files; then exit 1; fi
  test -f "$state/disabled"
  if run_migrations --scan; then exit 1; fi
  test -f "$state/disabled"
  test "$(readlink "$state/current")" = "$first"
  rm "$ROOT/adb/modules/demo/disable"
)
(. "$ROOT/space.sh"; run_migrations --scan)
test ! -e "$state/disabled"
test "$(readlink "$state/previous")" = "$first"
first=$(readlink "$state/current")

# A failed hasher must not publish an empty or partial manifest. Simulate
# an external executable failure, then use the runtime BusyBox explicitly.
mv "$ROOT/bin/sha256sum" "$ROOT/bin/working-hasher"
printf '#!/system/bin/sh\nexit 7\n' > "$ROOT/bin/sha256sum"
chmod 700 "$ROOT/bin/sha256sum"
if copy_preinit_files; then
  echo 'unexpected success after hash failure'
  exit 1
fi
test "$(readlink "$state/current")" = "$first"
test -f "$state/disabled"
# The first installed manager runs standalone ash with no external hasher.
# Exercise that path while the failing command is still on the fixture PATH.
ASH_STANDALONE=1 "$BB" sh -c '
  set -eu
  . "$ROOT/functions.sh"
  . "$ROOT/space.sh"
  ui_print() { echo "$1"; }
  run_migrations --scan
  cd "$ROOT/storage/kitsune-v2/current"
  test -s manifest
  sha256sum -c manifest
'
mkdir -p "$MAGISKTMP/.magisk/busybox"
ln -s "$BB" "$MAGISKTMP/.magisk/busybox/busybox"
copy_preinit_files
rm "$ROOT/bin/sha256sum"
mv "$ROOT/bin/working-hasher" "$ROOT/bin/sha256sum"
test -s "$state/current/manifest"
(cd "$state/current" && sha256sum -c manifest)
first=$(readlink "$state/current")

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
# Losing the rollback link must leave the old hook and active slot intact.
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
# A child still holds all descriptors between fork and exec. Wait until
# the new shell is running before checking close-on-exec.
/system/bin/sh -c 'echo ready > "$ROOT/ready"; exec sleep 2' &
worker=$!
exec 9>&-
while [ ! -s "$ROOT/ready" ]; do
  kill -0 "$worker"
  "$BB" usleep 20000
done
flock -n 0 <"$state/lock"
kill -0 "$worker"
wait "$worker"
echo 'PASS preinit recovery, disabled modules, OTA and lock lifetime'
