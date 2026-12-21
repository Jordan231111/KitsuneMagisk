# Frequently Asked Questions

### What should I do if Android keeps restarting after a module change?

A restart after a module update is a clue. It does not establish which change caused
the failure. Keep your backups and avoid deleting the whole module collection.

1. If the manager opens, disable the recent change in **Modules**. If several changes
   are involved, open **Home → Reboot → Safe mode** when available. Wait for the
   selection to be saved, then restart. If the state is unknown, reopen the menu
   to check it before relying on it. On MuMu, close and relaunch the guest completely.
2. If Android cannot finish starting, consult your device maker’s Safe Mode instructions.
   Kitsune can also detect volume-down early in startup on devices with a working
   input driver at that stage. Timing varies. Reaching Android Safe Mode alone
   cannot confirm that an [early module change](module-contract.md) was bypassed.
3. After a successful start, check **Modules** and the logs. Kitsune Safe Mode can
   disable modules and turn off Zygisk. Leave suspect changes disabled while you
   check compatibility. Re-enable known working changes individually and verify
   each restart.
4. If the device cannot reach recovery, use your verified original images and
   the manufacturer’s recovery procedure for the exact model and build. For an
   emulator, restore a known working backup of that guest. Follow the separate
   [System Mode recovery guidance](install.md#emulators) where applicable.

Removing every module is destructive and can discard configuration. Reserve it
for cases where you understand the loss and have a recovery plan.

### Q: Why is X app detecting root?

Magisk no longer handles root hiding. There are plenty of Magisk/Zygisk modules available that specifically provide these functionalities, please search around 😉

### Q: Magisk App shows Magisk Installed = N/A after an update but magisk su is still working.

If upgrading with App hidden (ie. you took the 'Hide the Magisk app' option), the stub app (for hiding Magisk) may remain while a full Magisk app is also installed. This creates a conflict and the full app fails to see or access root... Uninstalling and reinstalling the full app can fix this, but not if a hidden app (stub) still exists.

The solution is to check for a hidden stub app and remove it. It may not show up normally in your launcher homescreen any longer, but should be visible from general settings, Apps. The hidden app will be named 'Settings' (default) or whatever you named it during the hiding process. Note that it is possible to have multiple obfuscated apps present. Uninstall any iterations of the hidden app you find and try opening the full app again. If necessary, uninstall it and reinstall the full app matching the binaries installed. Typing magisk -c in a terminal emulator app will show the version and version code for Magisk binaries installed (despite Installed = N/A showing).

Additionally, if a 'second space', eg. Workspace, Parallel Space etc, or another sandboxed environment, eg. a Multiple User additional profile, Island app or similar, is set up, check that no iterations of Magisk (either hidden or full apps) are running within these environments.

### Q: After I take the 'Hide the Magisk app' option the app icon is broken.

When hiding the Magisk app, it will install a "stub" APK that has nothing in it. The only functionality this stub app has is to download the full Magisk app APK data into its internal storage and dynamically load it. Due to the fact that the stub APK is literally empty, it does not contain the image resource for the app icon.

When you open the hidden Magisk app, it will offer you the option to create a shortcut in the homescreen (which has both the correct app name and icon) for your convenience. You can also manually ask the app to create the icon in app settings.

### Which emulator setup should I use?

For development with a disposable Android Studio AVD, see the
[build guide](build.md) and [device checks](device-qualification.md).
The live setup is temporary. A cold-boot test needs a separate image and a
matching manager and backend. Preserve the original SDK image. Check
`./build.py emulator -h` and `./build.py avd_patch -h` for the respective inputs.

For a supported emulator that uses System Mode, follow the
[emulator installation guide](install.md#emulators) and make a backup first.
