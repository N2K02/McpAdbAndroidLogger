#!/usr/bin/env python3
"""Check actual packaged parser ELF segments (not just build flags) and size."""
import argparse
import hashlib
import json
import pathlib
import struct
import zipfile

ABIS = {"arm64-v8a": (183, 2), "x86_64": (62, 2), "armeabi-v7a": (40, 1), "x86": (3, 1)}

# Exact post-packaged AAR 80a6fbed752f (verified artifact 18394537546).
UPDATER_DIGESTS = {
    "arm64-v8a": "f4ea522cc30c3f0ea7b02f937baacb98defc62678fef0fb8066ac4fbd315d70f",
    "armeabi-v7a": "5d44945b21ceeae546846829d7c7043f41fd305ae3b2de81f60ad2ce526ad17a",
    "x86": "73b02df7bd38bba3ec66773dfe1bf019cfdd9d5002276060df4fabb7dce6f00a",
    "x86_64": "ace52fbd385332fba2ad0014321e02635ac820d97ac846a5151f3c69e1c82ce4",
}
PARSER_EXPORTS = tuple(b"Java_dev_n2k02_mcplogger_core_NativeLogRows_" + name for name in (
    b"incidentContextNative", b"batteryAggregateNative", b"pressureReduceNative"))

UPDATER_SYMBOL = b"Java_dev_n2k02_updater_NativeMetadataScanner_nativeScan"


def verify_elf(data, machine, elf_class):
    # ELF64/ELF32 little-endian. Verify all PT_LOAD segments' p_align and
    # p_offset/vaddr congruence from the packaged ELF, not just build flags.
    assert len(data) >= (64 if elf_class == 2 else 52), "truncated ELF header"
    assert data[:4] == b"\x7fELF" and data[4:6] == bytes((elf_class, 1)), "wrong ELF class/endian"
    assert struct.unpack_from("<H", data, 18)[0] == machine, "wrong ELF machine"
    if elf_class == 2:
        phoff = struct.unpack_from("<Q", data, 32)[0]
        entsize, count = struct.unpack_from("<HH", data, 54)
        min_size = 56
    else:
        phoff = struct.unpack_from("<I", data, 28)[0]
        entsize, count = struct.unpack_from("<HH", data, 42)
        min_size = 32
    assert entsize >= min_size and count > 0 and phoff + entsize * count <= len(data), "invalid program headers"
    aligns = []
    for i in range(count):
        start = phoff + i * entsize
        if elf_class == 2:
            kind, flags, offset, vaddr, paddr, filesz, memsz, align = struct.unpack_from("<IIQQQQQQ", data, start)
        else:
            kind, offset, vaddr, paddr, filesz, memsz, flags, align = struct.unpack_from("<IIIIIIII", data, start)
        if kind == 1:
            assert align >= 16384 and align & (align - 1) == 0, "PT_LOAD alignment <16 KiB"
            assert offset % align == vaddr % align, "PT_LOAD incongruent"
            assert filesz <= memsz and offset + filesz <= len(data), "invalid load segment sizes"
            aligns.append(align)
    assert aligns, "no load segments"
    return aligns


def verify_updater(z, digests):
    expected = {f"lib/{abi}/libn2k02_updater_metadata.so" for abi in ABIS}
    actual = [n for n in z.namelist() if n.startswith("lib/") and
              n.endswith("/libn2k02_updater_metadata.so")]
    assert len(actual) == len(expected) and set(actual) == expected, "missing/duplicate shared updater ABI"
    sizes = {}
    for abi, (machine, elf_class) in ABIS.items():
        name = f"lib/{abi}/libn2k02_updater_metadata.so"
        data = z.read(name)
        assert hashlib.sha256(data).hexdigest() == digests[abi], f"{abi}: updater JNI not exact reviewed AAR bytes"
        assert UPDATER_SYMBOL in data, f"{abi}: missing native updater export"
        aligns = verify_elf(data, machine, elf_class)
        sizes[abi] = {"bytes": len(data), "apk_compressed_bytes": z.getinfo(name).compress_size,
                      "pt_load_alignments": aligns}
    return sizes


def total_native_bytes(z):
    libs = [info for info in z.infolist() if info.filename.startswith("lib/") and info.filename.endswith(".so")]
    return {"all_native_uncompressed_bytes": sum(x.file_size for x in libs),
            "all_native_compressed_bytes": sum(x.compress_size for x in libs)}


def measure(apk, baseline=None):
    apk = pathlib.Path(apk)
    with zipfile.ZipFile(apk) as z:
        libs = {}
        for abi, (machine, elf_class) in ABIS.items():
            name = f"lib/{abi}/libn2k02_log_parser.so"
            assert z.namelist().count(name) == 1, f"missing/duplicate {name}"
            info = z.getinfo(name)
            data = z.read(info)
            assert all(symbol in data for symbol in PARSER_EXPORTS), f"{abi}: missing diagnostic JNI export"
            aligns = verify_elf(data, machine, elf_class)
            libs[abi] = {"bytes": info.file_size, "apk_compressed_bytes": info.compress_size, "pt_load_alignments": aligns}
        result = {"apk_bytes": apk.stat().st_size, "rust_libraries": libs,
                  "updater_libraries": verify_updater(z, UPDATER_DIGESTS), **total_native_bytes(z),
                "rust_payload_uncompressed_bytes": sum(x["bytes"] for x in libs.values()),
                "rust_payload_compressed_bytes": sum(x["apk_compressed_bytes"] for x in libs.values())}
    if baseline:
        baseline = pathlib.Path(baseline)
        with zipfile.ZipFile(baseline) as z:
            result["baseline"] = {"apk_bytes": baseline.stat().st_size, **total_native_bytes(z)}
        result["apk_delta_bytes"] = result["apk_bytes"] - result["baseline"]["apk_bytes"]
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("--baseline")
    args = parser.parse_args()
    print(json.dumps(measure(args.apk, args.baseline), indent=2))
