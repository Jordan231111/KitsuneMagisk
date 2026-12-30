# Release qualification

[Kitsune Mask 0.1.0 (31031)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0)
is the first Stable release under the shared signer. The [qualification receipt](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.0/release-info.json)
identifies the tested head of [PR #125](https://github.com/Jordan231111/KitsuneMagisk/pull/125).
The Beta and Stable feeds serve identical APKs. The [31026 Beta](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0-rc.1)
supports an in-place upgrade. See the [channel and preference checks](update-service.md#publication-and-verification).

The [31024 acceptance](release-pr16.json) for [PR16](https://github.com/Jordan231111/KitsuneMagisk/pull/44)
records the previous signer's APKs, public updates and cleanup.
Its Beta and Canary feeds expired on 2026-11-02. Follow the [clean reinstall procedure](update-service.md#signer-transition)
when moving from 31024. [Certificate identities](build-info.md#production-signer-transition) ·
[Update tracking](https://github.com/Jordan231111/KitsuneMagisk/issues/57)

For **0.1.1 (31034)** the [release policy](release-policy.json) requires all 37 PR jobs,
including Cuttlefish, the hosted AVDs and Product gate. Test both variants locally on
ARM64 AVDs at API 29, 35 and 36 with 4 KiB pages, API 35 with 16 KiB pages and
two separate disposable MuMu guests. Use the [disposable guest procedure](#disposable-guest-evidence).
The [31031 single-guest procedure](https://github.com/Jordan231111/KitsuneMagisk/blob/aff7e873e/docs/release.md#single-guest-evidence)
and 31025 scope apply only to those historical releases.

Physical validation is [deferred](https://github.com/Jordan231111/KitsuneMagisk/issues/39).
The only permitted gaps for 31034 are GrapheneOS QPR2, legacy Sony boot, physical
inactive-slot OTA and recovery ZIP restoration. Keep them unverified in the
[historical ledger](port-ledger.md), receipt and release notes. Do not infer
hardware support from simulator results.

Builds on the integrated source use the pinned Magisk v31.1 release
at `0972f67d97f9b6302b67c5171283330c74114b4a`. The project reviews later changes
individually. [Source and artifact gate](next-system-pr16.json) ·
[Upstream v31.1 release](https://github.com/topjohnwu/Magisk/releases/tag/v31.1) ·
[Upstream tracking](https://github.com/Jordan231111/KitsuneMagisk/issues/49)

The release ledger records tested replacement or migration decisions for the three unresolved historical source relationships. Independent recovery of the shared signer was verified on 2026-12-07. A different signer needs its own recovery proof. [Historical archives](https://github.com/Jordan231111/KitsuneMagisk/issues/40) · [Signing recovery](https://github.com/Jordan231111/KitsuneMagisk/issues/41) · [Publisher operation](publisher.md)
System Mode is available in both variants from code 31023, with [direct app installation](https://github.com/Jordan231111/KitsuneMagisk/pull/51) from code 31024.
The release matrix must exercise
the actual production-signed APK; debug tests alone do not qualify it. The implementation and existing qualification
records remain available. Candidate releases claim only their exact tested targets.

## Prepare a candidate

On the signing machine, use the exact clean PR head that passed all required jobs.
With the SDK, ONDK, JDK, GitHub CLI and external production JSON profile in place,
one command prepares the signed candidate. Set `ANDROID_SIGNING_PROFILE` to the
private profile path and `CI_RUN` to the successful pull-request run ID.

```sh
scripts/release.sh candidate --ci-run "$CI_RUN"
```

The command verifies the source and hosted checks, validates the external signer,
builds both variants, verifies the APKs and embedded loader, and writes
`out/candidate-build.json` and `out/rust-sbom.cdx.json`. It never tags or publishes.
The production APK embeds its own signed stub and certificate. Re-signing a lab
manager alone would break that pairing. Use the resulting production APKs for
the upgrade and lifecycle checks below. Only the subsequent verification step
can issue a release receipt.

1. Use an Android upgrade code above all previously distributed codes in `kitsune-build.json`,
   update the reviewed source contract and commit it.
   Preserve the compatibility epoch and protocol unless their contracts change.
   Preserve the exact clean final PR head for qualification. CI must test that head
   or its merge with the reviewed base and the identical tree. A new merge commit
   with identical contents still has a different build ID. For a final Stable
   candidate, set the fresh-install channel to Stable before building. Existing
   installations keep their saved choice.
2. Build both variants with `./build.py all` and
   `./build.py -r -c "$ANDROID_SIGNING_PROFILE" all`. Set `ANDROID_SIGNING_PROFILE` to the external shared Android JSON profile.
   Its private keystore and password file stay outside the checkout. CI's disposable signer is only for testing. Cargo uses the committed lockfiles.
3. Run the host suite, both Clippy profiles, app lint and the full PR workflow. Run the local
   matrix in `release-policy.json`.
   The release verifier checks every required CI job, including each API, image and architecture.
   Review the required list alongside any matrix change. Preserve the exact
   APKs, test logs and `kitsune.device-qualification.v1` records for each target.
   On local AVDs set `AVD_STRESS_ITERATIONS=8` and `AVD_STRESS_PARALLEL=6` for 48 root requests per variant.
   The concurrency-only runs also execute `MagiskAppTest#testSuRequest` to authorize the lab shell.
4. Audit all three owned Rust lockfiles with `scripts/env.py cargo audit --file PATH --json`.
   Retain the raw reports and current lockfile digests. Every lockfile must pass without
   vulnerabilities or dependency warnings.
5. Assemble `acceptance.json` beside its evidence files. Schema `1` includes `source_commit`,
   `ci_run`, `checks` (`host`, `clippy`, `lint`, `build-debug`, `build-release`), `runtime` keyed by
   the policy's target IDs, `mumu_lifecycle`, and `audits` keyed by the three Cargo.lock paths.
   Every file reference has a relative `path` and `sha256`. Checks include `command`, `exit_code`
   and `log`; audits include `lock_sha256`, UTC `checked_at` and `report`. The MuMu lifecycle
   record identifies the source/APK and each required lifecycle outcome. Preserve actual
   results; a success flag is a maintainer attestation, not a substitute for the linked logs.

```sh
scripts/release.sh verify --acceptance /path/to/evidence/acceptance.json
scripts/release.sh inventory
scripts/env.py python3 tools/update_service.py prepare \
  --config "$ANDROID_SIGNING_PROFILE" --qualification out/release-info.json \
  --channel beta --sequence NEXT_SEQUENCE --notes /path/to/release-notes.md \
  --output /path/to/feed/beta.json
```

The receipt binds the exact clean source, APK hashes, production certificate, runtime records,
current audits and passing CI jobs. Qualification expires after seven days. The Rust CycloneDX
inventory covers native/build-tool dependencies; the source contract records native submodules
and toolchain pins. It is not a complete Android or operating-system SBOM.

### Disposable guest evidence

Follow the [MuMu procedure](device-qualification.md#mumu). No disk or settings
backups are needed. The historical target names `mumu-device-1-debug` and
`mumu-device-1-release` in the matrix describe API 32 ARM64, 4 KiB, permissive
SELinux. Never use them to select an instance. Keep both new instance IDs distinct
and above 1. Keep private records of CLI and ADB observations.

The hashed `mumu_lifecycle` record binds `source_commit` and production `apk_sha256`
to the outcomes `suite_passed`, `upgrade_preserved_data`, `vendor_root_disabled`
and `uninstall_passed`. Under `runs`, link one hashed JSON record per variant.

- Record `instance_id`, `disposable`, installed manager `installed_sha256`, a hashed
  running daemon `backend` identity, `suite_passed`, `vendor_root_disabled`,
  `uninstall_passed` and `instance_deleted`.
- Link hashed `before` and `after` observations of the clean guest and the cold
  boot following uninstall. Each includes `instance_id`, `boot_id`, `runtime_absent`
  and matching stock `state` with `fingerprint`, `settings` and `files`.
  Check the paths and SHA-256 controls defined in [the verifier](../tools/release.py).
- Each entry in `launches` records the CLI `instance_id`, `adb_port`, disabled
  `vendor_root` and matching Android `boot_id`. Capture setup, one or more cold
  boots and acceptance with increasing UTC timestamps. Every boot ID must be unique.

Link the production `upgrade` report to the release setup `boot_id` and `instance_id`.
Start with public 31031, save Beta and Fraxure (Legacy), upgrade the manager in place
and cold-launch it. Record `before` and `after` with `application_id`, `uid`,
`app_version_code`, APK `sha256`, `certificate_sha256`, `channel` (`beta`) and
`theme` (`FRAXURE`). Require the same signer, UID and preferences. Test the
runtime upgrade separately. Fresh installations must default to Stable.

## Publish the tested bytes

Create a draft GitHub release at the receipt's source/tag. The maintainer chooses its prerelease
or regular-release status; this does not change the receipt’s eligible update channels. Attach only the tested manager,
matching stub, checksums, release receipt, Rust inventory and reviewed notes. An explicitly tested
debug manager may accompany the release for diagnostics; it uses a different signer
and never enters the update feed. Exclude instrumentation APKs, private signing files and fault fixtures.

Publish the immutable release, then publish metadata to the signer-specific namespace in
`updates/trust.json`. Preserve the sequence floor within that channel and the historical feed files.
Use `tools/update_service.py verify-published` and a clean production stub to check public downloads,
signer, embedded stub and manager startup. See [the update protocol](update-service.md).

Historical-public-key, debug-key and previous-package installations require backup and explicit
reinstallation as described in [namespace migration](build-info.md#pr15-namespace-migration).
Never disable certificate checks to make an upgrade succeed.

Stable metadata additionally requires an empty production-blocker list, a passing historical audit for the
declared device scope, a final semantic product version and a Stable default for fresh installations.
Closing an issue alone does not qualify a target.
Known intermittent lab failures remain tracked in [#43](https://github.com/Jordan231111/KitsuneMagisk/issues/43).

The Android 16.1 acceptance used an explicit temporary `-kernel` override matching the official
PR15 kernel digest. The installed SDK had a different custom kernel and was preserved. Bind
SDK inputs before testing; the qualification archive contains the actual harness and kernel record.
