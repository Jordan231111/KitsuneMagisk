# Device testing

The [compatibility table](../compatibility/TESTED.md) records exact tested targets and APKs.
The PR16 release record identifies the APKs and tests for release 31024.
The PR15 audit covers the earlier candidate and its additional virtual targets.
[Release 31024 evidence](release-pr16.json) · [PR15 requirement audit](device-pr15/requirements-audit.md)
Physical-phone testing is [deferred](https://github.com/Jordan231111/KitsuneMagisk/issues/39).

## User and package identity

The instrumentation driver defaults to user 0. On an HSUM guest, confirm headless mode
with `adb -s "$ANDROID_SERIAL" shell cmd user is-headless-system-user-mode` and check
`am get-current-user` on the same serial. Install the matching manager and instrumentation
APKs for that user. Set `AVD_INSTRUMENT_USER` explicitly for `run_instrumentation`.
The driver rejects a stale foreground user and checks every requested selector. Confirm
the installed paths and hashes with `pm path --user` and retain the user, boot ID and
crash buffer for each run. User 0 and a human profile are different test targets.

### Reading instrumentation coverage

An unmet assumption is one skipped method invocation. Counts include debug
and optimized builds, and some classes also run under a second manager identity.
Each successful invocation of the instrumentation driver appends validated
method names to `instrumentation.jsonl` in the qualification directory.
Count `passed` and `unmet` separately. A missing result is not a pass.

The [previous matrix](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/51749493834)
reported 460 unmet assumptions across 13 methods.

| Cases | Previous count | What to check |
|---|---:|---|
| Unverified bootstrap authorization | 108 | The negative authorization check requires a distinct package and a specific policy state. Keep it conditional. |
| Existing update directory during file patch | 108 | Run the same preservation assertions on ordinary and managed installations. Passing on an ordinary guest does not qualify System Mode. |
| Global early file | 54 | Use a separate Cuttlefish boot with no competing module. Require a different boot ID and a read from the unprivileged app. |
| Pre-init manifest and failed publication | 56 | Use mapped v2 storage where available, including on older guests. |
| Early consumer and early mount cleanup | 56 | Both require the Android 11 or later early boot fixture and pre-init. |
| Boot-completed callback and pending module state | 24 | Use a script-only module below API 26. |
| Module overlay and module-root API | 24 | The overlay fixture requires API 26 or later. |
| LSPosed compatibility | 26 | The fixture supports APIs 28 through 37 except 32-bit x86. |
| Module policy rule | 4 | Both API 28 images lacked the normal pre-init route. |

The global file fixture runs last in each disposable Cuttlefish variant,
after the ordinary suite. It can also be run on a disposable API 23–29 SDK
guest with verified mapped v2 storage. Run `.Environment#prepareGlobalEarlyReader`,
sync and cold-start the same guest with the same image, confirm that the
boot ID changed, then run `.Environment#testGlobalEarlyApplicationRead`.
A successful application read after boot does not prove init service timing.
The setup refuses an existing global directory.
The next variant starts with fresh userdata. Do not reuse that test guest.

### Bootstrap authorization

On the disposable secondary manager, the runner explicitly requires
`.BootstrapAuthorizationTest#missingPayloadDeniesNewRequest` and
`.BootstrapAuthorizationTest#malformedPayloadDeniesNewRequest`. Each checks
a fresh client before and after the interruption, requires a permission
denial during it, and restores the original file in a finally block.
Do not run these destructive fixture steps on a personal installation.

On a disposable MuMu guest, confirm the CLI instance, port and boot ID first.
Pass that ID as `MUMU_TEST_BOOT_ID` to `run_tests` for this boot only. The
runner checks the disposable port and boot, and the instrumented app requires
System Mode, the MuMu init service and the same boot ID. The SDK and Cuttlefish
path still requires the standard Android emulator flags.

Count these two security cases separately from the historical conditional
test, which also requires a specific visibility-policy configuration. The
ordinary installation has no separate bootstrap payload. The guest capability
check independently verifies the pre-init status, the script-only fixture on
older kernels, and non-installation of the unsupported module fixture.

Use independent fresh guests to compare differently signed debug and production APKs.
A rapid uninstall and reinstall under a different UID can race pending broadcasts on
API 35. The [observed failures](https://github.com/Jordan231111/KitsuneMagisk/issues/43#issuecomment-7694070570)
remain open. A clean run does not resolve that transition. Verify a same-signer upgrade
without uninstalling. Keep the native crash gate and reject manager crashes even when
instrumentation reports success.

## What a virtual device proves

For 31033, disposable AVDs and Cuttlefish are accepted as simulated
phone targets. Report the actual installation and recovery route for each image.
For example, patching an SDK ramdisk and completing Direct Install against a virtual
`init_boot` exercise different workflows. A real OTA or recovery test requires that
workflow to run on the recorded target. MuMu’s writable System Mode has its own
acceptance record. [Runtime matrix](release-policy.json)

An AVD profile changes simulated hardware settings. A profile named Pixel or Samsung still uses
an emulator kernel and SDK image; it does not reproduce that phone's bootloader, partition layout,
firmware, encryption or recovery. See [Android's AVD model](https://developer.android.com/studio/run/managing-avds)
and [Cuttlefish](https://source.android.com/docs/devices/cuttlefish).

Record the exact source, APK hash, image, ABI, page size, SELinux state and distinct cold-boot IDs.
Builds, synthetic image fixtures and repeated observations from one boot cannot replace runtime
qualification. Module installation alone does not prove hiding, audio, charging or attestation;
those results belong in the [module matrix](module-compatibility.md).

## Firmware archive checks

Install the candidate manager and its matching instrumentation APK on a disposable
online guest. Check the serial, current Android user and installed APK hashes first.
Run `ANDROID_SERIAL=emulator-5576 scripts/env.py bash scripts/avd.sh app-test`
with your guest’s actual serial. This command keeps the installed packages intact.
It runs the small TAR round trip and the [external firmware fixtures](../app/core/src/main/java/com/topjohnwu/magisk/test/FirmwareArchiveTest.kt)
from upstream v31.1. The tests use HTTP ranges for the factory and full OTA ZIPs and
stream a trimmed Samsung AP archive. They compare the extracted image size and
SHA-256 with fixed references. Use the clean baseline for each signer. Record network
failures separately and keep all failed attempts. These checks require access to
the upstream test files. CI also runs the offline archive tests.

Exercise **Cancel** during a file-only transfer with a stalled provider and a
stalled HTTP range. Confirm that the terminal shows **Cancelled** after cleanup,
no partial output remains, the original and any previous output still match
their hashes, and a second read can start immediately. Repeat after activity
recreation. Confirm the action disappears before patching and is absent for
direct installation, module operations, uninstall and recovery.

On disposable guests, also check these process boundaries in each variant.

1. Use a local TAR containing two inert `boot.img` entries. Open the system
   picker, allow Android to reclaim the background manager and verify the
   old process is gone. Select the archive. Check for a different manager PID,
   the duplicate-image error and unchanged Downloads contents. Open the picker
   again and cancel. On devices that expose image options, check that edits
   survive the round trip and hidden settings keep their device defaults.
2. Hold a test HTTPS response open. After the cancel control appears, background
   the manager, reclaim the process and resume the same task. Verify **Failed!**,
   no second request at the test server and an unchanged output directory.
   Repeat after an explicit cancellation. The restored result must be **Cancelled**.
3. While that terminal is open, request Install, then Settings, then an ordinary
   launcher resume. Back should reveal Settings. Returning to Home must leave
   the Install dialog closed.

For a successful image, compare the output after closing the stream and verify
the displayed destination. During writing, check the pending MediaStore row on
Android 11 and later or the separate partial file on older releases. Repeat with
an existing destination. Preserve that file and verify its digest on every path.

Run `ANDROID_SERIAL=emulator-5576 scripts/env.py bash scripts/avd.sh recovery-test`
separately on an unmetered connection. This reads the upstream Mica recovery ZIP
(build 16471258, 7.60 GB) and streams 19,230,966,272 bytes to a digest sink.
Check both partition tables, the two upstream partition hashes and whole-image
equality. It uses a separate 30-minute budget for the large transfer. It never
writes a USB device. This checks archive integrity only. Separately test the
manager's interactive file output from both local and HTTPS inputs. Cancel
the destination prompt, verify no output, then save a new file. Compare
every byte outside `init_boot_a` and verify the displayed SHA-256.

Only debug builds on Googlebooks with a single suitable drive offer raw
USB review. Use dedicated expendable media with known contents. Permission
opens the preview only. Check the path, vendor and product IDs, capacity and
image digest before typing the erase confirmation. Test denial, detachment,
replacement, cancellation, short I/O and independent readback. Never retry
automatically or count an interrupted transfer as successful.
The transport rechecks capacity, inquiry data, the first 34 sectors and the last
33 sectors before writing. This also catches changes confined to the backup GPT.
Identical samples cannot prove that a removable card is the original. Keep
ambiguous targets unavailable and test physical removal before enabling raw
output in release builds. Hardware recovery and a verified physical write remain open.

For a host-only round trip, set `KITSUNE_MICA_RECOVERY_ZIP` to the absolute
path of that ZIP and allow at least 40 GiB of temporary space in addition to
the archive. From `app/`, run
`../scripts/env.py ./gradlew :core:testDebugUnitTest --rerun-tasks --tests '*RecoveryGptProcessorTest.archiveRoundTripMatchesAnIndependentZipReader'`.
The test compares the independent ZIP reader, both extracted partition hashes
and the full staged file. It then exercises the bulk transport using a second
temporary file, flushes once and reads every byte back. Both files are removed.
With the variable unset it uses a small synthetic archive. No USB device is required.

For the independent Moonstone build 17068098 replacement check, set
`KITSUNE_MOONSTONE_RECOVERY_ZIP` to its local recovery ZIP and run the same
command with `--tests '*RecoveryGptProcessorTest.fullDiskChangesOnlyTheSelectedExtentAndSurvivesTransfer'`.
The test verifies the pinned source, writes inert fixture bytes, compares
the complete output with an independent ZIP decoder, then flushes and reads
back a second scratch file. Never attempt to boot a test fixture.

## Reproducing the checks

Cuttlefish CI uses the Android 17 `aosp_cf_x86_64_only_phone-userdebug` image and host
archive from build `16644040`, with Debian `cuttlefish-base` 1.2.0. Set `CF_HOME` to
a new or empty directory when running `scripts/cuttlefish.sh download`. The harness verifies
all three SHA-256 digests and retains their source URLs with the qualification records.
A stock control confirmed three distinct boots with the same fingerprint. The live group
configuration selected the original `init_boot.img` for the first boot and a separately
named, byte-identical copy for the clean restart and resume. The 17087704/1.57.15 pair
booted stock but rejected the per-image override used by Direct Install.
[Stock control](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/47949465602/job/147083442563) ·
[Override failure](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/47949465602/job/147083442215)

Use `scripts/env.py` for standalone tools. `scripts/avd.sh test API TYPE` patches a copy of the
SDK ramdisk and runs debug/release setup, SU, modules, Hide/SuList, providers, manager migration
and recovery. It closes and restarts the owned emulator process without overwriting the SDK ramdisk.

Configure each disposable instance with:

- `MAGISK_AVD_DEVICE`: installed hardware profile.
- `MAGISK_AVD_NAME` and `MAGISK_AVD_PORT`: unique instance name and port.
- `AVD_QUALIFICATION_DIR`: output directory for guest and boot records.
- `AVD_BOOT_FIXTURES=1`: MagiskBoot fixture tests.
- `AVD_STRESS_ITERATIONS=8` and `AVD_STRESS_PARALLEL=6`: 48 concurrent-root test requests per variant.
- `AVD_DISABLE_STORE_UPDATES=1`: optional disposable Play Store image control, recorded in
  `store-updater-state.txt`. This prevents guest updates from interrupting tests, not production updates.

`scripts/env.py python3 tools/boot_qualification.py --serial SERIAL --apk APK --output REPORT`
checks boot headers v0–v4, init_boot/vendor_boot, original-init restoration, kernel preservation,
Vivo/Samsung signatures, compression and AVB1 signatures against independent tools.
It does not boot an OEM kernel. Temporary signing keys and guest fixtures must be removed.

`scripts/env.py python3 tools/device_qualification.py render --check` verifies the generated
compatibility outputs against `docs/device-pr15.json`. Missing evidence, reused boot IDs, dirty
sources and unsupported status changes fail validation.

### Performance samples

Finish manager setup on an unlocked disposable guest before sampling.

```sh
python3 tools/device_performance.py --serial SERIAL --runs 3 > performance.json
```

Each run force-stops the stock manager, opens its launcher activity and records Android's
`TotalTime` in milliseconds. Two seconds later it samples the manager process's proportional
set size (PSS) in KiB. The JSON includes the installed APK's SHA-256 and embedded build
identity, the guest image fingerprint and the kernel boot ID. Compare samples taken on the
same image, boot route and host workload. Collect separate boot IDs for repeated boot timings.
[Android startup timing](https://developer.android.com/topic/performance/issues/launch-time) ·
[Android memory measurements](https://developer.android.com/tools/dumpsys#meminfo)

`screen_enable_ms` is the guest uptime when Android requests screen enablement after boot.
`mount_test_boot_completed_ms` times the repository's `mount_test/boot-completed.sh` hook
from its logged start through successful exit by the same worker. Missing or ambiguous
markers produce `null`.

Two additional durations use the daemon’s monotonic clock in microseconds. Both
require a matching clean manager and backend. The records must all belong to
one daemon PID, confirmed again at the end of sampling. The daemon repeats each completed
duration at boot completion in case both early log entries have rotated out.
When early markers remain, require one ordered pair from the same process and
thread. Any later record must have the same PID and duration. A missing scan,
failed scan, partial pair or conflicting records produce `null`. A measured zero
is distinct from a missing measurement.

- `module_apply_us` covers the combined filesystem pass after module discovery
  and post-fs-data scripts, through return from the final mount operation.
  It excludes earlier staging, scripts and asynchronous services. The elapsed
  time alone cannot establish that every mount succeeded.
- `app_inventory_us` covers the complete installed-app directory scan used to
  check saved authorization records. Empty policy tables can skip this scan.
  The value excludes database reads, deletions, later rescans and unrelated package lookups.

Compare fresh boots using an empty configuration and an inert test module.
Record the configuration separately, without package lists, file paths or
commands in the samples. Check for boot errors independently.

[Android boot event](https://android.googlesource.com/platform/frameworks/base/+/refs/heads/main/services/core/java/com/android/server/wm/ActivityTaskManagerService.java) ·
[Module hook implementation](../native/src/core/scripting.cpp)

One API 37 ARM64 AVD cold boot with 16 KiB pages and a manager-patched ramdisk reached
screen enablement at 19,283 ms. Three successive cold manager launches took 1,070, 1,179
and 1,178 ms, with PSS of 46,197, 46,625 and 46,589 KiB respectively. The boot log had
no matching module-hook pair. The guest used SDK image build `16571990`, boot ID
`11208cae-d717-4468-8300-f2cfd55514d7` and release 31025 from `1dc6ef84b66a`
with APK SHA-256 `9f24954880349edba7b1bbf8b740ad5c0cdba148e3b73391f24170d48696493d`.

### MuMu

Create a fresh disposable instance with `mumutool` for each signer. Leave Android
Device-1 and all other permanent instances untouched. Do not back up or copy
guest disks or settings. Use the [release evidence format](release.md#disposable-guest-evidence).

1. Verify the new instance ID, bundle path and CLI-reported ADB port before every
   operation. Use only that explicit serial. Enable writable storage and vendor root
   for initial setup. Record the stock path checks, settings, fingerprint and boot ID.
2. Install System Mode from the manager. Disable vendor root before testing the installed
   runtime. For each cold start fully close the guest with `mumutool`, wait for it
   to stop and open it again. Recheck the port, Android boot ID and daemon response.
   Never use `adb reboot` on MuMu.
3. Use the in-app uninstall. Restore the original vendor-root setting on the stopped
   test guest, cold-start it and compare the stock checks. Verify the daemon and
   managed files are absent. Retain failures and logs. Close and delete only the
   disposable guest and verify deletion. Keep the installer's recovery journal
   and rollback checks intact.

### BlueStacks and Waydroid

The [BlueStacks lifecycle](device-pr15/bluestacks-lifecycle.json) uses a disposable instance and
an external bootstrap tool, which is not redistributed. Its experimental host-initramfs adapter
(`tools/system_mode/host_image.py`) verifies APK/ARM payloads and preserves unrelated archive
entries. Stop players before publishing an image and retain a verified factory restore.
This route begins at post-fs-data; it does not qualify pre-init mounting, Direct-System,
inactive-slot OTA or recovery installation.

The [Waydroid lifecycle](device-pr15/waydroid-lifecycle.json) covers one Android 13/Waydroid 1.6.2
tuple with a lab init fixture and SELinux absent. It does not qualify a production installer or
other kernels. Neither result is a vendor-wide support claim.

## Compatibility changes and remaining boundaries

The implementation records retain the fixes and their exact test inputs:

| Area | Record |
| --- | --- |
| Native child exit status | [Regression and controls](device-pr15/child-exit-status.json) |
| Long/read-only properties and notifications | [Property overrides](device-pr15/property-overrides.json), [resetprop comparison](device-pr15/resetprop-comparison.json) |
| Bootstrap root and detached setup completion | [Live setup](device-pr15/live-setup.json) |
| Early mounts, policy parsing and module partitions | [Module contract](module-contract.md), [PR14 checks](module-pr14.json) |
| Hidden-manager registration and SU consent | [Manager contract](manager-contract.md), [CI acceptance](device-pr15/ci-acceptance.json) |
| Upstream fixes and Android-compatible AVB1 signing | [Applied changes](device-pr15/upstream-fixes.json) |
| Module and third-party hiding limits | [Compatibility matrix](module-compatibility.md), [signing diagnosis](device-pr15/shamiko-signing-identity.json) |

System Mode requires Android 7.1/API 25 or later, root and a writable system filesystem.
Recovery-ZIP `SYSTEMMODE` and automatic managed `addon.d` replay remain unsupported; use the
app to check the running target and select the correct boot strategy after an image change.
Ordinary Magisk recovery and `addon.d` remain separate routes.

Physical GrapheneOS (`ZYG-003-device`), legacy Sony (`BOOT-006`), A/B OTA (`ORD-003`) and recovery
ZIP/stock restoration (`ORD-004`) remain unqualified. The [feature ledger](port-ledger.md) tracks
these physical claims separately from the local qualification of codes 31025, 31031 and 31033. A Mac host reboot and commercial-emulator
version upgrade also remain unqualified.

## CI controls and unresolved failures

[CI acceptance](device-pr15/ci-acceptance.json) retains failed attempts as well as passing repeats.
The native-crash gate remains active; an unchanged-artifact retry does not prove a failure fixed.
Unexplained virtual-device failures are tracked in
[#43](https://github.com/Jordan231111/KitsuneMagisk/issues/43), and System Mode qualification drift in
[#46](https://github.com/Jordan231111/KitsuneMagisk/issues/46).

[SDK boot controls](system-mode/sdk-native-boot-controls.md) define the narrowly matched stock
crash exceptions. The [Android 9 fixture](device-pr15/ci-api28-composer-fixture.json) changes a
copied vendor init rule to preserve composer restart ordering. Its passing results apply to that
modified lab image; the unmodified image remains unqualified. Android 6 controls verify persisted
setup state before cold boots and framework restarts. Root/unroot transitions verify the observed
UID after reconnecting. No test timeout or crash gate is relaxed to obtain a pass.

Remove disposable instances, probes, backups and build outputs after verification. Preserve shared
SDK inputs, unrelated devices and permanent signing material. Historical [PR15 cleanup](device-pr15/cleanup.json)
and current [PR16 cleanup](release-pr16.json) identify what was restored and removed.
