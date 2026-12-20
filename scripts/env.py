#!/usr/bin/env python3
import functools
import multiprocessing
import os
import platform
import re
import sys
import shutil
import subprocess
from pathlib import Path
from typing import NoReturn


__all__ = [
    "ondk_version",
    "color_print",
    "error",
    "header",
    "Paths",
    "paths",
    "llvm_bin_dir",
    "run_once",
    "ensure_toolchain",
    "ensure_cargo",
    "ensure_jdk",
    "os_name",
    "is_windows",
    "EXE_EXT",
    "no_color",
    "cpu_count",
]

ondk_version = "r30.1"


def color_print(code, msg):
    if no_color:
        print(msg)
    else:
        msg = msg.replace("\n", f"\033[0m\n{code}")
        print(f"{code}{msg}\033[0m")


def error(msg) -> NoReturn:
    color_print("\033[41;39m", f"\n! {msg}\n")
    sys.exit(1)


def header(msg):
    color_print("\033[44;39m", f"\n{msg}\n")


class Paths:
    def __init__(self):
        try:
            self.sdk = Path(os.environ["ANDROID_HOME"])
        except KeyError:
            try:
                self.sdk = Path(os.environ["ANDROID_SDK_ROOT"])
            except KeyError:
                error(
                    "Please set Android SDK path to environment variable ANDROID_HOME"
                )

        self.ndk = self.sdk / "ndk" / "magisk"
        self.ndk_build = self.ndk / "ndk-build"
        self.rust_sysroot = self.ndk / "toolchains" / "rust"
        self.adb = self.sdk / "platform-tools" / f"adb{EXE_EXT}"
        project_root = Path(__file__).resolve().parent.parent
        self.gradlew = project_root / "app" / "gradlew"


@functools.cache
def paths() -> Paths:
    return Paths()


def run_once(func):
    @functools.wraps(func)
    def wrapper(*args, **kwargs):
        if not wrapper.has_run:
            wrapper.has_run = True
            return func(*args, **kwargs)

    wrapper.has_run = False
    return wrapper


def llvm_bin_dir(ndk: Path) -> Path:
    prebuilt = ndk / "toolchains/llvm/prebuilt"
    try:
        hosts = [entry for entry in prebuilt.iterdir() if entry.is_dir()]
    except OSError as exc:
        error(f"Cannot read ONDK LLVM toolchains: {exc}")
    if len(hosts) != 1:
        error(f"Expected one ONDK LLVM host toolchain, found {len(hosts)}")
    tools = hosts[0] / "bin"
    if not tools.is_dir():
        error(f"Missing ONDK LLVM tool directory: {tools}")
    return tools


@run_once
def ensure_toolchain():
    ndk = paths().ndk
    try:
        version = (ndk / "ONDK_VERSION").read_text(encoding="utf-8").strip()
    except (OSError, UnicodeError) as exc:
        error(f'Cannot read ONDK version: {exc}. Please install with "build.py ndk"')
    if version != ondk_version:
        error('Unmatched NDK. Please install/upgrade NDK with "build.py ndk"')
    llvm_bin = llvm_bin_dir(ndk)

    if sccache := shutil.which("sccache"):
        os.environ["RUSTC_WRAPPER"] = sccache
        os.environ["NDK_CCACHE"] = sccache
        os.environ["CARGO_INCREMENTAL"] = "0"
    if ccache := shutil.which("ccache"):
        os.environ["NDK_CCACHE"] = ccache
    os.environ["PATH"] = f"{llvm_bin}{os.pathsep}{os.environ['PATH']}"
    for triple, target in {
        "thumbv7neon-linux-androideabi": "armv7a-linux-androideabi23",
        "aarch64-linux-android": "aarch64-linux-android23",
        "i686-linux-android": "i686-linux-android23",
        "x86_64-linux-android": "x86_64-linux-android23",
        "riscv64-linux-android": "riscv64-linux-android36",
    }.items():
        normalized = triple.replace("-", "_")
        suffix = ".cmd" if is_windows else ""
        os.environ[f"CXX_{normalized}"] = str(llvm_bin / f"{target}-clang++{suffix}")
        os.environ[f"AR_{normalized}"] = str(llvm_bin / f"llvm-ar{EXE_EXT}")


@run_once
def ensure_cargo():
    ensure_toolchain()

    os.environ["CARGO_BUILD_RUSTFLAGS"] = f"-Z threads={min(8, cpu_count)}"
    if shutil.which("rustup"):
        # Go through rustup proxies by default if available
        os.environ["RUSTUP_TOOLCHAIN"] = str(paths().rust_sysroot)
    else:
        os.environ["PATH"] = (
            f"{paths().rust_sysroot / 'bin'}{os.pathsep}{os.environ['PATH']}"
        )
        # Cargo calls executables in $RUSTROOT/lib/rustlib/$TRIPLE/bin, we need
        # to make sure the runtime linker also search $RUSTROOT/lib for libraries.
        # This is only required on Unix, as Windows search dlls from PATH.
        if os_name in ("darwin", "linux"):
            key = "DYLD_FALLBACK_LIBRARY_PATH" if os_name == "darwin" else "LD_LIBRARY_PATH"
            existing = os.environ.get(key)
            rust_lib = str(paths().rust_sysroot / "lib")
            os.environ[key] = rust_lib + (os.pathsep + existing if existing else "")


@run_once
def ensure_jdk():
    if "ANDROID_STUDIO" in os.environ:
        studio = os.environ["ANDROID_STUDIO"]
        jbr = Path(studio, "jbr")
        if not jbr.exists():
            jbr = Path(studio, "Contents", "jbr", "Contents", "Home")
        if jbr.exists():
            os.environ["PATH"] = f'{jbr / "bin"}{os.pathsep}{os.environ["PATH"]}'
            os.environ["JAVA_HOME"] = str(jbr)
            os.environ["JDK_HOME"] = str(jbr)

    try:
        proc = subprocess.run(
            ["javac", "-version"],
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            text=True,
        )
        version = re.search(r"^javac (\d+)\b", proc.stdout, re.MULTILINE)
        no_jdk = proc.returncode != 0 or not version or int(version[1]) < 21
    except FileNotFoundError:
        no_jdk = True

    if no_jdk:
        error(
            "Please set Android Studio's path to environment variable ANDROID_STUDIO,\n"
            + "or install JDK 21 or later and make sure 'javac' is available in PATH"
        )


# OS detection
os_name = platform.system().lower()
is_windows = False
if os_name != "linux" and os_name != "darwin":
    # It's possible we're using MSYS/Cygwin/MinGW, treat them all as Windows
    is_windows = True
    os_name = "windows"
EXE_EXT = ".exe" if is_windows else ""

no_color = "NO_COLOR" in os.environ or not sys.stdout.isatty()
if is_windows and not no_color:
    try:
        import colorama

        colorama.init()
    except ImportError:
        # We can't do ANSI color codes in terminal on Windows without colorama
        no_color = True

# Environment detection
if not sys.version_info >= (3, 9):
    error("Requires Python 3.9+")

cpu_count = multiprocessing.cpu_count()

# When directly invoked, make it a command wrapper
if __name__ == "__main__":
    if len(sys.argv) < 2:
        sys.exit("Usage: env.py <command> [args...]")
    ensure_cargo()
    ensure_jdk()
    code = subprocess.run(sys.argv[1:]).returncode
    sys.exit(128 - code if code < 0 else code)
