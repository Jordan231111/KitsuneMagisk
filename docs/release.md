# Release qualification

[PR16](https://github.com/Jordan231111/KitsuneMagisk/pull/44) is merged. The
[Release 31024 acceptance](release-pr16.json) records the tested APKs, public updates and cleanup.
[PR #51](https://github.com/Jordan231111/KitsuneMagisk/pull/51) restores direct System Mode
installation without host authorization or full user-data snapshots. Release 31024 was published as a regular
GitHub release. Code 31025 uses a different production certificate. It requires qualification of its own APKs and a clean
reinstall from 31024. [Certificate identities](build-info.md#production-signer-transition) ·
[Reinstall procedure](update-service.md#signer-transition)

[0.1.0-rc.1 (31026)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0-rc.1)
is the published Beta prerelease. The 31024 Beta and Canary feeds expired on 2026-11-02.
The [shared-signer Beta channel](update-service.md) serves 31026. The latest regular
release, 31024, requires a clean reinstall. [Update tracking](https://github.com/Jordan231111/KitsuneMagisk/issues/57)

A private upgrade test starts with the verified public 31026 APK. Set a distinctive
theme and an explicit update channel. Record the installed APK hash and version,
install a higher-code candidate with the same certificate without uninstalling,
then verify the new installed bytes and saved choices after a cold launch.
This test gives no permission to publish. A future Stable build must deliberately
default new installations to Stable and deliver identical final APKs through
both Beta and Stable.

Only code 31025 may count temporary AVDs and Cuttlefish as simulated phones for Stable qualification.
Report the routes exercised on each image and the separate MuMu System Mode results. Physical
GrapheneOS QPR2, legacy Sony boot, inactive-slot OTA and recovery ZIP behavior remain unverified.
The full historical ledger keeps these four physical claims open. [Physical device tracking](https://github.com/Jordan231111/KitsuneMagisk/issues/39) · [Device qualification](device-qualification.md) ·
[Release policy](release-policy.json)

Builds use the maintained `next-system` branch and the pinned Magisk v31.0 prerelease
base. Official v31.1 became stable on 2026-10-25. The project reviews later changes
individually. [Source and artifact gate](next-system-pr16.json) ·
[Upstream v31.1 release](https://github.com/topjohnwu/Magisk/releases/tag/v31.1) ·
[Upstream tracking](https://github.com/Jordan231111/KitsuneMagisk/issues/49)

The release ledger records tested replacement or migration decisions for the three unresolved historical source relationships. Independent recovery of the shared signer was verified on 2026-12-07. A different signer needs its own recovery proof. [Historical archives](https://github.com/Jordan231111/KitsuneMagisk/issues/40) · [Signing recovery](https://github.com/Jordan231111/KitsuneMagisk/issues/41) · [Publisher operation](publisher.md)
System Mode is available in both variants from code 31023, with direct app installation from code 31024.
The release matrix must exercise
the actual production-signed APK; debug tests alone do not qualify it. The implementation and existing qualification
records remain available. Candidate releases claim only their exact tested targets.

## Prepare a candidate

1. Use an Android upgrade code above 31026 in `kitsune-build.json`, update the reviewed source contract and commit it.
   Preserve the compatibility epoch and protocol unless their contracts change.
2. Build both variants with `./build.py all` and
   `./build.py -r -c "$ANDROID_SIGNING_PROFILE" all`. Set `ANDROID_SIGNING_PROFILE` to the external shared Android JSON profile.
   Its private keystore and password file stay outside the checkout. CI's disposable signer is only for testing. Cargo uses the committed lockfiles.
3. Run the host suite, both Clippy profiles, app lint and the full PR workflow. Run the local
   matrix in `release-policy.json`, including 4/16 KiB AVDs and a disposable MuMu guest.
   The release verifier checks every required CI job, including each API, image and architecture.
   Review the required list alongside any matrix change. Use the [device guide](device-qualification.md)
   to distinguish a lab guest from the existing lifecycle evidence requirements. Preserve the exact
   APKs, test logs and `kitsune.device-qualification.v1` records. MuMu requires full CLI close/open,
   current-format upgrade/data preservation, vendor-root-off checks, uninstall and original-image restore.
   Set `AVD_STRESS_ITERATIONS=8` and `AVD_STRESS_PARALLEL=6` for 48 root requests per variant;
   the concurrency-only runs also execute `MagiskAppTest#testSuRequest` to authorize the lab shell.
4. Audit all three owned Rust lockfiles with `scripts/env.py cargo audit --file PATH --json`.
   Retain the raw reports and current lockfile digests. Every lockfile must pass without
   vulnerabilities or dependency warnings.
5. Assemble `acceptance.json` beside its evidence files. Schema `1` includes `source_commit`,
   `ci_run`, `checks` (`host`, `clippy`, `lint`, `build-debug`, `build-release`), `runtime` keyed by
   the policy's target IDs, `mumu_lifecycle`, and `audits` keyed by the three Cargo.lock paths.
   Every file reference has a relative `path` and `sha256`. Checks include `command`, `exit_code`
   and `log`; audits include `lock_sha256`, UTC `checked_at` and `report`. The MuMu lifecycle
   record identifies the source/APK and each required install/restore outcome. Preserve actual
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
declared device scope, and a final semantic product version. Closing an issue alone does not qualify a target.
Known intermittent lab failures remain tracked in [#43](https://github.com/Jordan231111/KitsuneMagisk/issues/43).

The Android 16.1 acceptance used an explicit temporary `-kernel` override matching the official
PR15 kernel digest. The installed SDK had a different custom kernel and was preserved. Bind
SDK inputs before testing; the qualification archive contains the actual harness and kernel record.
