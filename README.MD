![](docs/images/logo.png)

# KitsuneMagisk Next

Maintained by [Jordan231111](https://github.com/Jordan231111).

KitsuneMagisk provides Magisk root with Kitsune Hide/SuList, early mounting, module compatibility
and System Mode for writable emulator targets. The maintained source is based on official Magisk
[v31.1](https://github.com/topjohnwu/Magisk/releases/tag/v31.1).
Kitsune retains Android 6 support, the signed loader and interactive access requests.
The [integration review](docs/v31.1-review.csv) records the remaining device checks and fork differences.
Googlebook recovery disk patching and USB output are unavailable in this build.
Ordinary boot-image installation and recovery remain central to the project.

The source targets 0.1.0 (31031). Production qualification is pending. Download published
managers (`app-release.apk`) from [GitHub Releases](https://github.com/Jordan231111/KitsuneMagisk/releases).
Each qualified build includes the tested APK digests and platform results. Release 31024 also has an
[archived acceptance record](docs/release-pr16.json). See the [tested installation routes](compatibility/TESTED.md)
and the [roadmap](DEVELOPMENT_ROADMAP.md) for device coverage.

Current source uses **Kitsune Mask** on the home screen, following the
[original launcher label](https://github.com/Jordan231111/KitsuneMagisk/commit/ed3ff99f96be08dd4981e64eb94080bbbd506acd).
The manager still identifies this fork as KitsuneMagisk Next inside the app.
The package remains `io.github.jordan231111.magisk`. Release 31024’s beta and canary feeds
expired on 2026-11-02. Its full manager APK remains available from its release. Code
31025 uses a different production certificate. Moving to that signer requires a
clean manager reinstall and the matching backend. [Signing transition](docs/update-service.md#signer-transition) ·
[Earlier package migrations](docs/build-info.md#pr15-namespace-migration)

- [Installation guide](docs/install.md).
- [Shamiko installation and the tested workaround](https://github.com/Jordan231111/KitsuneMagisk/issues/48).
- [Hide/SuList](docs/hide-policy.md) and [manager/SU controls](docs/manager-contract.md).
- [Module APIs](docs/module-contract.md), [tested third-party modules](docs/module-compatibility.md)
  and [Zygisk providers](docs/adr/0001-zygisk-provider.md).
- [System Mode installation](docs/system-mode/pr7-machine-qualification.md): direct app installation
  in release and debug builds from code 31024, without host authorization or full data snapshots.
- [Current source and artifact contract](docs/next-system-pr16.json).

## Building

Follow the build guide to set up the toolchain. For a release build, set
`ANDROID_SIGNING_PROFILE` to the path of the external Android signing profile.
[Build guide](docs/build.md) · [Signing profile](docs/release.md#prepare-a-candidate)

```sh
./build.py -v all
./build.py -vr -c "$ANDROID_SIGNING_PROFILE" all
scripts/env.py python3 tools/next_system_baseline.py --manifest docs/next-system-pr16.json --source --artifacts out
```

A release test build must use an external, disposable or production-controlled signing key. The
repository contains no Kitsune release key and the artifact gate rejects the public Android debug key as
a release identity.

## Upstream project

Magisk and its original documentation are maintained by
[topjohnwu](https://github.com/topjohnwu/Magisk). KitsuneMagisk is an independent fork and must not
send fork-specific bug reports to the upstream project.

## License

Magisk, including all git submodules, is free software distributed under the GNU General Public
License, version 3 or (at your option) any later version. See [LICENSE](LICENSE).
