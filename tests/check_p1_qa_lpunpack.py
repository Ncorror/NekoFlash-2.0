"""FUN-05: offline black-box integrity / no-publication test for lpunpack."""
import struct
import subprocess
import tempfile
import unittest
import zlib
from pathlib import Path
from check_image_tools import super_image, block, pattern

ROOT = Path(__file__).resolve().parents[1]
# Use a raw prefix + non-zero FILL + DONT_CARE suffix. Request just an extent
# before the suffix; verification must still cover every expanded byte.
PREFIX = super_image()[:14 * block]
TAIL = bytes.fromhex("9fa120c3")
EXPANDED = PREFIX + TAIL * (block // 4) + bytes(block)
CRC = zlib.crc32(EXPANDED)


def chunk(kind, blocks, data=b''):
    return struct.pack('<HHII', kind, 0, blocks, 12 + len(data)) + data


def sparse(prefix=PREFIX, header_crc=CRC, tail_crc=CRC, declared_blocks=16, count=None):
    chunks = [chunk(0xcac1, 14, prefix), chunk(0xcac2, 1, TAIL), chunk(0xcac3, 1)]
    if tail_crc is not None:
        chunks.append(chunk(0xcac4, 0, struct.pack('<I', tail_crc)))
    return struct.pack('<IHHHHIIII', 0xed26ff3a, 1, 0, 28, 12, block,
                       declared_blocks, len(chunks) if count is None else count,
                       header_crc) + b''.join(chunks)


class UnpackIntegrity(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.suite = tempfile.TemporaryDirectory()
        cls.exe = Path(cls.suite.name) / "image-tools"
        subprocess.run(["g++", "-std=c++17", "-Wall", "-Wextra", "-Werror",
                        "-O2", ROOT / "app/src/main/cpp/image_tools.cpp", "-lz",
                        "-o", cls.exe], check=True)

    @classmethod
    def tearDownClass(cls):
        cls.suite.cleanup()

    def invoke(self, image, ok, multi=False):
        with tempfile.TemporaryDirectory() as d:
            base = Path(d)
            output = base / ("extracted" if multi else "vendor.img")
            args = ["lpunpack", "-", output] if multi else ["lpunpack", "-p", "vendor_a", "--single", "-", output]
            p = subprocess.run([self.exe, *args], input=image, cwd=base,
                               capture_output=True, timeout=8)
            msg = f"exit={p.returncode}, stdout={p.stdout!r}, stderr={p.stderr!r}"
            if ok:
                self.assertEqual(p.returncode, 0, msg)
                self.assertEqual((output / "vendor_a.img" if multi else output).read_bytes(), b'v' * block)
                if multi:
                    self.assertEqual((output / "system_a.img").read_bytes(),
                                     b's' * block + bytes(block) + pattern)
            else:
                self.assertNotEqual(p.returncode, 0, msg)
                self.assertFalse(output.is_file() or output.is_dir() and any(output.iterdir()), msg)
                self.assertFalse(any(f.is_file() for f in base.rglob('*')), "visible partial file")

    def test_controls(self):
        for hc, tc in [(0, None), (CRC, None), (0, CRC), (CRC, CRC)]:
            for multi in (False, True):
                with self.subTest(header=hc, tail=tc, multi=multi):
                    self.invoke(sparse(header_crc=hc, tail_crc=tc), True, multi)

    def test_integrity_before_any_output(self):
        changed = bytearray(PREFIX)
        changed[11 * block + 47] ^= 0x31
        cases = {
            'header-only': sparse(changed, tail_crc=None),
            'last-crc-only': sparse(changed, header_crc=0),
            'wrong-final-crc-with-correct-header': sparse(tail_crc=CRC ^ 1),
            'missing-physical-crc-field': sparse()[:-3],
            'missing-declared-extended-chunk': sparse(count=5),
            'declared-expanded-size-too-long': sparse(declared_blocks=17),
            'declared-expanded-size-too-short': sparse(declared_blocks=15),
        }
        for label, blob in cases.items():
            for multi in (False, True):
                with self.subTest(corruption=label, multi=multi):
                    self.invoke(blob, False, multi)


if __name__ == "__main__":
    unittest.main()
