import hashlib
import importlib.util
from pathlib import Path
import struct
import tempfile
import unittest
import zipfile

spec = importlib.util.spec_from_file_location("verifier", Path(__file__).with_name("verify-adb-native-apk.py"))
v = importlib.util.module_from_spec(spec)
spec.loader.exec_module(v)

class VerifyAdbNativeApk(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.apk = Path(self.tmp.name) / "fake.apk"
        self.data = bytearray(120)
        self.data[:6] = b"\x7fELF\x02\x01"
        struct.pack_into("<H", self.data, 18, 62)
        struct.pack_into("<Q", self.data, 32, 64)
        struct.pack_into("<HH", self.data, 54, 56, 1)
        struct.pack_into("<I", self.data, 64, 1)
        struct.pack_into("<Q", self.data, 112, 16384)
        self.old = v.ELFS["x86_64"]
        self.pin()
    def tearDown(self):
        v.ELFS["x86_64"] = self.old
        self.tmp.cleanup()
    def pin(self):
        v.ELFS["x86_64"] = (2, 62, hashlib.sha256(self.data).hexdigest())
    def write(self, abi="x86_64"):
        with zipfile.ZipFile(self.apk, "w") as z:
            z.writestr(f"lib/{abi}/libadb_frame_scan.so", self.data)
    def test_valid(self):
        self.write()
        v.verify(self.apk, ["x86_64"])
    def test_missing_or_unexpected_abi(self):
        self.write("x86")
        with self.assertRaises(AssertionError):
            v.verify(self.apk, ["x86_64"])
    def test_changed_bytes(self):
        self.data[-1] ^= 1
        self.write()
        with self.assertRaises(AssertionError):
            v.verify(self.apk, ["x86_64"])
    def test_unaligned_even_with_matching_digest(self):
        struct.pack_into("<Q", self.data, 112, 4096)
        self.pin()
        self.write()
        with self.assertRaises(AssertionError):
            v.verify(self.apk, ["x86_64"])
    def test_wrong_machine_even_with_matching_digest(self):
        struct.pack_into("<H", self.data, 18, 183)
        self.pin()
        self.write()
        with self.assertRaises(AssertionError):
            v.verify(self.apk, ["x86_64"])
if __name__ == "__main__":
    unittest.main()
