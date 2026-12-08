# KitsuneMagisk development

Use the maintainer’s current request to determine scope, priorities and authorized Git operations. The maintained branch is `next-system`. For a historical behavior, compare the original Kitsune release and legacy UI with the current user workflow. Check the production-signed manager as well as debug.

- For the Android manager, stub and instrumentation, see the [app guide](.agents/skills/magisk-app/SKILL.md).
- For the native build, Rust/C++ boundaries and device checks, see the [native guide](.agents/skills/magisk-native/SKILL.md).
- For commits and pull requests, see the [Git guide](.agents/skills/magisk-git/SKILL.md).

Run `./build.py` from the repository root. Use `scripts/env.py` for standalone toolchain commands. Scope verification to the change and record the exact build and device for runtime results. [Build instructions](docs/build.md) · [Contributing](CONTRIBUTING.md)
