# Contributing to KitsuneMagisk

## Pull requests

Target `next-system`. Describe the behavior before and after the change, who it affects
and how you verified it. Jordan231111 reviews changes across the boot and core code,
manager, CI, releases and documentation. [Build instructions](docs/build.md) ·
[Code ownership](.github/CODEOWNERS)

For a historical feature, compare the original release and legacy UI, identify the
affected ledger row and explain any replacement or migration. For release notes,
identify imported upstream fixes, Kitsune-specific changes and any action users need
to take when upgrading. [Feature ledger](docs/port-ledger.md)

From the repository root, run `scripts/env.py python3 -m unittest discover -s tests`.
Build and lint the affected components and exercise the normal entry point. For a
device-dependent change, include the source revision, APK variant, Android version,
ABI, device or emulator, installation route and recovery result. Identify which
behavior you tested on each target and which you checked in source. [Device
qualification](docs/device-qualification.md) · [Release checks](docs/release.md)

## Bug reports

Search the fork’s issues for your symptom. If you open a new report, include the
manager and installed core versions, steps to reproduce and the first unexpected
result. The template prompts for details specific to boot, app, policy, module
and update problems. [Existing issues](https://github.com/Jordan231111/KitsuneMagisk/issues) ·
[Report a bug](https://github.com/Jordan231111/KitsuneMagisk/issues/new?template=bug_report.md)
