# Building and Development

Development uses `next-system`, based on official **v31.0 prerelease** with maintained Kitsune
Hide/SuList, module APIs and experimental System Mode. See the
[current source contract](next-system-pr16.json), [build identity](build-info.md) and
[release qualification](release.md). Physical-device support requires matching runtime and recovery evidence.

For pull request requirements and bug reports, see [Contributing to KitsuneMagisk](../CONTRIBUTING.md).

System Mode supports clean installs and current-format upgrades. Remove older installations with
their original manager before installing; modules and user settings left by a successful uninstall
can be retained. Unsupported newer databases are preserved and refused, never reset automatically.

For MuMu System Mode testing, verify the intended instance and its ADB port, then use MuMu’s
CLI to fully close and reopen that instance for cold boots. Retain the original instance and
verify its restoration after testing. [System Mode installation](system-mode/pr7-machine-qualification.md) ·
[Lab procedure](device-qualification.md#mumu)

## Setup Environment

- Supported platforms:
  - Linux x64
  - macOS x64 (Intel)
  - macOS arm64 (Apple Silicon)
  - Windows x64
- Windows only: Enable [developer mode](https://learn.microsoft.com/en-us/windows/apps/get-started/enable-your-device-for-development). This is required because we need symbolic link support.
- Install Python 3.9+:
  - On Unix, install python3 using your favorite package manager
  - On Windows, download and install the latest Python version on the [official website](https://www.python.org/downloads/windows/).<br>
    Make sure to select **"Add Python to PATH"** during installation.
  - (Optional on Windows): Run `pip install colorama` to install the `colorama` python package
- Install Git:
  - On Unix, install git with your favorite package manager
  - On Windows, download and install the latest Git version from the [official website](https://git-scm.com/download/win).<br>
    Make sure to **"Enable symbolic links"** during installation.
- Install Android Studio and follow the instructions and go through the initial setup.
- Set environment variable `ANDROID_HOME` to the Android SDK folder. This path can be found in Android Studio settings.
- Setup JDK:
  - The recommended option is to set environment variable `ANDROID_STUDIO` to the path where your Android Studio is installed. The build script will automatically find and use the bundled JDK.
  - CI runs on JDK 25. Local builds also support JDK 21. The Android source and bytecode targets remain at Java 21.
- Clone sources: `git clone --recurse-submodules --branch next-system https://github.com/Jordan231111/KitsuneMagisk.git`
- Run `./build.py ndk` to let the script download and install NDK for you

## Building

From the repository root, run `./build.py all` for a debug build. The default outputs
are `out/app-debug.apk`, `out/stub-debug.apk` and `out/test-debug.apk`. Run
`./build.py -h` to list actions or `./build.py native -h` for help with one action.
Use `config.prop` for local options such as `outdir` and `abiList`. Keep release
signing files [outside the checkout](#signing-and-distribution).

Run `./build.py clippy` to check both Rust profiles for all four default ABIs.
`./build.py cargo` passes its arguments to Cargo in `native/src`. If available on
`PATH`, `sccache` handles Rust and NDK compilation. When `ccache` is available,
it takes precedence for NDK compilation.

Standalone Gradle, Cargo and toolchain commands must use `scripts/env.py` (for example,
`../scripts/env.py ./gradlew :apk:lintDebug` from `app/`). `build.py` configures that environment
itself. The Compose manager (`:apk`) uses `:core` for its services, data and preferences.
The manager and signed installer (`:stub`) both depend on `:shared`. The installer gets its
localized prompts from `:stub-res`. After changing shared code, build both variants and
check that the standalone stub matches the one embedded in the manager.

### Decode an instrumentation failure

Both test APKs use R8, including the one paired with the debug manager.
Use `mapping/test-debug/mapping.txt` or `mapping/test-release/mapping.txt`
from that run’s symbols artifact. CI checks each map against the corresponding
test APK. Local builds reuse `app/test/build/outputs/mapping/release/mapping.txt`
for both variants, so save it with each APK. Compare the `r8-map-id` in the
trace with `pg_map_id` before using [Retrace](https://developer.android.com/tools/retrace).
The separate `pg_map_hash` verifies the mapping contents and may differ from that ID.
Set `MAPPING` to the matching file and `TRACE` to a text file containing the stack trace.

```sh
scripts/env.py retrace --verify-mapping-file-hash "$MAPPING"
scripts/env.py retrace "$MAPPING" "$TRACE"
```

## Optional RISC-V static tools

RISC-V stays outside the four packaged ABIs. To check the static tools with
the project ONDK, put `abiList=riscv64` in a separate configuration file.
Build from the repository root with
`./build.py -c /path/to/riscv.prop native magiskboot magiskinit`.
Repeat with `-r` before `-c` for release. Preserve each pair of outputs from
`native/out/riscv64/` before switching variants.

On a disposable RISC-V Linux guest with the required CPU extensions, run
`sh tests/riscv64_smoke.sh /path/to/binaries` as a regular user. The check
needs a writable temporary directory and standard tools including `sha1sum`,
`cmp` and `gzip`. It verifies the non-init exit status, a digest and four
compression round trips. Android startup and installation need separate
device evidence.

## Reviewing translations

Run `python3 tools/check_translations.py --base HEAD` to review working-tree changes to
the core and stub string catalogs. For committed changes, replace `HEAD` with the
release tag or merge-base commit you want to compare. Use `--locale zh-rTW --all-missing`
to list every missing key for one Android locale, including earlier gaps.

A `review` line marks a translation whose wording stayed the same while the default
changed. Check whether the existing translation still conveys the updated meaning.
`obsolete` marks a translation without a translatable default. `missing` marks a new
or changed default with no translation, or a translation removed since the base.
The totals include all fallback entries. These findings are advisory and return
success. An unreadable revision, invalid XML or duplicate string key returns an error.
The host tests compare format arguments across all manager and stub languages.
The [manager contract](manager-contract.md) also checks the five Kitsune translation
files. To match the Linux CI check, run the following from `app/` without passing
the single-ABI build configuration. Both four-ABI APK builds and the Linux and
Windows checks must pass before device testing.

```sh
../scripts/env.py ./gradlew :core:testDebugUnitTest \
  :core:lintDebug :stub-res:lintDebug :apk:lintDebug :shared:lintDebug :stub:lintDebug
```

## Prepare an image file with ADB

Select the intended test device with `ANDROID_SERIAL` and verify it in `adb devices`.
Use an image from that exact build and choose a separate output path.

- `./build.py patch boot.img prepared.img` uses the normal file patcher from the APK.
- `./build.py patch --avd ramdisk.img prepared.img` uses the AVD ramdisk procedure.
- `./build.py avd_patch init_boot.img prepared.img` retains the existing emulator
  selection by filename for the integration scripts.

Pass `--apk` to select an existing manager or `--build` to build first. The command
checks the transferred result before replacing the output. It never flashes a
partition. Preserve the original image and keep unrelated files outside the output path.

## IDE Support

- Kotlin, Java, C++, and C code in the project should be supported in Android Studio out of the box. This repository can be directly opened with Android Studio as a project.
- For Rust development, see the next section.
- Build and check the native Linux or macOS image tool from the repository root with
  `./build.py host` or `./build.py -r host`. Both write `out/magiskboot`. The command uses
  the ONDK Rust compiler for the local machine, the host C++23 compiler, and the pinned
  LZ4 and CXX sources. Install the Xcode command line tools on macOS or a C++23 toolchain
  on Linux. Use `./build.py -v host --test` to include the Rust unit tests.
  The ARM64 and RISC-V fixtures probe the system decoder separately
  with fixed streams. If either filter is unsupported, the test builds the
  independent `xzminidec` utility once in a temporary directory. A decode
  error on candidate data always fails the check. Initialize the pinned
  `native/src/external/xz-embedded` submodule and install Make and a C compiler.
  Run `scripts/env.py python3 tools/boot_qualification.py --host out/magiskboot --output out/host-boot.json`
  with OpenSSL on PATH to check synthetic archives, signatures and recovery from malformed
  inputs. Android packaging, the app’s patch workflow and actual device boots need their own checks.
- Before editing native code, run `./build.py gen` to generate build flags, Rust/C++
  bindings and `native/compile_commands.json` for the IDE. Use `./build.py native`
  to verify compilation.

### Developing Rust

First, install [rustup](https://www.rust-lang.org/tools/install), the official Rust toolchain manager. The Magisk NDK package [ONDK](https://github.com/topjohnwu/ondk) (the one installed with `./build.py ndk`) bundles a complete Rust toolchain, so _building_ the Magisk project itself does not require any further configuration.

However, if you'd like to work on the Rust codebase, it'll be easier if you link ONDK's Rust toolchain in `rustup` and set it as default so several development tools and IDEs will work properly:

```bash
# Link the ONDK toolchain with the name "magisk"
rustup toolchain link magisk "$ANDROID_HOME/ndk/magisk/toolchains/rust"
# Set magisk as default
rustup default magisk
```

If you plan to use VSCode, you can then install the [rust-analyzer](https://marketplace.visualstudio.com/items?itemName=rust-lang.rust-analyzer) plugin and everything should be good to go. If you plan to use Jetbrain IDEs (e.g. [Rustrover](https://www.jetbrains.com/rust/), or its Rust Plugin), we need some additional setup:

- Install the official nightly toolchain and add some components. We won't actually use the nightly toolchain for anything other than tricking the IDE to cooperate; the magic happens in the wrapper we setup in the next step.

```bash
rustup toolchain install nightly
# Add components also included in ONDK
rustup +nightly component add rust-src clippy
```

- Create a wrapper cargo bin directory to workaround `rustup` limitations

```bash
# We choose ~/.cargo/wrapper here as an example (and a good recommendation)
# Pick any path you like, you just need to use this path in the next step
./build.py rustup ~/.cargo/wrapper
```

- In Settings > Rust > Toolchain location, set this to the path of the wrapper directory we just created.
- The IDE should now be fully functional, and you are able to enable `rustfmt` and use `Clippy` as the external linter.

## Signing and Distribution

Use a matching manager and backend from the same build. For a local release-mode
test, set `TEST_CONFIG` to the absolute path of a private `.prop` file outside the
checkout. Fill in the four signing fields from [config.prop.sample](../config.prop.sample)
using a [separate test key](https://developer.android.com/studio/publish/app-signing.html#generate-key).
Keep the keystore outside the checkout as well. Release builds reject the Android debug key.

```sh
./build.py -r -c "$TEST_CONFIG" all
```

The wrapper passes the selected file to Gradle for that invocation. A later standalone
Gradle command defaults to the repository’s `config.prop`. For a focused release check
after building the matching native binaries, pass the path again from `app/`.

```sh
../scripts/env.py ./gradlew :apk:compileReleaseKotlin -PconfigPath="$TEST_CONFIG"
```

For a [production candidate](release.md#prepare-a-candidate), use
`./build.py -r -c "$ANDROID_SIGNING_PROFILE" all` with the external shared JSON
profile. The build verifies the certificate against the project’s production identity.
Use that same profile path for `-PconfigPath` when checking this variant directly.
Keep the profile, keystore and password file private and outside the checkout.
An APK signed with a test key cannot update the [public Beta](build-info.md#production-signer-transition).

## Independent release verification

For archived release 31024, download `app-release.apk` and `stub-release.apk` from the tag
in the [acceptance record](release-pr16.json). From a trusted checkout containing that record,
run the following with `ANDROID_HOME` set and the Android SDK Build Tools installed. The
record pins each file's SHA-256 and the certificate used for that specific release.

```sh
python3 - /path/to/downloads <<'PY'
import json, sys
from pathlib import Path
from zipfile import ZipFile
from tools import next_system_baseline as baseline

directory = Path(sys.argv[1])
record = json.loads(Path("docs/release-pr16.json").read_text())
digests = {asset["name"]: asset["sha256"] for asset in record["release"]["assets"]}
apksigner = baseline.find_build_tool("apksigner", None)
for name in ("app-release.apk", "stub-release.apk"):
    apk = directory / name
    if baseline.sha256(apk) != digests[name]:
        raise SystemExit(f"SHA-256 mismatch for {name}")
    if baseline.signer_certificate(apksigner, apk) != record["production_certificate_sha256"]:
        raise SystemExit(f"Signer mismatch for {name}")
with ZipFile(directory / "app-release.apk") as manager:
    if manager.read("assets/stub.apk") != (directory / "stub-release.apk").read_bytes():
        raise SystemExit("Embedded stub differs from the standalone stub")
print("Manager, stub and signing certificate verified")
PY
```

For an active signed update feed, `tools/update_service.py verify-published` checks its
signed metadata, expiry, release tag, downloads and embedded stub together.
Use the trust record for that release's signer. [Feed verification command](update-service.md#publication-and-verification)

### Comparing local rebuilds

Use two clean checkouts at the same full commit with the pinned submodules initialized.
Use the same SDK, ONDK and JDK in both. Set `TEST_CONFIG` to the absolute path of a
private `.prop` file outside both checkouts. Set its four signing fields to one disposable
RSA keystore. Omit `abiList` to build all four packaged ABIs. The manager and stub both
embed the signer's certificate. [Signing properties](../config.prop.sample) · [CI key generation](../.github/workflows/build.yml)

On macOS or Linux, run this in each checkout. The temporary compiler launcher maps the
checkout path in native debug information to `/kitsune-src` before the linker calculates
GNU build IDs. The two builds must use the same logical path. `CI=1` sets the stub seed to 42.

```sh
(
    set -eu
    export CI=1 PYTHONHASHSEED=0 REBUILD_CHECKOUT="$(pwd -P)"
    export GRADLE_OPTS="-Dorg.gradle.caching=false -Dorg.gradle.configuration-cache=false -Dorg.gradle.daemon=false"
    scratch=$(mktemp -d /tmp/kitsune-rebuild.XXXXXXXX)
    trap 'rm -rf "$scratch"' EXIT
    cat > "$scratch/compiler" <<'SH'
#!/bin/sh
compiler=$1
shift
exec "$compiler" "-fdebug-prefix-map=$REBUILD_CHECKOUT=/kitsune-src" "$@"
SH
    chmod 700 "$scratch/compiler"
    export MAKEFLAGS="-- NDK_CCACHE=$scratch/compiler"
    export SCCACHE_DIR="$scratch/sccache" CCACHE_DIR="$scratch/ccache"
    ./build.py -r -c "$TEST_CONFIG" native
    ./build.py -r -c "$TEST_CONFIG" app
    shasum -a 256 out/app-release.apk out/stub-release.apk
)
```

Compare both whole-file hashes. To investigate a difference, `unzip -v FILE.apk` lists
the members and their CRCs. Hash an individual member with
`unzip -p FILE.apk classes.dex | shasum -a 256`. Reading the ZIP directly preserves
case-sensitive Android resource names. Repeated local builds test the selected inputs.
Verifying a published release also requires its recorded signer and digest.

On one Apple Silicon Mac, two clean checkouts of
`6ca9000243736a68d93e8aaddf5bc2314f5ceb25` at different absolute paths produced
byte-identical four-ABI managers and stubs with this recipe. All 107 manager members
matched, including 28 native files, both DEX files and the embedded stub. The builds
used ONDK r30.1, JDK 21.0.12.1, Build Tools 37.0.0, Gradle 9.7.1, shared downloaded
dependencies and one disposable RSA signer. Cross-host repeatability remains untested.

Without path mapping, two arm64 managers differed in the 20-byte GNU build IDs of
`libmagisk.so`, `libmagiskboot.so`, `libmagiskinit.so` and `libmagiskpolicy.so`,
plus three JAR signature records. Rebuilding at the original path reproduced the
original APK. Remapping only the C/C++ debug path reproduced even the unstripped ELF
files and the signed manager from the other path.
