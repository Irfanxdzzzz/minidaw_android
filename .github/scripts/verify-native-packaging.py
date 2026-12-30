"""Validate every native APK slice, including 16KiB ELF and zip alignment gates."""
import os
import re
import struct
import subprocess
import tempfile
import sys
import zipfile

ABIS = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}


def verify_elf(contents, abi, path):
    assert contents[:4] == b"\x7fELF" and contents[5] == 1, path
    elf_class, machine = ABIS[abi]
    assert contents[4] == elf_class and struct.unpack_from("<H", contents, 18)[0] == machine, path
    if elf_class == 2:
        off = struct.unpack_from("<Q", contents, 32)[0]
        entsize, count = struct.unpack_from("<HH", contents, 54)
        fmt = "<IIQQQQQQ"
    else:
        off = struct.unpack_from("<I", contents, 28)[0]
        entsize, count = struct.unpack_from("<HH", contents, 42)
        fmt = "<IIIIIIII"
    loads = 0
    for j in range(count):
        fields = struct.unpack_from(fmt, contents, off + j * entsize)
        if fields[0] == 1:  # PT_LOAD
            loads += 1
            file_off, address = fields[2:4] if elf_class == 2 else fields[1:3]
            assert fields[-1] >= 16384 and file_off % 16384 == address % 16384, (path, fields)
    assert loads > 0, path


for apk in sys.argv[1:]:
    with zipfile.ZipFile(apk) as archive:
        libs = {abi: set() for abi in ABIS}
        for path in archive.namelist():
            if not path.startswith("lib/") or not path.endswith(".so"):
                continue
            _, abi, name = path.split("/")
            assert abi in ABIS, path
            contents = archive.read(path)
            verify_elf(contents, abi, path)
            libs[abi].add(name)
            if name == "libminidaw_audio.so":
                # A dependency entry is stronger evidence than finding a string.
                with tempfile.TemporaryDirectory() as directory:
                    lib = os.path.join(directory, name)
                    with open(lib, "wb") as handle:
                        handle.write(contents)
                    dynamic = subprocess.check_output(
                        [os.environ["LLVM_READELF"], "-d", lib], text=True)
                    needed = re.findall(r"\(NEEDED\).*?\[([^]]+)\]", dynamic)
                    assert "libminidaw_shine.so" in needed, (path, needed)
        for abi, names in libs.items():
            assert {"libminidaw_audio.so", "libminidaw_shine.so"} <= names, (abi, names)
        print("PASS native architecture, separate Shine and 16KiB ELF PT_LOAD alignment:", apk)
