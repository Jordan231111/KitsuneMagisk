#####################################################################
#   Android and AVD image file preparation
#####################################################################
#
# ./build.py patch path/to/boot.img output.img
#
# With an emulator booted and accessible via ADB, usage:
# ./build.py patch --avd path/to/booted/avd-image/ramdisk.img output.img
#
# The purpose of this script is to patch AVD ramdisk.img and do a
# full integration test of magiskinit under several circumstances.
# After patching ramdisk.img, close the emulator, then select
# "Cold Boot Now" in AVD Manager to force a full reboot.
#
#####################################################################
# AVD Init Configurations:
#
# rootfs w/o early mount: API 23 - 25
# rootfs with early mount: API 26 - 27
# Legacy system-as-root: API 28
# 2 stage init: API 29 - 35
#####################################################################

if [ ! -f /system/build.prop ]; then
  # Running on PC
  echo 'Please run `./build.py patch` instead of directly executing the script!'
  exit 1
fi

cd "${0%/*}" || exit 1
chmod 755 busybox || exit 1

if [ -z "$FIRST_STAGE" ]; then
  export FIRST_STAGE=1
  export ASH_STANDALONE=1
  # Re-exec script with busybox
  exec ./busybox sh "$0" "$@"
fi

TARGET_FILE="$1"
OUTPUT_FILE=result.img
[ -s "$TARGET_FILE" ] && [ -f "$TARGET_FILE" ] || exit 1
case "$2" in
  avd) IS_RAMDISK=true ;;
  auto) case "${TARGET_FILE##*/}" in *ramdisk*) IS_RAMDISK=true ;; *) IS_RAMDISK=false ;; esac ;;
  boot) IS_RAMDISK=false ;;
  *) exit 1 ;;
esac

# Extract files from APK
unzip -oj magisk.apk 'assets/util_functions.sh' 'assets/stub.apk' || exit 1
. ./util_functions.sh

api_level_arch_detect

unzip -oj magisk.apk "lib/$ABI/*" -x "lib/$ABI/libbusybox.so" || exit 1
for file in lib*.so; do
  chmod 755 "$file" || exit 1
  mv "$file" "${file:3:${#file}-6}" || exit 1
done

# Use the manager's ordinary file preparation without the emulator overrides.
if [ "$2" = boot ]; then
  unzip -oj magisk.apk 'assets/app_functions.sh' 'assets/boot_patch.sh' || exit 1
  unzip -o magisk.apk 'assets/chromeos/*' || exit 1
  mv assets/chromeos chromeos || exit 1
  . ./app_functions.sh
  mount_partitions
  get_flags
  export KEEPVERITY KEEPFORCEENCRYPT PATCHVBMETAFLAG LEGACYSAR
  sh boot_patch.sh "$TARGET_FILE" || exit 1
  [ -s new-boot.img ] && mv new-boot.img "$OUTPUT_FILE" || exit 1
  sha256sum "$OUTPUT_FILE" > result.sha256
  exit $?
fi

set -e
if $IS_RAMDISK; then
  ./magiskboot decompress "$TARGET_FILE" ramdisk.cpio
else
  ./magiskboot unpack "$TARGET_FILE"
fi
cp ramdisk.cpio ramdisk.cpio.orig

export KEEPVERITY=true
export KEEPFORCEENCRYPT=true

echo "KEEPVERITY=$KEEPVERITY" > config
echo "KEEPFORCEENCRYPT=$KEEPFORCEENCRYPT" >> config
echo "PREINITDEVICE=$(./magisk --preinit-device)" >> config
# For API 28, we also manually disable SystemAsRoot
# Explicitly override skip_initramfs by setting RECOVERYMODE=true
[ $API = "28" ] && echo 'RECOVERYMODE=true' >> config
cat config

./magiskboot compress=xz magisk magisk.xz
./magiskboot compress=xz stub.apk stub.xz
./magiskboot compress=xz init-ld init-ld.xz

./magiskboot cpio ramdisk.cpio \
"add 0750 init magiskinit" \
"mkdir 0750 overlay.d" \
"mkdir 0750 overlay.d/sbin" \
"add 0644 overlay.d/sbin/magisk.xz magisk.xz" \
"add 0644 overlay.d/sbin/stub.xz stub.xz" \
"add 0644 overlay.d/sbin/init-ld.xz init-ld.xz" \
"patch" \
"backup ramdisk.cpio.orig" \
"mkdir 000 .backup" \
"add 000 .backup/.magisk config"

rm -f ramdisk.cpio.orig config *.xz
if $IS_RAMDISK; then
  ./magiskboot compress=gzip ramdisk.cpio "$OUTPUT_FILE"
else
  ./magiskboot repack "$TARGET_FILE" "$OUTPUT_FILE"
  ./magiskboot cleanup
fi
[ -s "$OUTPUT_FILE" ] || exit 1
sha256sum "$OUTPUT_FILE" > result.sha256
