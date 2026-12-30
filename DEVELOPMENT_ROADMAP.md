# KitsuneMagisk development roadmap

KitsuneMagisk Next maintains ordinary Magisk installation, root authorization and recovery alongside the fork’s System Mode, early mounting, module APIs, provider choice, MagiskHide and SuList. The maintained branch is `next-system`. The previous implementation is preserved at `archive/kitsune` and the signed update metadata lives on `update-feed`. [Installation](docs/install.md) · [Tested targets](compatibility/TESTED.md)

[Next milestone](#test-reliability-and-device-coverage) · [UI review](#kitsune-appearance-in-the-modern-manager) · [Hide and SuList](#magiskhide-and-sulist-development) · [Feature plan](#planned-features-and-the-31031-baseline) · [Research](#root-ecosystem-review) · [History](#milestones)

## Release status

[Kitsune Mask 0.1.1 (31036)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.1) shipped on December 30, 2026 from [`66ceaf606`](https://github.com/Jordan231111/KitsuneMagisk/commit/66ceaf606fa8aa305768d3197a581ad54090142f). [PR #131](https://github.com/Jordan231111/KitsuneMagisk/pull/131) merged the identical tree at `a8d0bfabf`. [Beta sequence 7](https://github.com/Jordan231111/KitsuneMagisk/commit/fcf38da12c9c481c1fbb8061378d75c9980bb355) and [Stable sequence 2](https://github.com/Jordan231111/KitsuneMagisk/commit/748f2cf27cc2ab8e49cfb3aec7c605af0bc0db9b) serve the same production APKs. New installations default to Stable.

The [release receipt](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.1/release-info.json) records two maintainer exceptions limited to this APK pair. The [MuMu uninstall investigation](https://github.com/Jordan231111/KitsuneMagisk/issues/129#issuecomment-8227081688) remains open after successful 31036 restoration checks. The [embedded LSPosed manager launch](https://github.com/Jordan231111/KitsuneMagisk/issues/45#issuecomment-8227030724) failed. [PR #132](https://github.com/Jordan231111/KitsuneMagisk/pull/132) remains separate. Neither exception carries into another build.

## Product priorities

**Next · [Test reliability and device coverage](#test-reliability-and-device-coverage).** Carry the open compatibility checks and testing infrastructure work into this milestone. Keep the historical evidence and [physical-device limits](https://github.com/Jordan231111/KitsuneMagisk/issues/39) intact.

| Order | Deliverable | When to move on |
|---|---|---|
| 1 · [Full cleanup](#full-cleanup-milestone) | Correct status first. Review every screen, restore missing cues, trim code and packaging, then reconcile the guides. | A user can identify what is running, find the original controls and recover from failed operations in debug and production. |
| 2 · [Hide and SuList on emulators](#magiskhide-and-sulist-development) | Verify saved choices, authorization and recovery across updates and full restarts. | Both manager forms and both modes pass on the stated targets. Unavailable or untested combinations are explicit. |
| 3 · [Test reliability and device coverage](#test-reliability-and-device-coverage) | After 0.1.1, shorten routine UI checks and add offline tests with real firmware. | Fewer reruns and faster feedback with the same regression and release coverage. |
| 4 · [P1 · Recovery and consent](#p1-recovery-and-consent) | Begin with offline Doctor and Rescue. Review access and module changes before automating recovery. | Each decision has a visible effect and a tested way back. |
| 5 · [P2 · Daily use](#p2-daily-use) | Begin with module search, persistent sorting and pending changes. Add selective transfer, install guidance, measurement and personalization. | Preserve choices through upgrades, cancellation and partial failures. |
| 6 · [P3 · Evaluation](#p3-evaluation) | Prototype the [remaining proposals](#root-ecosystem-review) individually. | A reproducible user need, measured benefit, recovery plan and maintenance cost justify adoption. |

Work on one change at a time. A reproducible loss of data, access, bootability or an original workflow takes priority over new features. Keep [physical qualification](#production-gates-and-tracked-work) and matched performance measurements open as targets become available.

### Full cleanup milestone

**Runtime status · Resolved [#126](https://github.com/Jordan231111/KitsuneMagisk/issues/126).** Home, Settings and System Mode now share [independent checks](app/core/src/main/java/com/topjohnwu/magisk/core/model/RuntimeStatus.kt) for a daemon reply and an installation record. On disposable MuMu API 32, a committed System Mode update stopped the old daemon before the cold boot. Both manager forms now defer policy reads while the new runtime awaits restart. Check other failures independently.

| Evidence | What the manager should show |
|---|---|
| App package and runtime version | Label **Kitsune Mask** (Android code 31031) and **Installed runtime** (Magisk compatibility 31100) separately. Use “Reinstall app” and “Reinstall runtime” where appropriate. Distinguish updates the same way. The proxy has its own version. |
| System Mode receipt | `COMMITTED` means “Waiting for boot verification”. `BOOT_VERIFIED` records a verified boot. A missing, unreadable or interrupted receipt needs its own explanation. |
| Current connection | Show whether the runtime answered the current check. Distinguish denied access, incompatible versions and unavailable status where evidence permits. Label old results, offer Retry and keep recovery help accessible. |
| Saved and running choices | Explain which change needs a restart. Distinguish the Zygisk preference, the running environment and Hide provider status. Verify what Ramdisk describes on ordinary and System Mode installs. |

Prove these states independently. A running previous version can coexist with a pending change. Test a failed refresh after success, a late result after Retry, denial, rotation, process recreation and a full restart. Home, Settings and System Mode must agree on shared facts. Refresh must never repeat a write or recommend reinstalling solely because a read failed.

Then finish the rest of the cleanup in small changes.

1. **UI and wording.** Walk [each manager workflow](docs/manager-contract.md#moving-from-the-view-manager-to-compose), including first launch, migration, errors and uninstall. Apply the [appearance review](#kitsune-appearance-in-the-modern-manager) and [policy wording](#magiskhide-and-sulist-development). Show Lite migration and install advice only where relevant. Preserve warnings, translations, attribution and accessibility.
2. **Code and packaging.** Trace callers before removing duplicate logic, obsolete comments, plugins, wrappers, dependencies or resources across the app, stub, native runtime, installer and build tools. Split files where ownership becomes clearer. Measure cold and incremental builds, APK size, test-code retention and startup on matched configurations. Preserve tests of the optimized manager, shared APK protocol, signed loader and resource package.
3. **Documentation.** Walk the current install, update, help, recovery and contributor guides against the shipped controls. Correct stale upstream advice and release claims. Keep historical evidence, migration decisions and the independent feature inventory traceable without repeating PR narratives.
4. **Exit checks.** Compare the original and legacy workflows with debug and production-signed builds. Check fresh install, genuine upgrades, saved settings, failure, recovery and uninstall on affected targets. Record the exact build, device, skips and results. Use the [app](.agents/skills/magisk-app/SKILL.md), [native](.agents/skills/magisk-native/SKILL.md) and [release](docs/release.md) guides. Changed APKs need a new version code.

### Kitsune appearance in the modern manager

Compare [Kitsune before maintenance](https://github.com/Jordan231111/KitsuneMagisk/tree/8e854f378ebabe427f02d65615ddee57af5b53d0), the [later View manager](https://github.com/Jordan231111/KitsuneMagisk/tree/c35e91a37/app/apk-legacy) and the [31031 release](https://github.com/Jordan231111/KitsuneMagisk/tree/kitsune-v0.1.0) separately. Check older Full and Lite releases when the last snapshot lacks a shipped workflow. [#55](https://github.com/Jordan231111/KitsuneMagisk/issues/55) asks for the icon, theme **and interface**. The artwork survived. Some interaction details still need work.

| Area | What 31031 kept or changed | Decision for cleanup |
|---|---|---|
| Home and navigation | The fox, Kitsune Mask launcher name and separate app and runtime cards remain. Settings has its own destination. The [original Uninstall button](https://github.com/Jordan231111/KitsuneMagisk/blob/8e854f378ebabe427f02d65615ddee57af5b53d0/app/src/main/res/layout/fragment_home_md2.xml#L123) became an icon. Two “Reinstall” buttons are hard to tell apart. | Keep the compact navigation bar and wide rail. Lead with status, pending work and named actions. Give uninstall a visible label and confirmation. Keep fork attribution, links and support below the primary tasks. |
| Appearance | The [original picker](https://github.com/Jordan231111/KitsuneMagisk/blob/8e854f378ebabe427f02d65615ddee57af5b53d0/app/src/main/res/layout/item_theme.xml) previewed colors and [defaulted to Piplup](https://github.com/Jordan231111/KitsuneMagisk/blob/8e854f378ebabe427f02d65615ddee57af5b53d0/app/src/main/java/com/topjohnwu/magisk/core/Config.kt#L141). The 31031 list names [eight historical palettes](app/apk/src/main/java/com/topjohnwu/magisk/ui/MagiskTheme.kt), Next and supported system colors. Material 3 generates different surfaces. | Check the [light and dark previews](app/apk/src/main/java/com/topjohnwu/magisk/ui/settings/ThemePicker.kt), selection, Cancel and rotation. Preserve saved choices, palette indices and AMOLED/Fraxure black backgrounds. Compare Piplup with the current fresh-install defaults of system colors on Android 12+ and Next on older devices before changing defaults. |
| Settings and access | The [labeled manager action](https://github.com/Jordan231111/KitsuneMagisk/issues/56) returned. Interactive Superuser prompts, restricted access, duration and revocation remain. Android authentication replaces older separate choices. | Keep the labeled Settings route alongside shortcuts. Explain eligibility when a control is unavailable. Show the requesting app, Android user, scope and duration before consent. Confirm denial, expiry and revocation visibly. |
| Modules and logs | Local installs, actions, logs and export remain. Action output stays open until dismissed. A staged update can disable Remove. Runtime logs are labeled “KitsuneMagisk Next”. | Explain why a button is disabled and when Restore is available. Use a plain “Runtime” tab beside “Superuser”. Distinguish Save log from Export diagnostics. Preserve results through rotation and distinguish empty, filtered, loading and failed lists. Test refresh after Clear. |
| Installation and recovery | File and URL input, firmware suggestions, progress and terminal output come from the newer manager. Kitsune adds System Mode and recovery. | Show the chosen input, target, consequence and next step. Keep local files usable offline. Returning to an unfinished operation must never repeat a write. |

**Names.** Use Kitsune Mask for the launcher and app, KitsuneMagisk for the project and Magisk for upstream or compatibility information. Keep development branch names in build details. Respect a user-chosen proxy label.

**Upstream decisions.** Keep the single Compose and Material 3 manager introduced with [Magisk v31.0](https://github.com/topjohnwu/Magisk/releases/tag/v31.0). Retain [v31.1](https://github.com/topjohnwu/Magisk/releases/tag/v31.1) improvements to resizing, keyboard and pointer input, Back, state restoration and installation feedback. Upstream moved approval to the Superuser tab, dropped repackaging and raised its Android minimum. Keep Kitsune prompts so users can decide when a request arrives. Retain the signed loader, repackaging and Android 6 support for existing installations. Check future imports against ordinary installation, System Mode, early mounting and the explicit Zygisk choice.

**Usability check.** Have a returning Kitsune user and a newcomer find the app update, identify a pending restart, change and restore a theme, deny a request, undo a module change and save a log without coaching. Record wrong turns, missed labels and failed tasks by build and layout. Include compact phones and wide emulator windows, touch, keyboard, D-pad, trackpad, [TalkBack and Switch Access](https://developer.android.com/guide/topics/ui/accessibility/testing), 200% text, right-to-left layouts and long translations. Preserve focus, readable contrast and a text equivalent for color and icons. Treat a blocked task as a defect. Check preferences with more users before changing defaults.

### MagiskHide and SuList development

Maintain Kitsune's [Hide/SuList implementation](docs/hide-policy.md) as a core product feature. MagiskHide originated in upstream Magisk, which [removed it in v24](https://github.com/topjohnwu/Magisk/releases/tag/v24.0). Kitsune retains and extends this behavior with inverse SuList and a no-Zygisk route. Keep these names recognizable while explaining the effect of each selection.

| Control | Meaning in 31031 |
|---|---|
| MagiskHide | Selected processes lose Magisk and module mounts when the policy is applied. This setting cannot guarantee an app's detection or attestation result. |
| SuList | Selected processes retain those mounts. Other processes lose them, subject to [system and recovery exceptions](docs/hide-policy.md). Eligible apps still need Superuser permission. Rules span Android profiles. Shared UIDs can share eligibility. |
| Superuser | Decide which requests for root to grant, restrict or deny. Review duration, expiry and revocation separately from the visibility list. |
| Hide the Magisk app | Repackage the manager through a proxy app. Restore reverses the package change. The [Settings action](app/apk/src/main/java/com/topjohnwu/magisk/ui/component/AppMigrationDialog.kt) requires an active environment and Android user 0. |
| Zygisk | Enable the built-in injection framework for compatible modules. A saved toggle can differ from the current environment until restart. |
| Hide provider | Choose the implementation used for Hide. A saved provider or engine label alone cannot verify that an external provider is working. |

**Policy status.** The [selection screen](app/apk/src/main/java/com/topjohnwu/magisk/ui/deny/DenyListScreen.kt) now uses a neutral title until a mode is known. Verify the read-only previous result and retry on a failed read. Check unavailable profiles and partial package inventories separately from empty search results.

Research found concrete confusion about [SuList versus DenyList and third-party modules](https://www.reddit.com/r/Magisk/comments/1h3uc4m/discussion_why_is_it_not_recommended_to_use/), [ReZygisk/SuList interoperability](https://github.com/MhmRdd/NoHello/issues/65) and [misleading provider status](https://github.com/Dr-TSNG/ZygiskNext/issues/190). Users also explicitly value [Kitsune's allowlist approach](https://www.reddit.com/r/Magisk/comments/1hsvirb/help_kitsune_mask_v264_user_i_found_out_the/). These reports identify needs to reproduce and measure. Upstream [ReZygisk v1.0.0](https://github.com/PerformanC/ReZygisk/releases/tag/v1.0.0) removed Kitsune support. Keep the tested Kitsune adapter distinct from stock provider releases and retain the [exact module limits](docs/module-compatibility.md).

| Order | Work | Acceptance |
|---|---|---|
| First, during cleanup | Make one coherent Hide/SuList settings flow. Explain selected versus unselected apps, show running and saved mode/provider separately, and put migration advice in the relevant flow. | A user can identify the active mode, pending restart and affected list. Preserve both lists and all existing controls. Changing mode cannot silently invert selections or grant root. |
| Next, before P1 expansion | Stabilize the existing built-in, no-injection and adapted-external paths on emulators. Share observed status between Home, Settings and the selection screen. | Retain selections and authorization across cold boots, updates, failed writes and provider changes. Test normal/hidden managers, selected/unselected apps, isolated processes, shared UIDs, work profiles and unavailable providers. Preserve recovery access with ordinary authorization. |
| With P1 Doctor/access review | Explain a selected app's effective rule on demand using the daemon's existing policy query. Report running mode, provider, matching rule, root eligibility and pending relaunch/restart. | Distinguish configured policy from observed application of mounts or injection. Unknown or failed observations stay visible. Diagnostic export remains explicit and redacted. |
| With P2 daily use | Improve existing search, process expansion and system-app filters. Persist sort/filter choices, explain partial selection and cross-user scope, then add confirmed bulk edits, reusable profiles and selective rule export/import. | Preview changes against the current mode, preserve disabled and unavailable entries, and reconcile partial failures. Imported visibility rules never import root grants. |
| Later research, retained | Broader provider adapters, richer per-app rules, new hiding engines, mounting strategies and kernel/SUSFS/KPM integration. | Start from a reported limitation and compare the prototype with the current route. Record benefit, target requirements, recovery and maintenance cost before promoting its priority. |

**Coverage gap.** In 31031 the [mode test](app/core/src/main/java/com/topjohnwu/magisk/test/HidePolicyTest.kt) restores the saved choice during the same boot. The repackaged manager test for active SuList was conditional and skipped in the release runs. Record a separate result after a cold boot in each mode before claiming full coverage.

**Emulator checks before P1.** Use a disposable native ARM64 MuMu guest for System Mode and an enforcing SDK AVD for the ordinary boot-image route. Record the exact build, image, ABI, page size and policy mode. Separate native execution from app translation. For MuMu, use a full player close and reopen, verify vendor root is off after setup and check the current runtime independently. Test upgrade, a second cold launch, interrupted operation, recovery, uninstall and stock restoration. Compare each guest with its own starting state. Keep hosted x86/x86_64 and applicable 4/16 KiB coverage. Prioritize additional emulator versions by reproducible reports and access to a stock control. One passing image cannot establish vendor-wide support.

### Test reliability and device coverage

Pilot these checks alongside the [existing matrix](docs/release-policy.json) on representative pull requests. Keep all 0.1.1 gates intact.

- **Manager changes.** Test state transitions on the JVM. Use [Compose component tests](https://developer.android.com/develop/ui/compose/testing) for layout, long translations and large text. Keep a small set of user journeys on representative SDK AVDs for consent, navigation, upgrades and recovery. Require the expected screen and outcome. A launcher, unrelated dialog or timeout cannot prove a manager opened.
- **Installation changes.** Compare Kitsune and the corresponding official Magisk release on identical, checksum-verified [Pixel firmware](https://developers.google.com/android/images) covering both `boot` and `init_boot`. Check image selection, output structure and preservation of unrelated contents offline. Record bootability separately. Reserve [Cuttlefish](scripts/cuttlefish.sh) for Direct Install, early boot and release checks. Verify which image actually booted after a cold restart. Use disposable MuMu guests for System Mode.
- **Release and failure review.** Retain the full [release checks](docs/release.md), including debug and production-signed builds. Preserve first failures, compare with stock controls and report app, third-party, automation and host failures separately. Compare time to first result and rerun rate on matched changes. Replay known regressions before moving any check. Keep [hardware claims](#production-gates-and-tracked-work) open until a tester can reproduce the workflow on a matching physical device.

### Planned features and the 31031 baseline

All six P1 work items, five P2 areas and three P3 proposals below remain in scope. The [108-feature ledger](docs/port-ledger.md) includes 26 documented retirements or replacements and four unqualified physical targets. Check visible workflows and saved choices when reviewing preservation.

| Area | Present in 31031 | Remaining plan |
|---|---|---|
| Diagnostics and recovery | [Diagnostic export](app/core/src/main/java/com/topjohnwu/magisk/core/model/ManagerDiagnostics.kt), Safe Mode, boot counting and System Mode recovery | Doctor, guided Rescue, named snapshots, Try for One Boot and a module conflict preview |
| Root access | Interactive consent, authentication, temporary grants, expiry, revocation and Android user handling | Last-use review, unused-grant reminders, pausing requests and confirmed bulk actions |
| Modules | [Install, update, enable, remove and action controls](app/apk/src/main/java/com/topjohnwu/magisk/ui/module/ModuleViewModel.kt), name ordering and [transaction recovery](native/src/core/module_store.rs) | Search, selectable persistent sort, favorites, categories, profiles, pins, notifications, history and user-selected rollback |
| Installation, performance and appearance | Image readers, ordinary and System Mode installation, timing sampler, original themes and adaptive layouts | Guided preflight, matched benchmarks, selective portable settings export and the remaining customization and accessibility checks |
| Module author tools | [Versioned starter](tools/module-template/README.md) | Declarative settings, expanded author fixtures, widgets and Quick Settings evaluation |

Snapshots and portable backup remain optional product proposals. Copies require an explicit user action and bounded retention.

### P1 Recovery and consent

Start with [read-only diagnostics](docs/manager-contract.md#system-mode-recovery-and-diagnostics). Follow Doctor and Rescue with access review and a module conflict preview. Both can help users before they change anything. Named snapshots and one-boot trials come last because they depend on reliable recovery. Reuse the [module transaction rules](docs/module-contract.md), [System Mode journal](docs/install.md) and [consent contract](docs/manager-contract.md).

| Order and user need | Implementation and risk | Acceptance before enabling |
|---|---|---|
| 1 · Doctor, even when [versions disagree](https://github.com/tiann/KernelSU/issues/4016) | Keep help available offline. Check manager, backend, components, storage, image, backup, update transport, signer, freshness and unfinished transactions on demand. Explain urgency and the next reversible step. | Inject each failure and missing evidence. Unknown stays unknown. Preview and [save locally](https://github.com/tiann/KernelSU/issues/1664) only on request. Seed reports with secrets and personal paths and verify none leave the app. |
| 2 · Rescue after an interrupted boot | Extend existing Safe Mode and boot counting with bounded local history, recent changes, prior selections and offline instructions. [Early restarts](https://github.com/topjohnwu/Magisk/issues/10067) and [lost selections](https://github.com/bmax121/APatch/issues/1481) require an explanation without assigning blame. | Exercise normal restart, emulator shutdown, Android crash, repeated incomplete boots and interrupted module and System Mode operations. Reach Safe Mode by keyboard. Verify owned file hashes after recovery and preserve unrelated data. Never delete modules automatically. |
| 3 · Review access by Android user | Reuse authenticated edits. Show recent requests and the reason for denial where known. Evaluate an opt-in one-time default for new requests. Show last use, temporary choices, expiry, shared UID scope, unused grants and bounded local decision history. Evaluate reminders, notification controls, pausing new requests and confirmed bulk revocation. | Cross profile, expiry, concurrent revoke, [authentication](https://github.com/tiann/KernelSU/issues/3432), cancellation and timeout tests must yield zero unintended grants. Keep command data out of the summary. |
| 4 · Explain [overlapping files](https://github.com/topjohnwu/Magisk/issues/6935) before and after installation | Compare inventory and archive metadata on demand, without executing supplied code. Show evidence for path collisions, prerequisites, API, ABI, page size, integrity and known conflicts. [MMRL](https://github.com/MMRLApp/MMRL) provides a comparison for file visibility. | Test aliases, ordinary precedence, early conflicts, malformed ZIPs and undeclared script effects. Separate verified incompatibility, potential conflict and unknown. A successful install gives no safety guarantee. |
| 5 · Named snapshots after Rescue | Record time, versions, enabled and pending states, compatible settings and a diff. Distinguish inventory from a restorable local copy. Reserve space before an optional pre-update copy and limit retention without evicting the last recovery copy. | Preview and restore one item or a selection. Reject incompatible, corrupt and full-disk cases before replacement. Interrupt each transition and recover exactly the old or the selected state. |
| 6 · Try for One Boot after snapshots | Trial one staged module change with explicit Keep or Revert. Treat [boot completion](https://www.reddit.com/r/Magisk/comments/1tec4fp/share_some_troubleshooting_knowledge_with/) as insufficient. Warn that scripts can affect files outside the snapshot. | Keep private until failure, no confirmation, manager loss and a second restart restore the prior selection without loops. Verify Keep persists exactly once. Require a recovery path independent of the UI. |

### P2 Daily use

Start with module search, sorting and a list of pending changes. Add confirmed operations after recovery is reliable. A batch must show each proposed action, allow exclusions and report individual outcomes. Keep accessibility fixes in cleanup throughout.

| Scope | Dependency and acceptance |
|---|---|
| Modules | Search, persistent [sort](https://github.com/KernelSU-Next/KernelSU-Next/issues/470), favorites, categories and profiles share one index. Exercise 500 entries, [pending changes](https://github.com/KernelSU-Next/KernelSU-Next/issues/787), update pins, opt-in notifications, changelogs, storage, failed attempts, history, individual rollback and a partially failed confirmed batch. Reconcile on cold launch. Require confirmation before installation. |
| [Portable backup](https://www.reddit.com/r/Magisk/comments/1ae35tp/help_can_magisk_modules_be_backed_up/) | Version and integrity-check an allowlist of appearance, preferences, inventories, profiles and supported module settings. Preview a selective cross-version import and reject malformed data. No grants, credentials, signing material or device secrets. Require fresh authorization. |
| Installation and OTA | Use Doctor and the verified image readers for model, build, slot, boot/init_boot/recovery, space and backup checks. Explain method, progress, cancellation, restore and post-update checks. Test contradictory inputs with zero writes. Keep hardware claims scoped to the tested layout. |
| Performance | Extend the [sampler](docs/device-qualification.md#performance-samples) with paired boot, launch, memory, background work, module, storage and throughput results. Report variability and unavailable stages. Compare configurations without inferring causality. Verify no periodic work while disabled. |
| Appearance and access | Preserve AMOLED, dynamic color and original themes. Measure demand for accents, density, Home cards, saved and recent Settings searches. Index only eligible actions. Check localization, rotation, focus, [D-pad reachability](https://github.com/topjohnwu/Magisk/issues/10309), trackpad, screen reader and 200% text in compact and wide layouts. |

### P3 Evaluation

Prototype one proposal at a time. Compare the result with the current workflow and record who benefits, support costs and how to remove the prototype safely.

- After portable backup, test a versioned declarative form for typed fields, choices, limits, help, reset and selective import/export. [KernelSU configuration](https://github.com/tiann/KernelSU/blob/main/website/docs/guide/module-config.md) is a storage precedent. Reject unknown actions, excessive input and invalid values. Rendering must run no third-party commands. Existing modules need no schema.
- Extend the [starter](tools/module-template/README.md) with metadata checks, versioned examples and reproducible compatibility and recovery fixtures. Require accurate errors for each rejected fixture. Publish advanced rules only with a reproducible positive and negative control.
- Prototype optional read-only widgets and Quick Settings shortcuts to existing screens if demand emerges. Check locked and secondary profiles, stale data and idle cost. Require in-app confirmation for changes.

### Root ecosystem review

Reviewed December 29, 2026. Individual reports identify tasks to test. They do not establish how common a problem is or whether it affects Kitsune. Check the reported version and device before applying a conclusion. Cross-project module and kernel compatibility needs separate tests.

| Reference | Useful behavior to study | Fit for Kitsune |
|---|---|---|
| [Magisk](https://topjohnwu.github.io/Magisk/guides.html) and [original Kitsune](docs/port-ledger.md) | Image tooling, module scripts and Zygisk | Preserve ordinary installation, API 23, Kitsune Mask, Hide/SuList, interactive consent, early mounting, System Mode, original themes and explicit Zygisk provider choice. |
| [KernelSU app profiles](https://kernelsu.org/guide/app-profile.html) and [module configuration](https://kernelsu.org/guide/module-config.html) | Per-app restrictions and persistent module settings | Show the Android user and effective scope of a decision in access review. Evaluate enforceable restrictions and typed settings in P3. Require fresh authorization on import. |
| [KernelSU Next](https://github.com/KernelSU-Next/KernelSU-Next#-features) | Module risk information, profile export and mounting-provider status | Show evidence for compatibility and preview imports. Preserve Kitsune's built-in module mounting. |
| [APatch rescue](https://apatch.dev/rescue-bootloop.html) and [module model](https://apatch.dev/what-is-apatch.html) | Accessible Safe Mode and separation of ordinary modules from kernel modules | In Rescue, show which modules were enabled before Safe Mode. Let users review them individually before re-enabling anything. Keep KernelPatch/KPM as a later proposal with architecture and device prerequisites. |
| [SukiSU Nova, formerly Ultra](https://github.com/SukiSU-Nova/SukiSU-Nova#features) | Provider status, temporary grants, sorting and themes | Preview the active palette and surface temporary grants in Compose. Keep kernel extensions, another UI stack and a theme store in the later backlog. |
| [MMRL](https://github.com/MMRLApp/MMRL#features) | Module files, dependencies, repositories and WebUI | Preview file changes and declared dependencies before local installation in P1/P2. Evaluate companion integration versus a built-in repository/WebUI in P3, including privileged access. Preserve local ZIPs. |

| User evidence | Need to retain in the plan | Priority for Kitsune |
|---|---|---|
| Magisk [v31 redesign discussion](https://www.reddit.com/r/Magisk/comments/1wbn2y2/magisk_v31_ui_revamp_what_are_your_thoughts/), [layout complaint](https://github.com/topjohnwu/Magisk/issues/10195) and [reaction to changed prompts](https://www.reddit.com/r/Magisk/comments/1xuwjt6/i_have_the_new_v311_but_dont_like_the_changes_how/) | Familiar controls after an upgrade and room for different tastes | P0 test the same tasks before and after an upgrade. Keep prompts, compare real previews and leave existing defaults alone until tested. |
| Magisk [disabled Remove](https://github.com/topjohnwu/Magisk/issues/10302) and [Clear log report](https://github.com/topjohnwu/Magisk/issues/10346) | Understand why an action is blocked or appears to have failed | P0 explain staged updates on the affected module and test visible log clearing, error and retry. P2 show queued changes together and allow confirmation per item. |
| Magisk [screen reader input](https://github.com/topjohnwu/Magisk/issues/7290) and [remote navigation](https://github.com/topjohnwu/Magisk/issues/10309) | Complete setup and answer a time-limited request without a touchscreen | P0 test focus and spoken scope, duration, countdown and result. Preserve authentication, tap protection and safe timeout behavior. |
| Magisk [one-time default](https://github.com/topjohnwu/Magisk/issues/8892) and [optional app lock](https://github.com/topjohnwu/Magisk/issues/4899) | Limit repeated grants and protect the manager on shared devices | P1 evaluate “Only this time” as the initial duration for new requests while preserving remembered decisions. P3 consider a separate app lock only after testing recovery and profile switching. |
| Magisk [missing DenyList apps](https://github.com/topjohnwu/Magisk/issues/10262) and APatch [secondary-user access](https://github.com/bmax121/APatch/issues/519) | Usable app lists and explicit user/profile scope | Hide/SuList correctness first, then P1 access review. Reproduce on our code before claiming a shared defect. |
| KernelSU [root-request discoverability](https://github.com/tiann/KernelSU/issues/1838) and [interactive temporary access](https://github.com/tiann/KernelSU/discussions/3697), APatch [root-use notifications](https://github.com/bmax121/APatch/issues/1010) | Understand who requested root, why it was denied and when it was used | Preserve Kitsune prompts and notification choices. Extend P1 history and explanations. |
| APatch [retained selections after recovery](https://github.com/bmax121/APatch/issues/1481), Kitsune [SuList toggle failures](https://www.reddit.com/r/Magisk/comments/1an5hn1/help_kitsune_app_crashes_on_sulist_toggle_for_some/) | Recover without losing working configuration | Hide write/error handling and P1 Rescue before richer automation. |
| KernelSU [reachable diagnostics](https://github.com/tiann/KernelSU/issues/4016) and [local log export](https://github.com/tiann/KernelSU/issues/1664) | Find help when versions disagree or root is unavailable | Give P1 Doctor a link from a failed status check. Keep Settings and local export reachable offline. |
| Magisk [module notifications](https://github.com/topjohnwu/Magisk/issues/3656) and [batch installs](https://github.com/topjohnwu/Magisk/issues/2036), KernelSU Next [persistent sort](https://github.com/KernelSU-Next/KernelSU-Next/issues/470) and [pending-state confusion](https://github.com/KernelSU-Next/KernelSU-Next/issues/787) | Less repetitive module work and trustworthy state | P2 notifications, sorting and confirmed batches. Keep user-enabled automatic updates as later research after recovery and source verification. |
| Kitsune [theme request](https://github.com/Jordan231111/KitsuneMagisk/issues/55) and APatch [redesign feedback](https://github.com/bmax121/APatch/issues/1718) | Familiar, coherent controls and retained appearance choices | Compare original Kitsune with Compose during cleanup. Preserve themes and keep alternate appearances/UI implementations in the later queue. |

Before promoting a proposal, compare the current workflow with a small prototype using the same tasks. Record build, device, user feedback, failures, time or steps saved and ongoing cost. Ask returning users, newcomers and module authors about the trade-offs. Keep worthwhile ideas visible even when evidence or hardware is missing.

## Milestones

See [product priorities](#product-priorities) for upcoming work. The PR numbers below are historical roadmap milestones. Links identify the actual integrations. Results apply to the named source and targets.

| Milestone | Verified implementation and scope | Record |
|---|---|---|
| PR1–2 | Merged on the original line. Established the product charter, release freeze and required PR build and emulator gates. | [#22](https://github.com/Jordan231111/KitsuneMagisk/pull/22), [#23](https://github.com/Jordan231111/KitsuneMagisk/pull/23) |
| PR3–4B | Integrated on the original line. Added read-only System Mode characterization (`e3fa3e829`), update and rollback-compatible data containment (`8e4e952b6`), portable lab controls (`52aaf1658`) and upstream comparison tooling. | [Archived source](https://github.com/Jordan231111/KitsuneMagisk/tree/archive/kitsune), [#24](https://github.com/Jordan231111/KitsuneMagisk/pull/24) |
| PR5, 5A, 5B | Merged on the original line. Hardened signing, updates and data migration. Qualified the journal, owned-file rollback and uninstall on the same restored MuMu 1.4.46 instance. | [#26](https://github.com/Jordan231111/KitsuneMagisk/pull/26), [#27](https://github.com/Jordan231111/KitsuneMagisk/pull/27), [MuMu record](docs/system-mode/mumu-pr5a-pr5b-2026-08-01.md) |
| PR6, 7, 7A | Integrated on `next-system`. Established a clean v30.7 baseline at `eab2968c9`, ported transactional System Mode on prepared MuMu, then adopted the v31.0 upstream base and Compose manager. | [Baseline](docs/next-system-baseline.json), [#29](https://github.com/Jordan231111/KitsuneMagisk/pull/29), [#30](https://github.com/Jordan231111/KitsuneMagisk/pull/30) |
| PR8 | Merged. Compared the original and maintained lines, archived the old line and assigned historical behaviors and source changes to the ledger. Archive dispositions are recorded below. Four physical claims remain open. | [#31](https://github.com/Jordan231111/KitsuneMagisk/pull/31), [Branch decision](docs/pr8-branch-decision.md), [Feature ledger](docs/port-ledger.md) |
| PR9–10 | Merged. Separated build identities and shipped project-owned, authenticated manager and stub updates with rollback, package and signer checks. | [#32](https://github.com/Jordan231111/KitsuneMagisk/pull/32), [#33](https://github.com/Jordan231111/KitsuneMagisk/pull/33), [Public stub acceptance](docs/update-service-acceptance.json) |
| PR11–12 | Merged. Defined a single active provider and versioned provider selection. Preserved separate classic Hide and inverse SuList semantics and rollback-compatible database migration. | [#34](https://github.com/Jordan231111/KitsuneMagisk/pull/34), [#35](https://github.com/Jordan231111/KitsuneMagisk/pull/35), [Provider decision](docs/adr/0001-zygisk-provider.md), [Policy contract](docs/hide-policy.md) |
| PR13 | Merged. Delivered manager controls, authenticated SU consent, package migration and recovery. Earlier lifecycle tests missed the Settings discoverability regression in 31024. | [#36](https://github.com/Jordan231111/KitsuneMagisk/pull/36), [Manager and SU evidence](docs/manager-pr13.json), [#56](https://github.com/Jordan231111/KitsuneMagisk/issues/56) |
| PR14 | Merged. Delivered versioned module-root and early-mount interfaces, staged updates, actions, bounded boot-completed callbacks and rollback. The 22 historical module rows have scoped dispositions. | [#37](https://github.com/Jordan231111/KitsuneMagisk/pull/37), [Module contract](docs/module-contract.md), [Qualification](docs/module-pr14.json) |
| PR15 | Available-lab scope completed and merged. Tested boot-image, Cuttlefish Direct Install, MuMu, BlueStacks and Waydroid routes as individually recorded. Physical recovery and OEM qualification are pending. | [#38](https://github.com/Jordan231111/KitsuneMagisk/pull/38), [Per-requirement results](docs/device-pr15/requirements-audit.md), [Target matrix](compatibility/TESTED.md) |
| PR16 and follow-ups | Pipeline and available-lab acceptance merged. Code 31023 enabled System Mode in release APKs. Code 31024 restored direct installation with in-app consent, on-device checks and recovery copies of owned files. | [#44](https://github.com/Jordan231111/KitsuneMagisk/pull/44), [#50](https://github.com/Jordan231111/KitsuneMagisk/pull/50), [#51](https://github.com/Jordan231111/KitsuneMagisk/pull/51), [Release procedure](docs/release.md) |
| 0.1.0 / v31.1 | Released as 31031. Beta and Stable shared the same signed APKs. | [Release](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0) |
| 0.1.1 / v31.1 | Released as 31036. The two release exceptions apply only to this build. | [Release status](#release-status) |

### Previous Beta

[0.1.0-rc.1 (31026)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0-rc.1) shipped from `baa0a1491`. [PR #61](https://github.com/Jordan231111/KitsuneMagisk/pull/61) brought the same tree to `next-system`.

- **Qualification.** [All 36 PR jobs passed on attempt 3](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/48226358492/attempts/3). The [receipt](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.0-rc.1/release-info.json) and [evidence archive](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.0-rc.1/qualification-evidence.zip) cover debug and production on ARM64 SDK guests at API 29, 35 and 36 with 4 KiB pages, API 35 with 16 KiB pages, and disposable MuMu API 32 with 4 KiB pages. MuMu exercised System Mode. Physical devices remain [separate work](https://github.com/Jordan231111/KitsuneMagisk/issues/39).
- **Updates.** Fresh RC installations default to Beta. A clean stub installed the public manager. A private same-signer 31025 manager on Beta upgraded through the public feed and retained settings. The [publisher renewed the signed feed](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/48242618917) without changing APKs. The old 31024 feeds expired. [Update protocol](docs/update-service.md) · [#57](https://github.com/Jordan231111/KitsuneMagisk/issues/57)

## Official Magisk v31.1 integration

[Kitsune 0.1.0](kitsune-build.json) uses Android code 31031, compatibility 31100 and protocol 1. Merge `47878772f` incorporates [Magisk v31.1](https://github.com/topjohnwu/Magisk/releases/tag/v31.1) at `0972f67d9`. The [v31.0 to v31.1 comparison](https://github.com/topjohnwu/Magisk/compare/v31.0...v31.1) spans 137 commits and 559 changed paths. [#49](https://github.com/Jordan231111/KitsuneMagisk/issues/49) tracks upstream review.

### Consolidated integration

[Installer ownership](https://github.com/Jordan231111/KitsuneMagisk/pull/105) preceded [firmware](https://github.com/Jordan231111/KitsuneMagisk/pull/106), [users and policy](https://github.com/Jordan231111/KitsuneMagisk/pull/107), [Compose resources](https://github.com/Jordan231111/KitsuneMagisk/pull/108), [native tools](https://github.com/Jordan231111/KitsuneMagisk/pull/109), [module sessions](https://github.com/Jordan231111/KitsuneMagisk/pull/110), [downloads](https://github.com/Jordan231111/KitsuneMagisk/pull/111), [manager lifecycle](https://github.com/Jordan231111/KitsuneMagisk/pull/112), [updates and logs](https://github.com/Jordan231111/KitsuneMagisk/pull/113) and [failure handling](https://github.com/Jordan231111/KitsuneMagisk/pull/114). The [integration history](https://github.com/Jordan231111/KitsuneMagisk/blob/be6b7f59d89956b7b7422132f89b8b98812ce31b/DEVELOPMENT_ROADMAP.md#consolidated-integration) preserves the individual builds, failed attempts and retries. Its pending checks refer to those earlier builds.

### Upstream behavior and evidence

The [revision review](docs/v31.1-review.csv) records authorship, decisions and remaining checks for every revision. Of 137 upstream commits, 94 were adapted, nine ported earlier, ten covered by equivalents, 20 intentionally handled differently, two superseded and two partially covered. The [device review](docs/v31.1-device-review.md) distinguishes source coverage from runtime results. See the [earlier test record](https://github.com/Jordan231111/KitsuneMagisk/blob/be6b7f59d89956b7b7422132f89b8b98812ce31b/DEVELOPMENT_ROADMAP.md#upstream-behavior-and-evidence) for intermediate decisions.

- Verify [Googlebook recovery files](docs/install.md#googlebook-recovery-files), physical boot and restoration separately. The file route can save to a mounted folder. Raw USB writing remains unavailable in release builds.
- Keep physical cutout, gesture, touchpad, Automotive consent, live action process loss, profile transitions, powered-off charging and OEM image/signing checks distinct from fixtures. Recheck [interaction and restoration](docs/v31.1-device-review.md#interaction-and-restoration) on affected builds.
- Revisit the 27 later revisions through `abfc69364` independently, including platform policy, terminal setup, toolchain, cache and CI changes. Preserve the v31.1 pin, [protocol 1](docs/tools.md#su), Android 6 compatibility and negative tests for updates, image processing and cross-profile access. Recheck the [PR15 ports](docs/device-pr15/upstream-fixes.json) on each candidate.

**31031 qualification.** Both variants passed in-app System Mode installation, authorization, interrupted module recovery, reinstall, uninstall and restoration on [one disposable MuMu guest](https://github.com/Jordan231111/KitsuneMagisk/blob/aff7e873e/docs/release.md#single-guest-evidence). MuMuPlayer Pro 1.9.2 ran API 32 ARM64 with 4 KiB pages and permissive SELinux. Each build passed 232 instrumentation checks with seven conditional skips. The same APKs passed 237 checks each with two conditional skips on an enforcing API 32 ARM64 SDK emulator. The two emulator-specific bootstrap tests ran on the SDK image. Separate checks on MuMu confirmed that missing and malformed payloads denied new requests. The hosted matrix recorded 108 direct authorization passes separately from 226 conditional skips.

The 31031 and 31036 scopes leave [four physical targets](https://github.com/Jordan231111/KitsuneMagisk/issues/39) unverified. The [Xiaomi storage regression](https://github.com/Jordan231111/KitsuneMagisk/issues/115#issuecomment-8060604147) used the reported figures in fixtures. Keep [performance follow-up](https://github.com/Jordan231111/KitsuneMagisk/issues/60) and the [virtual-device investigations](https://github.com/Jordan231111/KitsuneMagisk/issues/43) separate from this release. Other releases retain their own [qualification policy](docs/release-policy.json).

## Historical parity and installation contracts

The pre-maintenance endpoint is `8e854f378` and its shared Magisk ancestor is `154121f3`. The inventory also covers older and later tagged releases, both observed `v27.2-kitsune-4` incarnations, Full and Lite channel metadata, external module-template assets and the legacy manager. Changes that disappeared before the last snapshot can still affect users. [Source and shipment inventory](docs/port-ledger.md) · [Original source](https://github.com/Jordan231111/KitsuneMagisk/tree/8e854f378ebabe427f02d65615ddee57af5b53d0)

The historical checker accounts for 192 commits and 726 commit/path changes. Of 108 behavior rows, the ledger records 23 inherited, 55 ported with tests, 26 deliberately retired with evidence and four awaiting physical targets. Release 31024 also had four open archive limitations. The standalone stable stub was recovered. For the other three original compiled-source uncertainties, the release audit verifies per-feature replacement, reinstall or migration evidence. The old binaries retain their historical provenance limits. A ledger decision can be reopened when a user workflow diverges from its cited evidence. [Machine-readable dispositions and migrations](docs/port-ledger.json) · [Original stable archive](docs/port-history/original-stable.json)

- **Manager and SU.** Compare the original and current installed managers through the normal user path. A user must be able to find the labeled control, understand eligibility, change a setting, observe the result after relaunch and recover from denial, cancellation or process death. Check visible labels and summaries, accessibility, translations, saved settings and release resource shrinking. The RC and 31031 include the labeled Settings actions from the original and legacy managers. Check discoverability and preference retention separately from package replacement. Preserve consent deadlines, credential requirements, profile/shared-UID semantics and safe failure. [Manager contract](docs/manager-contract.md) · [Original Settings rows](https://github.com/Jordan231111/KitsuneMagisk/blob/8e854f378ebabe427f02d65615ddee57af5b53d0/app/src/main/java/com/topjohnwu/magisk/ui/settings/SettingsItems.kt) · [#56](https://github.com/Jordan231111/KitsuneMagisk/issues/56)
- **Boot and System Mode.** Qualify ordinary patch-file, Direct Install, inactive-slot OTA, recovery and emulator live setup separately. Managed System Mode requires an eligible rooted writable layout on API 25+. Bind persistent writes to their target, journal owned changes, preserve user data, verify boot and restore originals on uninstall or interrupted operations. Refuse immutable or unsupported layouts before writes. Keep early host authorization and full-instance backups as historical procedures. The 31024 app performs its own eligibility checks. Recovery ZIP activation and automatic System Mode replay through custom-ROM `addon.d` were retired. [Installation and migration](docs/install.md) · [Target requirements](docs/device-qualification.md)
- **Modules and policy.** Preserve versioned capabilities, safe mode, transactional module install/update/rollback, deterministic partition handling, policy-parser behavior and observable action results. Early mounting requires the supported boot stage and pre-init storage. Maintain the documented partition allowlist, conflict handling, file ownership and resource limits. Preserve policy selections across upgrades and scope provider/module compatibility to tested versions. [Module contract](docs/module-contract.md) · [Historical retirements](docs/port-history/retirements.json) · [Module matrix](docs/module-compatibility.md)
- **Identity and updates.** Preserve the project-owned package, certificate and signed feeds, independent API/version fields and documented clean migration from older package or signer identities. Verify the installed app and daemon independently. Preserve negative tests for stale, corrupted, downgraded or incorrectly signed downloads and for unauthorized SU grants. Historical public keys, signature bypasses, implicit privilege by filename and automatic ADB root are retired. [Build identity](docs/build-info.md) · [Update service](docs/update-service.md)
- **Target claims.** Record source, APK hashes, signer, platform build, ABI, page size, boot/policy layout, cold-boot identity and stock restore for each supported route. SDK boot-header and parser fixtures include legacy rootfs/SAR/2SI, `boot`, `init_boot`, `vendor_boot`, large archives, signatures and SELinux policies. A physical claim requires its own bootloader, encryption, OTA and recovery evidence. Mac host reboot and commercial-emulator version upgrades remain unqualified. Use dedicated emulator instances, restore their original state and report stock control failures. [Device evidence](docs/device-pr15.json) · [Qualification requirements](docs/device-pr15/requirements-audit.md)

## Production gates and tracked work

| Area | Evidence and remaining requirements |
|---|---|
| Deferred physical testing [#39](https://github.com/Jordan231111/KitsuneMagisk/issues/39) | Matching devices and recoverable stock images for GrapheneOS Android 14/QPR2 (`ZYG-003-device`), legacy Sony `init.real` (`BOOT-006`), A/B inactive-slot OTA (`ORD-003`) and ordinary recovery ZIP/uninstall/stock restore (`ORD-004`). Exercise patch-file and Direct Install independently on each claimed layout. |
| Historical archives [#40](https://github.com/Jordan231111/KitsuneMagisk/issues/40) | Production dispositions verified for all three remaining source uncertainties. The records distinguish three original K4 release events, cross-check preserved distribution bytes and identify what changed in the later Lite APK. Archived Full and Lite packages passed clean reinstall to owned builds. Tests cover the maintained runtime without `/sbin`. [Reinstall evidence](docs/port-history/clean-reinstall.json) · [Feature decisions](docs/port-ledger.md) |
| Signing recovery [#41](https://github.com/Jordan231111/KitsuneMagisk/issues/41) | Complete for the shared certificate `5486…a1c1`. Two independently restored credentials signed separate challenges. The public keys and signatures matched the pinned certificate. [Hosted proof](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/47937298675/attempts/2) |
| Next Stable promotion | Use a final semantic version, an Android code above the latest published build (currently 31036) and fresh qualification evidence within the seven-day window. Clear the production and historical gates. The [device policy](docs/release-policy.json) lists separate, version-specific scopes for 31025, 31031 and 31036. Verify debug/production parity and deliberately default new installations to Stable. Publish identical qualified final APKs to Beta and Stable. Verify upgrades from the supported public Beta and Stable builds, saved channels and the clean stub against public downloads. [Build variants](docs/build-info.md#runtime-queries) · [Release procedure](docs/release.md) |

### Reported problems and qualification limits

| Area | Work |
|---|---|
| System Mode | Reproduce the [31031 status discrepancy](#full-cleanup-milestone) separately from intermittent qualification drift and recovery after userdata reset with a surviving system payload. Keep evidence from fresh install, upgrade, recovery and uninstall distinct. [#46](https://github.com/Jordan231111/KitsuneMagisk/issues/46) · [#53](https://github.com/Jordan231111/KitsuneMagisk/issues/53) |
| Virtual devices and modules | Investigate intermittent SDK/Cuttlefish failures with stock controls. Pinned third-party module, page-size and signer constraints remain in the module matrix. [#43](https://github.com/Jordan231111/KitsuneMagisk/issues/43) · [#45](https://github.com/Jordan231111/KitsuneMagisk/issues/45) · [#48](https://github.com/Jordan231111/KitsuneMagisk/issues/48) |
| Dependencies and CI | Audit all three owned Cargo lockfiles, test compatible stable dependencies on the pinned Android toolchain and exercise private-key boot signing after crypto changes. The 31025 source uses stable RSA 0.10.0 and LZ4 1.11.1. The audited workspace and both host-tool lockfiles have no reported findings or warnings. Retain the upstream selection and CI runtime migration checks. [#42](https://github.com/Jordan231111/KitsuneMagisk/issues/42) · [#49](https://github.com/Jordan231111/KitsuneMagisk/issues/49) · [#52](https://github.com/Jordan231111/KitsuneMagisk/issues/52) |
| Manager | Check the [remaining UI differences](#kitsune-appearance-in-the-modern-manager) against the original. 31024 lost the visible Settings workflow and legacy theme choices. The 31025 source restores a labeled Settings entry, optional themes, launcher artwork and notification permission handling. It also preserves access to operation results, improves the readability of SU audit and shared-UID information, and guards against stale edits to expired or revoked grants. On Android 16 the signed manager completed both Settings actions and restored the original APK. Theme choice survived relaunch, notification denial and grant updated the visible control, and revoking a saved root grant took effect immediately. [#55](https://github.com/Jordan231111/KitsuneMagisk/issues/55) · [#56](https://github.com/Jordan231111/KitsuneMagisk/issues/56) |

The 31025 installer verifies stock backups before flashing, validates gzip and expanded image size before restoring, and reports failed writes. Inactive-slot installation requires the boot-control service to confirm the opposite slot. Host fixtures cover failed staging, rollback, write errors and slot activation. Physical NAND and OEM OTA recovery still require target-specific results. [Stock backup tests](tests/test_boot_backup.py) · [Image-write tests](tests/test_flash_image.py)

## Continuing maintenance

- On each candidate, run the host/transaction suite, JVM tests, Android lint, native Clippy, four-ABI debug/release builds, artifact/signature checks, boot/policy parser corpora, the historical inventory and the declared runtime matrix. Keep malformed input, fault injection, interrupted upgrades, resource exhaustion, rollback and recovery in scope. Record skips and failed attempts under the exact source and build they tested. [CI workflow](.github/workflows/build.yml) · [Candidate matrix](docs/release-policy.json)
- Preserve the prior P2 hardening worklist across privileged operations. Review unchecked errors and resource cleanup, bound child operations, verify rollback and redact diagnostic data by default. Extend targeted shell, Python, workflow and native static checks where they detect concrete regressions. Keep the upstream comparison, pinned toolchain/submodules, advisory dispositions and sanitizer findings reproducible. [Build instructions](docs/build.md) · [Device qualification](docs/device-qualification.md)
- The contributor guide, code ownership and bug template cover boot, app, policy, module and release changes. The architecture overview describes boot stages, SU consent and module updates. Release notes identify upstream imports, fork changes and migrations. [Contributing](CONTRIBUTING.md) · [Kitsune runtime](docs/details.md#kitsune-runtime)
- The Compose manager, generated target table, translation comparison and capability-based module starter are available. The starter passed local installation through the Android 16 manager. The performance sampler records boot screen enablement, cold manager launch, memory and a paired module-hook duration when available. The eight [boot timing samples](https://github.com/Jordan231111/KitsuneMagisk/issues/60#issuecomment-7742129674) cover both page sizes. Repeat them on the merged source. [Compatibility table](compatibility/TESTED.md) · [Translations](docs/build.md#reviewing-translations) · [Module starter](tools/module-template/README.md) · [Performance samples](docs/device-qualification.md#performance-samples) · [#60](https://github.com/Jordan231111/KitsuneMagisk/issues/60)
- Contributors can verify archived release bytes and compare clean local rebuilds with a disposable signer. The four packaged ABIs build. At `98860a938` and again on merged `2223d7546`, both [optional RISC-V tools](docs/build.md#optional-risc-v-static-tools) linked in debug and release with ONDK r30.1. Each pair passed an unprivileged Linux smoke test under QEMU. Android boot and installation on RISC-V remain unqualified. [Independent verification](docs/build.md#independent-release-verification) · [RISC-V tracking](https://github.com/Jordan231111/KitsuneMagisk/issues/58)

## Historical audit baselines

The [archived roadmap for release 31024](https://github.com/Jordan231111/KitsuneMagisk/blob/1b84ebb0baba1e3708de985b194d0817dc64c1d0/DEVELOPMENT_ROADMAP.md) retains the earlier per-milestone rationale, acceptance criteria and discarded design alternatives. These frozen tables are independent inputs to the ledger check. They preserve the minimum release observations, original channel snapshots and recovered APK digests against which changes to the generated inventory are checked. Each available APK, missing endpoint and shipment association has its own provenance record. [Ledger checker](tools/port_ledger.py) · [Original metadata](docs/port-history/metadata-index.json) · [Referenced assets](docs/port-history/asset-references.json)

<details>
<summary>Release commits, original channel metadata and APK digests</summary>

| Ledger tag / observed incarnation | Exact commit |
|---|---|
| `refs/tags/b149cd26` | `b149cd26f4add6f2b8ae917a656f88316784445b` |
| `v27.1-30370a9d` | `30370a9d424b4e4663ebeeb2a4002cf6c658222c` |
| `v27.2-kitsune-1` | `98ea500fd24d47e7a15e2aee583d89cd753efc52` |
| `v27.2-kitsune-2` | `0fc898ca3144ebd690f57eec1e65d71e6e3e9a06` |
| `v27.2-kitsune-3` | `63ddd0781df34b7bd75408f9913738d2af1c9b83` |
| `v27.2-kitsune-4` in the inherited 1q23 graph | `1279a82c2192fc35e9d93a6d8829dfc827d11528` |
| `v27.2-kitsune-4` in the surviving release archive | `d5b60627f2a5b51a7adf0b0ec669d37e001ff4a5` |
| `v31.0-70068d25` | `70068d25d9f1b2900243fa9685794b6942188ad4` |
| `v31.0-25fa2159` | `25fa2159fa2db2a9327fe69ee094520bd58cc04d` |

| Published channel/version | Version code | Immutable metadata commit |
|---|---:|---|
| Full stable `26.4-kitsune-2` | `26400` | `bb4af859f1ac6ed8a500ccbaf587411fa00f0bc8` |
| Full `R65976974-kitsune` | `26404` | `bb4af859f1ac6ed8a500ccbaf587411fa00f0bc8` |
| Full `R659E930C-kitsune` | `26404` | `51fad676c48c855d8e94ce054487dc4f00e4446a` |
| Full `R65A24840-kitsune` | `26404` | `02ba306efeb85827c83effa13b01ef0510192391` |
| Full `R65B8FE82-kitsune` | `26404` | `7fd85617f9a71d744ff49e8de4dcd8a9e33e53ce` |
| Full `R65C0A20A-kitsune` | `27001` | `29aaacaa07f74e1838d7c199f4c437aeeeed4702` |
| Full `R65C0CF63-kitsune` | `27001` | `c5d500af33e829314c05e6a3f722061a0257f6b3` |
| Full `R65C33E4F-kitsune` | `27001` | `2976a6f5ef29cac693764875dd4d68f1a19f6af6` |
| Full `R6687BB53-kitsune` | `27001` | `05003cd38adc7613cbfe089bbfd233edd22debfc` |
| Lite `R65A8DA99-kitsune-lite` | `26404` | `96724b2ee26f7ac537c37fb5298c2a7579a3d322` |
| Lite `R65B92427-kitsune-lite` | `26404` | `6440334763236cdc7ed30fbc6a98de13d324b5ea` |

| Archived artifact | Size | SHA-256 |
|---|---:|---|
| Full `R65976974-kitsune` | `12,751,676` | `f631f9dbb73e8f5a928fc0480f726ee40e50056bafbd33fb09b730ecd2c2b45d` |
| Full `R659E930C-kitsune` | `12,866,953` | `86a1dedb54a4d1da2b9de429902c5d2b503a96b6ed5cbbd29aecc1ea270d7d14` |
| Full `R65A24840-kitsune` | `12,871,049` | `e5246e95933111d818b01d925dfdb375f5fc129416783b515b5d959e269189af` |
| Full `R65B8FE82-kitsune` | `12,871,049` | `50e512b48a79d862f5beacb4bb9b7304d95d8e959d22cc59cfa8bc4767909c03` |
| Full `R65C0A20A-kitsune` | `12,872,134` | `af26d6133f5729cfb029d129ca8bab77e9d7bb2903565ba2389f657e7d1e2a91` |
| Full `R65C0CF63-kitsune` | `12,872,134` | `96d80844f7a73984d40d904e31f7134458bb8827cc89daa11517ed2b0d59e844` |
| Full `R65C33E4F-kitsune` | `12,872,134` | `6b557be3c75de371fed1ac8719c32208f16130b8d3c560b8e4b2a7447b661e1e` |
| Full `R6687BB53-kitsune` | `12,880,326` | `5a3e77d28d4ead274e39b83fa7a4c60d201c43b2d665b30955685179c77d53e7` |
| Lite `R65A8DA99-kitsune-lite` | `12,569,035` | `462d923d8c90c4f9f6f90ec7c02dcb8e14d8b3e4e9697f5c5eba83057eaa1d11` |
| Lite `R65B92427-kitsune-lite` | `12,569,035` | `b96bbf0111cd3770eda44588d2cbb28f86a50e94f718a31802147dcbc7696dd6` |
| Moved-k4 debug archive | `21,337,293` | `f7e8c0235ddaaa2f4044ed6e9db03b300127a3414fb449a6ebf8f77ffb4d0896` |

</details>

## Mandatory PR8 atomic seed

The following IDs are the independent lower bound on the historical feature inventory. Their original milestone assignments identify where to look for implementation history. The ledger contains the current per-feature decision, tested replacement or retirement, migration guidance and separately tracked device or archive limitation. [Feature ledger](docs/port-ledger.md)

<details>
<summary>Original behavior and milestone ownership by ID</summary>

| ID | Original behavior covered | Milestone |
|---|---|---|
| `SYS-001` | Direct-System core install on a writable system layout | PR7 |
| `SYS-002` | Manager entry, eligibility, warning, results, and recovery UI | PR7, then PR13 |
| `SYS-003` | Persistent payload, ABI binaries, config, init triggers, tmpfs/applet bootstrap | PR7 |
| `SYS-004` | Live/offline SELinux policy selection, backup, patch, load, and restoration | PR7 |
| `SYS-005` | Upgrade/reinstall and migration from legacy payload, RC, config, sidecar, and addon layouts | PR7 |
| `SYS-006` | Exact System Mode uninstall and restoration of init/policy/runtime state | PR7 |
| `SYS-007` | Explicit recovery/ZIP `SYSTEMMODE` entry | PR15 |
| `SYS-008` | Implicit privileged `systemmagisk` filename trigger | PR7 retirement, PR15 migration |
| `SYS-009` | Custom-ROM OTA/`addon.d` survival | PR15 |
| `SYS-010` | Historical API 23–24 System Mode availability/claim | PR7 retirement or PR15 qualification |
| `HID-001` | Classic MagiskHide enable/disable/status independent of SuList and built-in Zygisk | PR12 |
| `HID-002` | Per-package/process add/remove/list persistence and CLI | PR12 |
| `HID-003` | Manager list/filter/system-app/expansion/per-process selection UI | PR13 |
| `HID-004` | `magiskhide exec` isolated mount-namespace command | PR12 |
| `HID-005` | SuList enable/disable, Hide dependency, reboot-only transition, and live-disable refusal | PR12 |
| `HID-006` | SuList settings/list UI and reboot-mismatch messaging | PR13 |
| `HID-007` | Inverse root/module visibility plus automatic manager/SystemUI/Settings enrollment | PR12 |
| `HID-008` | Ptrace zygote/fork monitor, USAP, preinitialized processes, app zygotes, and restarts | PR12 |
| `HID-009` | Isolated/prefix matching, shared UID, secondary users/work profiles, and package rescans | PR12 |
| `HID-010` | Per-process cleanup of Magisk/module/early-mount/injected visibility | PR12 with PR14 |
| `HID-011` | Daemon's own internal namespace visibility after `ba6ed414` | PR12 |
| `HID-012` | Dynamic `/system/bin` MagiskSU/applet exposure and zygote-restart unmount | PR12 |
| `HID-013` | Randomized `/dev` daemon socket and SU-request FIFO endpoints | PR12 |
| `HID-014` | Enforcing/permissive/disabled-SELinux and Waydroid-style zygote operation | PR12 |
| `HID-015` | `hidelist`/`sulist`/`denylist` schemas, settings, CLI/provider source of truth, and rollback migration | PR12 |
| `HID-016` | Published SU injection relocation `/system/bin`→`/apex/com.android.runtime/bin`, `/debug_ramdisk/su` fallback, and compatibility-driven reversion | PR12 with PR15 |
| `HID-017` | MagiskSU exposure delayed until boot complete | PR12 with PR15 |
| `HID-018` | Lite product's always-enforced inverse SuList/whitelist and migration to the selected product | PR12 with PR13 and PR16 |
| `HID-019` | Lite product's log-based process monitoring lifecycle and visibility contract | PR12 with PR15 |
| `ZYG-001` | Older-tag built-in API v5, module loading, companion IPC, memfd loading and Riru exclusion; Hide integration is the explicit `ZYG-001-hide` child | PR11; child PR12 |
| `ZYG-002` | Ptrace-init injection architecture | PR11 |
| `ZYG-003` | GrapheneOS Android 14/QPR2 JNI descriptors; physical qualification is the explicit `ZYG-003-device` child | PR11; child PR15 |
| `ZYG-004` | Futile Hide handling for Zygisk module libraries | PR11 |
| `ZYG-005` | Faster revert/unmount path from `7072f9e9` | PR11 |
| `ZYG-006` | Zygote restart-monitor reliability fix from `be732edb` | PR11 |
| `ZYG-007` | Built-in removal, external-only direction, and exact provider/Hide/SuList migration contract | PR11 with PR12 |
| `ZYG-008` | Lite product's explicitly no-Zygisk behavior and migration/retirement impact | PR11 with PR16 |
| `MOD-001` | Global early-mount files and ordering | PR14 |
| `MOD-002` | Per-module `early-mount` storage, install, disable, and removal | PR14 |
| `MOD-003` | `initrc.d` init-RC injection | PR14 |
| `MOD-004` | `MODDIR/root` standard and expanded partition API | PR14 |
| `MOD-005` | Conditional Magisk binary injection when PATH already exposes tools | PR14 |
| `MOD-006` | Systemless-hosts read-only and visibility behavior | PR14 |
| `MOD-007` | Mirrorless magic-mount topology and visibility | PR14 |
| `MOD-008` | Shared tmpfs mount propagation to later namespaces | PR14 |
| `MOD-009` | `REMOVE` char-device whiteout deletion | PR14 |
| `MOD-010` | `.replace` directory semantics | PR14 |
| `MOD-011` | Live `sepolicy.rule` application and pre-init refresh/synchronization | PR14 |
| `MOD-012` | Empty-line-safe module policy parser | PR14 |
| `MOD-013` | `action.sh` discovery and execution backend | PR14 |
| `MOD-014` | Module Action manager surface | PR13 |
| `MOD-015` | Per-module `boot-completed.sh` stage | PR14 |
| `MOD-016` | Ordinary install/update/disable/remove/rollback, boot scripts, interruption, and safe mode | PR14 |
| `MOD-017` | Pre-init storage preference, no-`/persist` policy, and cache/metadata/data migration | PR14 |
| `MOD-018` | `.magisk/block` to `.magisk/device` layout compatibility | PR14 |
| `MOD-019` | `/apex` peer-group propagation and its namespace/detection behavior | PR14 with PR15 |
| `MOD-020` | Correct symlink handling distinct from `REMOVE` whiteout character devices, including upgrade from the shipped bug | PR14 |
| `MOD-021` | Historical module-template ZIP bytes, endpoint, guards, extended APIs and author migration | PR10 with PR14 |
| `MOD-022` | Lite product's published modules-unsupported contract and user migration | PR14 with PR16 |
| `SU-001` | Disabled, system-credential, and manager biometric authentication modes | PR13 |
| `SU-002` | Prompt/allow/deny/revoke/timeout, namespace, shared UID, multiuser, and no-manager lifecycle | PR13 |
| `SU-003` | Deterministic manager policy-row retrieval (`LIMIT 1`) | PR13 |
| `SU-004` | Daemon/client authorization, `restorecon`, and SU execution with SELinux disabled | PR12 with PR13 |
| `ID-001` | Kitsune package/application identity and upgrade path from `io.github.huskydg.magisk` | PR9 |
| `APP-001` | Kitsune Mask name, labels, logos/colors, attribution, and unofficial-build warning | PR13 |
| `APP-002` | Hidden-manager create/launch/upgrade/restore plus `com.*` random package generation | PR13 |
| `APP-003` | Manager/stub signature enforcement and retirement of the global bypass | PR10 with PR13 |
| `APP-004` | API 34 download engine, user-initiated jobs, foreground-service behavior, and suspendable I/O | PR10 |
| `APP-005` | Stub API 34 loading, expected-version self-repair, and manager-driven stub upgrade | PR10 |
| `APP-006` | HuskyDG/1q23 endpoints, channels, full-manager/stub URL migration, and failure behavior | PR10 |
| `APP-007` | FakeGMS ProviderInstaller restricted to system GMS | PR13 |
| `APP-008` | Inactive-slot OTA prompt requiring the System Updates Restart action | PR13 with PR15 |
| `APP-009` | Module-action close/focus/auto-close behavior | PR13 |
| `APP-010` | Flash/action orientation-lock behavior | PR13 |
| `APP-011` | Maintained zh-CN, zh-TW, Vietnamese, Russian, and Turkish fork strings/locales | PR13 |
| `APP-012` | Historical non-obfuscated manager/stub disposition | PR10 |
| `APP-013` | libsu `5.3.0` transition, `5.2.2` rollback and custom `DispatcherExecutor` task semantics | PR13 with PR15 |
| `ID-002` | Fake `29999`/`31000` identity and migration to truthful compatibility fields | PR9 |
| `SEC-001` | Debug ADB-shell automatic root, confined to a non-publishable lab flavor or retired | PR8 with PR16 |
| `SEC-002` | Public `TestKey-2024.jks`, runtime signature bypass, and production-signer migration | PR10 with PR16 |
| `DIST-001` | v31 debug/release manager-and-stub four-APK asset surface and source/tag provenance | PR16 |
| `DIST-002` | Both observed `v27.2-kitsune-4` source/release incarnations and intervening behavior | PR8 with PR16 |
| `DIST-003` | Original Full stable/R65/R66 manager-stub channels, assets and upgrade migration | PR8, PR9, PR10, PR13, PR16 |
| `DIST-004` | Original Lite always-SuList/no-Zygisk/no-modules/log-monitoring product and migration/retirement | PR8, PR11, PR12, PR13, PR14, PR16 |
| `BOOT-001` | P-521 boot-image signing and verification | PR15 |
| `BOOT-002` | 16 KiB binary/ZIP/runtime support, including disable/re-enable history | PR15 |
| `BOOT-003` | Tar input/output with entries larger than 8 GiB | PR15 |
| `BOOT-004` | `magiskboot split -n` compressed-kernel preservation | PR15 |
| `BOOT-005` | 2SI transition avoiding `/init` hexpatch when possible | PR15 |
| `BOOT-006` | Sony `init.real` handling removal and resulting legacy-Sony compatibility | PR15 |
| `DEV-001` | Emulator `/sbin` PATH and missing-directory creation | PR7 generic path, PR15 exact target |
| `DEV-002` | Vivo `do_mount_check` kernel workaround | PR15 |
| `DEV-003` | Historical Samsung PROCA disable/rename workaround | PR15 |
| `ORD-001` | Select-and-Patch for `boot`, `init_boot`, `vendor_boot`, recovery, and supported archives | PR15 |
| `ORD-002` | Ordinary Direct Install | PR15 |
| `ORD-003` | Inactive-slot installation and OTA completion | PR15 |
| `ORD-004` | Ordinary recovery ZIP install/uninstall and stock restoration | PR15 |
| `ORD-005` | Emulator live setup independent of persistent System Mode | PR15 |
| `ORD-006` | MagiskBoot, `resetprop`, `magiskpolicy`, multicall applets, and bundled BusyBox compatibility | PR15 |

</details>
