import struct
import unittest
import tempfile
import zipfile

from importlib.util import spec_from_file_location, module_from_spec
from pathlib import Path
spec = spec_from_file_location("verify_rust_apk", Path(__file__).with_name("verify-rust-apk.py"))
verify = module_from_spec(spec)
spec.loader.exec_module(verify)


def elf(machine=183, align=16384, offset=0, vaddr=0, elf_class=2):
    data = bytearray(128)
    data[:6] = b"\x7fELF" + bytes((elf_class, 1))
    struct.pack_into("<H", data, 18, machine)
    if elf_class == 2:
        struct.pack_into("<Q", data, 32, 64)
        struct.pack_into("<HH", data, 54, 56, 1)
        struct.pack_into("<IIQQQQQQ", data, 64, 1, 5, offset, vaddr, 0, 128, 128, align)
    else:
        struct.pack_into("<I", data, 28, 52)
        struct.pack_into("<HH", data, 42, 32, 1)
        struct.pack_into("<IIIIIIII", data, 52, 1, offset, vaddr, 0, 128, 128, 5, align)
    return data


class VerifyNativeApk(unittest.TestCase):
    def test_real_elf_headers_not_build_flags(self):
        self.assertEqual(verify.verify_elf(elf(), 183, 2), [16384])
        self.assertEqual(verify.verify_elf(elf(machine=40, elf_class=1), 40, 1), [16384])
        for data in [elf(machine=62), elf(align=4096), elf(vaddr=1), elf()[:70]]:
            with self.assertRaises(AssertionError):
                verify.verify_elf(data, 183, 2)

    def test_compare_actual_zip_payload_sizes_and_require_all_abis(self):
        with tempfile.TemporaryDirectory() as d:
            candidate = Path(d) / "candidate.apk"
            baseline = Path(d) / "baseline.apk"
            with zipfile.ZipFile(baseline, "w", compression=zipfile.ZIP_DEFLATED) as z:
                z.writestr("lib/arm64-v8a/libexisting.so", b"existing")
            with zipfile.ZipFile(candidate, "w", compression=zipfile.ZIP_DEFLATED) as z:
                z.writestr("lib/arm64-v8a/libexisting.so", b"existing")
                for abi, (machine, elf_class) in verify.ABIS.items():
                    z.writestr(f"lib/{abi}/libn2k02_log_parser.so", elf(machine=machine, elf_class=elf_class))
            measured = verify.measure(candidate, baseline)
            self.assertEqual(measured["rust_payload_uncompressed_bytes"], 512)
            self.assertGreater(measured["rust_payload_compressed_bytes"], 0)
            self.assertEqual(measured["baseline"]["all_native_uncompressed_bytes"], len(b"existing"))
            self.assertEqual(measured["apk_delta_bytes"], candidate.stat().st_size - baseline.stat().st_size)
            with self.assertRaises(AssertionError):
                verify.measure(baseline)
