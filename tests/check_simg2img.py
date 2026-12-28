"""Standalone host fixtures. No phone, root or Android SDK required."""
from pathlib import Path
import struct
import subprocess
import tempfile
import zlib

root = Path(__file__).resolve().parents[1]
block = 4096
pattern = bytes.fromhex("ff 12 35 00")
raw = bytes(range(256)) * 16
expected = raw + pattern * (block * 20) + bytes(block)
crc = zlib.crc32(expected)


def chunk(kind, count, data=b''):
    return struct.pack('<HHII', kind, 0, count, len(data) + 16) + b'ext!' + data


def image(parts, blocks, checksum=0):
    return struct.pack('<I4H4I', 0xed26ff3a, 1, 0, 32, 16, block, blocks,
                       len(parts), checksum) + b'ext!' + b''.join(parts)


parts = [chunk(0xcac1, 1, raw), chunk(0xcac2, 80, pattern), chunk(0xcac3, 1),
         chunk(0xcac4, 0, struct.pack('<I', crc))]
valid = image(parts, 82, crc)
with tempfile.TemporaryDirectory() as directory:
    work = Path(directory)
    tool = work / 'simg2img'
    subprocess.run(['cc', '-O2', '-Wall', '-Wextra', '-Werror', root / 'app/src/main/cpp/simg2img.c',
                    '-lz', '-o', tool], check=True)
    src, dst = work / 'input file.img', work / 'output file.img'
    src.write_bytes(valid)
    subprocess.run([tool, src, dst], check=True, capture_output=True)
    assert dst.read_bytes() == expected and src.read_bytes() == valid
    dst.write_bytes(b'keep')
    for target in [src, dst]:
        assert subprocess.run([tool, src, target], capture_output=True).returncode
    assert dst.read_bytes() == b'keep' and src.read_bytes() == valid
    dst.unlink()
    for data in [valid[:-1], valid[:100], valid + b'x', image(parts, 83), image(parts, 81),
                 image(parts, 82, crc ^ 1), valid[:-1] + bytes([valid[-1] ^ 1]),
                 image([chunk(0x1234, 1)], 1), image([chunk(0xcac1, 1, b'bad')], 1),
                 image([chunk(0xcac3, 0xffffffff)], 0xffffffff)]:
        result = subprocess.run([tool, '-', dst], input=data, capture_output=True, timeout=5)
        assert result.returncode == 1 and not dst.exists(), result
    assert b'insufficient free space' in result.stderr
    with subprocess.Popen([tool, '-', dst], stdin=subprocess.PIPE, stderr=subprocess.PIPE) as child:
        child.stdin.write(valid[:100])
        child.stdin.flush()
        assert child.stderr.readline().startswith(b'RAW 0 ')
        child.terminate()
        assert child.wait(timeout=3) == 143
    assert not dst.exists() and not list(work.glob('.neko-raw-*'))
    print('PASS sparse expansion, extended headers, CRC, invalid input, collision, space and cancellation')
