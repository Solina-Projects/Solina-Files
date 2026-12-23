#!/usr/bin/env python3
"""Audit native libraries in a universal or ABI-specific APK (Python 3 + GNU readelf)."""
import argparse
import re
import struct
import subprocess
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
ABIS = {"arm64-v8a": (2, 183, 16384), "armeabi-v7a": (1, 40, 4096), "x86_64": (2, 62, 16384)}
CORE = {"libsolina_native.so", "libpdfium.so"}
SYSTEM = {"libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so"}

def jni_exports():
    result = set()
    for path in ("nativebridge/NativeBridge", "pdf/view/Pdfium"):
        cls = "ir_solina_files_core_" + path.replace("/", "_")
        source = (ROOT / ("app/src/main/java/ir/solina/files/core/" + path + ".kt")).read_text()
        names = re.findall(r"\bexternal\s+fun\s+(\w+)\s*\(", source)
        if not names:
            raise ValueError(f"No JNI declarations in {path}")
        result.update(f"Java_{cls}_{name}" for name in names)
    return result

def require(condition, message):
    if not condition:
        raise ValueError(message)

def inspect(apk, expected, readelf, allow_extra):
    jni = jni_exports()
    with zipfile.ZipFile(apk) as z, tempfile.TemporaryDirectory() as work:
        libs = [i for i in z.infolist() if re.fullmatch(r"lib/[^/]+/[^/]+\.so", i.filename)]
        require(len(libs) == len({i.filename for i in libs}), "Duplicate native entries")
        actual = {i.filename.split("/")[1] for i in libs}
        require(expected <= actual, f"Missing ABIs: {expected - actual}")
        require(allow_extra or expected == actual, f"Unexpected/partial ABIs: {actual - expected}")
        print(f"JNI declarations: {len(jni)}; extra ABIs: {sorted(actual - expected)}")
        print("ABI\tLibrary\tRaw bytes\tZIP bytes\tLOAD alignment")
        for abi in sorted(expected):
            cls, machine, page = ABIS[abi]
            entries = {i.filename.rsplit("/", 1)[1]: i for i in libs if i.filename.split("/")[1] == abi}
            require(CORE <= entries.keys(), f"{abi}: missing {CORE - entries.keys()}")
            for name, info in sorted(entries.items()):
                data = z.read(info)
                require(len(data) >= 20 and data[:4] == b"\x7fELF" and data[4:6] == bytes([cls, 1])
                        and struct.unpack_from("<H", data, 18)[0] == machine, f"{info.filename}: wrong ELF ABI")
                f = Path(work) / name
                f.write_bytes(data)
                def elf(*args):
                    return subprocess.check_output([readelf, *args, str(f)], text=True)
                loads = [line.split() for line in elf("-lW").splitlines() if line.strip().startswith("LOAD ")]
                require(bool(loads), f"{info.filename}: no LOAD segments")
                align = min(int(p[-1], 16) for p in loads)
                require(all(int(p[-1], 16) >= page and (int(p[1], 16) - int(p[2], 16)) % page == 0
                            for p in loads), f"{info.filename}: invalid {page}-byte alignment")
                if info.compress_type == zipfile.ZIP_STORED:
                    with open(apk, "rb") as stream:
                        stream.seek(info.header_offset)
                        header = stream.read(30)
                    filename_len, extra_len = struct.unpack_from("<HH", header, 26)
                    require((info.header_offset + 30 + filename_len + extra_len) % page == 0,
                            f"{info.filename}: unaligned uncompressed ZIP entry")
                if name in CORE:
                    dependencies = set(re.findall(r"\(NEEDED\).*?\[(.*?)\]", elf("-dW")))
                    require(dependencies <= entries.keys() | SYSTEM,
                            f"{info.filename}: missing dependencies {dependencies - entries.keys() - SYSTEM}")
                if name == "libsolina_native.so":
                    symbols = {row.split()[-1].split("@")[0] for row in elf("--dyn-syms", "--wide").splitlines()
                               if re.search(r"\bGLOBAL\s+DEFAULT\s+\d+\s+Java_", row)}
                    require(jni <= symbols, f"{abi}: missing JNI exports: {sorted(jni - symbols)}")
                print(f"{abi}\t{name}\t{info.file_size}\t{info.compress_size}\t{align}")
            print(f"{abi}\tTOTAL\t{sum(i.file_size for i in entries.values())}\t{sum(i.compress_size for i in entries.values())}")
    print("Native audit passed")

if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk")
    parser.add_argument("--abi", choices=ABIS, action="append", help="For split APKs; default: all three ABIs")
    parser.add_argument("--readelf", default="readelf")
    parser.add_argument("--allow-extra-abis", action="store_true", help="Audit historical APKs with extra partial ABIs")
    args = parser.parse_args()
    try:
        inspect(args.apk, set(args.abi or ABIS), args.readelf, args.allow_extra_abis)
    except (ValueError, OSError, subprocess.CalledProcessError, zipfile.BadZipFile) as exc:
        parser.exit(1, f"Native audit failed: {exc}\n")
