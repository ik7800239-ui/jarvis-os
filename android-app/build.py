#!/usr/bin/env python3
"""Build, 4-byte zip-align, sign, and verify JarvisOS Android APK cleanly on Termux."""

from __future__ import annotations

import hashlib
import shutil
import struct
import subprocess
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent
HOME = Path.home()
ANDROID_JAR = HOME / ".android-sdk" / "android-34" / "android.jar"
KEYSTORE = HOME / ".android-sdk" / "jarvis-debug.keystore"

LIBS_DIR = ROOT / "libs"
BUILD_DIR = ROOT / "build"
CACHE_DIR = BUILD_DIR / "libs_cache"
OBJ_DIR = BUILD_DIR / "obj"
GEN_DIR = BUILD_DIR / "gen"
CLASSES_DIR = BUILD_DIR / "classes"
APP_DEX_DIR = BUILD_DIR / "app_dex"
DEX_DIR = BUILD_DIR / "dex"
MERGED_ASSETS = BUILD_DIR / "merged_assets"
DIST_DIR = ROOT / "dist"

RES_APK = BUILD_DIR / "resources.ap_"
ALIGNED_APK = BUILD_DIR / "JarvisOS-aligned-unsigned.apk"
FINAL_APK = DIST_DIR / "JarvisOS-v8.5.0.apk"
DOWNLOAD_APK = Path("/sdcard/Download/JarvisOS-v8.5.0.apk")

EXTRA_PACKAGES = (
    "com.ironsource.sdk.mediation:"
    "com.google.android.gms.common:"
    "com.google.android.gms.base:"
    "com.google.android.gms.tasks:"
    "com.google.android.gms.fido:"
    "org.mozilla.geckoview:"
    "org.mozilla.geckoview.thirdparty:"
    "androidx.lifecycle.runtime:"
    "androidx.startup:"
    "androidx.core"
)


def run(cmd: list[str]) -> None:
    print("+", " ".join(str(c) for c in cmd))
    subprocess.run([str(c) for c in cmd], check=True)


def prepare_libs_cache() -> tuple[list[Path], list[Path], Path, Path, list[Path]]:
    jars_dir = CACHE_DIR / "jars"
    res_zips_dir = CACHE_DIR / "res_zips"
    assets_dir = CACHE_DIR / "assets"
    dex_dir = CACHE_DIR / "dex"
    aar_unpacked = CACHE_DIR / "aar_unpacked"
    native_dir = CACHE_DIR / "native" / "arm64-v8a"
    stamp_file = CACHE_DIR / ".stamp"

    lib_files = sorted(
        list(LIBS_DIR.glob("*.jar")) + list(LIBS_DIR.glob("*.aar"))
    ) if LIBS_DIR.is_dir() else []

    h = hashlib.sha256()
    for f in lib_files:
        st = f.stat()
        h.update(f"{f.name}:{st.st_size}:{int(st.st_mtime)}|".encode())
    cur_stamp = h.hexdigest()

    if stamp_file.exists() and stamp_file.read_text().strip() == cur_stamp and list(dex_dir.glob("*.dex")):
        print("[0/6] Using cached LevelPlay/AndroidX AAR/JAR libraries & dex")
    else:
        print("[0/6] Refreshing LevelPlay/AndroidX AAR/JAR cache...")
        for d in (jars_dir, res_zips_dir, assets_dir, dex_dir, aar_unpacked, native_dir):
            if d.exists():
                shutil.rmtree(d)
            d.mkdir(parents=True, exist_ok=True)

        if LIBS_DIR.is_dir():
            for jar in sorted(LIBS_DIR.glob("*.jar")):
                shutil.copy2(jar, jars_dir / jar.name)

            for idx, aar in enumerate(sorted(LIBS_DIR.glob("*.aar")), 1):
                udir = aar_unpacked / f"{idx}_{aar.stem}"
                udir.mkdir(parents=True, exist_ok=True)
                with zipfile.ZipFile(aar, "r") as zf:
                    zf.extractall(udir)
                cjar = udir / "classes.jar"
                if cjar.is_file():
                    shutil.copy2(cjar, jars_dir / f"aar_{idx}_{aar.stem}.jar")
                sublibs = udir / "libs"
                if sublibs.is_dir():
                    for sj in sorted(sublibs.glob("*.jar")):
                        shutil.copy2(sj, jars_dir / f"sub_{idx}_{sj.name}")
                uassets = udir / "assets"
                if uassets.is_dir():
                    shutil.copytree(uassets, assets_dir, dirs_exist_ok=True)
                ures = udir / "res"
                if ures.is_dir() and any(ures.rglob("*")):
                    run(["aapt2", "compile", "--dir", str(ures), "-o", str(res_zips_dir / f"{idx}_{aar.stem}.zip")])
                ujni = udir / "jni" / "arm64-v8a"
                if ujni.is_dir():
                    for so in sorted(ujni.glob("*.so")):
                        shutil.copy2(so, native_dir / so.name)

        all_jars = sorted(str(p) for p in jars_dir.glob("*.jar"))
        if all_jars:
            run([
                "d8", "--intermediate", "--min-api", "26",
                "--lib", str(ANDROID_JAR),
                "--output", str(dex_dir),
                *all_jars,
            ])
        CACHE_DIR.mkdir(parents=True, exist_ok=True)
        stamp_file.write_text(cur_stamp)

    return (
        sorted(jars_dir.glob("*.jar")),
        sorted(res_zips_dir.glob("*.zip")),
        assets_dir,
        native_dir,
        sorted(dex_dir.glob("*.dex")),
    )


def verify_zip_alignment(apk_path: Path) -> None:
    with open(apk_path, "rb") as f:
        data = f.read()
    pos = 0
    checked = 0
    while pos + 30 <= len(data):
        sig = struct.unpack_from("<I", data, pos)[0]
        if sig != 0x04034B50:
            break
        (_, _flags, comp_method, _mt, _md, _crc, comp_size, _us, fname_len, extra_len) = struct.unpack_from("<HHHHHIIIHH", data, pos + 4)
        fname_start = pos + 30
        fname = data[fname_start : fname_start + fname_len].decode("utf-8", errors="replace")
        data_offset = fname_start + fname_len + extra_len
        if comp_method == 0:
            checked += 1
            if data_offset % 4 != 0:
                raise RuntimeError(f"Unaligned STORED entry '{fname}' at {data_offset}")
        pos = data_offset + comp_size
    print(f"Verified {checked} STORED entries are 4-byte aligned in {apk_path.name}")


def package_aligned_apk(res_apk: Path, dex_files: list[Path], jni_dir: Path, lib_native_dir: Path, out_apk: Path) -> None:
    entries = []
    with zipfile.ZipFile(res_apk, "r") as zin:
        for info in zin.infolist():
            if "__pycache__" in info.filename or info.filename.endswith(".pyc"):
                continue
            raw = zin.read(info.filename)
            keep_stored = info.filename == "resources.arsc" or info.compress_type == zipfile.ZIP_STORED
            entries.append((info.filename, raw, keep_stored))
    for dex in dex_files:
        entries.append((dex.name, dex.read_bytes(), False))
    seen_libs: set[str] = set()
    if jni_dir.is_dir():
        for abi_dir in sorted(jni_dir.iterdir()):
            if not abi_dir.is_dir():
                continue
            for so in sorted(abi_dir.glob("*.so")):
                arc = f"lib/{abi_dir.name}/{so.name}"
                seen_libs.add(arc)
                entries.append((arc, so.read_bytes(), False))
    if lib_native_dir.is_dir():
        for so in sorted(lib_native_dir.glob("*.so")):
            arc = f"lib/arm64-v8a/{so.name}"
            if arc not in seen_libs:
                entries.append((arc, so.read_bytes(), False))
    if out_apk.exists():
        out_apk.unlink()
    with zipfile.ZipFile(out_apk, "w") as zout:
        for name, raw, keep_stored in entries:
            zi = zipfile.ZipInfo(name)
            zi.date_time = (2026, 12, 22, 0, 0, 0)
            zi.create_system = 3
            zi.external_attr = 0o644 << 16
            zi.compress_type = zipfile.ZIP_STORED if keep_stored else zipfile.ZIP_DEFLATED
            if keep_stored:
                cur_pos = zout.fp.tell()
                data_start = cur_pos + 30 + len(name.encode("utf-8"))
                rem = data_start % 4
                if rem != 0:
                    pad_payload_len = 4 - rem
                    zi.extra = struct.pack("<HH", 0xD935, pad_payload_len) + (b"\x00" * pad_payload_len)
            zout.writestr(zi, raw, compress_type=zi.compress_type)
    verify_zip_alignment(out_apk)


def main() -> None:
    if not ANDROID_JAR.exists():
        raise FileNotFoundError(f"Missing {ANDROID_JAR}")
    if not KEYSTORE.exists():
        raise FileNotFoundError(f"Missing {KEYSTORE}")

    import setup_native_libs
    setup_native_libs.main()

    jars, res_zips, lib_assets_dir, lib_native_dir, cached_dexes = prepare_libs_cache()

    for d in (OBJ_DIR, GEN_DIR, CLASSES_DIR, APP_DEX_DIR, DEX_DIR, MERGED_ASSETS):
        if d.exists():
            shutil.rmtree(d)
        d.mkdir(parents=True, exist_ok=True)
    DIST_DIR.mkdir(parents=True, exist_ok=True)

    if lib_assets_dir.is_dir() and any(lib_assets_dir.iterdir()):
        shutil.copytree(lib_assets_dir, MERGED_ASSETS, dirs_exist_ok=True)
    if (ROOT / "assets").is_dir():
        shutil.copytree(ROOT / "assets", MERGED_ASSETS, dirs_exist_ok=True)

    run(["aapt2", "compile", "--dir", str(ROOT / "res"), "-o", str(OBJ_DIR / "res.zip")])
    link_cmd = [
        "aapt2", "link",
        "-o", str(RES_APK),
        "-I", str(ANDROID_JAR),
        "--manifest", str(ROOT / "AndroidManifest.xml"),
        "-A", str(MERGED_ASSETS),
        "--java", str(GEN_DIR),
        "--min-sdk-version", "26",
        "--target-sdk-version", "34",
        "--version-code", "145",
        "--version-name", "8.5.0",
        "--auto-add-overlay",
        "-0", "arsc",
        "-0", "ja",
    ]
    if jars or res_zips:
        link_cmd.extend(["--extra-packages", EXTRA_PACKAGES])
    link_cmd.append(str(OBJ_DIR / "res.zip"))
    for rz in res_zips:
        link_cmd.extend(["-R", str(rz)])
    run(link_cmd)

    cp = str(ANDROID_JAR)
    if jars:
        cp = cp + ":" + ":".join(str(j) for j in jars)
    java_sources = sorted(str(p) for p in list((ROOT / "src").rglob("*.java")) + list(GEN_DIR.rglob("*.java")))
    run(["javac", "--release", "17", "-Xlint:none", "-cp", cp, "-d", str(CLASSES_DIR), *java_sources])

    class_files = sorted(str(p) for p in CLASSES_DIR.rglob("*.class"))
    if cached_dexes:
        run(["d8", "--intermediate", "--min-api", "26", "--lib", str(ANDROID_JAR), "--output", str(APP_DEX_DIR), *class_files])
        merge_inputs = [str(d) for d in sorted(APP_DEX_DIR.glob("*.dex"))] + [str(d) for d in cached_dexes]
        run(["d8", "--min-api", "26", "--lib", str(ANDROID_JAR), "--output", str(DEX_DIR), *merge_inputs])
    else:
        run(["d8", "--min-api", "26", "--lib", str(ANDROID_JAR), "--output", str(DEX_DIR), *class_files])

    dex_files = sorted(DEX_DIR.glob("*.dex"))
    package_aligned_apk(RES_APK, dex_files, ROOT / "jniLibs", lib_native_dir, ALIGNED_APK)

    if FINAL_APK.exists():
        FINAL_APK.unlink()
    run([
        "apksigner", "sign",
        "--ks", str(KEYSTORE),
        "--ks-pass", "pass:jarvis123",
        "--key-pass", "pass:jarvis123",
        "--ks-key-alias", "jarvis",
        "--out", str(FINAL_APK),
        str(ALIGNED_APK),
    ])
    run(["apksigner", "verify", "--verbose", str(FINAL_APK)])
    with zipfile.ZipFile(FINAL_APK, "r") as zchk:
        bad = zchk.testzip()
        if bad is not None:
            raise RuntimeError(f"Corrupt ZIP entry in final APK: {bad}")
    DOWNLOAD_APK.parent.mkdir(parents=True, exist_ok=True)
    shutil.copy2(FINAL_APK, DOWNLOAD_APK)
    print(f"SUCCESS: {FINAL_APK} & {DOWNLOAD_APK} ({FINAL_APK.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
