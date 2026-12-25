############################################
# Magisk General Utility Functions
############################################

#MAGISK_VERSION_STUB

###################
# Global Variables
###################

# True if the script is running on booted Android, not something like recovery
# BOOTMODE=

# The path to store temporary files that don't need to persist
# TMPDIR=

# The non-volatile path where magisk executables are stored
# MAGISKBIN=

###################
# Helper Functions
###################

ui_print() {
  if $BOOTMODE; then
    echo "$1"
  else
    echo -e "ui_print $1\nui_print" >> /proc/self/fd/$OUTFD
  fi
}

toupper() {
  echo "$@" | tr '[:lower:]' '[:upper:]'
}

grep_cmdline() {
  local REGEX="s/^$1=//p"
  { echo $(cat /proc/cmdline)$(sed -e 's/[^"]//g' -e 's/""//g' /proc/cmdline) | xargs -n 1; \
    sed -e 's/ = /=/g' -e 's/, /,/g' -e 's/"//g' /proc/bootconfig; \
  } 2>/dev/null | sed -n "$REGEX"
}

grep_prop() {
  local REGEX="s/^$1=//p"
  shift
  local FILES=$@
  [ -z "$FILES" ] && FILES='/system/build.prop'
  cat $FILES 2>/dev/null | dos2unix | sed -n "$REGEX" | head -n 1
}

grep_get_prop() {
  local result=$(grep_prop $@)
  if [ -z "$result" ]; then
    # Fallback to getprop
    getprop "$1"
  else
    echo $result
  fi
}

getvar() {
  local VARNAME=$1
  local VALUE
  local PROPPATH='/data/.magisk /cache/.magisk'
  [ ! -z $MAGISKTMP ] && PROPPATH="$MAGISKTMP/.magisk/config $PROPPATH"
  VALUE=$(grep_prop $VARNAME $PROPPATH)
  [ ! -z $VALUE ] && eval $VARNAME=\$VALUE
}

is_mounted() {
  grep -q " $(readlink -f $1) " /proc/mounts 2>/dev/null
  return $?
}

abort() {
  ui_print "$1"
  $BOOTMODE || recovery_cleanup
  [ ! -z $MODPATH ] && rm -rf $MODPATH
  rm -rf $TMPDIR
  exit 1
}

print_title() {
  local len line1len line2len bar
  line1len=$(echo -n $1 | wc -c)
  line2len=$(echo -n $2 | wc -c)
  len=$line2len
  [ $line1len -gt $line2len ] && len=$line1len
  len=$((len + 2))
  bar=$(printf "%${len}s" | tr ' ' '*')
  ui_print "$bar"
  ui_print " $1 "
  [ "$2" ] && ui_print " $2 "
  ui_print "$bar"
}

######################
# Environment Related
######################

setup_flashable() {
  ensure_bb
  $BOOTMODE && return
  if [ -z $OUTFD ] || readlink /proc/$$/fd/$OUTFD | grep -q /tmp; then
    # We will have to manually find out OUTFD
    for FD in $(ls /proc/$$/fd); do
      if readlink /proc/$$/fd/$FD | grep -q pipe; then
        if ps | grep -v grep | grep -qE " 3 $FD |status_fd=$FD"; then
          OUTFD=$FD
          break
        fi
      fi
    done
  fi
  recovery_actions
}

ensure_bb() {
  if set -o | grep -q standalone; then
    # We are definitely in busybox ash
    set -o standalone
    return
  fi

  # Find our busybox binary
  local bb
  if [ -f $TMPDIR/busybox ]; then
    bb=$TMPDIR/busybox
  elif [ -f $MAGISKBIN/busybox ]; then
    bb=$MAGISKBIN/busybox
  else
    abort "! Cannot find BusyBox"
  fi
  chmod 755 $bb

  # Busybox could be a script, make sure /system/bin/sh exists
  if [ ! -f /system/bin/sh ]; then
    umount -l /system 2>/dev/null
    mkdir -p /system/bin
    ln -s $(command -v sh) /system/bin/sh
  fi

  export ASH_STANDALONE=1

  # Read the original NUL-delimited arguments in BusyBox, replacing only
  # the interpreter. Keep this parent alive until its cmdline is read.
  "$bb" sh -c '
    bb=$1
    {
      IFS= read -r -d "" arg
      set --
      while IFS= read -r -d "" arg; do
        set -- "$@" "$arg"
      done
    } < /proc/$2/cmdline
    exec "$bb" sh "$@"
  ' sh "$bb" "$$"
  exit
}

recovery_actions() {
  # Make sure random won't get blocked
  mount -o bind /dev/urandom /dev/random
  # Unset library paths
  OLD_LD_LIB=$LD_LIBRARY_PATH
  OLD_LD_PRE=$LD_PRELOAD
  OLD_LD_CFG=$LD_CONFIG_FILE
  unset LD_LIBRARY_PATH
  unset LD_PRELOAD
  unset LD_CONFIG_FILE
}

recovery_cleanup() {
  local DIR
  ui_print "- Unmounting partitions"
  (
  if [ ! -d /postinstall/tmp ]; then
    umount -l /system
    umount -l /system_root
  fi
  umount -l /vendor
  umount -l /persist
  umount -l /metadata
  for DIR in /apex /system /system_root; do
    if [ -L "${DIR}_link" ]; then
      rmdir $DIR
      mv -f ${DIR}_link $DIR
    fi
  done
  umount -l /dev/random
  ) 2>/dev/null
  [ -z $OLD_LD_LIB ] || export LD_LIBRARY_PATH=$OLD_LD_LIB
  [ -z $OLD_LD_PRE ] || export LD_PRELOAD=$OLD_LD_PRE
  [ -z $OLD_LD_CFG ] || export LD_CONFIG_FILE=$OLD_LD_CFG
}

#######################
# Installation Related
#######################

# find_block [partname...]
find_block() {
  local BLOCK DEV DEVICE DEVNAME PARTNAME UEVENT
  for BLOCK in "$@"; do
    DEVICE=$(find /dev/block \( -type b -o -type c -o -type l \) -iname $BLOCK | head -n 1) 2>/dev/null
    if [ ! -z $DEVICE ]; then
      echo $DEVICE
      return 0
    fi
  done
  # Fallback by parsing sysfs uevents
  for UEVENT in /sys/dev/block/*/uevent; do
    DEVNAME=$(grep_prop DEVNAME $UEVENT)
    PARTNAME=$(grep_prop PARTNAME $UEVENT)
    for BLOCK in "$@"; do
      if [ "$(toupper $BLOCK)" = "$(toupper $PARTNAME)" ]; then
        echo /dev/block/$DEVNAME
        return 0
      fi
    done
  done
  # Look just in /dev in case we're dealing with MTD/NAND without /dev/block devices/links
  for DEV in "$@"; do
    DEVICE=$(find /dev \( -type b -o -type c -o -type l \) -maxdepth 1 -iname $DEV | head -n 1) 2>/dev/null
    if [ ! -z $DEVICE ]; then
      echo $DEVICE
      return 0
    fi
  done
  return 1
}

# setup_mntpoint <mountpoint>
setup_mntpoint() {
  local POINT=$1
  [ -L $POINT ] && mv -f $POINT ${POINT}_link
  if [ ! -d $POINT ]; then
    rm -f $POINT
    mkdir -p $POINT
  fi
}

# mount_name <partname(s)> <mountpoint> <flag>
mount_name() {
  local PART=$1
  local POINT=$2
  local FLAG=$3
  setup_mntpoint $POINT
  is_mounted $POINT && return
  # First try mounting with fstab
  mount $FLAG $POINT 2>/dev/null
  if ! is_mounted $POINT; then
    local BLOCK=$(find_block $PART)
    mount $FLAG $BLOCK $POINT || return
  fi
  ui_print "- Mounting $POINT"
}

# mount_ro_ensure <partname(s)> <mountpoint>
mount_ro_ensure() {
  # We handle ro partitions only in recovery
  $BOOTMODE && return
  local PART=$1
  local POINT=$2
  mount_name "$PART" $POINT '-o ro'
  is_mounted $POINT || abort "! Cannot mount $POINT"
}

# After calling this method, the following variables will be set:
# SLOT, SYSTEM_AS_ROOT, LEGACYSAR
mount_partitions() {
  # Check A/B slot
  SLOT=$(grep_cmdline androidboot.slot_suffix)
  if [ -z $SLOT ]; then
    SLOT=$(grep_cmdline androidboot.slot)
    [ -z $SLOT ] || SLOT=_${SLOT}
  fi
  [ "$SLOT" = "normal" ] && unset SLOT
  [ -z $SLOT ] || ui_print "- Current boot slot: $SLOT"

  # Mount ro partitions
  if is_mounted /system_root; then
    umount /system 2>/dev/null
    umount /system_root 2>/dev/null
  fi
  mount_ro_ensure "system$SLOT app$SLOT" /system
  if [ -f /system/init -o -L /system/init ]; then
    SYSTEM_AS_ROOT=true
    setup_mntpoint /system_root
    if ! mount --move /system /system_root; then
      umount /system
      umount -l /system 2>/dev/null
      mount_ro_ensure "system$SLOT app$SLOT" /system_root
    fi
    mount -o bind /system_root/system /system
  else
    if grep ' / ' /proc/mounts | grep -qv 'rootfs' || grep -q ' /system_root ' /proc/mounts; then
      SYSTEM_AS_ROOT=true
    else
      SYSTEM_AS_ROOT=false
    fi
  fi
  $SYSTEM_AS_ROOT && ui_print "- Device is system-as-root"

  LEGACYSAR=false
  if $BOOTMODE; then
    grep ' / ' /proc/mounts | grep -q '/dev/root' && LEGACYSAR=true
  else
    # Recovery mode, assume devices that don't use dynamic partitions are legacy SAR
    local IS_DYNAMIC=false
    if grep -q 'androidboot.super_partition' /proc/cmdline; then
      IS_DYNAMIC=true
    elif [ -n "$(find_block super)" ]; then
      IS_DYNAMIC=true
    fi
    if $SYSTEM_AS_ROOT && ! $IS_DYNAMIC; then
      LEGACYSAR=true
      ui_print "- Legacy SAR, force kernel to load rootfs"
    fi
  fi
}

# After calling this method, the following variables will be set:
# ISENCRYPTED, PATCHVBMETAFLAG,
# KEEPVERITY, KEEPFORCEENCRYPT, RECOVERYMODE, VENDORBOOT
get_flags() {
  if grep ' /data ' /proc/mounts | grep -q 'dm-'; then
    ISENCRYPTED=true
  elif [ "$(getprop ro.crypto.state)" = "encrypted" ]; then
    ISENCRYPTED=true
  elif [ "$DATA" = "false" ]; then
    # No data access means unable to decrypt in recovery
    ISENCRYPTED=true
  else
    ISENCRYPTED=false
  fi
  if [ -n "$(find_block vbmeta vbmeta_a)" ]; then
    PATCHVBMETAFLAG=false
  else
    PATCHVBMETAFLAG=true
    ui_print "- No vbmeta partition, patch vbmeta in boot image"
  fi

  # Overridable config flags with safe defaults
  getvar KEEPVERITY
  getvar KEEPFORCEENCRYPT
  getvar RECOVERYMODE
  getvar VENDORBOOT
  if [ -z $KEEPVERITY ]; then
    if $SYSTEM_AS_ROOT; then
      KEEPVERITY=true
      ui_print "- System-as-root, keep dm-verity"
    else
      KEEPVERITY=false
    fi
  fi
  if [ -z $KEEPFORCEENCRYPT ]; then
    if $ISENCRYPTED; then
      KEEPFORCEENCRYPT=true
      ui_print "- Encrypted data, keep forceencrypt"
    else
      KEEPFORCEENCRYPT=false
    fi
  fi
  [ -z $RECOVERYMODE ] && RECOVERYMODE=false
  [ -z $VENDORBOOT ] && VENDORBOOT=false
}

# Paths produced by magiskboot unpack, in boot patching order.
find_boot_ramdisk() {
  local path
  for path in ramdisk.cpio vendor_ramdisk/init_boot.cpio vendor_ramdisk/ramdisk.cpio; do
    if [ -f "$path" ]; then
      echo "$path"
      return 0
    fi
  done
  return 1
}

# Returns whether the device is GKI 13+
is_gt_gki_13() {
  [ "$(uname -r | cut -d. -f1)" -ge 5 ] && uname -r | grep -Evq "android12-|^5\.4"
}

# Require RECOVERYMODE, VENDORBOOT, SLOT to be set.
# After calling this method, BOOTIMAGE will be set.
find_boot_image() {
  BOOTIMAGE=
  if $VENDORBOOT; then
    BOOTIMAGE="/dev/block/by-name/vendor_boot$SLOT"
  elif $RECOVERYMODE; then
    if [ "${1:-}" = --inactive ]; then
      BOOTIMAGE=$(find_block "recovery$SLOT" "sos$SLOT")
    else
      BOOTIMAGE=$(find_block "recovery$SLOT" sos)
    fi
  elif [ -e "/dev/block/by-name/init_boot$SLOT" ] && is_gt_gki_13; then
    # init_boot is only used with GKI 13+. It is possible that some devices with init_boot
    # partition still uses Android 12 GKI or previous kernels, so we need to explicitly detect that scenario.
    BOOTIMAGE="/dev/block/by-name/init_boot$SLOT"
  elif [ -e "/dev/block/by-name/boot$SLOT" ]; then
    # Standard location since AOSP Android 10+
    BOOTIMAGE="/dev/block/by-name/boot$SLOT"
  elif [ -n "$SLOT" ]; then
    # Fallback for A/B devices running < Android 10
    BOOTIMAGE=$(find_block "ramdisk$SLOT" "boot$SLOT")
  else
    # Fallback for all legacy and non-standard devices
    BOOTIMAGE=$(find_block ramdisk kern-a android_boot kernel bootimg boot lnx boot_a)
  fi
  if [ "${1:-}" = --inactive ]; then
    # An unslotted fstab entry can refer to the running slot.
    case "$SLOT" in _a|_b) ;; *) BOOTIMAGE= ;; esac
    [ -b "$BOOTIMAGE" ] || [ -c "$BOOTIMAGE" ] || BOOTIMAGE=
  elif [ -z "$BOOTIMAGE" ]; then
    # Lets see what fstabs tells me
    BOOTIMAGE=$(grep -v '#' /etc/*fstab* | grep -E '/boot(img)?[^a-zA-Z]' | grep -oE '/dev/[a-zA-Z0-9_./-]*' | head -n 1)
  fi
}

# Android 10 gzip -dc passes plain input through with status 0.
check_gzip_header() {
  local magic
  magic=$(od -An -tx1 -N3) || return 1
  [ "$(echo "$magic" | tr -d '[:space:]')" = 1f8b08 ]
}

# Return 1 for an oversized image, 2 for a read-only device, 3 for other failures.
flash_image() (
  local image="$1" target="$2" size capacity readonly written blocks tail
  [ -f "$image" ] && [ -s "$image" ] && [ -e "$target" ] &&
    [ ! "$image" -ef "$target" ] || return 3
  set -o pipefail || return 3
  exec 8<"$image" || return 3
  case "$image" in
    *.gz)
      # Validate the complete gzip stream before opening the destination or erasing NAND.
      # The header, size check and flash must all read the same inode from offset zero.
      { [ /proc/self/fd/6 -ef /proc/self/fd/8 ] && [ /proc/self/fd/7 -ef /proc/self/fd/8 ] &&
        check_gzip_header <&6 && size=$(gzip -dc <&7 | wc -c); } 6<"$image" 7<"$image" || return 3
      set -- gzip -dc
      ;;
    *)
      # mksh marks fd 8 close-on-exec; pass the pinned source as stat's stdin.
      size=$(stat -Lc '%s' /proc/self/fd/0 <&8) || return 3
      set -- cat
      ;;
  esac
  [ "$size" -gt 0 ] || return 3
  if [ -b "$target" ]; then
    capacity=$(blockdev --getsize64 "$target") && [ "$capacity" -gt 0 ] || return 3
    [ "$size" -le "$capacity" ] || return 1
    readonly=$(blockdev --getro "$target") || return 3
    case "$readonly" in
      0) ;;
      1) blockdev --setrw "$target" && [ "$(blockdev --getro "$target")" = 0 ] || return 2 ;;
      *) return 3 ;;
    esac
  elif [ -c "$target" ]; then
    command -v nandwrite >/dev/null || return 3
    flash_eraseall "$target" >&2 && "$@" <&8 | nandwrite -p "$target" - >&2 || return 3
    return 0
  elif [ -f "$target" ]; then
    ui_print "- Not block or char device, storing image"
    capacity=$size
  else
    return 3
  fi

  # Probe the required tools before opening the destination for writing.
  # Android 10 dd supports bs and count but lacks GNU byte-count options.
  blocks=$(( (capacity - size) / 1048576 ))
  tail=$(( (capacity - size) % 1048576 ))
  if [ "$blocks" -gt 0 ] || [ "$tail" -gt 0 ]; then
    dd if=/dev/zero bs=1048576 count=0 > /dev/null || return 3
  fi
  fsync "$target" || return 3

  { "$@" <&8 >&9 &&
    { [ "$blocks" -eq 0 ] || dd if=/dev/zero bs=1048576 count="$blocks" >&9; } &&
    { [ "$tail" -eq 0 ] || dd if=/dev/zero bs="$tail" count=1 >&9; } &&
    fsync /proc/self/fd/9 &&
    written=$(awk '$1 == "pos:" { print $2 }' /proc/self/fdinfo/9) &&
    [ "$written" -eq "$capacity" ]; } 9>"$target" || return 3
)

# Common installation script for flash_script.sh and addon.d.sh
install_magisk() {
  migrate_stock_backups --preserve "$MAGISKBIN" || abort "! Cannot migrate existing stock images"
  cd $MAGISKBIN

  # Source the boot patcher
  SOURCEDMODE=true
  . ./boot_patch.sh "$BOOTIMAGE"

  migrate_stock_backups --flash "${SHA1:-}" "${STATUS:-}" "$MAGISKBIN" || abort "! Cannot save stock images"
  ui_print "- Flashing new boot image"
  flash_image new-boot.img "$BOOTIMAGE"
  case $? in
    0) ;;
    1)
      abort "! Insufficient partition size"
      ;;
    2)
      abort "! $BOOTIMAGE is read only"
      ;;
    *)
      abort "! Could not write the boot image to $BOOTIMAGE"
      ;;
  esac

  ./magiskboot cleanup
  rm -f new-boot.img

  copy_preinit_files
}

sign_chromeos() {
  ui_print "- Signing ChromeOS boot image"

  echo > empty || return 1
  ./chromeos/futility vbutil_kernel --pack new-boot.img.signed \
  --keyblock ./chromeos/kernel.keyblock --signprivate ./chromeos/kernel_data_key.vbprivk \
  --version 1 --vmlinuz new-boot.img --config empty --arch arm --bootloader empty --flags 0x1 || return 1

  rm -f empty
  [ -s new-boot.img.signed ] && mv -f new-boot.img.signed new-boot.img
}

remove_system_su() {
  [ -d /postinstall/tmp ] && POSTINST=/postinstall
  cd $POSTINST/system
  if [ -f bin/su -o -f xbin/su ] && [ ! -f /su/bin/su ]; then
    ui_print "- Removing system installed root"
    blockdev --setrw /dev/block/mapper/system$SLOT 2>/dev/null
    mount -o rw,remount $POSTINST/system
    # SuperSU
    cd bin
    if [ -e .ext/.su ]; then
      mv -f app_process32_original app_process32 2>/dev/null
      mv -f app_process64_original app_process64 2>/dev/null
      mv -f install-recovery_original.sh install-recovery.sh 2>/dev/null
      if [ -e app_process64 ]; then
        ln -sf app_process64 app_process
      elif [ -e app_process32 ]; then
        ln -sf app_process32 app_process
      fi
    fi
    # More SuperSU, SuperUser & ROM su
    cd ..
    rm -rf .pin bin/.ext etc/.installed_su_daemon etc/.has_su_daemon \
    xbin/daemonsu xbin/su xbin/sugote xbin/sugote-mksh xbin/supolicy \
    bin/app_process_init bin/su /cache/su lib/libsupol.so lib64/libsupol.so \
    su.d etc/init.d/99SuperSUDaemon etc/install-recovery.sh /cache/install-recovery.sh \
    .supersu /cache/.supersu /data/.supersu \
    app/Superuser.apk app/SuperSU /cache/Superuser.apk
  elif [ -f /cache/su.img -o -f /data/su.img -o -d /data/su -o -d /data/adb/su ]; then
    ui_print "- Removing systemless installed root"
    umount -l /su 2>/dev/null
    rm -rf /cache/su.img /data/su.img /data/su /data/adb/su /data/adb/suhide \
    /cache/.supersu /data/.supersu /cache/supersu_install /data/supersu_install
  fi
  cd $TMPDIR
}

api_level_arch_detect() {
  API=$(grep_get_prop ro.build.version.sdk)
  ABI=$(grep_get_prop ro.product.cpu.abi)
  if [ "$ABI" = "arm64-v8a" ]; then
    ARCH=arm64
    ABI32=armeabi-v7a
    IS64BIT=true
  elif [ "$ABI" = "x86_64" ]; then
    ARCH=x64
    ABI32=x86
    IS64BIT=true
  elif [ "$ABI" = "armeabi-v7a" ]; then
    ARCH=arm
    ABI32=armeabi-v7a
    IS64BIT=false
  elif [ "$ABI" = "x86" ]; then
    ARCH=x86
    ABI32=x86
    IS64BIT=false
  elif [ "$ABI" = "riscv64" ]; then
    ARCH=riscv64
    ABI32=riscv32
    IS64BIT=true
  fi
}

check_data() {
  DATA=false
  DATA_DE=false
  if grep ' /data ' /proc/mounts | grep -vq 'tmpfs'; then
    # Test if data is writable
    touch /data/.rw && rm /data/.rw && DATA=true
    # Test if data is decrypted
    $DATA && [ -d /data/adb ] && touch /data/adb/.rw && rm /data/adb/.rw && DATA_DE=true
    $DATA_DE && [ -d /data/adb/magisk ] || mkdir /data/adb/magisk || DATA_DE=false
  fi
  MAGISKBIN="/data/magisk"
  $DATA || MAGISKBIN="/cache/data_adb/magisk"
  $DATA_DE && MAGISKBIN="/data/adb/magisk"
}

stock_gzip_contents() {
  # Android 10 gzip has no -t. Read to EOF to verify the archive trailer.
  [ ! -L "$1" ] && [ -f "$1" ] && check_gzip_header < "$1" && gzip -dc < "$1"
}

stock_boot_digest() (
  local digest
  set -o pipefail
  digest=$(stock_gzip_contents "$1" | sha1sum) || return 1
  echo "${digest%% *}"
)

# Print the verified backup directory. Status 1 permits an old image's
# internal-ramdisk fallback. Status 2 means a recorded backup is invalid.
find_stock_backup() (
  local dir digest result=1
  [ -n "$1" ] || return 1
  [ "${#1}" -eq 40 ] || return 2
  case "$1" in *[!0-9a-f]*) return 2 ;; esac
  for dir in "/data/magisk_backup_$1" "/cache/magisk_backup_$1"; do
    [ -e "$dir" ] || [ -L "$dir" ] || continue
    result=2
    [ ! -L "$dir" ] && [ -f "$dir/boot.img.gz" ] && [ ! -L "$dir/boot.img.gz" ] || continue
    digest=$(stock_boot_digest "$dir/boot.img.gz") && [ "$digest" = "$1" ] || continue
    echo "$dir"
    return 0
  done
  return "$result"
)

# $1 = backup directory, remaining arguments = stock images (boot last)
publish_stock_backup() (
  local target="$1" stage archives parent source name digest published= failed=false
  local IFS=' '
  shift
  umask 077
  [ ! -L "$target" ] || return 1
  parent=${target%/*}
  if [ -d "$target" ]; then
    parent=$target
  else
    [ ! -e "$target" ] || return 1
  fi
  stage=$(mktemp -d "$parent/.magisk-backup.XXXXXXXX") || return 1
  trap 'rm -rf "$stage"' EXIT
  # Give staged entries their published basenames. Moving them to the
  # parent directory works on older Android mv and addresses the exact leaf.
  archives="$stage/${target##*/}"
  mkdir "$archives" "$stage/previous" || return 1
  for source in "$@"; do
    [ ! -L "$source" ] && [ -f "$source" ] || return 1
    case "$source" in
      *.gz)
        name=${source##*/}
        case "$name" in stock_boot*) name=boot.img.gz ;; esac
        cp "$source" "$archives/$name" || return 1
        ;;
      *)
        name=${source##*/stock_}.gz
        [ -s "$source" ] && gzip -9c < "$source" > "$archives/$name" || return 1
        ;;
    esac
    if [ "$name" = boot.img.gz ]; then
      digest=$(stock_boot_digest "$archives/$name") &&
        [ "$digest" = "${target##*/magisk_backup_}" ] || return 1
    else
      stock_gzip_contents "$archives/$name" > /dev/null || return 1
    fi
    [ ! -L "$target/$name" ] || return 1
    if [ -e "$target/$name" ]; then
      [ -f "$target/$name" ] && ln "$target/$name" "$stage/previous/$name" || return 1
    fi
  done
  fsync "$archives"/*.gz "$archives" || return 1
  if [ -d "$target" ]; then
    for source in "$archives"/*.gz; do
      name=${source##*/}
      if ! mv -f "$source" "$target/"; then
        failed=true
        break
      fi
      published="$name $published"
    done
    if $failed || ! fsync "$target"; then
      for name in $published; do
        if [ -f "$stage/previous/$name" ]; then
          mv -f "$stage/previous/$name" "$target/" && continue
        else
          rm -f "$target/$name" && continue
        fi
        # Keep any remaining previous versions if storage also fails during rollback.
        trap - EXIT
        ui_print "! Previous stock backup retained in $stage"
        return 1
      done
      fsync "$target"
      return 1
    fi
  else
    # A first backup only becomes visible when every image is complete.
    mv -f "$archives" "$parent/" && fsync "$parent" || return 1
  fi
  for source in "$@"; do
    rm -f "$source" || return 1
  done
)

# Preserve an unimportable archive before its containing runtime is replaced.
# Persistent /data and /cache sources can simply stay where they are.
retain_stock_images() (
  local mode="$1" root="$2" dir="$3" retained source
  shift 3
  [ "$mode" != strict ] || return 1
  if [ "$mode" = scan ] || [ "$dir" = "$root" ] || [ "${dir%/magisk_backup_*}" = /cache ]; then
    ui_print "! Stock backup left for manual inspection: $1"
    return 0
  fi
  retained=$(mktemp -d "$root/magisk_unmigrated_XXXXXXXX") || return 1
  ui_print "! Retaining unimportable stock files in $retained"
  for source in "$@"; do
    # Keep the entry itself, including broken links. Never open a special file.
    if [ -L "$source" ] || [ -f "$source" ]; then
      mv "$source" "$retained/" || return 1
    else
      # A cross-filesystem mv can fall back to copying. A hard link either
      # preserves the node or leaves the original in place for inspection.
      ln "$source" "$retained/" && rm -f "$source" || return 1
    fi
    source="$retained/${source##*/}"
    [ -L "$source" ] || [ ! -f "$source" ] || fsync "$source" || return 1
  done
  fsync "$retained" "$root"
)

# --scan leaves bad inputs in place. --preserve moves them out of runtimes
# about to be replaced. --flash also checks the patched target's stock identity.
migrate_stock_backups() (
  local dir source name digest root=/data mode=strict current= active= patch_status= suspect=false
  case "${1:-}" in
    --scan) mode=scan; shift ;;
    --preserve) mode=replace; shift ;;
    --flash) mode=replace; active=$2; patch_status=$3; current=$4; shift 4 ;;
  esac
  # Recovery may only have persistent storage on the cache partition.
  if [ "${DATA:-true}" = false ]; then
    is_mounted /cache || mount /cache || return 1
    root=/cache
  fi
  umask 077
  # mksh closes exec descriptors in external commands, even after a self-dup
  # on a shell function wrapping flock. Pass the open file description via
  # stdin (directories) or stdout (lock files) only for the lock command.
  exec 8<"$root" && flock -x 0 0<&8 || return 1
  # Handle the current capture last so historical companions cannot replace it.
  for dir in /cache/magisk_backup_* "$root" "$@" "$current"; do
    [ -n "$dir" ] || continue
    if [ -L "$dir" ]; then
      case "$dir" in
        /cache/magisk_backup_*) [ "$mode" != strict ] || return 1
          ui_print "! Ignoring stock backup directory symlink: $dir"; continue ;;
        *) return 1 ;;
      esac
    fi
    case "$dir" in
      /cache/magisk_backup_*)
        [ "$root" = /data ] && { [ -e "$dir/boot.img.gz" ] || [ -L "$dir/boot.img.gz" ]; } || continue
        set --
        for name in dtb dtbo dtbs boot; do
          source="$dir/$name.img.gz"
          if [ -e "$source" ] || [ -L "$source" ]; then set -- "$@" "$source"; fi
        done
        if publish_stock_backup "/data/${dir##*/}" "$@"; then
          rmdir "$dir" || ui_print "! Retained other files in $dir"
        else
          retain_stock_images "$mode" "$root" "$dir" "$@" || return 1
        fi
        continue
        ;;
    esac
    for source in "$dir"/stock_boot*.gz; do
      [ -e "$source" ] || [ -L "$source" ] || continue
      # Some older backups omitted the digest from the filename.
      if digest=$(stock_boot_digest "$source"); then
        case "${source##*/}" in
          stock_boot_"$digest".img.gz|stock_boot_.img.gz|stock_boot.img.gz)
            publish_stock_backup "$root/magisk_backup_$digest" "$source" && continue ;;
        esac
      fi
      if [ -n "$active" ] && [ "${source##*/}" = "stock_boot_$active.img.gz" ]; then
        # Another source may still supply this image. Keep the evidence in
        # place until the pre-flash check verifies an alternative.
        suspect=true
        ui_print "! Could not import matching stock backup: $source"
      else
        retain_stock_images "$mode" "$root" "$dir" "$source" || return 1
      fi
    done

    set --
    for name in dtb dtbo dtbs boot; do
      source="$dir/stock_$name.img"
      if [ -e "$source" ] || [ -L "$source" ]; then set -- "$@" "$source"; fi
    done
    [ "$#" -gt 0 ] || continue
    source="$dir/stock_boot.img"
    if [ ! -L "$source" ] && [ -f "$source" ] && [ -s "$source" ] && digest=$(sha1sum < "$source"); then
      digest=${digest%% *}
      if [ "$dir" = "$current" ] && [ -n "$active" ] && [ "$active" != "$digest" ]; then
        ui_print "! Stock capture does not match the image being installed"
        return 1
      fi
      if [ "$dir" = "$current" ] && [ "$#" = 1 ] &&
         [ "$(find_stock_backup "$digest")" = "$root/magisk_backup_$digest" ]; then
        # Reuse a verified complete copy. No extra space is needed to flash.
        rm -f "$1"
        return
      fi
      if publish_stock_backup "$root/magisk_backup_$digest" "$@"; then
        [ "$dir" != "$current" ] || return 0
        continue
      fi
    fi
    [ "$dir" != "$current" ] && retain_stock_images "$mode" "$root" "$dir" "$@" || return 1
  done
  if [ -n "$active" ]; then
    find_stock_backup "$active" >/dev/null || {
      # Old patched images may have only an internal ramdisk backup.
      if [ "$?" != 1 ] || [ "$patch_status" = 0 ] || $suspect; then
        ui_print "! Cannot verify the recorded stock backup for $active"
        return 1
      fi
    }
  elif [ "$patch_status" = 0 ]; then
    return 1
  fi
  return 0
)

run_migrations() {
  migrate_stock_backups "$@" "$MAGISKBIN" || return 1
  copy_preinit_files "${MAGISKTMP:-}" "${1:-}"
}

has_module_runtime() (
  # Use the runtime roots recognized by get_magisk_tmp(). Never create .magisk here.
  case "$1" in /debug_ramdisk|/sbin) ;; *) return 1 ;; esac
  # Keep working directory aliases, but never use the filesystem root as state.
  [ -d "$1/.magisk" ] || return 1
  cd -P "$1" && [ "$PWD" != / ] && cd -P .magisk || return 1
  [ "$PWD" != / ] && [ "$PWD" != /.magisk ]
)

copy_preinit_files() (
  # customize.sh may change IFS. Budget and df output contain space-separated
  # numeric fields; parse them independently of the module's shell settings.
  local IFS=' '
  # Serialize manager toggles and installers. A crash releases the descriptor;
  # a directory lock would strand future refreshes after SIGKILL or power loss.
  local runtime="${1-${MAGISKTMP:-}}"
  has_module_runtime "$runtime" || { ui_print "! Kitsune runtime directory unavailable; skipping pre-init refresh"; return 1; }
  local PREINITDIR=$runtime/.magisk/preinit
  if [ ! -d "$PREINITDIR" ] && grep -qxF 'SYSTEMMODE=true' /data/adb/magisk/config 2>/dev/null; then
    # The managed launcher already runs after /data is available. This file is
    # in its existing transaction contract; it is not raw pre-init storage.
    PREINITDIR=/data/adb
  fi
  [ -d "$PREINITDIR" ] || { ui_print "- Unable to find preinit dir"; return 1; }
  umask 077
  local EARLY=false STATE="$runtime/.magisk/module-policy" POLICY=
  if [ "$(cat "$runtime/.magisk/early-mount-api" 2>/dev/null)" = 2 ]; then
    [ -L "$PREINITDIR" ] || { ui_print "! Pre-init storage is not mapped"; return 1; }
    EARLY=true
    STATE="$PREINITDIR/kitsune-v2"
  fi
  [ ! -L "$STATE" ] || return 1
  mkdir -p "$STATE" || return 1
  exec 9>"$STATE/lock" || return 1
  flock -x 1 1>&9 || return 1
  local CURRENT= PREVIOUS= generation
  if $EARLY; then
    [ ! -e "$STATE/current" ] || [ -L "$STATE/current" ] || return 1
    [ ! -e "$STATE/previous" ] || [ -L "$STATE/previous" ] || return 1
    CURRENT=$(readlink "$STATE/current") || CURRENT=
    PREVIOUS=$(readlink "$STATE/previous") || PREVIOUS=
    for generation in "$CURRENT" "$PREVIOUS"; do
      case "$generation" in ""|gen.????????) ;; *) return 1 ;; esac
      case "$generation" in *[!a-zA-Z0-9.]*) return 1 ;; esac
      [ -z "$generation" ] || { [ -d "$STATE/$generation" ] && [ ! -L "$STATE/$generation" ]; } || return 1
    done
    # Only unpublished generations are garbage. Keep both complete recovery
    # points, including after a writer was killed while copying its payload.
    for generation in "$STATE"/gen.????????; do
      [ "${generation##*/}" = "$CURRENT" ] || [ "${generation##*/}" = "$PREVIOUS" ] ||
        rm -rf "$generation" || return 1
    done
  fi
  local STAGE=
  trap 'rm -rf "$STAGE"; rm -f "$POLICY" "$STATE/link.$$" "$PREINITDIR/.policy.$$"' EXIT
  # A startup scan has made no module changes. Defer inhibition until it can
  # actually stage a refresh. Mutating callers must inhibit stale policy even
  # if preflight fails, e.g. after a module was disabled or removed.
  local scan=false
  if ! $EARLY; then
    # System Mode owns only sepolicy.rule. Keep working state in runtime tmpfs.
    POLICY=$(mktemp "$PREINITDIR/.policy.XXXXXXXX") || return 1
    sync -f "$POLICY" && mv -Tf "$POLICY" "$PREINITDIR/sepolicy.rule" || return 1
    sync -f "$PREINITDIR" || return 1
  elif [ "${2:-}" = --scan ]; then
    scan=true
  else
    touch "$STATE/disabled" && sync -f "$STATE" || return 1
  fi
  # Account for logical file sizes (including sparse files) and directory
  # metadata before allocating a persistent generation. Leave room for Android
  # even if power loss strands the entire new staging tree.
  local sizes totals bytes entries space total free needed reserve d id live
  sizes=$(
    for d in /data/adb/modules/* /data/adb/modules_update/*; do
      [ -d "$d" ] && [ ! -L "$d" ] || continue
      id=${d##*/}
      case "$id" in .*|*[!a-zA-Z0-9._-]*) continue ;; esac
      live=/data/adb/modules/$id
      [ ! -e "$live/disable" ] && [ ! -e "$live/remove" ] || continue
      [ ! -e "$d/disable" ] && [ ! -e "$d/remove" ] || continue
      [ "$d" != "$live" ] || [ ! -d "/data/adb/modules_update/$id" ] || continue
      [ ! -f "$d/sepolicy.rule" ] || stat -c %s "$d/sepolicy.rule" || exit 1
      if $EARLY && [ -d "$d/early-mount" ] && [ ! -L "$d/early-mount" ]; then
        find "$d/early-mount" -exec stat -c %s '{}' ';' || exit 1
        stat -c %s "$d/module.prop" || exit 1
      fi
    done
    if $EARLY && [ -d /data/adb/early-mount.d ] && [ ! -L /data/adb/early-mount.d ] &&
       [ ! -e /data/adb/early-mount.d/disable ]; then
      find /data/adb/early-mount.d -exec stat -c %s '{}' ';' || exit 1
    fi
  ) || return 1
  totals=$(printf '%s\n' "$sizes" | awk 'NF { if ($0 !~ /^[0-9]+$/) exit 1; size += $1; count++ }
    END { printf "%.0f %d\n", size, count }') || return 1
  set -- $totals
  bytes=$1 entries=$2
  [ "$bytes" -le 33554432 ] && [ "$entries" -le 4096 ] || {
    ui_print "! Pre-init input exceeds the snapshot budget"; return 1;
  }
  space=$(df -Pk "$PREINITDIR" | awk 'NR == 2 { print $2, $4 }') || return 1
  set -- $space
  [ "$#" = 2 ] || return 1
  total=$1 free=$2
  case "$total$free" in *[!0-9]*) return 1 ;; esac
  [ "$total" -gt 0 ] && [ "$free" -le "$total" ] || return 1
  # Small F2FS metadata volumes can report less than a quarter of their
  # capacity available even when almost empty (#115). Keep two full copy
  # budgets and 1–16 MiB of headroom, using an eighth on mapped storage.
  reserve=$((total / 4))
  if $EARLY; then reserve=$((total / 8)); fi
  [ "$reserve" -le 16384 ] || reserve=16384
  [ "$reserve" -ge 1024 ] || reserve=1024
  needed=$(((bytes + 1023) / 1024 + (entries + 32) * 8))
  [ "$free" -ge $((needed * 2 + reserve)) ] || {
    ui_print "! Insufficient pre-init space; the previous snapshot is preserved"; return 1;
  }
  if $scan; then
    touch "$STATE/disabled" && sync -f "$STATE" || return 1
  fi
  STAGE=$(mktemp -d "$STATE/gen.XXXXXXXX") || return 1
  mkdir "$STAGE/modules" || return 1
  printf '2\n' > "$STAGE/version" || return 1
  : > "$STAGE/sepolicy.rule" || return 1
  local d id live
  for d in /data/adb/modules/* /data/adb/modules_update/*; do
    [ -d "$d" ] && [ ! -L "$d" ] || continue
    id=${d##*/}
    case "$id" in .*|*[!a-zA-Z0-9._-]*) continue ;; esac
    live=/data/adb/modules/$id
    [ ! -e "$live/disable" ] && [ ! -e "$live/remove" ] || continue
    [ ! -e "$d/disable" ] && [ ! -e "$d/remove" ] || continue
    # An installed module is superseded only by a completely published update.
    [ "$d" != "$live" ] || [ ! -d "/data/adb/modules_update/$id" ] || continue
    if [ -f "$d/sepolicy.rule" ] && [ ! -L "$d/sepolicy.rule" ]; then
      cat "$d/sepolicy.rule" >> "$STAGE/sepolicy.rule" || return 1
      printf '\n' >> "$STAGE/sepolicy.rule" || return 1
    fi
    if $EARLY && [ -d "$d/early-mount" ] && [ ! -L "$d/early-mount" ]; then
      [ -z "$(find "$d/early-mount" ! -type f ! -type d -print)" ] || {
        ui_print "! $id: early-mount v2 requires regular files and directories"
        return 1
      }
      mkdir "$STAGE/modules/$id" || return 1
      cp -af "$d/early-mount" "$STAGE/modules/$id/" || return 1
      cp "$d/module.prop" "$STAGE/modules/$id/" || return 1
    fi
  done
  if ! $EARLY; then
    POLICY=$(mktemp "$PREINITDIR/.policy.XXXXXXXX") || return 1
    cat "$STAGE/sepolicy.rule" > "$POLICY" || return 1
    sync -f "$POLICY" && mv -Tf "$POLICY" "$PREINITDIR/sepolicy.rule" || return 1
    sync -f "$PREINITDIR" || return 1
    return 0
  fi
  if [ -d /data/adb/early-mount.d ] && [ ! -L /data/adb/early-mount.d ] &&
     [ ! -e /data/adb/early-mount.d/disable ]; then
    [ -z "$(find /data/adb/early-mount.d ! -type f ! -type d -print)" ] || return 1
    cp -af /data/adb/early-mount.d "$STAGE/global" || return 1
  fi
  # Every payload is durable before the one-name publication. Interrupted copies
  # are unreachable; the prior complete generation remains available for recovery.
  # Older Android images lack a standalone sha256sum, and find -exec can
  # succeed even when the command fails. Check enumeration and hashing
  # separately, with NUL-delimited paths, before switching generations.
  (
    cd "$STAGE" || exit 1
    bb="$runtime/.magisk/busybox/busybox"
    if [ -x "$bb" ]; then
      "$bb" find . -type f ! -path ./manifest -print0 > manifest || exit 1
      [ -s manifest ] || exit 1
      "$bb" xargs -0 "$bb" sha256sum < manifest > .hashes || exit 1
    else
      # The first manager shell runs standalone ash from the APK. Invoke
      # its applet directly until the runtime BusyBox has been installed.
      find . -type f ! -path ./manifest -print0 > manifest || exit 1
      [ -s manifest ] || exit 1
      printf '\000' >> manifest || exit 1
      (
        while IFS= read -r -d '' file; do
          [ -n "$file" ] || exit 0
          sha256sum "$file" || exit 1
        done
        # A premature EOF must not publish the hashes of just a prefix.
        exit 1
      ) < manifest > .hashes || exit 1
    fi
    [ -s .hashes ] && mv -f .hashes manifest
  ) || return 1
  sync -f "$STAGE" || return 1
  local OLD=$CURRENT
  if [ -n "$OLD" ]; then
    ln -s "$OLD" "$STATE/link.$$" || return 1
    mv -Tf "$STATE/link.$$" "$STATE/previous" || return 1
  fi
  ln -s "${STAGE##*/}" "$STATE/link.$$" || return 1
  mv -Tf "$STATE/link.$$" "$STATE/current" || return 1
  STAGE=
  sync -f "$STATE" || return 1
  ln -s kitsune-v2/current/sepolicy.rule "$PREINITDIR/.policy.$$" || return 1
  mv -Tf "$PREINITDIR/.policy.$$" "$PREINITDIR/sepolicy.rule" || return 1
  sync -f "$PREINITDIR" || return 1
  rm -f "$STATE/disabled" || return 1
  sync -f "$STATE" || return 1
  # Retain one previous generation. Only our own generation names are eligible.
  local CURRENT
  CURRENT=$(readlink "$STATE/current")
  for d in "$STATE"/gen.*; do
    [ "${d##*/}" = "$CURRENT" ] || [ "${d##*/}" = "$OLD" ] || rm -rf "$d"
  done
)

#################
# Module Related
#################

set_perm() {
  chown $2:$3 $1 || return 1
  chmod $4 $1 || return 1
  local CON=$5
  [ -z $CON ] && CON=u:object_r:system_file:s0
  chcon $CON $1 || return 1
}

set_perm_recursive() {
  find $1 -type d 2>/dev/null | while read dir; do
    set_perm $dir $2 $3 $4 $6
  done
  find $1 -type f -o -type l 2>/dev/null | while read file; do
    set_perm $file $2 $3 $5 $6
  done
}

mktouch() {
  mkdir -p ${1%/*} 2>/dev/null
  [ -z $2 ] && touch $1 || echo $2 > $1
  chmod 644 $1
}

boot_actions() { return; }

# Require ZIPFILE to be set
is_legacy_script() {
  unzip -l "${1:-$ZIPFILE}" install.sh | grep -q install.sh
  return $?
}

# $1 = MODPATH
set_default_perm() {
  set_perm_recursive $1 0 0 0755 0644
  set_perm_recursive $1/system/bin 0 2000 0755 0755
  set_perm_recursive $1/system/xbin 0 2000 0755 0755
  set_perm_recursive $1/system/system_ext/bin 0 2000 0755 0755
  set_perm_recursive $1/system/vendor/bin 0 2000 0755 0755 u:object_r:vendor_file:s0
}

# Require OUTFD, ZIPFILE to be set
install_module() {
  local installer_runtime="${MAGISKTMP:-}"
  if [ -z "$installer_runtime" ] && [ "${BOOTMODE:-false}" = true ]; then
    # A caller can export an empty value even while the installed runtime is up.
    if ! installer_runtime=$(magisk --path 2>/dev/null) || ! has_module_runtime "$installer_runtime"; then
      installer_runtime=
    fi
  fi
  local TMPDIR completion="- Done"
  TMPDIR=$(mktemp -d /dev/kitsune-install.XXXXXXXX) || {
    ui_print "! Cannot create installer work directory"
    return 1
  }
  chcon u:object_r:system_file:s0 "$TMPDIR"
  cd "$TMPDIR" || {
    rm -rf "$TMPDIR"
    ui_print "! Cannot open installer work directory"
    return 1
  }

  setup_flashable
  mount_partitions
  api_level_arch_detect

  # Setup busybox and binaries
  if $BOOTMODE; then
    boot_actions
  else
    recovery_actions
  fi

  # A rename of a selected file must not substitute a different archive after
  # verification. Keep ZIPFILE unchanged for module-defined callbacks.
  local archive=/proc/self/fd/7
  [ -f "$ZIPFILE" ] || abort "! Module ZIP is not a regular file"
  exec 7<"$ZIPFILE" || abort "! Cannot open module ZIP"
  "$MAGISKBIN/magiskboot" verify-module-zip "$archive" 7<&7 || abort "! Module ZIP is damaged or unreadable"

  # Extract prop file
  unzip -o "$archive" module.prop -d "$TMPDIR" 7<&7 >&2 || abort "! Cannot extract module.prop"
  [ ! -f $TMPDIR/module.prop ] && abort "! This zip is not a Magisk module!"

  local MODDIRNAME=modules
  $BOOTMODE && MODDIRNAME=modules_update
  local MODULEROOT=/data/adb/$MODDIRNAME
  MODID=$(grep_prop id $TMPDIR/module.prop)
  MODNAME=$(grep_prop name $TMPDIR/module.prop)
  MODAUTH=$(grep_prop author $TMPDIR/module.prop)
  case "$MODID" in
    ""|.*|*[!a-zA-Z0-9._-]*) abort "! Invalid module ID" ;;
  esac
  mkdir -p "$MODULEROOT" || abort "! Cannot create module directory"
  exec 8>/data/adb/.module-install.lock || abort "! Cannot lock module installation"
  flock -x 1 1>&8 || abort "! Cannot lock module installation"
  local FINALPATH=$MODULEROOT/$MODID
  local PREVIOUS=$MODULEROOT/.previous-$MODID
  # Recover an interrupted publication before starting another install.
  if [ -d "$PREVIOUS" ] && [ ! -e "$FINALPATH" ]; then
    mv -T "$PREVIOUS" "$FINALPATH" || abort "! Cannot recover previous module"
  fi
  MODPATH=$(mktemp -d "$MODULEROOT/.staging-$MODID.XXXXXXXX") || abort "! Cannot stage module"
  local INSTALL_STAGE=$MODPATH
  trap 'rm -rf "$INSTALL_STAGE" "$TMPDIR"' EXIT
  chcon u:object_r:system_file:s0 "$MODPATH"

  if is_legacy_script "$archive" 7<&7; then
    unzip -oj "$archive" module.prop install.sh uninstall.sh 'common/*' -d $TMPDIR 7<&7 >&2
    exec 7<&-

    # Load install script
    . $TMPDIR/install.sh

    # Callbacks
    print_modname
    on_install

    [ -f $TMPDIR/uninstall.sh ] && cp -af $TMPDIR/uninstall.sh $MODPATH/uninstall.sh
    $SKIPMOUNT && touch $MODPATH/skip_mount
    $PROPFILE && cp -af $TMPDIR/system.prop $MODPATH/system.prop
    cp -af $TMPDIR/module.prop $MODPATH/module.prop
    $POSTFSDATA && cp -af $TMPDIR/post-fs-data.sh $MODPATH/post-fs-data.sh
    $LATESTARTSERVICE && cp -af $TMPDIR/service.sh $MODPATH/service.sh

    ui_print "- Setting permissions"
    set_permissions
  else
    print_title "$MODNAME" "by $MODAUTH"
    print_title "Powered by Magisk"

    if ! unzip -o "$archive" customize.sh -d "$MODPATH" 7<&7 >&2 && [ -f "$MODPATH/customize.sh" ]; then
      abort "! Cannot extract customize.sh"
    fi

    if ! grep -q '^SKIPUNZIP=1$' $MODPATH/customize.sh 2>/dev/null; then
      ui_print "- Extracting module files"
      unzip -o "$archive" -x 'META-INF/*' -d "$MODPATH" 7<&7 >&2 || abort "! Cannot extract module files"
      set_default_perm $MODPATH
    fi

    exec 7<&-
    # Load customization script
    [ -f $MODPATH/customize.sh ] && . $MODPATH/customize.sh
  fi

  # Handle replace folders
  for TARGET in $REPLACE; do
    ui_print "- Replace target: $TARGET"
    mktouch $MODPATH$TARGET/.replace
  done

  for TARGET in $REMOVE; do
    ui_print "- Remove target: $TARGET"
    mkdir -p $(dirname $MODPATH$TARGET) 2>/dev/null
    mknod $MODPATH$TARGET c 0 0
  done

  if [ -d "$MODPATH/early-mount" ] && ! magisk --early-mount-status >/dev/null 2>&1; then
    abort "! Early mounting is unavailable on this boot route"
  fi
  if [ -d "$MODPATH/early-mount" ] || [ -d "$FINALPATH/early-mount" ] ||
     [ -d "/data/adb/modules/$MODID/early-mount" ]; then
    # Inhibit the old early plan before making a different ordinary version
    # pending. A failed refresh leaves a recoverable safe-mode boundary.
    (
      umask 077
      has_module_runtime "$installer_runtime" || exit 1
      state=$installer_runtime/.magisk/preinit/kitsune-v2
      [ ! -L "$state" ] && mkdir -p "$state" || exit 1
      exec 9>"$state/lock" || exit 1
      flock -x 1 1>&9 && touch "$state/disabled" && sync -f "$state"
    ) || abort "! Cannot inhibit the previous early snapshot"
  fi

  # Publish only after extraction and customization completed successfully.
  # A process death before this rename cannot expose an incomplete new module.
  sync -f "$MODPATH" || abort "! Cannot sync module"
  rm -rf "$PREVIOUS"
  if [ -e "$FINALPATH" ]; then
    mv -T "$FINALPATH" "$PREVIOUS" || abort "! Cannot preserve previous module"
    sync -f "$MODULEROOT" || abort "! Cannot sync previous module"
  fi
  if ! mv -T "$MODPATH" "$FINALPATH"; then
    [ ! -e "$PREVIOUS" ] || mv -T "$PREVIOUS" "$FINALPATH"
    abort "! Cannot publish module"
  fi
  MODPATH=$FINALPATH
  sync -f "$MODULEROOT" || abort "! Cannot sync module publication"
  rm -rf "$PREVIOUS"

  if $BOOTMODE; then
    # Update info for Magisk app
    mktouch /data/adb/modules/$MODID/update
    rm -rf /data/adb/modules/$MODID/remove 2>/dev/null
    cp -af $MODPATH/module.prop /data/adb/modules/$MODID/module.prop
  fi

  # Removing rules or early files in an update also invalidates the old snapshot.
  copy_preinit_files "$installer_runtime" || completion="! Module files installed. Pre-init refresh did not complete."

  # Remove stuff that doesn't belong to modules and clean up any empty directories
  rm -rf \
  $MODPATH/system/placeholder $MODPATH/customize.sh \
  $MODPATH/README.md $MODPATH/.git*
  rmdir -p $MODPATH 2>/dev/null

  cd /
  $BOOTMODE || recovery_cleanup
  rm -rf $TMPDIR

  trap - EXIT
  exec 8>&-
  ui_print "$completion"
}

##########
# Presets
##########

# Detect whether in boot mode
[ -z $BOOTMODE ] && ps | grep zygote | grep -qv grep && BOOTMODE=true
[ -z $BOOTMODE ] && ps -A 2>/dev/null | grep zygote | grep -qv grep && BOOTMODE=true
[ -z $BOOTMODE ] && BOOTMODE=false

TMPDIR=/dev/tmp
MAGISKBIN="/data/adb/magisk"
