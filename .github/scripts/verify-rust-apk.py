#!/usr/bin/env python3
"""Check actual packaged parser ELF segments (not just build flags) and size."""
import argparse
import hashlib
import json
import pathlib
import struct
import zipfile

ABIS = {"arm64-v8a": (183, 2), "x86_64": (62, 2), "armeabi-v7a": (40, 1), "x86": (3, 1)}

# Exact post-packaged AAR f5b2db900457 (verified artifact 18409442562).
UPDATER_DIGESTS = {
    "arm64-v8a": "c36f6c7b27c771ecf52e4418f913fa42b726d9462ab12c4d60e8b520d5273ae4",
    "armeabi-v7a": "da8e8b097656ed2711d6db0cdd0df410c850d4890fb869cf7359e7ee9b2b6ccf",
    "x86": "46b53aeadc29e519a34fea9666380f80de8f61c376b1ef94f486fa66e057b554",
    "x86_64": "10cdb3996e607055c446813022ac005771dfc52da4fa0f96d7038fc9de67e851",
}
PARSER_EXPORTS = tuple(b"Java_dev_n2k02_mcplogger_core_NativeLogRows_" + name for name in (
    b"incidentContextNative", b"batteryAggregateNative", b"pressureReduceNative",
    b"thermalPeaksNative", b"frameTrendNative"))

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
