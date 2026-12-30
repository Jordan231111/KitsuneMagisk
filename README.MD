![](docs/images/logo.png)

# KitsuneMagisk Next

Maintained by [Jordan231111](https://github.com/Jordan231111).

KitsuneMagisk provides Magisk root with Kitsune Hide/SuList, early mounting, module compatibility
and System Mode for writable emulator targets. The maintained source is based on official Magisk
[v31.1](https://github.com/topjohnwu/Magisk/releases/tag/v31.1).
Kitsune retains Android 6 support, the signed loader and interactive access requests.
The [integration review](docs/v31.1-review.csv) records the remaining device checks and fork differences.
Googlebook recovery images can be saved to a file. Raw USB writing remains unavailable in release builds.

## [Kitsune Mask 0.1.1 (31036)](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.1)

[Download the full manager](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.1/app-release.apk) · [SHA-256 checksums](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.1/SHA256SUMS) · [Release receipt](https://github.com/Jordan231111/KitsuneMagisk/releases/download/kitsune-v0.1.1/release-info.json)

Stable and Beta deliver the same signed manager and stub. New installations default to Stable.
You can [upgrade from 0.1.0 or 31026 Beta](docs/update-service.md) in place. An explicit channel selection and your theme carry over.
Update the runtime separately using the [installation guide](docs/install.md).
Review the [known MuMu recovery and LSPosed launch limitations](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-v0.1.1#known-limitations) before updating.
See the [roadmap](DEVELOPMENT_ROADMAP.md) for the tested virtual devices and [deferred physical-device checks](https://github.com/Jordan231111/KitsuneMagisk/issues/39).

Look for **Kitsune Mask** on the home screen.
This keeps the [original launcher name](https://github.com/Jordan231111/KitsuneMagisk/commit/ed3ff99f96be08dd4981e64eb94080bbbd506acd).
The package remains `io.github.jordan231111.magisk`. Release 31024 used a different signing certificate.
Back up your settings and follow the clean reinstall procedure before moving from 31024.
[Signing transition](docs/update-service.md#signer-transition) ·
[Earlier package migrations](docs/build-info.md#pr15-namespace-migration)

- [Installation guide](docs/install.md).
- [Shamiko installation and the tested workaround](https://github.com/Jordan231111/KitsuneMagisk/issues/48).
- [Hide/SuList](docs/hide-policy.md) and [manager/SU controls](docs/manager-contract.md).
- [Module APIs](docs/module-contract.md), [tested third-party modules](docs/module-compatibility.md)
  and [Zygisk providers](docs/adr/0001-zygisk-provider.md).
- [System Mode installation](docs/system-mode/pr7-machine-qualification.md): direct app installation
  in release and debug builds from code 31024. Read the [MuMu uninstall warning](docs/install.md#emulators) first.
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
