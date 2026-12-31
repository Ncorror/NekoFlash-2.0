"""Standalone host fixtures. No phone, root or Android SDK required."""
from pathlib import Path
import os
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
    # Model delayed last-close on shared storage without depending on df or timing:
    # hold a separate reader on the temporary inode while the native writer exits.
    # After an early cancel or validation failure, even this still-open inode
    # must no longer hold a multi-MiB partial allocation.
    filled = 4 * 1024 * 1024
    incomplete = image([chunk(0xcac2, filled // block, b'NEKO'), chunk(0xcac4, 0, bytes(4))], filled // block)
    for cancel in (True, False):
        with subprocess.Popen([tool, '-', dst], stdin=subprocess.PIPE, stderr=subprocess.PIPE) as child:
            child.stdin.write(incomplete[:-20])
            child.stdin.flush()
            marker = f'RAW {filled} {filled}\n'.encode()
            # Do not let a silent/no-progress regression hang the test indefinitely.
            import threading
            written = threading.Event()
            def drain():
                for line in child.stderr:
                    if line == marker:
                        written.set()
            drain_thread = threading.Thread(target=drain, daemon=True)
            drain_thread.start()
            try:
                assert written.wait(5), "decoder did not finish writing the fixture"
                with next(work.glob('.neko-raw-*')).open('rb') as held:
                    assert os.fstat(held.fileno()).st_size > 0
                    if cancel:
                        child.terminate()
                    else:
                        child.stdin.close()  # missing CRC chunk
                    assert child.wait(timeout=5) == (143 if cancel else 1)
                    assert os.fstat(held.fileno()).st_size == 0
                    assert os.fstat(held.fileno()).st_blocks == 0
                    assert not dst.exists() and not list(work.glob('.neko-raw-*'))
            finally:
                if child.poll() is None:
                    child.kill()
                drain_thread.join(timeout=5)
    # A too-short final chunk may leave only stdio-buffered bytes. Error exit
    # must not flush them *after* truncating and unlinking the failed output.
    tiny = struct.pack('<I4H4I', 0xed26ff3a, 1, 0, 28, 12, 4, 1, 2, 0)
    tiny += struct.pack('<HHIII', 0xcac2, 0, 1, 16, 42)
    with subprocess.Popen([tool, '-', dst], stdin=subprocess.PIPE, stderr=subprocess.PIPE) as child:
        child.stdin.write(tiny)
        child.stdin.flush()
        assert child.stderr.readline() == b'RAW 0 4\n'
        assert child.stderr.readline() == b'RAW 4 4\n'
        with next(work.glob('.neko-raw-*')).open('rb') as held:
            child.stdin.close()
            assert child.wait(timeout=5) == 1
            assert os.fstat(held.fileno()).st_size == 0 and not dst.exists()
    # Force the old Android O_EXCL fallback and deliver a queued signal at the
    # exact reserve/rename boundary. A completed rename wins; a failed one
    # removes both staging and our placeholder, never an old destination.
    wrap = work / 'publish.c'
    wrap.write_text(r"""
#include <errno.h>
#include <signal.h>
#include <stdlib.h>
long __wrap_syscall(long number, ...) { (void)number; errno = ENOSYS; return -1; }
int __real_rename(const char*, const char*);
int __wrap_rename(const char *src, const char *dst) {
    raise(SIGTERM);
    if (getenv("FAIL_PUBLISH")) { errno = EIO; return -1; }
    return __real_rename(src, dst);
}
""")
    fallback = work / 'fallback'
    subprocess.run(['cc', '-O2', '-Wall', '-Wextra', '-Werror', root / 'app/src/main/cpp/simg2img.c',
                    wrap, '-Wl,--wrap=syscall', '-Wl,--wrap=rename', '-lz', '-o', fallback], check=True)
    cancelled_at_commit = subprocess.run([fallback, '-', dst], input=valid, capture_output=True, timeout=5)
    assert cancelled_at_commit.returncode == 0 and dst.read_bytes() == expected, cancelled_at_commit
    dst.unlink()
    failed = subprocess.run([fallback, '-', dst], input=valid, capture_output=True, timeout=5,
                            env=dict(os.environ, FAIL_PUBLISH='1'))
    assert failed.returncode != 0 and not dst.exists() and not list(work.glob('.neko-raw-*'))
    dst.write_bytes(b'old')
    assert subprocess.run([fallback, '-', dst], input=valid, capture_output=True, timeout=5).returncode != 0
    assert dst.read_bytes() == b'old'
    print('PASS sparse expansion, extended headers, CRC, invalid input, collision, space and cancellation')
