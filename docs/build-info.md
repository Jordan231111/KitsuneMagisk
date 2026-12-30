# Kitsune build identity and migration (PR9)

`kitsune-build.json` is the reviewed product specification. `tools/build_info.py` combines it
with the actual Git source state; Python builds and standalone Gradle builds call that same
generator. Kotlin, C++/Rust, installer scripts and APK assets consume its output. Identity
overrides in `config.prop` or `magisk.versionCode` are rejected.

| Field | Current contract |
|---|---|
| Release qualification | The [31036 receipt](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.1/release-info.json) lists the two exceptions for this exact build. New builds require [fresh qualification](release.md). |
| Latest release | [0.1.1](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.1), Android code 31036, released on Stable and Beta |
| Android app code | Monotonically increasing `app_version_code` in [kitsune-build.json](../kitsune-build.json). Code 31025 introduces the shared production signer. |
| Package | `io.github.jordan231111.magisk`; see the one-time namespace migration below |
| Upstream | Official `v31.1`, commit `0972f67d97f9b6302b67c5171283330c74114b4a` |
| Module compatibility epoch | `31100`, independent of the Android upgrade code |
| Manager/daemon protocol | `1`; independent of both upgrade and module codes |
| Build channel | `next-system`. Signed channel metadata determines what the updater offers. |
| Source | Full commit, dirty flag and content digest; dirty builds carry `-dirty` |
| Build ID | SHA-256 of the complete generated identity, including source and variant |
| Tags | `kitsune-canary-<full-commit>` for development; `kitsune-v<product-version>` otherwise |
| Signer | Actual verified certificate SHA-256 in the artifact report, together with APK hash/size |

The generator verifies the pinned upstream ancestor and its compatibility code, and checks the
upstream tag when present. Fresh fork clones need no separately fetched tags; the artifact gate
also checks the version/commit against the reviewed baseline. It rejects dirty submodules.
Re-editing a file at the same HEAD changes the build ID.
Generated files are rewritten only when their content changes. Packaging rejects native binaries
from a different source state or variant. The final artifact verifier compares the generated JSON,
manifest, shell variables, every ABI's native identity, APK comments, embedded stub and signers.
The signer describes the signed artifact, rather than claiming a certificate before signing.

## Runtime queries

```sh
magisk --version-json          # The invoked binary, no daemon required
magisk --daemon-version-json   # The running daemon; never starts one
magisk --features              # Compiled Kitsune capabilities, one per line
```

The daemon request uses a reserved value outside the historical request range. Existing request
numbers are unchanged. An old daemon rejects the request, rather than treating it as another
fork's privileged command. A manager encountering a legacy daemon can still offer an explicit
installation; equal `31000` values are no longer evidence that manager and runtime match.
Known incompatible protocols cannot be presented as an active supported runtime. Environment
repair requires the running daemon's build/protocol to match the installed utility payload.
Release daemon manager validation uses the Android app code and protocol, independently of the
module epoch, while retaining the existing signer checks. An incompatible code/protocol is refused
without uninstalling the manager or deleting its data; it is distinct from a signer failure.

The feature list identifies capabilities compiled into the installed binary. Release and debug
builds both provide transactional System Mode from code 31023 and direct in-app installation
from 31024. An installation still requires clean source, user consent and a supported target.
The artifact gate compares the capabilities embedded in both APKs, their native and asset inventories,
and their installer and recovery scripts. The generated build ID differs by variant. Release also
ships Android startup profiles. UI and device testing verify behavior beyond these packaging checks.
Both managers expose ordinary user logs, settings and consent controls. Debug adds developer tracing
and a signed local manager-loading path for stub development. The production daemon enforces its
manager certificate checks. The original project also ran its device tests on both variants.
[Original device harness](https://github.com/Jordan231111/KitsuneMagisk/blob/8e854f378ebabe427f02d65615ddee57af5b53d0/scripts/avd_test.sh)
[Build specification](../kitsune-build.json) · [System Mode](system-mode/pr7-machine-qualification.md)

Module authors can test for an exact identifier in the output of `magisk --features`. An
unknown option or absent identifier means unavailable. Check running settings and route
eligibility separately, particularly for early mounting. Ordinary upstream module guards read
`MAGISK_VER_CODE` or `magisk -V`. The module epoch tracks the tested upstream API and stays
independent of Android package upgrades. [Module contract](module-contract.md)

## Production signer transition

Android requires a clean manager reinstall between these two signers. Both builds use
`io.github.jordan231111.magisk`. Installed 31024 managers and clean stubs pin the
original certificate. The shared production certificate first shipped with Beta 31026 in a separate signer namespace.

| Build | Production certificate SHA-256 |
|---|---|
| Published 31024 | `9b09eb317c96036185884700d9584e63cc4a2a288825a0172633ba7bfe222ec6` |
| Shared signer for 31025 (private), 31026, 31031 and 31036 | `5486b776291d98b9bc5a70586b9af89afce8674fd462889238c0ebd99786a1c1` |

You can inspect a downloaded APK with `apksigner verify --print-certs app-release.apk`.
Check the certificate SHA-256 against the matching row above. The file's own
SHA-256 is a separate value and must match the release record.

Preserve recovery material and the previous APK before migrating. Use the release’s
installation guide for the matching manager and backend, then review app preferences,
permissions and root grants. The older acceptance records keep their original signer and
APK identities. [Installation](install.md) · [Reinstall and update-feed transition](update-service.md#signer-transition)

## PR15 namespace migration

PR15 moves the maintained manager to `io.github.jordan231111.magisk` at the
maintainer's request. Both the previous and new IDs follow Android's application
ID rules; the number of dots was not a compatibility defect. Android treats this
as a separate application, with a new UID, private settings and permissions.
It is not an in-place APK update. Historical evidence below retains its original
package names and artifact hashes.

Restore a hidden manager using that manager before migrating. Keep an external
recovery copy and the previous APK. For ordinary patched-boot installs, install
the new manager, approve its root request using the old manager, and explicitly
install the matching new backend using the normal supported installation route.
After a cold boot, verify root requests reach the new manager before removing
the old manager application. Do not use Complete uninstall merely to remove the
old application: that operation removes the root backend.

For managed System Mode, use the old manager’s Complete uninstall and its recovery
procedure first. Once the clean target has booted, install the new manager and select
System Mode. The new installer checks the running target. Module files and daemon
policies follow the backend’s preservation rules. The new Android app UID has separate
private preferences. Review grants, notifications, shortcuts and module-specific settings.

PR15 separated the new package’s feed under `update-feed/v1/io.github.jordan231111.magisk/`
from the previous package’s `v1/` feed. Code 31024 uses the former location. From
the private 31025 candidate onward, the feed path also contains the production
certificate digest. The public 31026 Beta, 31031 and 31036 releases share this signer. Package and
certificate checks apply to every channel. [Update troubleshooting](update-service.md#if-the-manager-cannot-verify-an-update)

## Historical upgrade rules

1. A Next manager at code `31000` can update in place to `31001` **with the same signer**.
   Package, app UID, settings and permissions remain Android's existing update domain. A newer
   manager does not silently replace the installed root backend.
2. Historical `io.github.huskydg.magisk`, Lite, official Magisk and randomized hidden packages are
   different identities. A higher code does not create a cross-package or cross-signer upgrade.
   Restore a hidden manager through its existing manager first. Keep an external recovery copy;
   uninstall an old System Mode backend with the manager that owns it, then qualify a clean Next
   installation. Retain supported user module/settings data as described by the existing uninstall
   contract. No automatic legacy payload or database conversion is introduced.
3. If Android reports a signer mismatch, use the backup and clean-install transition above.
   Previously tested transitions identify the starting package, signer and destination build.
   [Manager migration evidence](manager-pr13.json) · [Owned update service](update-service.md)
4. A local dirty build is diagnostic evidence only. Persistent System Mode continues to reject it;
   no clean-commit claim is synthesized to permit installation.

`scripts/release.sh verify --acceptance FILE` writes `out/release-info.json` after checking
the clean source, artifacts, signer, CI run and runtime evidence. `tag-name` prints the expected
fork tag for a clean source tree. Publication and feed signing require the matching release
receipt. [Release procedure](release.md)

## Local verification — 2026-10-14

The PR9 implementation was exercised on MuMuPlayer Pro 1.9.2, VM 0, Android 12 ARM64,
ADB `127.0.0.1:26624`. The installed historical `31.0-kitsune` release daemon was preserved.
The original Next manager APK and private data were saved outside the repository before testing.
Android accepted the same-signer Next manager update from `31000` to `31001` and retained UID
10101. The updated manager launched without a fatal exception; both `BuildInfoTest` instrumentation
cases passed. This proves the existing Next package update, not a historical-package/signer merge.

Both debug and release native runtimes were tested in private mount/PID namespaces with temporary
`/debug_ramdisk`, `/data/adb` and `/cache` filesystems. Local and daemon JSON matched, module epoch
remained `31000`, release omitted the debug-only System Mode capability, and the release runtime
completed 32 concurrent root requests. Exiting namespace PID 1 removed the temporary daemon and
mounts. The installed daemon's PID/version were checked unchanged. No boot installation or
`adb reboot` was used. This is PR9 identity/IPC/SU evidence, not a new persistent System Mode or
physical-phone qualification.

Debug/release builds cover ARM64, ARM32, x86 and x86_64. The artifact verifier checks exact source
identity, manifest/app code, native/module epoch, shell fields, all ABI payloads, 16 KiB alignment,
embedded/standalone stubs and signer-matched test APKs. Native Clippy and Android lint passed.
The legacy manager also compiled. Host regressions include the production Rust APK parser's
compatible, old-code and wrong/missing-protocol cases, plus variant, dirty-content and upstream
identity checks. The normal emulator suite now asserts the running daemon's complete JSON against
the manager's generated identity. PR9 and PR10 subsequently passed all 33 hosted checks, and
[PR10 acceptance](update-service-acceptance.json) records the owned signer and live update flows.
Physical-device breadth and historical state transitions retain their later roadmap gates.
