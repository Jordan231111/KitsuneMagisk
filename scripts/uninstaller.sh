#MAGISK
############################################
# Magisk Uninstaller (updater-script)
############################################

##############
# Preparation
##############

# Default permissions
umask 022

OUTFD=$2
COMMONDIR=$INSTALLER/assets
CHROMEDIR=$INSTALLER/assets/chromeos

if [ ! -f $COMMONDIR/util_functions.sh ]; then
  echo "! Unable to extract zip file!"
  exit 1
fi

# Load utility functions
. $COMMONDIR/util_functions.sh

setup_flashable

############
# Detection
############

if echo $MAGISK_VER | grep -q '\.'; then
  PRETTY_VER=$MAGISK_VER
else
  PRETTY_VER="$MAGISK_VER($MAGISK_VER_CODE)"
fi
print_title "Magisk $PRETTY_VER Uninstaller"

is_mounted /data || mount /data || abort "! Unable to mount /data, please uninstall with the Magisk app"
mount_partitions
check_data
$DATA_DE || abort "! Cannot access /data, please uninstall with the Magisk app"
get_flags
find_boot_image

[ -z $BOOTIMAGE ] && abort "! Unable to detect target image"
ui_print "- Target image: $BOOTIMAGE"

# Detect version and architecture
api_level_arch_detect

ui_print "- Device platform: $ABI"

BINDIR=$INSTALLER/lib/$ABI
cd $BINDIR
for file in lib*.so; do mv "$file" "${file:3:${#file}-6}"; done
cd /
cp -af $CHROMEDIR/. $BINDIR/chromeos
chmod -R 755 $BINDIR

############
# Uninstall
############

cd $BINDIR

CHROMEOS=false
BOOT_TARGET=$BOOTIMAGE

ui_print "- Unpacking boot image"
# Dump image for MTD/NAND character device boot partitions
if [ -c "$BOOTIMAGE" ]; then
  nanddump -f boot.img "$BOOTIMAGE" || abort "! Cannot read boot image"
  BOOTIMAGE=boot.img
fi
./magiskboot unpack "$BOOTIMAGE"

case $? in
  0|3 ) ;;  # Android boot or vendor boot
  2 )
    ui_print "- ChromeOS boot image detected"
    CHROMEOS=true
    ;;
  * ) abort "! Unable to unpack boot image" ;;
esac

# Detect boot image state
ui_print "- Checking ramdisk status"
if RAMDISK=$(find_boot_ramdisk); then
  ./magiskboot cpio "$RAMDISK" test
  STATUS=$?
else
  # Stock A only system-as-root
  STATUS=0
fi
case $STATUS in
  0 )  # Stock boot
    ui_print "- Stock boot image detected"
    ;;
  1 )  # Magisk patched
    ui_print "- Magisk patched image detected"
    # Find SHA1 of stock boot image
    SHA1=
    if ./magiskboot cpio "$RAMDISK" "exists .backup/.magisk"; then
      ./magiskboot cpio "$RAMDISK" "extract .backup/.magisk config.orig" ||
        abort "! Could not read the stock boot image identity"
      chmod 0644 config.orig || abort "! Could not read the stock boot image identity"
      SHA1=$(grep_prop SHA1 config.orig)
      rm config.orig
    fi
    if BACKUPDIR=$(find_stock_backup "$SHA1"); then
      # The patched boot image carries the backup identity. Keep it until companion
      # partitions have been restored so a failed write can be retried.
      set --
      for name in dtb dtbo dtbs; do
        archive="$BACKUPDIR/$name.img.gz"
        [ -e "$archive" ] || [ -L "$archive" ] || continue
        [ ! -L "$archive" ] && [ -f "$archive" ] &&
          size=$(set -o pipefail && stock_gzip_contents "$archive" | wc -c) &&
          [ "$size" -gt 0 ] || abort "! Invalid stock $name backup"
        IMAGE=$(find_block "$name$SLOT")
        [ -n "$IMAGE" ] || abort "! Cannot find the stock $name restore target"
        set -- "$@" "$name" "$IMAGE"
      done
      while [ "$#" -gt 0 ]; do
        name=$1
        IMAGE=$2
        shift 2
        ui_print "- Restoring stock $name image"
        flash_image "$BACKUPDIR/$name.img.gz" "$IMAGE" || abort "! Could not restore the stock $name image"
      done
      ui_print "- Restoring stock boot image"
      flash_image "$BACKUPDIR/boot.img.gz" "$BOOT_TARGET" || abort "! Could not restore the stock boot image"
    elif [ "$?" = 1 ]; then
      ui_print "! Boot image backup unavailable"
      ui_print "- Restoring ramdisk with internal backup"
      ./magiskboot cpio "$RAMDISK" restore || abort "! Could not restore the stock ramdisk"
      if [ "$RAMDISK" = ramdisk.cpio ]; then
        # Only an empty top-level ramdisk can represent an originally ramdiskless image.
        ./magiskboot cpio "$RAMDISK" "ls -r" > ramdisk.list || abort "! Could not read the restored ramdisk"
        [ -s ramdisk.list ] || rm -f "$RAMDISK" || abort "! Could not remove the empty ramdisk"
      fi
      ./magiskboot repack "$BOOTIMAGE" || abort "! Could not repack the restored boot image"
      # Sign chromeos boot
      if $CHROMEOS; then sign_chromeos || abort "! Could not sign the restored boot image"; fi
      ui_print "- Flashing restored boot image"
      flash_image new-boot.img "$BOOT_TARGET" || abort "! Could not write the restored boot image"
    else
      abort "! Stock boot image backup failed verification"
    fi
    ;;
  2 )  # Unsupported
    ui_print "! Boot image patched by unsupported programs"
    abort "! Cannot uninstall"
    ;;
  * ) abort "! Could not identify the installed ramdisk" ;;
esac

if $BOOTMODE; then
  ui_print "- Removing modules"
  magisk --remove-modules -n
fi

ui_print "- Removing Magisk files"
rm -rf \
/cache/*magisk* /cache/unblock /data/*magisk* /data/cache/*magisk* /data/property/*magisk* \
/cache/.magisk-backup.lock /data/.magisk-backup.lock \
/data/Magisk.apk /data/busybox /data/custom_ramdisk_patch.sh /data/adb/*magisk* \
/data/adb/post-fs-data.d /data/adb/service.d /data/adb/modules* \
/data/unencrypted/magisk /metadata/magisk /metadata/watchdog/magisk /persist/magisk /mnt/vendor/persist/magisk

ADDOND=/system/addon.d/99-magisk.sh
if [ -f $ADDOND ]; then
  blockdev --setrw /dev/block/mapper/system$SLOT 2>/dev/null
  mount -o rw,remount /system || mount -o rw,remount /
  rm -f $ADDOND
fi

cd /

if $BOOTMODE; then
  ui_print "********************************************"
  ui_print " The Magisk app will uninstall itself, and"
  ui_print " the device will reboot after a few seconds"
  ui_print "********************************************"
  (sleep 8; /system/bin/reboot)&
else
  ui_print "********************************************"
  ui_print " The Magisk app will not be uninstalled"
  ui_print " Please uninstall it manually after reboot"
  ui_print "********************************************"
  recovery_cleanup
  ui_print "- Done"
fi

rm -rf $TMPDIR
exit 0
