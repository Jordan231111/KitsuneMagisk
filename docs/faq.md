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

### What do MagiskHide, SuList and Superuser control?

Kitsune retains MagiskHide. In MagiskHide mode, selected processes lose
Magisk and module mounts when the policy is applied. SuList reverses the
selection. Selected processes keep those mounts and other processes lose
them, subject to [system and recovery exceptions](hide-policy.md#selection-and-ownership).
The list applies across Android profiles.

Selection alone never grants root. **Superuser** controls permission to use
root. **Zygisk** provides injection for compatible modules. **Hide the Magisk
app** changes the manager package. None of these controls guarantees that an
app will accept a modified device.

### How can I tell whether the runtime is responding?

Kitsune Mask 0.1.0 shows Android app code **31031** and Magisk compatibility
code **31100**. That difference is expected. A version on Home can reflect
an earlier check.

In 0.1.1, use **Refresh runtime status** on Home or **Refresh** under
**Settings → System Mode**. The app checks the runtime and installation
record separately. **Last response** refers to an earlier check.
On 0.1.0 the System Mode refresh reads only the installation record.
`COMMITTED` means boot verification is pending. `BOOT_VERIFIED` records a
successful boot. Neither establishes that the runtime is responding now.

If a status read fails, retry it. If you have a terminal where the Kitsune
command is available, [`magisk --daemon-version-json`](build-info.md#runtime-queries)
queries the running daemon without starting it. A missing command or denied
access leaves the result unknown. If the problem persists, note the exact
error and build. Open **Logs** and select **Runtime** (**KitsuneMagisk Next** in
0.1.0) if there are two tabs. **Save log** writes the visible log.
**Export diagnostics** saves a separate local report. Review it before sharing. Avoid removing apps or clearing data on
the basis of a failed check alone.

### Why did the launcher icon change?

**Hide the Magisk app** installs a small proxy app with a separate launcher
identity. It verifies and loads the manager. On supported launchers,
**Settings → Add shortcut to home screen** offers a recognizable shortcut.
The [manager recovery guide](manager-contract.md#historical-manager-behavior)
explains what **Restore the Magisk app** does and which preferences transfer.

### Which emulator setup should I use?

For development with a disposable Android Studio AVD, see the
[build guide](build.md) and [device checks](device-qualification.md).
The live setup is temporary. A cold-boot test needs a separate image and a
matching manager and backend. Preserve the original SDK image. Check
`./build.py emulator -h` and `./build.py avd_patch -h` for the respective inputs.

For a supported emulator that uses System Mode, follow the
[emulator installation guide](install.md#emulators) and make a backup first.
