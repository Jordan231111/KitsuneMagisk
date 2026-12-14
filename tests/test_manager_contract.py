"""Keep the manager's bounded diagnostic vocabulary aligned with backend schemas."""
import json
from pathlib import Path
import re
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]


class ManagerContractTest(unittest.TestCase):
    def test_action_keeps_directory_and_propagates_status(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            functions = (ROOT / 'scripts/app_functions.sh').read_text()
            (root / 'app.sh').write_text(functions.replace('/data/adb', str(root)))
            module = root / 'modules' / 'action.test'
            module.mkdir(parents=True)
            (module / 'action.sh').write_text('exit 37\n')
            (root / 'action.sh').write_text('touch wrong-directory\n')
            script = r'''
. ./app.sh
here=$PWD
run_action action.test
test "$?" = 37 && test "$PWD" = "$here" || exit 1
for id in missing .. ../. . ""; do
    if run_action "$id"; then exit 1; fi
done
test ! -e wrong-directory
'''
            subprocess.run(['sh', '-c', script], cwd=root, check=True)

    def test_runtime_repair_preserves_previous_files_on_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            source = (ROOT / 'scripts/app_functions.sh').read_text()
            (root / 'app.sh').write_text(source.replace('/data/adb', str(root / 'data/adb')))
            script = r'''
set -eu
. "$1/app.sh"
MAGISKBIN="$1/data/adb/magisk"
source="$1/source"
mkdir -p "$MAGISKBIN" "$source"
echo old > "$MAGISKBIN/magisk"
echo saved > "$MAGISKBIN/.keep"
for name in magisk magiskinit magiskboot magiskpolicy busybox util_functions.sh boot_patch.sh; do
  echo new > "$source/$name"
done
flock() { :; }
chown() { :; }
sync() { :; }
stat() { test "$1" = -c && test "$2" = '%u:%a' && echo 0:700; }
mv() {
  if [ "$1" = -T ]; then shift; fi
  if [ "${fail_move:-0}" = 1 ] && [ "$1" = "$MAGISKBIN.repair/next" ]; then return 1; fi
  command mv "$@"
}
cp() { [ "${fail_copy:-0}" != 1 ] && command cp "$@"; }
migrate_stock_backups() { :; }
if (trap '' XFSZ; ulimit -f 0; fix_env "$source"); then exit 1; fi
test -f "$MAGISKBIN.repair/format" && test ! -s "$MAGISKBIN.repair/format"
test "$(cat "$MAGISKBIN/magisk")" = old
cp -R "$source" "$1/next-source"
fix_env "$source"
test "$(cat "$MAGISKBIN/magisk")" = new && test ! -e "$MAGISKBIN.repair"
mv "$1/next-source" "$source"
echo old > "$MAGISKBIN/magisk"
# An unknown file or marker must never be discarded on retry.
mkdir -m 700 "$MAGISKBIN.repair"
: > "$MAGISKBIN.repair/format"
echo user-data > "$MAGISKBIN.repair/.keep"
if fix_env "$source"; then exit 1; fi
test "$(cat "$MAGISKBIN.repair/.keep")" = user-data
rm "$MAGISKBIN.repair/.keep"
echo unknown > "$MAGISKBIN.repair/format"
if fix_env "$source"; then exit 1; fi
test "$(cat "$MAGISKBIN.repair/format")" = unknown
printf 'kitsune-runtime-' > "$MAGISKBIN.repair/format"
fail_copy=1
if fix_env "$source"; then exit 1; fi
test "$(cat "$MAGISKBIN/magisk")" = old && test -f "$source/magisk"
test ! -e "$MAGISKBIN.repair"
fail_copy=0
ln -s missing "$source/broken"
if fix_env "$source"; then exit 1; fi
test "$(cat "$MAGISKBIN/magisk")" = old
rm "$source/broken"
fail_move=1
if fix_env "$source"; then exit 1; fi
test "$(cat "$MAGISKBIN/magisk")" = old && test -f "$source/magisk"
fail_move=0
mkdir -m 700 "$MAGISKBIN.repair"
echo kitsune-runtime-repair-v1 > "$MAGISKBIN.repair/format"
mv "$MAGISKBIN" "$MAGISKBIN.repair/previous"
fix_env "$source"
test "$(cat "$MAGISKBIN/magisk")" = new && test "$(cat "$MAGISKBIN/.keep")" = saved
test ! -e "$source" && test ! -e "$MAGISKBIN.repair"
'''
            result = subprocess.run(['sh', '-c', script, 'repair', str(root)], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)

    def test_ota_slot_switch_and_boot_confirmation(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            runtime = root / 'magisk'
            runtime.mkdir()
            bootctl = runtime / 'bootctl'
            bootctl.write_text("""#!/bin/sh
case "$1" in
  hal-info) exit "${HAL_ERROR:-0}" ;;
  get-current-slot) echo "$CURRENT_SLOT" ;;
  set-active-boot-slot) [ "${SET_ERROR:-0}" = 0 ] || exit 1; echo "$2" > "$EVENTS/activated" ;;
  mark-boot-successful) echo "$CURRENT_SLOT" > "$EVENTS/marked" ;;
  *) exit 1 ;;
esac
""")
            bootctl.chmod(0o755)
            source = (ROOT / 'scripts/app_functions.sh').read_text()
            (root / 'app.sh').write_text(source.replace('/data/adb', str(root)))
            script = r'''
set -eu
. "$1/app.sh"
MAGISKBIN="$1/magisk"
export EVENTS="$1" CURRENT_SLOT=0
hook="$1/post-fs-data.d/post_ota.sh"
mv() { [ "$1" != -fT ] || shift; command mv "$@"; }
flock() { :; }
fsync() { [ "${SYNC_ERROR:-0}" = 0 ]; }
if post_ota _a || (export HAL_ERROR=1; post_ota _b) || (export CURRENT_SLOT=unknown; post_ota _a); then exit 1; fi
test ! -e "$EVENTS/activated" && test ! -e "$hook"
if (export SET_ERROR=1; post_ota _b); then exit 1; fi
test ! -e "$hook"
post_ota _b
test "$(cat "$EVENTS/activated")" = 1
cp -p "$hook" "$EVENTS/first-hook"
if (export SET_ERROR=1; post_ota _b); then exit 1; fi
test -x "$hook" && cmp "$EVENTS/first-hook" "$hook"
test "$(cat "$EVENTS/activated")" = 1
sh "$hook"
test ! -e "$EVENTS/marked" && test ! -e "$hook"
post_ota _b
CURRENT_SLOT=1 sh "$hook"
test "$(cat "$EVENTS/marked")" = 1 && test ! -e "$hook"
export CURRENT_SLOT=1
echo '# older pending hook' > "$hook"
chmod 755 "$hook"
for failure in SET_ERROR SYNC_ERROR; do
  if (export "$failure=1"; post_ota _a); then exit 1; fi
  test -x "$hook" && test "$(cat "$hook")" = '# older pending hook'
  test "$(cat "$EVENTS/activated")" = 1
done
post_ota _a
test "$(cat "$EVENTS/activated")" = 0
CURRENT_SLOT=0 sh "$hook"
test "$(cat "$EVENTS/marked")" = 0 && test ! -e "$hook"
'''
            result = subprocess.run(['sh', '-c', script, 'ota', str(root)], capture_output=True, text=True)
            self.assertEqual(0, result.returncode, result.stderr)

    def test_inactive_slot_lookup_refuses_unslotted_recovery(self):
        script = r'''
. "$1"
find_block() {
  for name in "$@"; do
    if [ "$name" = sos ]; then echo /dev/null; return 0; fi
  done
  return 1
}
VENDORBOOT=false
RECOVERYMODE=true
SLOT=_b
find_boot_image
test "$BOOTIMAGE" = /dev/null || exit 1
find_boot_image --inactive
test -z "$BOOTIMAGE" || exit 1
find_block() { test "$1" = recovery_b && echo /dev/null; }
find_boot_image --inactive
test "$BOOTIMAGE" = /dev/null
'''
        result = subprocess.run(['sh', '-c', script, 'slot', str(ROOT / 'scripts/util_functions.sh')],
                                capture_output=True, text=True)
        self.assertEqual(0, result.returncode, result.stderr)

    def test_installer_only_sets_supported_app_op_after_success(self):
        script = r'''
. "$1"
cp() { :; }
chmod() { :; }
rm() { :; }
su() { return "$INSTALL_RESULT"; }
pm() { return "$INSTALL_RESULT"; }
appops() { printf 'appops:%s\n' "$*"; }
SDK_INT="$2"
INSTALL_RESULT="$3"
adb_pm_install fixture.apk fixture.package
'''
        for sdk in (23, 24, 25, 26, 35):
            for status in (0, 1):
                with self.subTest(sdk=sdk, status=status):
                    result = subprocess.run(['bash', '-c', script, 'test',
                                             str(ROOT / 'scripts/app_functions.sh'), str(sdk), str(status)],
                                            text=True, capture_output=True, timeout=5)
                    self.assertEqual(status, result.returncode, result.stderr)
                    expected = 'appops:set fixture.package REQUEST_INSTALL_PACKAGES allow\n' if sdk >= 26 and status == 0 else ''
                    self.assertEqual(expected, result.stdout)

    def test_transaction_vocabulary_matches_the_contract(self):
        source = (ROOT / 'app/core/src/main/java/com/topjohnwu/magisk/core/model/ManagerDiagnostics.kt').read_text()
        states = re.search(r'val transactionStates = setOf\((.*?)\)', source, re.S).group(1)
        actual = set(re.findall(r'"([A-Z_]+)"', states))
        contract = json.loads((ROOT / 'tools/system_mode/contracts/install-state-machine.json').read_text())
        self.assertEqual(set(contract['states']), actual)

    def test_product_locales_retain_format_arguments(self):
        resources = ROOT / 'app/core/src/main/res'
        default = {x.attrib['name']: x.text or '' for x in ET.parse(resources / 'values/strings.xml').getroot() if x.tag == 'string'}
        expected = None
        for locale in ['zh-rCN', 'zh-rTW', 'vi', 'ru', 'tr']:
            strings = {x.attrib['name']: x.text or '' for x in ET.parse(resources / f'values-{locale}/kitsune.xml').getroot()}
            for key in ('system_mode_unverified_files', 'system_mode_missing_receipt', 'update_unavailable'):
                self.assertIn(key, strings, locale)
            if expected is None:
                expected = set(strings)
            self.assertEqual(expected, set(strings))
            for key, value in strings.items():
                self.assertIn(key, default)
                self.assertTrue(value.strip(), (locale, key))
                self.assertEqual(re.findall(r'%\d+\$[ds]', default[key]), re.findall(r'%\d+\$[ds]', value), (locale, key))

    def test_appearance_choices_retain_available_legacy_translations(self):
        resources = ROOT / 'app/core/src/main/res'
        for path in resources.glob('values-*/strings.xml'):
            strings = {x.get('name'): x.text for x in ET.parse(path).getroot() if x.tag == 'string'}
            for choice in ('system', 'light', 'dark'):
                if strings.get(f'settings_dark_mode_{choice}'):
                    self.assertTrue(strings.get(f'color_mode_{choice}'), (path.parent.name, choice))
