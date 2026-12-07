![](docs/images/logo.png)

# KitsuneMagisk Next

Maintained by [Jordan231111](https://github.com/Jordan231111).

KitsuneMagisk provides Magisk root with Kitsune Hide/SuList, early mounting, module compatibility
and System Mode for writable emulator targets. The maintained source is based on official Magisk
v31.0 prerelease with selected later fixes. It does not include every change on upstream master;
[follow-up integration](https://github.com/Jordan231111/KitsuneMagisk/issues/49) is tracked separately.
Ordinary boot-image installation and recovery remain central to the project.

The current [Release 31024](https://github.com/Jordan231111/KitsuneMagisk/releases/tag/kitsune-canary-5869bd7f9612e1f07e7ec07420afb8f11b868cf6)
is GitHub’s latest release. Its [acceptance record](docs/release-pr16.json) identifies the tested APKs and
follow-up work. [Compatibility records](compatibility/TESTED.md) retain their exact tested versions;
virtual devices do not qualify physical phones. See the [roadmap](DEVELOPMENT_ROADMAP.md) for status.

The manager package is `io.github.jordan231111.magisk`. Release 31024’s beta and canary feeds
expired on 2026-11-02. Its full manager APK remains available from the release above. The
31025 candidate uses a different production certificate. Moving to that signer requires a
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

Follow this branch's [build and development guide](docs/build.md), then run:

```sh
./build.py -v all
./build.py -vr -c /path/to/external-signing-config.prop all
python3 tools/next_system_baseline.py --manifest docs/next-system-pr16.json --source --artifacts out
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
