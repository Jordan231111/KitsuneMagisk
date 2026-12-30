# Installing KitsuneMagisk

Download **app-release.apk** from the [KitsuneMagisk releases](https://github.com/Jordan231111/KitsuneMagisk/releases).
Install the manager APK, then follow the installation route for your device below.

The [compatibility table](../compatibility/TESTED.md) lists tested targets.
Physical-phone testing is [deferred](https://github.com/Jordan231111/KitsuneMagisk/issues/39).

## Updating an existing installation

- **0.1.0 (31031)** and **31026 Beta** can update in place to [0.1.1 (31036)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.1).
  Beta and Stable offer the same signed 31036 APKs. An explicit channel selection
  survives the upgrade. With no saved choice, 31036 defaults to Stable.
- **31024** uses a different certificate. Its Beta and Canary feeds expired on
  November 2, 2026. A clean reinstall can erase manager preferences.
  Follow the [clean manager reinstall procedure](update-service.md#signer-transition)
  for your installation route.

Updating the manager leaves the installed runtime in place. The 31036 app uses
Magisk compatibility code 31100. [The two numbers serve different purposes](build-info.md).

On Home, the app action updates the manager. To update an existing ordinary
boot-image installation, open the runtime installation options, select
**Direct Install**, wait for completion and restart the phone. **Boot ramdisk**
describes the expected boot layout. It does not verify a System Mode installation.

On an Android SDK emulator, **Update emulator runtime files** refreshes files in
the guest. The emulator still boots the ramdisk chosen on the host. To change
runtime versions, start it with the corresponding patched ramdisk, then check
the responding version on Home. Restarting with the old ramdisk keeps the old
runtime and can bring back the setup prompt. MuMu System Mode has a separate
restart procedure below.

**Original Lite users** should review the [Lite migration steps](hide-policy.md#qualified-configurations-and-remaining-gates)
before updating the runtime. Lite could apply its mode without saving that preference.
The manager cannot identify an old Lite installation from its database alone.

Switching from official Magisk, an older Kitsune package or a debug APK is a separate migration.
Follow the [package and signing transition](build-info.md#pr15-namespace-migration);
do not treat another root implementation as an ordinary in-place update.

For an Android system update, see [Updating Android](ota.md). The inactive-slot
option is reserved for an already installed OTA awaiting restart. Physical
inactive-slot testing is deferred.

## First installation on a phone

1. Back up your data. Check that your exact model supports bootloader unlocking and follow its
   manufacturer's procedure. Unlocking normally erases the phone.
2. Obtain the original firmware matching your model and installed software build. Keep an
   untouched copy for recovery. Confirm which image your device uses: usually `init_boot.img`
   on newer devices, otherwise `boot.img`. Devices without a boot ramdisk may use recovery.
3. Install this project's APK on the phone and copy the original image to it.
4. In the app, choose **Install → Select and patch a file**. Select the image and
   wait for success. Copy the exact `.img` file shown in the result to your computer.
   The name and folder depend on your settings.
5. Flash that patched image to the matching partition using your model's flashing instructions.
   Start the phone, open KitsuneMagisk and complete any additional setup it requests.

Patch the image on the device where it will be used. Do not flash another person's patched image
or guess the partition. The
[upstream installation guide](https://topjohnwu.github.io/Magisk/install.html)
explains fastboot, recovery and boot-layout differences; use the Kitsune APK for this fork.

### Image inputs on the development branch

Use **Select and patch a file** for a local image. **Download and patch a file** reads a
direct firmware URL. The server must support byte ranges. If it does not, download the
original file first and use the local option. Check the exact device and build before
starting. Existing public APKs may accept fewer formats.

Both routes recognize raw images, supported full OTA payloads, factory ZIPs and Samsung
AP TAR files. The reader prefers `init_boot.img` to `boot.img`. Random access to an inner
factory ZIP or `payload.bin` requires an uncompressed archive entry. Incremental OTAs that
need the old partition are unsupported. Allow space for the working copy and output.
The manager uses a new filename if the destination exists. Wait for the success
message and use the output location shown there. After an interruption, keep
the original firmware and avoid using any leftover `.partial` file. Check free
space before retrying. If a TAR contains duplicate boot images or a damaged
header, download a fresh archive for the same model and build. A recovery GPT
is recognized but cannot be written as an ordinary boot image.

On eligible Pixels and Googlebooks, the URL dialog can also show an official
firmware source. Check the model and build before using it. If Google requires
[acknowledgment of the factory-image terms](https://developers.google.com/android/images),
open the Google page and review them yourself. A matching URL is only filled
when you choose it. You can still paste a direct HTTPS URL or use a local file
if the catalog is unavailable.

#### Googlebook recovery files

Use the matching firmware and CPU architecture on a development device.
After verifying both partition tables and the complete source, Kitsune asks
before changing `init_boot_a`. Choose **Save to Downloads** or **Choose output
folder**. Android's local folder picker can save a new `.bin` file on a mounted
USB drive. Allow space for the expanded disk, about 19 GB for Mica or Moonstone.
FAT32 cannot store a single file that large. Keep the source available for a
second read. The manager checks the saved bytes before publishing the result.
After an interruption, discard any incomplete `.partial` file.

**Saving an image does not create bootable USB media.** The changed partition
no longer matches the factory signature. Verified Boot may reject the disk.
Kitsune keeps the original vendor recovery, verification and wipe policies.
Recovery may erase user data. Keep a separate stock image and use the
manufacturer's instructions for restoration. Physical boot and restoration
are unverified. Release builds do not offer raw drive erasure.

While the manager reads a local file or a firmware URL, choose **Cancel** (×)
to stop. Wait for **Cancelled** before leaving the screen or trying again.
The button disappears when patching starts. Device installation, slot updates
and recovery operations have separate completion and recovery steps.

If the archive has multiple matching images, the server changes the file, or
storage fills up, save the log and check the source and free space. Retry with
an intact original file. Never install a partial download or output.

### Samsung phones

Back up your data first. Initial installation wipes the phone and permanently
trips the Knox Warranty Bit. Check that your exact model and region support
the procedure before you start.

Samsung devices use the **AP firmware archive** from a matching Samsung firmware
package. Keep the complete original package for recovery. The
[upstream Samsung guide](https://github.com/topjohnwu/Magisk/blob/v31.1/docs/install.md#samsung-devices)
describes the third-party `samloader-rs` tool and distinguishes first installation
from an OS upgrade. Follow the section for your situation and use the Kitsune
APK. Do not use the generic fastboot steps above or restore individual stock
partitions afterward.

### Custom recovery

Renaming the APK to a ZIP remains an inherited installation route, but it is deprecated upstream
and is not qualified on physical devices in this fork. Prefer patching the correct firmware image.
See [upstream recovery instructions](https://topjohnwu.github.io/Magisk/install.html#custom-recovery)
for its restrictions.

## Emulators

**Use a disposable MuMu instance.** On one tested guest, the emulator’s own root
files remained missing after System Mode uninstall, even after re-enabling
built-in root. ADB still reported root access. Avoid this route on an instance
you rely on. [Uninstall investigation](https://github.com/Jordan231111/KitsuneMagisk/issues/129)

From code **31024**, enable the emulator’s built-in root, install KitsuneMagisk, grant root,
then choose **Install → System Mode**. Wait for completion and fully close and reopen the emulator.
The app checks compatibility automatically. If the option is missing after a permission
prompt, check the current session and the emulator’s writable system setting.
See [System Mode installation](system-mode/pr7-machine-qualification.md) for supported layouts.

On MuMu, fully close and reopen the instance. For automated tests, use the
player CLI. Avoid `adb reboot`. Under **Settings → System Mode**, `COMMITTED`
means boot verification is pending. `BOOT_VERIFIED` records a successful boot.
Check [current runtime status](faq.md#how-can-i-tell-whether-the-runtime-is-responding)
separately.
Phone fastboot instructions do not apply to MuMu. Android Studio AVD testing uses the separate
boot-image route described in [device testing](device-qualification.md).

## Uninstalling

Use **Uninstall** in the app and wait for completion before restarting.
System Mode keeps user modules, policies and scripts. Its recovery action is in the app. Legacy installations require their matching legacy
uninstaller or recovery procedure.
