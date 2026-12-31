#!/usr/bin/env python3
"""Reject missing/extra, altered, or incorrectly aligned experimental scanner libraries."""
import hashlib
import struct
import sys
import zipfile

# Exact individual ELF digests from immutable reviewed Maven AAR 0.1.0-exp-9caa17b8470c.
ELFS = {
    "arm64-v8a": (2, 183, "e27b67d24296540832d4410d97b60262f14466e71cea68bf84647b7e2251f223"),
    "armeabi-v7a": (1, 40, "7255f596a0d8331da85ad5b3715b1e2ef7a4fe8060518ade09474edbf6a6b710"),
    "x86": (1, 3, "57bcffc39456dd400a26bc296ee9a9ee63dbf38d8d19ade89b305746a0723516"),
    "x86_64": (2, 62, "79d73e8129d482ecaae19e1df1a947d4b9ee2293c8897b2f0fa88f66c2e8c6cb"),
}

def verify(path, expected):
    with zipfile.ZipFile(path) as apk:
        scanner = [n for n in apk.namelist() if n.endswith("/libadb_frame_scan.so")]
        assert sorted(scanner) == sorted(f"lib/{abi}/libadb_frame_scan.so" for abi in expected), f"Unexpected scanner ABI coverage: {scanner}"
        for abi in expected:
            data = apk.read(f"lib/{abi}/libadb_frame_scan.so")
            cls, machine, known = ELFS[abi]
            assert hashlib.sha256(data).hexdigest() == known, f"{abi}: native bytes differ from validated AAR"
            assert data[:4] == b"\x7fELF" and data[4] == cls and data[5] == 1
            assert struct.unpack_from("<H", data, 18)[0] == machine
            off = struct.unpack_from("<I" if cls == 1 else "<Q", data, 28 if cls == 1 else 32)[0]
            entsize, num = struct.unpack_from("<HH", data, 42 if cls == 1 else 54)
            assert entsize >= (32 if cls == 1 else 56) and off + num * entsize <= len(data)
            loads = 0
            for i in range(num):
                p = off + i * entsize
                if struct.unpack_from("<I", data, p)[0] != 1:
                    continue
                loads += 1
                poff, vaddr = struct.unpack_from("<II" if cls == 1 else "<QQ", data, p + (4 if cls == 1 else 8))
                align = struct.unpack_from("<I" if cls == 1 else "<Q", data, p + (28 if cls == 1 else 48))[0]
                assert align == 16384 and poff % align == vaddr % align, f"{abi}: PT_LOAD not 16 KiB aligned"
            assert loads > 0
            print(f"Verified adb-frame JNI {abi}: exact bytes and {loads} 16KiB LOAD segments")
if __name__ == "__main__":
    if len(sys.argv) < 3 or any(abi not in ELFS for abi in sys.argv[2:]):
        raise SystemExit("usage: verify-adb-native-apk.py APK ABI [ABI...]")
    verify(sys.argv[1], sys.argv[2:])
