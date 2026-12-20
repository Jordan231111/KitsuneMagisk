#!/usr/bin/env python3
import argparse
import functools
import glob
import hashlib
import json
import lzma
import os
import re
import shlex
import shutil
import stat
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.request
import uuid
from pathlib import Path
from zipfile import BadZipFile, ZipFile

sys.dont_write_bytecode = True
from scripts.env import *
from tools import build_info

repo_root = Path(__file__).resolve().parent

# Common constants
support_abis = {
    "arm64-v8a": "aarch64-linux-android",
    "armeabi-v7a": "thumbv7neon-linux-androideabi",
    "x86_64": "x86_64-linux-android",
    "x86": "i686-linux-android",
    "riscv64": "riscv64-linux-android",
}
abi_alias = {
    "arm": "armeabi-v7a",
    "arm32": "armeabi-v7a",
    "arm64": "arm64-v8a",
    "x64": "x86_64",
}
default_abis = support_abis.keys() - {"riscv64"}
support_targets = {"magisk", "magiskinit", "magiskboot", "magiskpolicy", "resetprop"}
default_targets = support_targets - {"resetprop"}
rust_targets = default_targets.copy()
clean_targets = {"native", "cpp", "rust", "app"}

# Global vars
config = {}
args: argparse.Namespace
build_abis: dict[str, str]
force_out = False

###################
# Helper functions
###################


def vprint(msg):
    if args.verbose > 0:
        print(msg)


def mv(source: Path, target: Path):
    try:
        shutil.move(source, target)
        vprint(f"mv {source} -> {target}")
    except (OSError, shutil.Error) as e:
        error(f"Cannot move {source} -> {target}: {e}")


def cp(source: Path, target: Path):
    try:
        shutil.copyfile(source, target)
        vprint(f"cp {source} -> {target}")
    except (OSError, shutil.Error) as e:
        error(f"Cannot copy {source} -> {target}: {e}")


def export_stub(manager_apk: Path, target: Path):
    """Export exactly the stub APK embedded in the verified manager artifact."""

    temporary = target.with_name(f".{target.name}.tmp")
    rm(temporary)
    rm(target)
    try:
        with ZipFile(manager_apk) as archive:
            with archive.open("assets/stub.apk") as source, open(
                temporary, "xb"
            ) as output:
                shutil.copyfileobj(source, output)
        os.replace(temporary, target)
        vprint(f"export {manager_apk}:assets/stub.apk -> {target}")
    except (BadZipFile, KeyError, OSError) as exc:
        rm(temporary)
        rm(target)
        error(f"Cannot export the manager's embedded stub APK: {exc}")


def rm(file: Path):
    try:
        file.unlink(missing_ok=True)
    except PermissionError:
        if not is_windows or file.is_symlink():
            raise
        file.chmod(stat.S_IWRITE)
        file.unlink(missing_ok=True)
    vprint(f"rm {file}")


def rm_on_error(func, path, exc):
    # Before Python 3.12 rmtree passes an exc_info tuple instead of an exception.
    reason = exc[1] if isinstance(exc, tuple) else exc
    if isinstance(reason, FileNotFoundError):
        return
    if not is_windows or not isinstance(reason, PermissionError) or Path(path).is_symlink():
        raise reason
    os.chmod(path, stat.S_IWRITE)
    func(path)


def rm_rf(path: Path):
    if path.is_symlink() or not path.is_dir():
        rm(path)
        return
    vprint(f"rm -rf {path}")
    if sys.version_info >= (3, 12):
        shutil.rmtree(path, onexc=rm_on_error)
    else:
        shutil.rmtree(path, onerror=rm_on_error)


def remove_test_native_cache(path: Path):
    """Remove one exact generated CMake tree without following redirections."""

    try:
        metadata = path.lstat()
    except FileNotFoundError:
        return
    if stat.S_ISLNK(metadata.st_mode) or not stat.S_ISDIR(metadata.st_mode):
        error(f"Refusing unsafe test native cache: {path}")
    try:
        rm_rf(path)
    except FileNotFoundError:
        # A concurrent clean may win after the pinned lstat. No other removal
        # failure is suppressed.
        return


def execv(cmds: list, env=None, *, direct=False):
    out = None if force_out or args.verbose > 0 else subprocess.DEVNULL
    # Windows build wrappers need PATHEXT. ADB accepts literal argument lists.
    proc = subprocess.run(cmds, stdout=out, env=env, shell=is_windows and not direct)
    if cmds[0] == "cargo" and proc.returncode:
        raise SystemExit(128 - proc.returncode if proc.returncode < 0 else proc.returncode)
    return proc


def git_source_state():
    proc = subprocess.run(
        [
            "git", "status", "--porcelain=v2", "--branch",
            "--untracked-files=normal",
        ],
        cwd=repo_root,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        encoding="utf-8",
        errors="strict",
        check=False,
    )
    if proc.returncode != 0:
        detail = proc.stderr.strip() or "no diagnostic output"
        raise RuntimeError(f"Cannot inspect Git source state: {detail}")
    match = re.search(r"(?m)^# branch\.oid ([a-f0-9]{40})$", proc.stdout)
    if match is None:
        raise RuntimeError("Cannot bind Git source state to one commit")
    try:
        digest = build_info.source_state(repo_root)["source_digest"]
    except (OSError, ValueError, subprocess.CalledProcessError) as exc:
        raise RuntimeError(f"Cannot fingerprint Git source state: {exc}") from exc
    return match.group(1), proc.stdout + digest


def verify_source_state(expected, source, target):
    try:
        actual = git_source_state()
    except RuntimeError as exc:
        rm(source)
        rm(target)
        error(str(exc))
    if actual != expected:
        rm(source)
        rm(target)
        error("Git source state changed while building the APK")


def llvm_tool(name: str) -> Path:
    llvm_bin = llvm_bin_dir(paths().ndk)
    for suffix in (EXE_EXT, ".cmd", ""):
        candidate = llvm_bin / f"{name}{suffix}"
        if candidate.is_file():
            return candidate
    error(f"Missing ONDK LLVM tool: {name}")


def strip_cargo_cxx_runtime(archive: Path):
    """Keep CXX Rust glue but let ndk-build own the single C++ runtime object."""
    llvm_ar = llvm_tool("llvm-ar")
    proc = subprocess.run(
        [llvm_ar, "t", archive],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if proc.returncode != 0:
        error(f"Cannot inspect Rust archive {archive}: {proc.stderr.strip()}")
    runtime_objects = [
        member
        for member in proc.stdout.splitlines()
        if re.fullmatch(r"[0-9a-f]+-cxx\.o", member)
    ]
    if len(runtime_objects) != 1:
        error(
            f"Expected exactly one Cargo CXX runtime object in {archive}, "
            f"found {runtime_objects}"
        )
    proc = subprocess.run(
        [llvm_ar, "d", archive, runtime_objects[0]],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    if proc.returncode != 0:
        error(f"Cannot remove Cargo CXX runtime from {archive}: {proc.stderr.strip()}")


###############
# Build Native
###############


def clean_elf(targets: set[str]):
    ensure_cargo()
    cargo_toml = Path("tools", "elf-cleaner", "Cargo.toml")
    cmds = ["cargo", "run", "--locked", "--release", "--manifest-path", cargo_toml]
    if args.verbose == 0:
        cmds.append("-q")
    elif args.verbose > 1:
        cmds.append("--verbose")
    cmds.append("--")
    for abi in build_abis:
        for target in sorted(targets):
            cmds.append(Path("native", "out", abi, target))
    execv(cmds)


def collect_ndk_build():
    for arch in build_abis.keys():
        arch_dir = Path("native", "libs", arch)
        out_dir = Path("native", "out", arch)
        for source in arch_dir.iterdir():
            target = out_dir / source.name
            mv(source, target)


def run_ndk_build(cmds: list[str]):
    os.chdir("native")
    cmds.append("NDK_PROJECT_PATH=.")
    cmds.append("NDK_APPLICATION_MK=src/Application.mk")
    cmds.append(f"APP_ABI={' '.join(build_abis.keys())}")
    cmds.append(f"-j{cpu_count}")
    if args.verbose > 1:
        cmds.append("V=1")
    if not args.release:
        cmds.append("MAGISK_DEBUG=1")
    proc = execv([paths().ndk_build, *cmds])
    if proc.returncode != 0:
        error("Build binary failed!")
    os.chdir("..")


def build_cpp_src(targets: set[str]):
    cmds = []

    if "magisk" in targets:
        cmds.append("B_MAGISK=1")

    if "magiskpolicy" in targets:
        cmds.append("B_POLICY=1")

    if "magiskinit" in targets:
        cmds.append("B_PRELOAD=1")

    if "resetprop" in targets:
        cmds.append("B_PROP=1")

    if cmds:
        run_ndk_build(cmds)
        collect_ndk_build()

    cmds.clear()

    if "magiskinit" in targets:
        cmds.append("B_INIT=1")

    if "magiskboot" in targets:
        cmds.append("B_BOOT=1")

    if cmds:
        cmds.append("B_CRT0=1")
        run_ndk_build(cmds)
        collect_ndk_build()

    if clean_targets := targets & {"magisk", "magiskpolicy"}:
        clean_elf(clean_targets)


def build_rust_src(targets: set[str]):
    ensure_cargo()

    targets = targets.copy()
    if "resetprop" in targets:
        targets.add("magisk")
    targets = targets & rust_targets
    if not targets:
        return

    os.chdir(Path("native", "src"))

    # Start building the build commands
    cmds = ["cargo", "build", "--lib", "--locked"]
    if args.release:
        cmds.append("-r")
        profile = "release"
    else:
        profile = "debug"
    if args.verbose == 0:
        cmds.append("-q")
    elif args.verbose > 1:
        cmds.append("--verbose")

    for triple in build_abis.values():
        cmds.append("--target")
        cmds.append(triple)

    for tgt in sorted(targets):
        execv([*cmds, "-p", tgt])

    os.chdir(Path("..", ".."))

    native_out = Path("native", "out")
    rust_out = native_out / "rust"
    for arch, triple in build_abis.items():
        arch_out = native_out / arch
        arch_out.mkdir(mode=0o755, exist_ok=True)
        for tgt in targets:
            source = rust_out / triple / profile / f"lib{tgt}.a"
            target = arch_out / f"lib{tgt}-rs.a"
            strip_cargo_cxx_runtime(source)
            mv(source, target)


def dump_flags_native():
    info = build_info.variant_info(config["buildInfo"], "release" if args.release else "debug")
    flag_txt = "#pragma once\n"
    flag_txt += f'#define MAGISK_VERSION      "{config["version"]}"\n'
    flag_txt += f'#define MAGISK_VER_CODE     {config["versionCode"]}\n'
    flag_txt += f"#define MAGISK_DEBUG        {0 if args.release else 1}\n"
    flag_txt += f'#define JAVA_PACKAGE_NAME {json.dumps(info["application_id"])}\n'
    flag_txt += f'#define KITSUNE_APP_VERSION_CODE {info["app_version_code"]}\n'

    native_gen_path = Path("native", "out", "generated")
    native_gen_path.mkdir(mode=0o755, parents=True, exist_ok=True)
    build_info.write_if_changed(native_gen_path / "flags.h", flag_txt)

    rust_flag_txt = f'pub const MAGISK_VERSION: &str = "{config["version"]}";\n'
    rust_flag_txt += f'pub const MAGISK_VER_CODE: i32 = {config["versionCode"]};\n'
    rust_flag_txt += f'pub const APP_VERSION_CODE: i32 = {info["app_version_code"]};\n'
    rust_flag_txt += f'pub const APP_PACKAGE_NAME: &str = {json.dumps(info["application_id"])};\n'
    rust_flag_txt += f'pub const PROTOCOL_VERSION: i32 = {info["protocol_version"]};\n'
    rust_flag_txt += f'pub const BUILD_INFO: &str = r#"{build_info.encoded(info)}"#;\n'
    rust_flag_txt += f'pub const BUILD_FEATURES: &str = {json.dumps(chr(10).join(info["capabilities"]))};\n'
    build_info.write_if_changed(native_gen_path / "flags.rs", rust_flag_txt)


def build_native():
    ensure_toolchain()

    if "targets" not in vars(args) or not args.targets:
        targets = default_targets
    else:
        targets = set(args.targets) & support_targets
        if not targets:
            return

    header("* Building: " + " ".join(targets))

    dump_flags_native()
    build_rust_src(targets)
    build_cpp_src(targets)


############
# Build App
############


def dump_flags_app():
    flag_txt = f"abiList={','.join(build_abis.keys())}\n"
    flag_txt += f"version={config['version']}\n"
    flag_txt += f"versionCode={config['buildInfo']['app_version_code']}\n"
    flag_txt += f"compatVersionCode={config['versionCode']}\n"

    app_build_dir = Path("app", "build")
    app_build_dir.mkdir(parents=True, exist_ok=True)
    build_info.write_if_changed(app_build_dir / "flags.prop", flag_txt)


def build_apk(module: str, output_name=None):
    ensure_jdk()
    dump_flags_app()
    props = args.config.resolve()
    build_type = "Release" if args.release else "Debug"
    module_paths = module.split(":")
    apk = f"{module_paths[-1]}-{build_type.lower()}.apk"
    source = Path("app", *module_paths, "build", "outputs", "apk", build_type.lower(), apk)
    target = config["outdir"] / (output_name or apk)
    rm(source)
    rm(target)
    try:
        source_state = git_source_state()
    except RuntimeError as exc:
        error(str(exc))

    os.chdir("app")
    proc = execv(
        [
            paths().gradlew,
            f"{module}:assemble{build_type}",
            f"-PconfigPath={props}",
            f"-PabiList={','.join(build_abis.keys())}",
            f"-PexpectedSourceCommit={source_state[0]}",
            f"-PpythonExecutable={sys.executable}",
        ],
    )
    os.chdir("..")
    if proc.returncode != 0:
        error(f"Build {module} failed!")

    verify_source_state(source_state, source, target)
    mv(source, target)
    return target


def build_app():
    header("* Building the Magisk app")
    build_type = "release" if args.release else "debug"
    stub_target = config["outdir"] / f"stub-{build_type}.apk"
    rm(stub_target)
    target = build_apk(":apk", f"app-{build_type}.apk")
    header(f"Output: {target}")

    # Stub building is directly integrated into the main app
    # build process. Copy the stub APK into output directory.
    export_stub(target, stub_target)


def build_stub():
    header("* Building the stub app")
    apk = build_apk(":stub")
    header(f"Output: {apk}")


def build_test():
    old_release = args.release
    # Test APK has to be built as release to prevent classname clash
    args.release = True
    try:
        # externalNativeBuild can otherwise package an object newer than a
        # checked-out source file. This target is tiny; always rebuild it so
        # artifact behavior is bound to the current source tree.
        remove_test_native_cache(Path("app", "test", ".cxx"))
        remove_test_native_cache(Path("app", "test", "build", "intermediates", "cxx"))
        header("* Building the test app")
        variant = "release" if old_release else "debug"
        target = build_apk(":test", f"test-{variant}.apk")
        # Keep the historical name for callers that build only one variant.
        cp(target, target.parent / "test.apk")
        header(f"Output: {target}")
    finally:
        args.release = old_release


################
# Build General
################


def cleanup():
    if args.targets:
        targets: set[str] = set(args.targets) & clean_targets
        if "native" in targets:
            targets.add("cpp")
            targets.add("rust")
    else:
        targets = clean_targets

    if "cpp" in targets:
        header("* Cleaning C++")
        rm_rf(Path("native", "libs"))
        rm_rf(Path("native", "obj"))

    if "rust" in targets:
        header("* Cleaning Rust")
        rm_rf(Path("native", "out", "rust"))
        rm_rf(Path("native", "out", "host-tests"))
        rm(Path("native", "src", "boot", "proto", "mod.rs"))
        rm(Path("native", "src", "boot", "proto", "update_metadata.rs"))
        for rs_gen in glob.glob("native/**/*-rs.*pp", recursive=True):
            rm(Path(rs_gen))

    if "native" in targets:
        header("* Cleaning native")
        rm_rf(Path("native", "out"))
        rm_rf(Path("tools", "elf-cleaner", "target"))

    if "app" in targets:
        ensure_jdk()
        header("* Cleaning app")
        os.chdir("app")
        try:
            result = execv([paths().gradlew, ":clean"])
        finally:
            os.chdir("..")
        if result.returncode:
            raise SystemExit(128 - result.returncode if result.returncode < 0 else result.returncode)


def build_all():
    build_native()
    build_app()
    build_test()


############
# Utilities
############


def gen_ide():
    ensure_cargo()

    # Do not dump compilation database with ccache
    if "NDK_CCACHE" in os.environ:
        os.environ.pop("NDK_CCACHE")

    # Dump flags for both native and app
    dump_flags_native()
    dump_flags_app()

    # Prefer the first configured 64-bit ABI unless the caller selected a target.
    abi = args.abi or next((name for name in build_abis if "64" in name), None)
    set_build_abis({abi or next(iter(build_abis))})
    (target,) = build_abis.values()

    # Run build.rs to generate Rust/C++ FFI bindings
    os.chdir(Path("native", "src"))
    execv(["cargo", "check", "--locked", "--target", target])
    os.chdir(Path("..", ".."))

    # Generate compilation database
    rm_rf(Path("native", "compile_commands.json"))
    run_ndk_build(
        [
            "B_MAGISK=1",
            "B_INIT=1",
            "B_BOOT=1",
            "B_POLICY=1",
            "B_PRELOAD=1",
            "B_PROP=1",
            "B_CRT0=1",
            "compile_commands.json",
        ]
    )


def clippy_cli():
    ensure_cargo()
    global force_out
    force_out = True
    if args.abi:
        set_build_abis(set(args.abi))
    else:
        set_build_abis(default_abis)

    if not args.release and not args.debug:
        # If none is specified, run both
        args.release = True
        args.debug = True

    os.chdir(Path("native", "src"))
    cmds = ["cargo", "clippy", "--locked", "--no-deps", "--target"]
    for triple in build_abis.values():
        if args.debug:
            execv(cmds + [triple])
        if args.release:
            execv(cmds + [triple, "--release"])
    os.chdir(Path("..", ".."))


def build_host():
    if os_name not in ("darwin", "linux"):
        error("Host MagiskBoot requires macOS or Linux")
    ensure_cargo()
    dump_flags_native()
    target = subprocess.check_output(["rustc", "-vV"], text=True)
    host = next(line.removeprefix("host: ") for line in target.splitlines() if line.startswith("host: "))
    if os_name == "darwin":
        # GNU ar can emit unaligned Mach-O members that Apple's linker rejects.
        variable = f"AR_{host.replace('-', '_')}"
        if not os.environ.get(variable) and not os.environ.get("AR"):
            os.environ[variable] = subprocess.check_output(["xcrun", "--find", "ar"], text=True).strip()
    profile = "release" if args.release else "debug"
    profile_args = ["--release"] if args.release else []
    header(f"* Building MagiskBoot for {host} ({profile})")
    command = [
        "cargo", "build", "--locked", "-p", "magiskboot", "--bin", "magiskboot",
        "--target", host, "--target-dir", "../out/rust", *profile_args,
    ]
    try:
        os.chdir(Path("native", "src"))
        execv(command)
        if args.test:
            # Keep the test harness's build-std artifacts separate from the binary.
            execv(["cargo", "test", "--locked", "--lib", "-p", "magiskboot", "--target", host,
                   "--target-dir", "../out/host-tests", "-Zpanic-abort-tests", *profile_args])
    finally:
        os.chdir(repo_root)
    result = config["outdir"] / "magiskboot"
    temporary = result.with_name(f".magiskboot.{os.getpid()}.tmp")
    try:
        shutil.copy2(Path("native", "out", "rust", host, profile, "magiskboot"), temporary)
        temporary.replace(result)
    finally:
        temporary.unlink(missing_ok=True)
    header(f"Output: {result}")


def cargo_cli():
    ensure_cargo()
    global force_out
    force_out = True
    if len(args.commands) >= 1 and args.commands[0] == "--":
        args.commands = args.commands[1:]
    cwd = Path.cwd()
    try:
        os.chdir(Path("native", "src"))
        execv(["cargo", *args.commands])
    finally:
        os.chdir(cwd)


class ProgressStream:
    """Report compressed bytes without emitting terminal redraws in CI."""

    def __init__(self, response):
        self.response = response
        size = response.headers.get("Content-Length", "")
        self.total = int(size) if size.isdecimal() else 0
        self.read_bytes = 0
        self.next_update = 0.0
        self.is_tty = sys.stdout.isatty()

    def read(self, size=-1):
        chunk = self.response.read(size)
        self.read_bytes += len(chunk)
        if chunk and self.is_tty:
            now = time.monotonic()
            if now >= self.next_update or self.read_bytes == self.total:
                self.next_update = now + 0.1
                fraction = f" ({self.read_bytes / self.total:.1%})" if self.total else ""
                print(f"\rDownloading: {self.read_bytes / 1048576:.1f} MiB{fraction}", end="", flush=True)
        return chunk


def setup_ndk():
    url = f"https://github.com/topjohnwu/ondk/releases/download/{ondk_version}/ondk-{ondk_version}-{os_name}.tar.xz"
    ndk = paths().ndk
    ndk.parent.mkdir(parents=True, exist_ok=True)
    header(f"* Downloading and extracting {url.split('/')[-1]}")
    with tempfile.TemporaryDirectory(dir=ndk.parent, prefix=".ondk-") as directory:
        with urllib.request.urlopen(url) as response:
            progress = ProgressStream(response)
            try:
                with lzma.LZMAFile(progress) as stream:
                    with tarfile.open(mode="r|", fileobj=stream) as tar:
                        if hasattr(tarfile, "data_filter"):
                            tar.extractall(directory, filter="data")
                        else:
                            tar.extractall(directory)
                    # TAR can end before the XZ checksum and HTTP body.
                    while stream.read(1024 * 1024):
                        pass
            finally:
                if progress.is_tty:
                    print()
            if progress.total and progress.read_bytes != progress.total:
                error("Incomplete ONDK download")

        staged = Path(directory, f"ondk-{ondk_version}")
        if (staged / "ONDK_VERSION").read_text().strip() != ondk_version:
            error("Downloaded ONDK version does not match the build configuration")
        previous = ndk.with_name("magisk.previous")
        if previous.exists() or previous.is_symlink():
            error(f"Preserve or restore the previous ONDK before retrying: {previous}")
        installed = ndk.exists() or ndk.is_symlink()
        if installed:
            ndk.rename(previous)
        try:
            staged.rename(ndk)
        except BaseException:
            if installed:
                previous.rename(ndk)
            raise
        if installed:
            rm_rf(previous)


def setup_rustup():
    wrapper_dir = Path(args.wrapper_dir)
    rm_rf(wrapper_dir)
    wrapper_dir.mkdir(mode=0o755, parents=True, exist_ok=True)
    if "CARGO_HOME" in os.environ:
        cargo_home = Path(os.environ["CARGO_HOME"])
    else:
        cargo_home = Path.home() / ".cargo"
    cargo_bin = cargo_home / "bin"
    for src in cargo_bin.iterdir():
        tgt = wrapper_dir / src.name
        tgt.symlink_to(f"rustup{EXE_EXT}")

    # Build rustup-wrapper
    wrapper_src = Path("tools", "rustup-wrapper")
    cargo_toml = wrapper_src / "Cargo.toml"
    cmds = ["cargo", "build", "--locked", "--release", f"--manifest-path={cargo_toml}"]
    if args.verbose > 1:
        cmds.append("--verbose")
    execv(cmds)

    # Replace rustup with wrapper
    wrapper = wrapper_dir / (f"rustup{EXE_EXT}")
    wrapper.unlink(missing_ok=True)
    cp(wrapper_src / "target" / "release" / (f"rustup-wrapper{EXE_EXT}"), wrapper)
    wrapper.chmod(0o755)


##################
# AVD and testing
##################


def manager_apk() -> Path:
    if args.build:
        build_all()

    if args.apk:
        apk = Path(args.apk)
    else:
        name = "app-release.apk" if args.release else "app-debug.apk"
        apk = Path(config["outdir"], name)
    if not apk.is_file():
        error(f"APK not found: {apk}. Select --apk or build the manager first.")

    return apk


def selected_adb() -> list:
    # Keep all transfers, including cleanup, on the initially selected guest.
    adb = adb_path()
    requested = os.environ.get("ANDROID_SERIAL")
    command = [adb, "-s", requested] if requested else [adb]
    serial = subprocess.run([*command, "get-serialno"], stdout=subprocess.PIPE, text=True)
    target = serial.stdout.strip()
    if serial.returncode or not target or target == "unknown" or (requested and target != requested):
        error("Select one Android target with ANDROID_SERIAL")
    return [adb, "-s", target]


def push_files(adb: list, apk: Path, script: Path, directory="/data/local/tmp"):
    try:
        abi = subprocess.check_output([*adb, "shell", "getprop", "ro.product.cpu.abi"], text=True).strip()
    except subprocess.CalledProcessError:
        error("Cannot determine the selected Android target's ABI")
    if abi not in support_abis:
        error(f"Missing or unsupported Android ABI: {abi}")

    # Never overwrite a pre-existing file in the configured output directory.
    with tempfile.TemporaryDirectory(prefix="kitsune-adb-") as tmp:
        busybox = Path(tmp, "busybox")
        try:
            with ZipFile(apk) as zf, zf.open(f"lib/{abi}/libbusybox.so") as src, busybox.open("xb") as dst:
                shutil.copyfileobj(src, dst)
        except (OSError, KeyError, BadZipFile) as exc:
            error(f"Cannot extract BusyBox for {abi} from {apk}: {exc}")
        proc = execv([*adb, "push", busybox, script, directory], direct=True)
        if proc.returncode != 0:
            error("adb push failed!")

    proc = execv([*adb, "push", apk, f"{directory}/magisk.apk"], direct=True)
    if proc.returncode != 0:
        error("adb push failed!")


def setup_avd():
    header("* Setting up emulator")

    apk = manager_apk()
    adb = selected_adb()
    push_files(adb, apk, Path("scripts", "live_setup.sh"))

    proc = execv([*adb, "shell", "sh", "/data/local/tmp/live_setup.sh"], direct=True)
    if proc.returncode != 0:
        error("live_setup.sh failed!")


def patch_avd_file():
    input_file = Path(args.image)
    output = Path(args.output)
    if not input_file.is_file() or not input_file.stat().st_size:
        error(f"Expected a nonempty image file: {input_file}")
    if (not output.parent.is_dir() or output.is_symlink() or
            output.exists() and (not output.is_file() or input_file.samefile(output))):
        error("Choose a separate output file in an existing directory")
    if args.build:
        variant = "release" if args.release else "debug"
        names = [f"{module}-{variant}.apk" for module in ("app", "stub", "test")]
        for name in [*names, "test.apk"]:
            generated = config["outdir"] / name
            for image in (input_file, output):
                if (image.resolve() == generated.resolve() or
                        image.exists() and generated.exists() and image.samefile(generated)):
                    error(f"Image path conflicts with a generated APK: {image}")

    header(f"* Patching {input_file.name}")
    directory = f"/data/local/tmp/kitsune-{uuid.uuid4().hex}"
    remote = f"{directory}/input/{input_file.name}"
    mode = "auto" if args.command == "avd_patch" else "avd" if args.avd else "boot"
    apk = manager_apk()
    if output.exists() and output.samefile(apk):
        error("Output would overwrite the manager APK")
    adb = selected_adb()

    # Old ADB shells can lose the exit code. Require an acknowledgement from
    # this operation and publish only the checked bytes from its private folder.
    create = f"umask 077 && mkdir {directory} && echo {directory}"
    result = subprocess.run([*adb, "shell", create], stdout=subprocess.PIPE)
    if result.returncode or result.stdout.strip() != directory.encode():
        error("Cannot confirm a private Android staging directory")
    try:
        push_files(adb, apk, Path("scripts", "host_patch.sh"), directory)
        if execv([*adb, "shell", "mkdir", f"{directory}/input"], direct=True).returncode:
            error("Cannot create image input directory")
        if execv([*adb, "push", input_file, remote], direct=True).returncode:
            error("Cannot transfer input image")
        command = [*adb, "shell", "sh", f"{directory}/host_patch.sh", shlex.quote(remote), mode]
        if execv(command, direct=True).returncode:
            error("host_patch.sh failed!")
        with tempfile.TemporaryDirectory(dir=output.parent, prefix=".kitsune-image-") as tmp:
            staged = Path(tmp, "result.img")
            digest = Path(tmp, "result.sha256")
            for path in (digest, staged):
                if execv([*adb, "pull", f"{directory}/{path.name}", path], direct=True).returncode:
                    error(f"Cannot retrieve {path.name}")
            if (digest.is_symlink() or not digest.is_file() or digest.stat().st_size > 128 or
                    staged.is_symlink() or not staged.is_file() or not staged.stat().st_size):
                error("Missing or empty image result")
            expected = digest.read_bytes().split()
            if len(expected) != 2 or expected[1] != b"result.img":
                error("Invalid image digest record")
            sha = hashlib.sha256()
            with staged.open("rb") as stream:
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    sha.update(block)
            if sha.hexdigest().encode() != expected[0]:
                error("Transferred image does not match the Android result")
            os.replace(staged, output)
    finally:
        try:
            cleaned = execv([*adb, "shell", "rm", "-rf", directory], direct=True).returncode == 0
        except OSError:
            cleaned = False
        if not cleaned:
            print(f"Could not remove the Android staging directory {directory}", file=sys.stderr)

    header(f"Output: {output}")


###################
# Config, argparse
###################


# We allow using several functionality without requirement to set ANDROID_HOME
@functools.cache
def adb_path() -> Path:
    if "ANDROID_HOME" in os.environ or "ANDROID_SDK_ROOT" in os.environ:
        if paths().adb.is_file():
            return paths().adb
    if adb := shutil.which("adb"):
        return Path(adb)
    error("Command 'adb' cannot be found in PATH")


def parse_props(file: Path) -> dict[str, str]:
    props = {}
    with open(file, "r") as f:
        for line in f:
            line = line.strip(" \t\r\n")
            if line.startswith("#") or len(line) == 0:
                continue
            key, sep, value = line.partition("=")
            if not sep:
                continue
            key = key.strip(" \t\r\n")
            value = value.strip(" \t\r\n")
            if not key or not value:
                continue
            props[key] = value
    return props


def set_build_abis(abis: set[str]):
    global build_abis
    # Try to convert several aliases to real ABI
    abis = {abi_alias.get(k, k) for k in abis}
    # Check any unknown ABIs
    for k in abis - support_abis.keys():
        error(f"Unknown ABI: {k}")
    build_abis = {k: target for k, target in support_abis.items() if k in abis}


def load_config():
    # Default values
    config["outdir"] = "out"

    # Load config.prop
    shared_profile = args.config.suffix.lower() == ".json"
    if not shared_profile and args.config.exists():
        config.update(parse_props(args.config))
    if any(key in config for key in ("version", "versionCode", "magisk.versionCode")):
        error("Set product identity in kitsune-build.json, not config.prop")
    builds_apk = args.func in {
        build_all, build_app, build_stub, build_test,
    } or getattr(args, "build", False)
    if args.release and builds_apk:
        try:
            if shared_profile:
                ensure_jdk()
                build_info.signing_profile(args.config, repo_root)
            else:
                build_info.validate_signing_config(config, args.config, repo_root)
        except ValueError as exc:
            error(str(exc))

    gradle_props = Path("app", "gradle.properties")
    for key, value in parse_props(gradle_props).items():
        if key.startswith("magisk."):
            config[key[7:]] = value

    builds_code = args.func in {
        build_all, build_native, build_app, build_stub, build_test,
        gen_ide, cargo_cli, clippy_cli, build_host,
    } or getattr(args, "build", False)
    if builds_code:
        try:
            info = build_info.generate(repo_root)
        except (ValueError, OSError, subprocess.CalledProcessError) as exc:
            error(f"Cannot generate build identity: {exc}")
        config["buildInfo"] = info
        config["version"] = info["version_name"]
        config["versionCode"] = info["compat_version_code"]

    config["outdir"] = Path(config["outdir"])
    config["outdir"].mkdir(mode=0o755, parents=True, exist_ok=True)

    if "abiList" in config:
        abis = set(re.split("\\s*,\\s*", config["abiList"]))
    else:
        abis = default_abis

    set_build_abis(abis)


def parse_args():
    parser = argparse.ArgumentParser(description="Magisk build script")
    parser.add_argument(
        "-r", "--release", action="store_true", help="compile in release mode"
    )
    parser.add_argument(
        "-v", "--verbose", action="count", default=0, help="verbose output"
    )
    parser.add_argument(
        "-c",
        "--config",
        default="config.prop",
        help="build properties or an external shared Android signing profile (default: config.prop)",
    )
    subparsers = parser.add_subparsers(title="actions", required=True)

    all_parser = subparsers.add_parser("all", help="build everything")

    native_parser = subparsers.add_parser("native", help="build native binaries")
    native_parser.add_argument(
        "targets",
        nargs="*",
        help=f"{', '.join(support_targets)}, \
        or empty for defaults ({', '.join(default_targets)})",
    )

    app_parser = subparsers.add_parser("app", help="build the Magisk app")

    stub_parser = subparsers.add_parser("stub", help="build the stub app")

    test_parser = subparsers.add_parser("test", help="build the test app")

    clean_parser = subparsers.add_parser("clean", help="cleanup")
    clean_parser.add_argument(
        "targets",
        nargs="*",
        help="native, cpp, rust, app, or empty to clean all",
    )

    ndk_parser = subparsers.add_parser("ndk", help="setup Magisk NDK")

    emu_parser = subparsers.add_parser("emulator", help="setup AVD for development")
    emu_parser.add_argument("apk", help="a Magisk APK to use", nargs="?")
    emu_parser.add_argument(
        "-b", "--build", action="store_true", help="build before patching"
    )

    for command in ("patch", "avd_patch"):
        help_text = "patch a boot image file over ADB" if command == "patch" else "patch an AVD ramdisk or init_boot image"
        patch_parser = subparsers.add_parser(command, help=help_text)
        patch_parser.add_argument("image", help="path to the original image")
        patch_parser.add_argument("output", help="separate output file")
        source = patch_parser.add_mutually_exclusive_group() if command == "patch" else patch_parser
        source.add_argument("--apk", help="a Magisk APK to use")
        source.add_argument("-b", "--build", action="store_true", help="build before patching")
        if command == "patch":
            patch_parser.add_argument("--avd", action="store_true", help="input is an AVD ramdisk")
        patch_parser.set_defaults(func=patch_avd_file, command=command)

    cargo_parser = subparsers.add_parser(
        "cargo", help="call 'cargo' commands against the project"
    )
    cargo_parser.add_argument("commands", nargs=argparse.REMAINDER)

    clippy_parser = subparsers.add_parser("clippy", help="run clippy on Rust sources")
    clippy_parser.add_argument(
        "--abi", action="append", help="target ABI(s) to run clippy"
    )
    clippy_parser.add_argument(
        "-r", "--release", action="store_true", default=argparse.SUPPRESS, help="run clippy as release"
    )
    clippy_parser.add_argument(
        "-d", "--debug", action="store_true", help="run clippy as debug"
    )

    rustup_parser = subparsers.add_parser("rustup", help="setup rustup wrapper")
    rustup_parser.add_argument(
        "wrapper_dir", help="path to setup rustup wrapper binaries"
    )

    gen_parser = subparsers.add_parser("gen", help="generate files for IDE")
    gen_parser.add_argument("--abi", help="target ABI to generate")

    # Set callbacks
    all_parser.set_defaults(func=build_all)
    host_parser = subparsers.add_parser("host", help="build MagiskBoot for the local machine")
    host_parser.add_argument("--test", action="store_true", help="run the host Rust unit tests")
    host_parser.set_defaults(func=build_host)
    native_parser.set_defaults(func=build_native)
    cargo_parser.set_defaults(func=cargo_cli)
    clippy_parser.set_defaults(func=clippy_cli)
    rustup_parser.set_defaults(func=setup_rustup)
    gen_parser.set_defaults(func=gen_ide)
    app_parser.set_defaults(func=build_app)
    stub_parser.set_defaults(func=build_stub)
    test_parser.set_defaults(func=build_test)
    emu_parser.set_defaults(func=setup_avd)
    clean_parser.set_defaults(func=cleanup)
    ndk_parser.set_defaults(func=setup_ndk)

    if len(sys.argv) == 1:
        parser.print_help()
        sys.exit(1)

    return parser.parse_args()


def main():
    global args
    args = parse_args()
    # CLI paths are relative to the caller. Project outputs stay in the checkout.
    for name in ("config", "apk", "image", "output", "wrapper_dir"):
        if value := getattr(args, name, None):
            setattr(args, name, Path(value).absolute())
    os.chdir(repo_root)
    load_config()
    args.func()


if __name__ == "__main__":
    main()
