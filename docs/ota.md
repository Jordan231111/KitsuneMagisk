# Updating Android with KitsuneMagisk

A system update changes Android on your device. A [manager update](update-service.md)
replaces the app. Installing a new APK alone does not update Android or the installed
backend.

**Physical inactive-slot updates remain unverified in this fork.** See
[the tested targets](../compatibility/TESTED.md) and [the open device checks](https://github.com/Jordan231111/KitsuneMagisk/issues/39).
The steps below describe the manager's ordinary boot-image installation route.
System Mode, Samsung devices and recovery disks need their own procedures.

## Before you start

- Back up your data and keep the manufacturer's original firmware for the exact
  model, region and installed build. Check that you can restore it if startup fails.
- Read the device manufacturer's update instructions. Check whether the device
  uses [A/B slots](https://source.android.com/docs/core/ota/ab). Stop if the layout
  is unclear or if the updater has already restarted the device.
- For an ordinary installation with a matching backup, open **Uninstall → Restore
  images** before starting the update. Wait for success. If the backup is missing,
  restoration fails or another partition has been modified, use the manufacturer's
  recovery procedure before proceeding. Avoid rebooting between restoration and
  the update if you intend to use the inactive-slot route.

## A/B devices

1. Start the system update from Android Settings. Let installation and optimization
   finish. Wait until Android offers to restart.
2. Before restarting, open **Install → Install to inactive slot (After OTA)** in
   KitsuneMagisk. Use this option only for the completed, pending update. Read the
   confirmation and check the reported target slot.
3. Wait for the manager to confirm installation and slot selection. If it cannot
   identify, verify or activate the other slot, save the log and stop. Avoid
   guessing a partition or repeating the operation against a different slot.
4. On success, return to **System Updates** and use Android's **Restart** button.
   After startup, check the Android build number, the installed backend version
   and your settings. If the device reverted to its previous build, keep the log
   and check the update status before doing anything else.

## Other devices and inputs

- **Single-slot devices** have no inactive slot. Follow the manufacturer's stock
  update procedure. If needed, use the [installation guide](install.md) with
  original images from the newly installed build.
- **Samsung devices** use the [Samsung firmware procedure](install.md#samsung-phones).
- **System Mode** has a separate [maintenance and recovery path](install.md#emulators).
  The ordinary inactive-slot installer rejects an active System Mode installation.
- **Googlebooks** can show an official recovery source on the development branch.
  A recovery disk is a whole device image. [Recovery file output](install.md#googlebook-recovery-files)
  replaces only `init_boot_a` and checks the saved image. It preserves vendor
  recovery behavior, including possible data loss. It does not install an OTA.

Reading a [full OTA ZIP as a file](install.md#image-inputs-on-the-development-branch)
extracts an image for patching. It does not install the system update. Incremental
payloads that require data from an earlier installation are unsupported.
