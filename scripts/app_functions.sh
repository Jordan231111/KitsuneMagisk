##################################
# Magisk app internal scripts
##################################

# $1 = delay
# $2 = command
run_delay() {
  (sleep $1; $2)&
}

system_mode_status() (
  local state=/data/adb/kitsune/system-mode path mode size
  [ "$(id -u)" = 0 ] || return 1
  [ ! -L /data/adb ] && [ ! -L /data/adb/kitsune ] &&
    [ ! -L "$state" ] && [ ! -L "$state/transaction.env" ] || return 1
  if [ -f "$state/transaction.env" ]; then
    for path in /data/adb /data/adb/kitsune "$state" "$state/transaction.env"; do
      [ "$(stat -c %u "$path")" = 0 ] || return 1
      mode=$(stat -c %a "$path") || return 1
      case "$mode" in *[2367]?|*[2367]) return 1 ;; esac
    done
    exec 7<"$state/transaction.env" || return 1
    [ -f /proc/self/fd/7 ] && [ ! -L "$state/transaction.env" ] &&
      [ /proc/self/fd/7 -ef "$state/transaction.env" ] || return 1
    # mksh marks exec descriptors close-on-exec. Inherit the pinned file only
    # for commands that read it, without reopening the mutable pathname.
    size=$(stat -Lc %s /proc/self/fd/7 7<&7) || return 1
    [ "$size" -gt 0 ] && [ "$size" -le 65536 ] || return 1
    tail -c 1 /proc/self/fd/7 7<&7 | grep -qx '' || return 1
    printf 'RECEIPT\n'
    head -c "$size" <&7 && [ "$(stat -Lc %s /proc/self/fd/7 7<&7)" = "$size" ]
    return
  fi
  # Partial state and interrupted setup/rollback markers still need recovery.
  [ ! -e "$state" ] || return 1
  for path in /data/adb/.kitsune-system-mode-*.env /data/adb/.kitsune-system-mode-*.env.new; do
    [ ! -e "$path" ] && [ ! -L "$path" ] || return 1
  done
  for path in /system/etc/init/magisk /system/etc/init/magisk.rc /system/etc/init/hw/magisk.rc \
    /system/etc/init/00-kitsune-magisk-rescue.rc /system/etc/init/hw/00-kitsune-magisk-rescue.rc \
    /system/etc/init/.kitsune-system-mode-rescue /system/etc/init/hw/.kitsune-system-mode-rescue; do
    if [ -e "$path" ] || [ -L "$path" ]; then
      echo MISSING_RECEIPT
      return 0
    fi
  done
  echo ABSENT
)

# $1 = version string
# $2 = version code
# $3 = protocol version (absent on pre-PR9 daemons)
# $4 = build ID
env_check() {
  local receipt=/data/adb/kitsune/system-mode/transaction.env
  for file in busybox magiskboot magiskinit util_functions.sh boot_patch.sh; do
    [ -f "$MAGISKBIN/$file" ] || return 1
  done
  if [ "$2" -ge 25000 ]; then
    [ -f "$MAGISKBIN/magiskpolicy" ] || return 1
  fi
  if [ "$2" -ge 25210 ]; then
    if [ ! -b "$MAGISKTMP/.magisk/device/preinit" ] && [ ! -b "$MAGISKTMP/.magisk/block/preinit" ]; then
      if grep -qxF 'SYSTEMMODE=true' "$MAGISKBIN/config"; then
        [ -f "$receipt" ] && [ ! -L "$receipt" ] &&
          grep -qxF 'STATE=BOOT_VERIFIED' "$receipt" &&
          grep -qxF "RUNTIME_PATH=$MAGISKTMP" "$receipt" &&
          grep -qxF 'PREINIT_DEVICE_B64=' "$receipt" &&
          grep -qxF 'PREINIT_DIR_B64=' "$receipt" || return 2
      else
        # Reflashing cannot create eligible storage. Probe without changing
        # the runtime pre-init mirror or creating directories on a partition.
        local result=0
        MAGISKTMP= magisk --preinit-device >/dev/null 2>&1 || result=$?
        [ "$result" -eq 1 ] || return 2
      fi
    fi
  fi
  grep -xqF "MAGISK_VER='$1'" "$MAGISKBIN/util_functions.sh" || return 3
  grep -xqF "MAGISK_VER_CODE=$2" "$MAGISKBIN/util_functions.sh" || return 3
  if [ -n "${3:-}" ]; then
    grep -xqF "KITSUNE_PROTOCOL_VERSION=$3" "$MAGISKBIN/util_functions.sh" || return 3
    grep -xqF "KITSUNE_BUILD_ID='$4'" "$MAGISKBIN/util_functions.sh" || return 3
  fi
  return 0
}

# $1 = dir to copy
# $2 = destination (optional)
cp_readlink() (
  local file full dir="$1"
  [ -d "$dir" ] || return 1
  if [ -n "${2:-}" ]; then
    cp -af "$dir/." "$2/" || return 1
    dir="$2"
  fi
  cd "$dir" || return 1
  for file in ./*; do
    if [ -L "$file" ]; then
      full=$(readlink -f "$file") && [ -e "$full" ] || return 1
      rm "$file" && cp -af "$full" "$file" || return 1
    fi
  done
  chmod -R 755 .
)

# $1 = install dir
fix_env() (
  local parent="${MAGISKBIN%/*}" work="$MAGISKBIN.repair" source file size
  local format=kitsune-runtime-repair-v1
  case "$MAGISKBIN" in /data/adb/magisk|/data/magisk|/cache/data_adb/magisk) ;; *) return 1 ;; esac
  [ -d "$1" ] && [ ! -L "$1" ] || return 1
  source=$(readlink -f "$1") && [ -n "$source" ] && [ "$source" != / ] || return 1
  case "$MAGISKBIN/" in "$source/"*) return 1 ;; esac
  case "$source/" in "$MAGISKBIN/"*|"$work/"*) return 1 ;; esac
  [ ! -L "$parent" ] && [ ! -L "$MAGISKBIN" ] && [ ! -L "$work" ] || return 1
  mkdir -p "$parent" || return 1
  if [ "$parent" = /data/adb ]; then chmod 700 "$parent" || return 1; fi
  exec 9<"$parent" && flock -x 0 0<&9 || return 1
  [ -e "$work" ] || mkdir -m 700 "$work" || return 1
  [ -d "$work" ] && [ "$(stat -c '%u:%a' "$work")" = 0:700 ] &&
    [ ! -L "$work/format" ] || return 1
  if [ ! -f "$work/format" ] || ! printf '%s\n' "$format" | cmp -s - "$work/format"; then
    # A failed first write can leave just a prefix of the marker. A journal
    # containing any payload must already have a complete, recognized marker.
    for file in "$work"/* "$work"/.[!.]* "$work"/..?*; do
      [ -e "$file" ] || [ -L "$file" ] || continue
      [ "$file" = "$work/format" ] && [ -f "$file" ] || return 1
      size=$(wc -c < "$file") && [ "$size" -le "${#format}" ] &&
        printf '%s' "$format" | head -c "$size" | cmp -s - "$file" || return 1
    done
    rm -f "$work/format" && (set -C; printf '%s\n' "$format" > "$work/format") &&
      printf '%s\n' "$format" | cmp -s - "$work/format" || return 1
  fi
  if [ -d "$work/previous" ] && [ ! -L "$work/previous" ] && [ ! -e "$MAGISKBIN" ]; then
    mv -T "$work/previous" "$MAGISKBIN" || return 1
  fi
  migrate_stock_backups --preserve "$work/previous" "$work/next" "$MAGISKBIN" "$1" ||
    { echo "! Cannot migrate existing stock images"; return 1; }
  rm -rf "$work/next" "$work/previous" || return 1
  mkdir "$work/next" || return 1
  if ! cp_readlink "$1" "$work/next" || ! chown -R 0:0 "$work/next"; then
    rm -rf "$work"
    return 1
  fi
  for file in magisk magiskinit magiskboot magiskpolicy busybox util_functions.sh boot_patch.sh; do
    if [ ! -s "$work/next/$file" ] || [ ! -f "$work/next/$file" ]; then
      echo "! Missing runtime file: $file"
      rm -rf "$work"
      return 1
    fi
  done
  # Keep hidden entries that the previous in-place replacement preserved.
  for file in "$MAGISKBIN"/.[!.]* "$MAGISKBIN"/..?*; do
    [ -e "$file" ] || [ -L "$file" ] || continue
    if [ ! -e "$work/next/${file##*/}" ] && [ ! -L "$work/next/${file##*/}" ]; then
      cp -a "$file" "$work/next/" || return 1
    fi
  done
  sync -f "$work" || return 1
  if [ -e "$MAGISKBIN" ]; then
    [ -d "$MAGISKBIN" ] && mv -T "$MAGISKBIN" "$work/previous" || return 1
  fi
  if ! mv -T "$work/next" "$MAGISKBIN"; then
    if [ -d "$work/previous" ]; then mv -T "$work/previous" "$MAGISKBIN" || return 1; fi
    rm -rf "$work"
    return 1
  fi
  sync -f "$parent" && rm -rf "$work" "$1"
)

# $1 = install dir
# $2 = boot partition
direct_install() {
  local stock_id= patch_status=
  if [ -e "$1/stock_boot.id" ] || [ -L "$1/stock_boot.id" ]; then
    [ ! -L "$1/stock_boot.id" ] && [ -f "$1/stock_boot.id" ] &&
      IFS=' ' read -r patch_status stock_id < "$1/stock_boot.id" || return 1
    case "$patch_status" in 0|1) ;; *) return 1 ;; esac
  fi
  migrate_stock_backups --flash "$stock_id" "$patch_status" "$1" "$MAGISKBIN" ||
    { echo "! Cannot save stock images"; return 1; }
  echo "- Flashing new boot image"
  flash_image "$1/new-boot.img" "$2"
  case $? in
    0) ;;
    1)
      echo "! Insufficient partition size"
      return 1
      ;;
    2)
      echo "! $2 is read only"
      return 2
      ;;
    *)
      echo "! Could not write the boot image to $2"
      return 1
      ;;
  esac

  rm -f "$1/new-boot.img" "$1/stock_boot.id"
  fix_env "$1" || { echo "! Boot image written, but runtime update failed. Repair the runtime before restarting."; return 1; }
  # Do not activate an OTA slot after a failed update to mapped pre-init
  # storage. A first install can legitimately have no mapped storage yet.
  if ! copy_preinit_files && [ -n "${MAGISKTMP:-}" ] && [ -d "$MAGISKTMP/.magisk/preinit" ]; then
    echo "! Boot image written, but pre-init refresh failed. Repair the snapshot before restarting."
    return 1
  fi

  return 0
}

# $1 = uninstaller zip
run_uninstaller() {
  rm -rf /dev/tmp
  mkdir -p /dev/tmp/install
  unzip -o "$1" "assets/*" "lib/*" -d /dev/tmp/install
  INSTALLER=/dev/tmp/install sh /dev/tmp/install/assets/uninstaller.sh dummy 1 "$1"
}

# $1 = boot partition
restore_imgs() {
  local SHA1 BACKUPDIR
  SHA1=$(grep_prop SHA1 "$MAGISKTMP/.magisk/config") || return 1
  BACKUPDIR=$(find_stock_backup "$SHA1") || { echo "! No verified stock boot image backup"; return 1; }
  flash_image "$BACKUPDIR/boot.img.gz" "$1" || {
    echo "! Could not restore the stock boot image to $1"
    return 1
  }
}

# $1 = bootctl, $2 = target slot suffix
check_ota_slot() {
  local current
  "$1" hal-info >/dev/null || return 1
  current=$("$1" get-current-slot) || return 1
  case "$current:$2" in 0:_b|1:_a) return 0 ;; *) return 1 ;; esac
}

# $1 = target slot suffix
post_ota() (
  local ctl="$MAGISKBIN/bootctl" dir=/data/adb/post-fs-data.d stage slot dest
  dest="$dir/post_ota.sh"
  check_ota_slot "$ctl" "$1" || return 1
  case "$1" in _a) slot=0 ;; _b) slot=1 ;; *) return 1 ;; esac
  [ ! -L "$dir" ] && mkdir -p "$dir" || return 1
  exec 9<"$dir" && flock -x 0 0<&9 || return 1
  [ ! -L "$dest" ] || return 1
  stage=$(mktemp -d /data/adb/.post-ota.XXXXXX) || return 1
  trap 'rm -rf "$stage"' EXIT
  # The bootloader may fall back. Mark success only on the requested slot.
  cat > "$stage/next" <<EOF || return 1
#!/system/bin/sh
current=\$("$ctl" get-current-slot) || exit 1
case "\$current" in
  $slot) "$ctl" mark-boot-successful || exit 1 ;;
  0|1) ;;
  *) exit 1 ;;
esac
rm -f "\$0"
EOF
  if [ -e "$dest" ]; then
    [ -f "$dest" ] || return 1
    if [ -x "$dest" ] && cmp -s "$stage/next" "$dest"; then
      fsync "$dest" "$dir" && "$ctl" set-active-boot-slot "$slot"
      return $?
    fi
    ln "$dest" "$stage/previous" || return 1
  fi
  chmod 755 "$stage/next" && mv -fT "$stage/next" "$dest" || return 1
  if ! fsync "$dest" "$dir" || ! "$ctl" set-active-boot-slot "$slot"; then
    if [ -f "$stage/previous" ]; then
      if ! mv -fT "$stage/previous" "$dest"; then
        trap - EXIT
        echo "! Previous OTA hook retained in $stage"
        return 1
      fi
    else
      rm -f "$dest" || return 1
    fi
    fsync "$dir" || return 1
    return 1
  fi
)

# $1 = APK
# $2 = package name
adb_pm_install() {
  local tmp=/data/local/tmp/temp.apk
  cp -f "$1" $tmp
  chmod 644 $tmp
  su 2000 -c pm install -g $tmp || pm install -g $tmp || su 1000 -c pm install -g $tmp
  local res=$?
  rm -f $tmp
  # Per-app install-source authorization exists only on Android O and later.
  if [ $res = 0 ] && [ "${SDK_INT:-0}" -ge 26 ]; then
    appops set "$2" REQUEST_INSTALL_PACKAGES allow
  fi
  return $res
}

check_boot_ramdisk() {
  # Create boolean ISAB
  ISAB=true
  [ -z $SLOT ] && ISAB=false

  # If we are A/B, then we must have ramdisk
  $ISAB && return 0

  # If we are using legacy SAR, but not A/B, assume we do not have ramdisk
  if $LEGACYSAR; then
    # Override recovery mode to true
    RECOVERYMODE=true
    return 1
  fi

  return 0
}

check_encryption() {
  if $ISENCRYPTED; then
    if [ $SDK_INT -lt 24 ]; then
      CRYPTOTYPE="block"
    else
      # First see what the system tells us
      CRYPTOTYPE=$(getprop ro.crypto.type)
      if [ -z $CRYPTOTYPE ]; then
        # If not mounting through device mapper, we are FBE
        if grep ' /data ' /proc/mounts | grep -qv 'dm-'; then
          CRYPTOTYPE="file"
        else
          # We are either FDE or metadata encryption (which is also FBE)
          CRYPTOTYPE="block"
          grep -q ' /metadata ' /proc/mounts && CRYPTOTYPE="file"
        fi
      fi
    fi
  else
    CRYPTOTYPE="N/A"
  fi
}

printvar() {
  eval echo $1=\$$1
}

##########################
# Non-root util_functions
##########################

mount_partitions() {
  [ "$(getprop ro.build.ab_update)" = "true" ] && SLOT=$(getprop ro.boot.slot_suffix)
  # Check whether non rootfs root dir exists
  SYSTEM_AS_ROOT=false
  grep ' / ' /proc/mounts | grep -qv 'rootfs' && SYSTEM_AS_ROOT=true

  LEGACYSAR=false
  grep ' / ' /proc/mounts | grep -q '/dev/root' && LEGACYSAR=true
}

get_flags() {
  KEEPVERITY=$SYSTEM_AS_ROOT
  ISENCRYPTED=false
  [ "$(getprop ro.crypto.state)" = "encrypted" ] && ISENCRYPTED=true
  KEEPFORCEENCRYPT=$ISENCRYPTED
  if [ -n "$(getprop ro.boot.vbmeta.device)" -o -n "$(getprop ro.boot.vbmeta.size)" ]; then
    PATCHVBMETAFLAG=false
  elif getprop ro.product.ab_ota_partitions | grep -wq vbmeta; then
    PATCHVBMETAFLAG=false
  else
    PATCHVBMETAFLAG=true
  fi
  [ -z $RECOVERYMODE ] && RECOVERYMODE=false
  [ -z $VENDORBOOT ] && VENDORBOOT=false
}

run_migrations() { return; }

grep_prop() { return; }

#############
# Initialize
#############

app_init() {
  mount_partitions >/dev/null
  RAMDISKEXIST=false
  check_boot_ramdisk && RAMDISKEXIST=true
  get_flags >/dev/null
  run_migrations --scan >/dev/null
  check_encryption

  # Dump variables
  printvar SLOT
  printvar SYSTEM_AS_ROOT
  printvar RAMDISKEXIST
  printvar ISAB
  printvar CRYPTOTYPE
  printvar PATCHVBMETAFLAG
  printvar LEGACYSAR
  printvar RECOVERYMODE
  printvar KEEPVERITY
  printvar KEEPFORCEENCRYPT
  printvar VENDORBOOT
}

export BOOTMODE=true
