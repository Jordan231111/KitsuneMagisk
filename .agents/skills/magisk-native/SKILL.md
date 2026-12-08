---
name: magisk-native
description: Build and verify KitsuneMagisk's native Android binaries, Rust/C++ bridges and boot or daemon changes.
---

# KitsuneMagisk native code

Start in `native/src/`. `boot/` handles image formats, `init/` handles early boot, `core/` owns the daemon, SU and applets, `sepolicy/` owns the policy tools, and `base/` provides shared system interfaces. Keep the Android manager, shell and native runtime in agreement on the protocol, module epoch and build identity. [Runtime identity](../../../docs/build-info.md)

From the repository root, `./build.py native` builds all packaged native targets. For an individual tool, use a command such as `./build.py native magiskboot`. The orchestrator generates the build flags, compiles the Rust static libraries and CXX bridges, then links with the NDK. Edit the bridge declarations and build scripts at their source. Use `./build.py gen` when the IDE needs regenerated files.

Use the workspace’s Rust 2024 and C++23 settings. At FFI boundaries, follow nearby uses of `Utf8CStr`, `cstr!` and the libc result conversions in `base/`. Preserve error propagation, ownership and descriptor lifetimes across both languages. Follow the surrounding logging conventions for recoverable and fatal errors.

Run `./build.py clippy` and `./build.py -r clippy` for Rust changes. Use `scripts/env.py` for standalone Cargo commands. Exercise affected installer, boot or daemon behavior on the authorized target using both product variants. Record the tested ABI, page size, installation route and recovery result. [Device qualification](../../../docs/device-qualification.md)
