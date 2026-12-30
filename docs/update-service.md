# Signed manager and stub updates

The manager and stub verify updates against the project signing certificate.
[0.1.1 (31036)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.1) ships the same signed APKs on Stable and Beta. A clean stub
downloads the Stable manager. The [31026 Beta](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0-rc.1)
offers the in-place upgrade on Beta. After installation, an explicit Beta selection stays on Beta.
With no saved selection, the manager follows the new Stable default.

The 31024 Beta and Canary feeds expired on November 2, 2026. That release uses the
previous certificate. Follow the [signer transition](#signer-transition) before reinstalling.

## Ownership and identity

The package remains `io.github.jordan231111.magisk`. Starting with candidate 31025,
the maintainer's shared Android signing identity signs both the manager/stub and metadata.
The feed namespace includes the complete certificate SHA-256. The public
[31026 prerelease](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.0-rc.1)
uses this identity and defaults to Beta. Code 31025 was never published.

```
https://raw.githubusercontent.com/Jordan231111/KitsuneMagisk/update-feed/v1/io.github.jordan231111.magisk/5486b776291d98b9bc5a70586b9af89afce8674fd462889238c0ebd99786a1c1/{stable,beta,canary}.json
```

Release 31024 and earlier installations retain their original public trust and feed URLs.
The package-specific directory immediately under `v1/` belongs to the 31024 signer.
The files immediately under `v1/` belong to the earlier `io.github.huskydg.magisk.next`
package. Preserve those paths and their sequence history. [Package migration](build-info.md#pr15-namespace-migration)

Fresh managers and clean stubs use the channel in their packaged trust file. Version
`0.1.0-rc.1` defaults to Beta. Releases 31031 and 31036 default to Stable. A saved choice
takes precedence over both the default and any leftover View-era channel.
Opening Home checks that channel. Enabling background notifications schedules a fresh check
every twelve hours when the device is idle and connected. Android retains the job across
restarts. Turning the setting off cancels it.
Explicit Stable, Beta and Custom choices persist across same-signer upgrades. Old Debug selections
follow the packaged default. Custom URLs require HTTPS, the project signature and a filename of
`stable.json`, `beta.json` or `canary.json`. Publication to Stable requires the [production gates](release.md).

The new RSA-4096 certificate SHA-256 is
`5486b776291d98b9bc5a70586b9af89afce8674fd462889238c0ebd99786a1c1`.
An external PKCS12 profile supplies the keystore, alias and an owner-only password file.
The build checks the actual keystore certificate against `updates/trust.json`.
The repository and release APKs contain public certificate data. The APK verifier also
checks the installed package and signer, and a restored manager must satisfy its existing
signer checks. The [release gate](https://github.com/Jordan231111/KitsuneMagisk/issues/41)
tracks independent, access-controlled recovery of the active signing identity.

## If the manager cannot verify an update

Check the clock, connection and selected channel, then press **Refresh**. A higher
installed version will reject an older public download. If your Android version
lacks a required HTTPS root certificate, the app may be unable to reach the
signed metadata at all. The [Android 7.0 and Android 10 comparison](https://github.com/Jordan231111/KitsuneMagisk/issues/57#issuecomment-7695685161)
records this difference for the public Beta. [Let's Encrypt](https://letsencrypt.org/docs/certificate-compatibility/)
lists Android 7.1.1 as the starting version for ISRG Root X1 in stock trust stores.

On Android 6 and 7.0 (API 23–24), both the manager and bootstrap downloader
first use the device's usual TLS configuration. If Android reports a missing
trust anchor, a single retry is allowed for the configured channel files on
`raw.githubusercontent.com` or an approved APK redirect to
`release-assets.githubusercontent.com`. The retry uses the platform validator
with the [self-signed ISRG Root X1 certificate](https://letsencrypt.org/certificates/)
in a separate store. Its DER SHA-256 is
`96bcec06264976f37460779acf28c5a7cfe8a3c0aae11a8ffcee05c0bddf08c6`.
The build checks the certificate in both APKs. Each redirect starts again
with ordinary platform trust. Other endpoints and apps are unaffected.
Hostname validation, signed metadata, expiry and version checks, APK identity
and digest verification apply on both paths.

To exercise a currently signed Beta on a disposable device, run the
`.LiveUpdateTransportTest` class with the matching app instrumentation
runner. This opt-in check reads the public feed and manager APK through
both transports, verifies them under the public certificate in temporary
storage, then removes the files. It does not install an update or change
the device's selected channel.

Use an up-to-date device to download the **full manager APK** from
[project releases](https://github.com/Jordan231111/KitsuneMagisk/releases).
[Verify its identity](build-info.md#production-signer-transition) against the
published release before copying it to the older device. Use an in-place update
only with the same package, matching signer and a newer Android version code.
If the signatures differ, follow the clean reinstall procedure below. Never
disable certificate or signature verification to get past a download error.

## Signer transition

Release 31024 uses certificate
`9b09eb317c96036185884700d9584e63cc4a2a288825a0172633ba7bfe222ec6`.
Android rejects an in-place install of the new signer over that package.
The same applies to installing the old signer over the new one.
[Android app signing](https://developer.android.com/studio/publish/app-signing#considerations)

1. Obtain the new **full manager APK** and the APK currently installed. Keep your device's
   known-good stock image or emulator recovery copy, and back up user data, settings and
   modules you need before removing the old installation.
2. If the current manager is repackaged, use its existing **Restore the Magisk app** action.
   Open the restored original manager and confirm it controls the old installation before
   continuing. If an old stub cannot download its manager, use the full APK with its original
   signer for recovery. Retain the working installation until recovery is available.
3. For an ordinary rooted device, return to its known-good stock boot configuration using the
   old installation's supported uninstall or recovery procedure. For System Mode, use the
   **old manager's Complete Uninstall** while it can still authenticate and apply the supported
   cold restart. Confirm the old backend has stopped. Remove any remaining old manager through
   Android app settings. A device that has only the manager installed needs just the app removal.
4. Install the new full manager and complete a fresh install of its matching backend using
   the documented route for your device. Recheck root requests, policies and modules after
   restarting. Android removes private app settings when the old package is uninstalled.
   [Installation and recovery](install.md)

## Wire contract

An envelope has exactly `schema`, `key_id`, `payload`, and `signature`. `payload` is canonical base64
of the UTF-8 JSON bytes. The RSA PKCS#1 SHA-256 signature covers the domain separator
`KitsuneMagisk update v1\n` followed by those exact bytes. Clients reject duplicate/unknown keys,
malformed UTF-8, noncanonical base64, invalid numbers, excess nesting and oversized input.

The signed payload separates its distribution channel (`beta`/`stable`/`canary`) from the APK
build channel (`next-system` for code 31025). It records monotonic sequence, issue/expiry times, product and Android
versions, minimum Android API, package, exact source/upstream commits, dirty state, build ID, protocol,
variant, signer, inline release/migration notes, release tag, and separate manager/stub URL/size/SHA-256
descriptors. The publisher derives the minimum API from both APK manifests; clients reject unsupported
Android versions before downloading, and API 24+ also compares the parsed manifest requirement.
Metadata is limited to 128 KiB, manager APKs to 200 MiB and stubs to 8 MiB. Validity is at most
30 days (14 by default). Public publication tooling rejects dirty sources and debug artifacts.
QA fixtures are signed test inputs in ignored `out/`, explicitly separate from feed preparation.

Rollback protection persists accepted sequence and payload hash per channel, the highest accepted
Android code and its APK hash across channels, and the latest valid observed time. Switching channels
does not reset the floor. The same sequence cannot change content; the same app code cannot identify
different APK bytes. A clock rollback beyond five minutes, expired metadata or corrupt saved state
fails closed. Refreshing a channel requires a higher sequence; the publisher can authenticate expired
old metadata to preserve its floor. Clearing app data/root-controlled rollback is outside the remote
replay boundary; the installed/embedded app-code floor and expiry still apply.

All network operations are bounded and run off the manager UI thread. Metadata reads have a
60-second transfer budget and APK reads a ten-minute budget, in addition to bounded connection/read
timeouts; slow trickles cannot hold a downloader indefinitely. Metadata redirects stay on
the selected HTTPS host. APK descriptors must name this repository's release/tag, and redirects are
limited to GitHub and its release-asset host. Credentials, plaintext redirects, unexpected encoding
and excessive redirect chains are rejected. Streams are length/hash checked before any installation.
Stopped jobs/services cancel their downloads, interrupted APK writes abandon the installer session,
and unsuccessful metadata checks still finish their scheduler job.

The platform verifies the APK signature and exact signer/package/version; the APK's build info and
embedded stub must also match the signed record. Files are written to private temporary paths,
synced, verified, made read-only and atomically renamed. Failed downloads retain the current manager.
Unfinished `.part` files are never loadable. Hidden-manager current/update/development/seed APKs are
verified before creating a classloader, independently of whether they arrived through this client.
This uses the platform's certificate collection with verification enabled, as in
[AOSP PackageManager](https://android.googlesource.com/platform/frameworks/base/+/4be0bf277e19be48f68bb50904ecbd9e872c751e/core/java/android/content/pm/PackageManager.java).
API 28+ requests both signature flags: [Android 9-10's archive parser](https://android.googlesource.com/platform/frameworks/base/+/android-10.0.0_r47/core/java/android/content/pm/PackageManager.java)
requires the legacy flag to collect and verify certificates even when modern signing information is requested.

## Publication and verification

Use the [release guide](release.md) to prepare, qualify and publish a candidate.
Publish the exact tested APKs before their signed feed, preserve the channel sequence floor,
and keep production and debug signing identities separate.
Before signing, `prepare` verifies the current envelopes on all project channels, including
expired ones. Promoting an existing Android version code requires the same release artifacts
and build identity. Sequence numbers advance independently on each channel.

### Renew an existing publication

Renewal extends the availability of an already published manager and stub between releases.
Clients keep enforcing the signed expiry. From a trusted publisher checkout with Git, JDK 21
and Android SDK Build Tools, initialize a dedicated bare clone of the feed (once per host)
and check its active channels:

```sh
git clone --bare --no-tags --single-branch --branch update-feed \
  https://github.com/Jordan231111/KitsuneMagisk.git /private/publisher/feed.git
python3 tools/renew_updates.py --feed /private/publisher/feed.git --anchor "$TRUSTED_FEED_COMMIT"
```

Use an independently reviewed full `update-feed` commit for the anchor. The clone retains
the latest verified head and refuses rewritten history. A protected hosted runner pins its
anchor in the publisher environment. [Publisher setup](publisher.md)

With five days or fewer remaining, the publisher signs a new 14-day window for each due
channel, including an expired one. Use `--channel` to require specific existing channels.
The command defaults to a read-only public check. On the signing host, use:

```sh
python3 tools/renew_updates.py --feed /private/publisher/feed.git --anchor "$TRUSTED_FEED_COMMIT" \
  --publish --config "$ANDROID_SIGNING_PROFILE"
```

The publisher checks signed Git history against the live feed, resolves the immutable
release tag, checks the archived qualification against its original publication time,
and re-verifies the public APK hashes, signatures, build identity and embedded stub.
An archived receipt can establish the original qualification after seven days. New bytes
and new channels still require the initial promotion process. Renewal changes only sequence,
issue time and expiry. All due channels publish together, conditional on the verified remote
head. The publisher then reads back the exact new envelopes from their public URLs. If a
push succeeds but the CDN check times out, rerun the check. A missing or withdrawn channel,
changed release, invalid signature or conflicting history requires investigation.

Verify the actual public downloads:

```sh
scripts/env.py python3 tools/update_service.py verify-published \
  --url https://raw.githubusercontent.com/Jordan231111/KitsuneMagisk/update-feed/v1/io.github.jordan231111.magisk/5486b776291d98b9bc5a70586b9af89afce8674fd462889238c0ebd99786a1c1/beta.json \
  --channel beta --output out/published-update-verification
```

If the release includes `app-debug.apk`, supply `--debug-apk-sha256` with its tested digest.
The verifier rejects extra APKs unless explicitly pinned. Then test a clean production stub
and confirm that its installed manager matches the published APK.

Verify the public metadata and immutable APKs for the release's default channel with
`verify-published --channel beta` for a Beta release or `--channel stable` for a Stable release.
Start each check on a fresh unrooted guest.
Verify both Beta and Stable metadata and compare the downloaded manager and stub
digests across channels. Check the public 31036 manager on Beta and Stable.
The fresh final stub should use Stable.

1. Install a lower-code full manager with the same signer and channel default. A lab-only
   predecessor may exercise the first release under a new signer. Set a non-channel app
   preference, leave the channel untouched and open Home. Confirm the offered version
   exceeds the installed code. Accept the update through the Android package installer,
   then verify the installed APK SHA-256, version, retained preference and displayed channel.
2. From a clean baseline, install only the published stock stub, open it and accept its
   download and Android installation prompts. Confirm the installed package, signer,
   version and APK SHA-256 match the full manager in the signed channel metadata.

CI uses a disposable signer. `tools/update_service.py test-fixtures --config /path/to/config.prop`
prepares failure cases for `UpdateServiceTest`; it does not need the production key.
MuMu cold boots require full CLI close/open, never `adb reboot`.

## Historical distribution and remaining gates

Original Full/Lite and moved-tag release provenance remains in the PR8 ledger. Their dead/unsigned
endpoints are not trusted redirects into the new feed. A matching old version label is not an
authenticated upgrade path. The [historical ledger](port-ledger.md), [Hide/SuList contract](hide-policy.md)
and [module contract](module-contract.md) describe retained behavior and migration. Keep an existing
qualified setup where the replacement target remains unqualified.
The [historical module template](port-history/module-template.json) retains its exact 8,537-byte
digest and immutable archive locator. It is an archival reference for the old module API, not an
advertised installer/template for the new runtime. The [module contract](module-contract.md) records
that API's tested migration.

## Acceptance evidence

For [0.1.1 (31036)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.1),
Beta sequence 7 and Stable sequence 2 delivered identical APKs. Both public upgrades
from 31031 kept the UID, theme and channel. A clean installer downloaded the same
manager and opened on Stable. On Android 15, reopen the installer if Android returns
to the launcher after you allow installation from this source.

The [31036 receipt](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.1/release-info.json)
binds the maintainer's acceptance of the [MuMu uninstall risk](https://github.com/Jordan231111/KitsuneMagisk/issues/129)
and [failed LSPosed embedded launch](https://github.com/Jordan231111/KitsuneMagisk/issues/45)
to the exact source and signed APK hashes. The suite result remains false. Neither
exception applies to another build.

The [PR10 acceptance record](update-service-acceptance.json) retains the original package's
public-download, clean-stub, manager-update and signer checks. The
[Release 31024 record](release-pr16.json) identifies the published APKs, the clean production-stub
download, the release and debug System Mode lifecycle on the tested MuMu instance, and restoration
of its original state. Physical testing is deferred under
[#39](https://github.com/Jordan231111/KitsuneMagisk/issues/39).
