# KitsuneMagisk development roadmap

KitsuneMagisk Next maintains ordinary Magisk installation, root authorization and recovery alongside the fork’s System Mode, early mounting, module APIs, provider choice, MagiskHide and SuList. The maintained branch is `next-system`. The previous implementation is preserved at `archive/kitsune` and the signed update metadata lives on `update-feed`. [Installation](docs/install.md) · [Tested targets](compatibility/TESTED.md)

## Release status

[0.1.0-rc.1 (31026)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0-rc.1) is the public Beta prerelease from `baa0a1491`. [PR #61](https://github.com/Jordan231111/KitsuneMagisk/pull/61) brought the same tree to `next-system`. The regular [Latest release](https://github.com/Jordan231111/KitsuneMagisk/releases/latest) remains [31024](docs/release-pr16.json). Its signer differs, so moving to the RC requires a [clean reinstall](docs/update-service.md#signer-transition). Update the installed backend as well as the manager to get the shared module installer fixes.

- **Qualification.** [All 36 PR jobs passed on attempt 3](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/48226358492/attempts/3). The [receipt](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.0-rc.1/release-info.json) and [evidence archive](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.0-rc.1/qualification-evidence.zip) cover debug and production on ARM64 SDK guests at API 29, 35 and 36 with 4 KiB pages, API 35 with 16 KiB pages, and disposable MuMu API 32 with 4 KiB pages. MuMu exercised System Mode. Physical devices remain [separate work](https://github.com/Jordan231111/KitsuneMagisk/issues/39).
- **Updates.** Fresh RC installations default to Beta. A clean stub installed the public manager. A private same-signer 31025 manager on Beta upgraded through the public feed and retained settings. The [publisher renewed the signed feed](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/48242618917) without changing APKs. The old 31024 feeds expired. [Update protocol](docs/update-service.md) · [#57](https://github.com/Jordan231111/KitsuneMagisk/issues/57)

## Next milestone — official Magisk v31.1 upgrade

**Planned.** The [current base](kitsune-build.json) is official v31.0 (`96221b69f`) plus selected fixes. Target the complete [v31.1 release](https://github.com/topjohnwu/Magisk/releases/tag/v31.1) at [`0972f67d9`](https://github.com/topjohnwu/Magisk/commit/0972f67d97f9b6302b67c5171283330c74114b4a). Track the [137 commits](https://github.com/topjohnwu/Magisk/compare/v31.0...v31.1) in [#49](https://github.com/Jordan231111/KitsuneMagisk/issues/49). The [earlier review](docs/device-pr15/upstream-fixes.json) covered the first 90 through `af8c2566b`. Recheck its eight ports and three equivalent behaviors, then account for the remaining 47. Review later development commits separately.

For each change, record the upstream revision, local implementation or reason for divergence, and test evidence. Keep upstream attribution. Integrate in dependency order and obtain maintainer approval before removing a supported workflow or changing its defaults.

| Workstream | Port and verify |
|---|---|
| Toolchain and host builds | Reconcile Gradle, Cargo, XZ and submodule updates, the AVD scripts and CI. Build and test native MagiskBoot on Linux and macOS, then run the four Android ABI builds and three lockfile audits. |
| Boot images | Port native ChromeOS signing and automatic re-signing before retiring `futility`. Cover XZ BCJ filters, compressed zImage detection and malformed input. Recheck existing AVB1 DER, AVB2 descriptor and Samsung SignerVer02 preservation with independently verified round trips. |
| Patching and firmware | Unify local and URL inputs for raw images, OTA and factory ZIPs, Odin TARs and Aluminium OS recovery GPTs. Port Pixel and Googlebook firmware suggestions, read/write progress and rates. Test cancellation, short reads and corrupt archives. Require explicit device selection, confirmation and verified recovery for Googlebook USB output. |
| Core and user profiles | Port Headless System User Mode (HSUM) support across user lookup, manager lifecycle, permissions and notifications. Exercise secondary and locked profiles, missing managers, database NULLs and daemon failures. Recheck group option precedence, argument forwarding and signal handling. |
| Authorization and compatibility | Evaluate explicit advance grants for HSUM. Preserve interactive consent, reauthentication, revocation, API 23, legacy manager, signed stub and saved settings on supported configurations. Upstream drops several of these. Keep unsupported combinations explicit and test denied requests and migration before enabling new routes. |
| Manager and modules | Port adaptive layouts, D-pad and trackpad navigation, accessibility, translations, progress and error handling. Compare Settings state, list refresh, back navigation, log export, terminal exit status, module metadata and cancellation against existing fixes. Exercise process restoration without repeating an install or action. |
| Kitsune regression checks | Preserve System Mode, module and early-mount contracts, MagiskHide and SuList settings, provider choice, and signed updates. Test unavailable services, rapid Settings revisits, retry, stale responses and saved choices across restarts. Record read counts, launch time and memory on matched builds. Keep [unmeasured timings](https://github.com/Jordan231111/KitsuneMagisk/issues/60) open. |

**Exit criteria.** Reconcile the entire tag in Git history before advancing the upstream pin. Update the reviewed source and dependency contracts, compatibility code (v31.1 uses `31100`), build identity checks, migration notes and installation guides together. Keep the Android upgrade code and daemon protocol independent. Run the full PR matrix, boot corpus and [device qualification](docs/device-qualification.md) against the integrated debug and production builds. Require target-specific HSUM and Googlebook evidence before claiming support. Keep the four physical claims below open until independently demonstrated.

## Milestones

The PR numbers in the first column are roadmap milestones. GitHub numbers identify the actual integration. Older results belong to the named source line and target.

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

## Historical parity and installation contracts

The pre-maintenance endpoint is `8e854f378` and its shared Magisk ancestor is `154121f3`. The inventory also covers older and later tagged releases, both observed `v27.2-kitsune-4` incarnations, Full and Lite channel metadata, external module-template assets and the legacy manager. Changes that disappeared before the last snapshot can still affect users. [Source and shipment inventory](docs/port-ledger.md) · [Original source](https://github.com/Jordan231111/KitsuneMagisk/tree/8e854f378ebabe427f02d65615ddee57af5b53d0)

The historical checker accounts for 192 commits and 726 commit/path changes. Of 108 behavior rows, the ledger records 23 inherited, 55 ported with tests, 26 deliberately retired with evidence and four awaiting physical targets. Release 31024 also had four open archive limitations. The standalone stable stub was recovered. For the other three original compiled-source uncertainties, the release audit verifies per-feature replacement, reinstall or migration evidence. The old binaries retain their historical provenance limits. A ledger decision can be reopened when a user workflow diverges from its cited evidence. [Machine-readable dispositions and migrations](docs/port-ledger.json) · [Original stable archive](docs/port-history/original-stable.json)

- **Manager and SU.** Compare the original and current installed managers through the normal user path. A user must be able to find the labeled control, understand eligibility, change a setting, observe the result after relaunch and recover from denial, cancellation or process death. Check visible labels and summaries, accessibility, translations, saved settings and release resource shrinking. The RC restores the labeled Settings actions from the original and legacy managers. Check discoverability and preference retention separately from package replacement. Preserve consent deadlines, credential requirements, profile/shared-UID semantics and safe failure. [Manager contract](docs/manager-contract.md) · [Original Settings rows](https://github.com/Jordan231111/KitsuneMagisk/blob/8e854f378ebabe427f02d65615ddee57af5b53d0/app/src/main/java/com/topjohnwu/magisk/ui/settings/SettingsItems.kt) · [#56](https://github.com/Jordan231111/KitsuneMagisk/issues/56)
- **Boot and System Mode.** Qualify ordinary patch-file, Direct Install, inactive-slot OTA, recovery and emulator live setup separately. Managed System Mode requires an eligible rooted writable layout on API 25+. Bind persistent writes to their target, journal owned changes, preserve user data, verify boot and restore originals on uninstall or interrupted operations. Refuse immutable or unsupported layouts before writes. Keep early host authorization and full-instance backups as historical or lab procedures. The 31024 app performs its own eligibility checks. Recovery ZIP activation and automatic System Mode replay through custom-ROM `addon.d` were retired. [Installation and migration](docs/install.md) · [Target requirements](docs/device-qualification.md)
- **Modules and policy.** Preserve versioned capabilities, safe mode, transactional module install/update/rollback, deterministic partition handling, policy-parser behavior and observable action results. Early mounting requires the supported boot stage and pre-init storage. Maintain the documented partition allowlist, conflict handling, file ownership and resource limits. Preserve policy selections across upgrades and scope provider/module compatibility to tested versions. [Module contract](docs/module-contract.md) · [Historical retirements](docs/port-history/retirements.json) · [Module matrix](docs/module-compatibility.md)
- **Identity and updates.** Preserve the project-owned package, certificate and signed feeds, independent API/version fields and documented clean migration from older package or signer identities. Verify the installed app and daemon independently. Preserve negative tests for stale, corrupted, downgraded or incorrectly signed downloads and for unauthorized SU grants. Historical public keys, signature bypasses, implicit privilege by filename and automatic ADB root are retired. [Build identity](docs/build-info.md) · [Update service](docs/update-service.md)
- **Target claims.** Record source, APK hashes, signer, platform build, ABI, page size, boot/policy layout, cold-boot identity and stock restore for each supported route. SDK boot-header and parser fixtures include legacy rootfs/SAR/2SI, `boot`, `init_boot`, `vendor_boot`, large archives, signatures and SELinux policies. A physical claim requires its own bootloader, encryption, OTA and recovery evidence. Mac host reboot and commercial-emulator version upgrades remain unqualified. Use dedicated emulator instances, restore their original state and report stock control failures. [Device evidence](docs/device-pr15.json) · [Qualification requirements](docs/device-pr15/requirements-audit.md)

## Production gates and tracked work

| Area | Evidence and remaining requirements |
|---|---|
| Physical support [#39](https://github.com/Jordan231111/KitsuneMagisk/issues/39) | Matching devices and recoverable stock images for GrapheneOS Android 14/QPR2 (`ZYG-003-device`), legacy Sony `init.real` (`BOOT-006`), A/B inactive-slot OTA (`ORD-003`) and ordinary recovery ZIP/uninstall/stock restore (`ORD-004`). Exercise patch-file and Direct Install independently on each claimed layout. |
| Historical archives [#40](https://github.com/Jordan231111/KitsuneMagisk/issues/40) | Production dispositions verified for all three remaining source uncertainties. The records distinguish three original K4 release events, cross-check preserved distribution bytes and identify what changed in the later Lite APK. Archived Full and Lite packages passed clean reinstall to owned builds. Tests cover the maintained runtime without `/sbin`. [Reinstall evidence](docs/port-history/clean-reinstall.json) · [Feature decisions](docs/port-ledger.md) |
| Signing recovery [#41](https://github.com/Jordan231111/KitsuneMagisk/issues/41) | Complete for the shared certificate `5486…a1c1`. Two independently restored credentials signed separate challenges. The public keys and signatures matched the pinned certificate. [Hosted proof](https://github.com/Jordan231111/KitsuneMagisk/actions/runs/47937298675/attempts/2) |
| Stable promotion | Use a final semantic version, a higher Android code than 31026 and a fresh seven-day qualification. Clear the production and historical gates. The [simulated-device exception](docs/release-policy.json) is scoped to 31025. Verify debug/production parity and deliberately default new installations to Stable. Publish identical qualified final APKs to Beta and Stable. Verify the RC upgrade, saved channels and clean stub against public downloads. [Build variants](docs/build-info.md#runtime-queries) · [Release procedure](docs/release.md) |

### Reported problems and qualification limits

| Area | Work |
|---|---|
| System Mode | Investigate intermittent qualification drift and recovery after userdata reset with a surviving system payload. Keep evidence from fresh install, upgrade, recovery and uninstall distinct. [#46](https://github.com/Jordan231111/KitsuneMagisk/issues/46) · [#53](https://github.com/Jordan231111/KitsuneMagisk/issues/53) |
| Virtual devices and modules | Investigate intermittent SDK/Cuttlefish failures with stock controls. Pinned third-party module, page-size and signer constraints remain in the module matrix. [#43](https://github.com/Jordan231111/KitsuneMagisk/issues/43) · [#45](https://github.com/Jordan231111/KitsuneMagisk/issues/45) · [#48](https://github.com/Jordan231111/KitsuneMagisk/issues/48) |
| Dependencies and CI | Audit all three owned Cargo lockfiles, test compatible stable dependencies on the pinned Android toolchain and exercise private-key boot signing after crypto changes. The 31025 source uses stable RSA 0.10.0 and LZ4 1.11.1. The audited workspace and both host-tool lockfiles have no reported findings or warnings. Retain the upstream selection and CI runtime migration checks. [#42](https://github.com/Jordan231111/KitsuneMagisk/issues/42) · [#49](https://github.com/Jordan231111/KitsuneMagisk/issues/49) · [#52](https://github.com/Jordan231111/KitsuneMagisk/issues/52) |
| Manager | 31024 lost the visible Settings workflow and legacy theme choices. The 31025 source restores a labeled Settings entry, optional themes, launcher artwork and notification permission handling. It also preserves access to operation results, improves the readability of SU audit and shared-UID information, and guards against stale edits to expired or revoked grants. On Android 16 the signed manager completed both Settings actions and restored the original APK. Theme choice survived relaunch, notification denial and grant updated the visible control, and revoking a saved root grant took effect immediately. [#55](https://github.com/Jordan231111/KitsuneMagisk/issues/55) · [#56](https://github.com/Jordan231111/KitsuneMagisk/issues/56) |

The 31025 installer verifies stock backups before flashing, validates gzip and expanded image size before restoring, and reports failed writes. Inactive-slot installation requires the boot-control service to confirm the opposite slot. Host fixtures cover failed staging, rollback, write errors and slot activation. Physical NAND and OEM OTA recovery still require target-specific results. [Stock backup tests](tests/test_boot_backup.py) · [Image-write tests](tests/test_flash_image.py)

## Continuing maintenance

- On each candidate, run the host/transaction suite, JVM tests, Android lint, native Clippy, four-ABI debug/release builds, artifact/signature checks, boot/policy parser corpora, the historical inventory and the declared runtime matrix. Keep malformed input, fault injection, interrupted upgrades, resource exhaustion, rollback and recovery in scope. Record skips and failed attempts under the exact source and build they tested. [CI workflow](.github/workflows/build.yml) · [Candidate matrix](docs/release-policy.json)
- Preserve the prior P2 hardening worklist across privileged operations. Review unchecked errors and resource cleanup, bound child operations, verify rollback and redact diagnostic data by default. Extend targeted shell, Python, workflow and native static checks where they detect concrete regressions. Keep the upstream comparison, pinned toolchain/submodules, advisory dispositions and sanitizer findings reproducible. [Build instructions](docs/build.md) · [Device qualification](docs/device-qualification.md)
- The contributor guide, code ownership and bug template cover boot, app, policy, module and release changes. The architecture overview describes boot stages, SU consent and module updates. Release notes identify upstream imports, fork changes and migrations. [Contributing](CONTRIBUTING.md) · [Kitsune runtime](docs/details.md#kitsune-runtime)
- The Compose manager, generated target table, translation comparison and capability-based module starter are available. The starter passed local installation through the Android 16 manager. The performance sampler records boot screen enablement, cold manager launch, memory and a paired module-hook duration when available. Full mount and package-rescan timings still lack paired measurements. [Compatibility table](compatibility/TESTED.md) · [Translations](docs/build.md#reviewing-translations) · [Module starter](tools/module-template/README.md) · [Performance samples](docs/device-qualification.md#performance-samples) · [#60](https://github.com/Jordan231111/KitsuneMagisk/issues/60)
- Contributors can verify archived release bytes and compare clean local rebuilds with a disposable signer. The four packaged ABIs build. Optional static RISC-V tools still require a working runtime library and an on-device test. [Independent verification](docs/build.md#independent-release-verification) · [RISC-V tracking](https://github.com/Jordan231111/KitsuneMagisk/issues/58)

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
