# Internal Details

## Kitsune runtime

- On a patched boot image, `magiskinit` runs before Android init. Early module mounts
  require this stage and usable pre-init storage. When `/data` becomes available,
  `post-fs-data` checks safe mode and loads ordinary modules. The `late_start` stage
  runs service scripts. After Android reports boot completion, eligible modules can run
  a final, time-limited script. [Boot stages](#magisk-booting-process) ·
  [Early mount requirements](module-contract.md#early-mounting)
- For an SU request that needs consent, the daemon and manager verify each other.
  The manager shows the caller and collects the decision and any required Android
  credential confirmation. The daemon checks the response and deadline and saves
  any remembered policy before acknowledging it. [SU consent protocol](manager-contract.md#su-consent-and-authentication)
- The module installer stages a complete update for activation at the next boot.
  The core preserves the disabled state across upgrades and applies enabled modules
  in module-ID order. Safe mode disables installed and pending modules. The module
  contract describes interrupted updates, removal and recovery. [Module lifecycle](module-contract.md)

## File Structure

### Paths in "Magisk tmpfs directory"

Magisk will mount a `tmpfs` directory to store some temporary data. For devices with the `/sbin` folder, it will be chosen as it will also act as an overlay to inject binaries into `PATH`. From Android 11 onwards, the `/sbin` folder might not exist, so Magisk will use `/debug_ramdisk` as the base folder.

```
# In order to get the current base folder Magisk is using,
# use the command `magisk --path`.
# Binaries like magisk, magiskinit, and all symlinks to
# applets are directly stored in this path. This means when
# this is /sbin, these binaries will be directly in PATH.
MAGISKTMP=$(magisk --path)

# Magisk internal stuffs
INTERNALDIR=$MAGISKTMP/.magisk

# /data/adb/modules will be bind mounted here.
# The original folder is not used due to nosuid mount flag.
$INTERNALDIR/modules

# The current Magisk installation config
$INTERNALDIR/config

# Partition mirrors
# Each directory in this path will be mounted with the
# partition of its directory name.
# e.g. system, system_ext, vendor, data ...
$INTERNALDIR/mirror

# Root directory patch files
# On system-as-root devices, / is not writable.
# All pre-init patched files are stored here and bind mounted.
$INTERNALDIR/rootdir
```

### Paths in `/data`

Kitsune keeps installed modules, pending updates and authorization records in
`/data/adb`. On devices with file-based encryption this storage can be available
before the user unlocks the device. Treat its contents as private.

```
SECURE_DIR=/data/adb

# Folder storing general post-fs-data scripts
$SECURE_DIR/post-fs-data.d

# Folder storing general late_start service scripts
$SECURE_DIR/service.d

# Magisk modules
$SECURE_DIR/modules

# Complete pending installs and updates, activated on the next boot
$SECURE_DIR/modules_update

# Database storing settings and root permissions
MAGISKDB=$SECURE_DIR/magisk.db

# All magisk related binaries, including busybox,
# scripts, and magisk binaries. Used in supporting
# module installation, addon.d, the Magisk app etc.
DATABIN=$SECURE_DIR/magisk

```

## Magisk Booting Process

### Pre-Init

`magiskinit` will replace `init` as the first program to run.

- Early mount required partitions. On legacy system-as-root devices, we switch root to system; on 2SI devices, we patch the original `init` to redirect the 2nd stage init file to magiskinit and execute it to mount partitions for us.
- Inject magisk services into `init.rc`
- On devices using monolithic policy, load sepolicy from `/sepolicy`; otherwise we hijack nodes in selinuxfs with FIFO, set `LD_PRELOAD` to hook `security_load_policy` and assist hijacking on 2SI devices, and start a daemon to wait until init tries to load sepolicy.
- Patch sepolicy rules. If we are using "hijack" method, load patched sepolicy into kernel, unblock init and exit daemon
- Execute the original `init` to continue the boot process

### post-fs-data

When `/data` becomes available, the daemon checks for Safe Mode. On a normal
boot it runs general scripts, processes pending module changes and starts
`post-fs-data.sh` before ordinary module mounts. A disabled module stays
disabled across an update. The [module contract](module-contract.md#installation-and-ordinary-mounts)
describes interrupted activation and recovery.

### late_start

During `late_start`, general service scripts and eligible modules' `service.sh`
scripts start in parallel with the rest of Android startup.

### boot-complete

When Android reports boot completion, the daemon resets its failed-boot
counter. Outside Safe Mode it starts a separate worker for eligible modules'
`boot-completed.sh` scripts. The [boot script guide](guides.md#boot-scripts)
lists the time limits for each stage.

## Resetprop

By default, [`resetprop`](tools.md#resetprop) reads the current in-memory value.
Android can also keep a saved copy of a `persist.` property. For a single
property, `-p` checks that copy if the live value is missing. Uppercase `-P`
reads only the saved copy. The two values can differ, so compare both when
diagnosing a setting that changes after restart.

Wait mode checks the live property. With only a name, it returns as soon as
the property exists. With an old value, it waits until the live value differs
from that value. A property change alone does not confirm that a service has
finished starting.

## SELinux Policies

Magisk will patch the stock `sepolicy` to make sure root and Magisk operations can be done in a safe and secure way. The new domain `magisk` is effectively permissive, which is what `magiskd` and all root shell will run in. `magisk_file` is a new file type that is setup to be allowed to be accessed by every domain (unrestricted file context).

Before Android 8.0, all allowed su client domains are allowed to directly connect to `magiskd` and establish connection with the daemon to get a remote root shell. Magisk also have to relax some `ioctl` operations so root shells can function properly.

After Android 8.0, to reduce relaxation of rules in Android's sandbox, a new SELinux model is deployed. The `magisk` binary is labelled with `magisk_exec` file type, and processes running as allowed su client domains executing the `magisk` binary (this includes the `su` command) will transit to `magisk_client` by using a `type_transition` rule. Rules strictly restrict that only `magisk` domain processes are allowed to attribute files to `magisk_exec`. Direct connection to sockets of `magiskd` are not allowed; the only way to access the daemon is through a `magisk_client` process. These changes allow us to keep the sandbox intact, and keep Magisk specific rules separated from the rest of the policies.

The full set of rules can be found in `sepolicy/rules.cpp`.
