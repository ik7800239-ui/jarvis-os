#!/usr/bin/env python3
"""Compile JNI C PTY/Shell libraries and prepare Bionic BusyBox runtime in jniLibs/arm64-v8a."""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
JNI_DIR = ROOT / "jni"
ABI_DIR = ROOT / "jniLibs" / "arm64-v8a"
CLANG = shutil.which("aarch64-linux-android-clang") or "aarch64-linux-android-clang"

REQUIRED_BB_LIBS = [
    "libbusybox.so",
    "libjarvis_bbx_lib.so",
    "libandroid-selinux.so",
    "libpcre2-8.so",
]


def ensure_bionic_busybox() -> None:
    ABI_DIR.mkdir(parents=True, exist_ok=True)
    if all((ABI_DIR / name).exists() for name in REQUIRED_BB_LIBS):
        return

    old_soname = b"libbusybox.so.1.38.0"
    new_soname = b"libjarvis_bbx_lib.so"
    assert len(old_soname) == len(new_soname)

    with tempfile.TemporaryDirectory() as tmp:
        tmp_path = Path(tmp)
        dl_dir = tmp_path / "debs"
        ex_dir = tmp_path / "ext"
        dl_dir.mkdir()
        ex_dir.mkdir()
        subprocess.run(
            ["apt-get", "download", "busybox", "libandroid-selinux", "pcre2"],
            cwd=str(dl_dir),
            check=True,
        )
        for deb in sorted(dl_dir.glob("*.deb")):
            subprocess.run(["dpkg-deb", "-x", str(deb), str(ex_dir)], check=True)

        usr = ex_dir / "data" / "data" / "com.termux" / "files" / "usr"
        (ABI_DIR / "libbusybox.so").write_bytes(
            (usr / "bin" / "busybox").read_bytes().replace(old_soname, new_soname)
        )
        (ABI_DIR / "libjarvis_bbx_lib.so").write_bytes(
            (usr / "lib" / "libbusybox.so.1.38.0").read_bytes().replace(old_soname, new_soname)
        )
        shutil.copy2(usr / "lib" / "libandroid-selinux.so", ABI_DIR / "libandroid-selinux.so")
        shutil.copy2(usr / "lib" / "libpcre2-8.so", ABI_DIR / "libpcre2-8.so")

        for fname in REQUIRED_BB_LIBS:
            os.chmod(ABI_DIR / fname, 0o755)
    print(f"Prepared Bionic BusyBox runtime in {ABI_DIR}")


def compile_jni() -> None:
    ABI_DIR.mkdir(parents=True, exist_ok=True)
    subprocess.run(
        [
            CLANG,
            "--target=aarch64-linux-android26",
            "-O2",
            "-Wall",
            "-Wextra",
            str(JNI_DIR / "jarvis_sh.c"),
            "-o",
            str(ABI_DIR / "libjarvis_sh.so"),
        ],
        check=True,
    )
    subprocess.run(
        [
            CLANG,
            "--target=aarch64-linux-android26",
            "-shared",
            "-fPIC",
            "-O2",
            "-Wall",
            "-Wextra",
            str(JNI_DIR / "jarvis_pty.c"),
            "-o",
            str(ABI_DIR / "libjarvis_pty.so"),
        ],
        check=True,
    )
    for name in ("libjarvis_sh.so", "libjarvis_pty.so"):
        os.chmod(ABI_DIR / name, 0o755)
    print(f"Compiled native JNI libs: libjarvis_sh.so, libjarvis_pty.so")


def main() -> None:
    ensure_bionic_busybox()
    compile_jni()


if __name__ == "__main__":
    main()
