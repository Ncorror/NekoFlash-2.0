"""Independent byte-level RAW, sparse, LP and full OTA fixtures for the NDK CLI."""
import bz2
import hashlib
import lzma
import os
import select
from pathlib import Path
import struct
import subprocess
import tempfile
import time
import zlib

root = Path(__file__).resolve().parents[1]
cpp = root / 'app/src/main/cpp'
sha = lambda x: hashlib.sha256(x).digest()
block = 4096
pattern = bytes(range(256)) * 16


def super_image():
    image = bytearray(block*16)
    geometry = bytearray(struct.pack('<II32sIII', 0x616c4467, 52, b'', 4096, 2, 4096))
    geometry[8:40] = sha(geometry)
    image[4096:4096+52] = geometry
    tables = [
        b''.join(struct.pack('<36sIIII', *row) for row in
                 [(b'system_a', 1, 0, 3, 0), (b'vendor_a', 1, 3, 1, 0)]),
        b''.join(struct.pack('<QIQI', 8, flag, start, 0) for flag, start in
                 [(0, 104), (1, 0), (0, 80), (0, 88)]),
        struct.pack('<36sIQ', b'default', 0, 0),
        struct.pack('<QIIQ36sI', 64, 4096, 0, len(image), b'super', 0)
    ]
    data = b''.join(tables)
    header = bytearray(struct.pack('<IHHI32sI32s', 0x414c5030, 10, 0, 128, b'', len(data), sha(data)))
    offset = 0
    for table, size in zip(tables, (52, 24, 48, 64)):
        header.extend(struct.pack('<III', offset, len(table)//size, size))
        offset += len(table)
    header[12:44] = sha(header)
    image[12288:12288+128+len(data)] = header+data
    image[10*block:11*block] = pattern
    image[11*block:12*block] = b'v'*block
    image[13*block:14*block] = b's'*block
    return bytes(image)


def varint(v):
    return bytes([v]) if v < 128 else bytes([128 | (v & 127)]) + varint(v >> 7)


def field(tag, v):
    if isinstance(v, int):
        return varint(tag*8) + varint(v)
    return varint(tag*8+2) + varint(len(v)) + v


def payload(delta=False, mismatch=False, bad_op=None, final_hash=True, op_hash=True):
    packed = bytearray()

    def op(kind, data, *destinations):
        msg = field(1, kind) + field(2, len(packed)) + field(3, len(data))
        if data and op_hash:
            msg += field(8, sha(b"incorrect" if kind == bad_op else data))
        packed.extend(data)
        for start in destinations:
            msg += field(6, field(1, start) + field(2, 1))
        return field(8, msg)

    def partition(name, raw, ops):
        info = field(1, len(raw))
        if final_hash:
            info += field(2, sha(raw if not mismatch else b'wrong'))
        return field(13, field(1, name) + field(7, info) + ops)

    boot = pattern + bytes(block) + b'A'*block + b'B'*block
    operations = op(4 if delta else 0, pattern, 0) + op(8, lzma.compress(b'B'*block + b'A'*block), 3, 2) + op(6,b'',1)
    manifest = field(3,block) + partition(b'boot',boot,operations)
    manifest += partition(b'dtbo',pattern,op(1,bz2.compress(pattern),0))
    return struct.pack('>4sQQI', b'CrAU',2,len(manifest),4) + manifest + b'sign' + packed


def check_sparse_super(exe, work, run, image):
    raw, fill, skip, crc = 0xcac1, 0xcac2, 0xcac3, 0xcac4

    def chunk(kind, blocks, data=b''):
        # Exercise extended file and chunk headers (including CRC chunks).
        return struct.pack('<HHIII', kind, 0, blocks, 16+len(data), 0xabcdef) + data

    def sparse(chunks, blocks=16, checksum=0, count=None):
        return struct.pack('<IHHHHIIIII', 0xed26ff3a, 1, 0, 32, 16, block, blocks,
                           len(chunks) if count is None else count, checksum, 0x1234) + b''.join(chunks)

    def checkpoint(data):
        return chunk(crc, 0, struct.pack('<I', zlib.crc32(data)))

    args = ('lpunpack','-p','vendor_a','--single','-')
    output = work/'extracted.img'

    def reject(data, message=None, directory=False):
        argv = ('lpunpack','-') if directory else args
        error = run(*argv,output,data=data,ok=False)
        assert not output.exists() and not list(work.glob('*.part-*')), error
        assert b'DONE' not in error and (message is None or message in error), error

    # Both original audit reproductions: valid LP metadata, one byte of vendor
    # changed from 'v' to 'w', integrity information calculated over the original.
    bad = bytearray(image)
    bad[11*block] += 1
    for chunks, checksum, reason in [
        ([chunk(raw,16,bad)], zlib.crc32(image), b'header CRC32 mismatch'),
        ([chunk(raw,16,bad),checkpoint(image)], 0, b'bad CRC32 chunk')]:
        data = sparse(chunks,checksum=checksum)
        reject(data, reason)
        reject(data, reason, directory=True)
        assert b'vendor_a' in run('lpunpack','--list','-',data=data)
        converter = subprocess.run([work/'simg2img','-',output], input=data, capture_output=True)
        assert converter.returncode == 1 and reason in converter.stderr and not output.exists()

    prefix = chunk(raw,11,image[:11*block])
    chunks = [prefix, chunk(fill,1,b'vvvv'), checkpoint(image[:12*block]), chunk(skip,1),
              chunk(fill,1,b'ssss'), chunk(skip,2), checkpoint(image)]
    good = sparse(chunks,checksum=zlib.crc32(image))
    run(*args,output,data=good)
    assert output.read_bytes() == b'v'*block
    # Existing output is not replaced, even on an otherwise successful extraction.
    output.write_bytes(b'keep')
    assert b'destination already exists' in run(*args,output,data=good,ok=False)
    assert output.read_bytes() == b'keep'
    output.unlink()
    assert subprocess.run([work/'simg2img','-',output], input=good, capture_output=True).returncode == 0
    assert output.read_bytes() == image
    output.unlink()

    for data in [
            good[:-1], good+b'!', good+sparse(chunks), sparse(chunks,count=8), sparse(chunks,count=6),
            sparse(chunks,blocks=15), sparse(chunks,blocks=17),
            sparse(chunks[:-1]+[chunk(0xabcd,0)]),
            sparse(chunks[:-1]+[chunk(fill,0,b'12')]),
            sparse(chunks[:3]+[chunk(raw,4,image[:4*block-1])]),
            sparse(chunks[:-1]+[chunk(crc,1,b'1234')],blocks=17),
            sparse([prefix,chunk(fill,1,b'vvvv'),checkpoint(image),chunk(skip,4)])]:
        reject(data)

    # A compact 4-TiB image with multi-GiB fill/skip runs needs neither a
    # full-size scratch file nor an expanded linear-time validation pass.
    giant = 1 << 29
    # CRC32 of fixture + (b'VIS!' * 2**39) + (four zero bytes * 2**39),
    # calculated independently by polynomial squaring. No 32-bit truncation.
    huge = sparse([*chunks,chunk(fill,giant,b'VIS!'),chunk(skip,giant)],
                  blocks=16+2*giant,checksum=0x91cb95df)
    run(*args,output,data=huge)
    assert output.read_bytes() == b'v'*block
    output.unlink()

    # Supply even the final valid CRC, but keep stdin open. No result can be
    # committed before EOF. SIGTERM while waiting must remove the staging path.
    for argv in [args, ('lpunpack','-p','vendor_a','-')]:
        with subprocess.Popen([exe,*argv,output],cwd=work,stdin=subprocess.PIPE,
                              stderr=subprocess.PIPE,bufsize=0) as proc:
            try:
                view = memoryview(good)
                while view:
                    view = view[proc.stdin.write(view):]
                emitted = b''
                deadline = time.monotonic()+8
                while b'RAW 4096 4096' not in emitted:
                    timeout = max(0,deadline-time.monotonic())
                    assert select.select([proc.stderr], [], [], timeout)[0], emitted
                    data = os.read(proc.stderr.fileno(),4096)
                    assert data, emitted
                    emitted += data
                assert not output.exists()
                proc.terminate()
                assert proc.wait(timeout=3) == 130
                assert not output.exists() and not list(work.glob('*.part-*'))
            finally:
                if proc.poll() is None: proc.kill()
    print('PASS LP full sparse CRC/length/chunk validation, metadata-only list, 4-TiB skips, cancellation and staging')


def main(work):
    exe = work / 'images'
    # Reproduce shared storage refusing to unlink a still-open scratch file.
    # Final outputs must still be staged on the destination filesystem.
    private = work / 'private cache'
    private.mkdir()
    wrap = work / 'unlink.cpp'
    wrap.write_text(r"""
#include <cerrno>
#include <sys/stat.h>
#include <unistd.h>
extern "C" int __real_unlink(const char*);
extern "C" int __wrap_unlink(const char* path) {
    struct stat target{}, current{};
    if (*path != '/' && !stat(path, &target)) {
        for (int fd = 3; fd < 64; ++fd) {
            if (!fstat(fd, &current) && current.st_dev == target.st_dev && current.st_ino == target.st_ino) {
                errno = EPERM;
                return -1;
            }
        }
    }
    return __real_unlink(path);
}
""")
    subprocess.run(['g++','-std=c++17','-O2','-Wall','-Wextra','-Werror',cpp/'image_tools.cpp',wrap,'-Wl,--wrap=unlink','-lz','-o',exe],check=True)
    subprocess.run(['cc','-O2',cpp/'simg2img.c','-lz','-o',work/'simg2img'],check=True)

    def run(*args, data=None, ok=True, scratch=private):
        p = subprocess.run([exe,*args],input=data,cwd=work,capture_output=True,timeout=12,
                           env=dict(os.environ, TMPDIR=str(scratch)))
        assert (p.returncode == 0 if ok else p.returncode == 1), (args,p.returncode,p.stderr)
        return p.stdout if ok else p.stderr

    image = super_image()
    check_sparse_super(exe,work,run,image)
    # Known-size input and a provider with unknown length have the same encoded
    # result, but only the former gets a percentage. Both count consumed RAW.
    size = 16 * 1024 * 1024
    sample = b'NEKO' * (size // 4)
    for label, args, expected_total in [('known', ['--size', str(size)], size), ('pipe', [], 0)]:
        path = work / (label + '.img')
        result = subprocess.run([exe, 'img2simg', *args, '-', path], input=sample, capture_output=True, check=True)
        assert f'RAW {size} {expected_total}\n'.encode() in result.stderr, result.stderr
        assert path.stat().st_size == 44
    assert (work / 'known.img').read_bytes() == (work / 'pipe.img').read_bytes()
    run('img2simg','-','sparse.img',data=image)
    subprocess.run([work/'simg2img',work/'sparse.img',work/'raw.img'],check=True,capture_output=True)
    assert (work/'raw.img').read_bytes() == image
    for name in ('super.img.0', 'SUPER.img.53', 'super.img.sparsechunk.1', 'super.img_sparsechunk.2'):
        fragment = work/name
        fragment.write_bytes((work/'sparse.img').read_bytes())
        assert b'complete super.img' in run('lpunpack',fragment,'partial',ok=False)
        failed = subprocess.run([work/'simg2img',fragment,work/'partial'],capture_output=True)
        assert failed.returncode == 1 and b'complete super.img' in failed.stderr
        assert not (work/'partial').exists()
    for n, data in enumerate((image,(work/'sparse.img').read_bytes())):
        assert b'PART 12288 system_a' in run('lpunpack','-l','-',data=data)
        run('lpunpack','-',str(n),data=data)
        assert (work/str(n)/'system_a.img').read_bytes() == b's'*block + bytes(block) + pattern
        assert (work/str(n)/'vendor_a.img').read_bytes() == b'v'*block
    run('lpunpack','-p','vendor_a','--single','raw.img','v.img')
    assert (work/'v.img').read_bytes() == b'v'*block
    assert b'checksum mismatch' in run('lpunpack','-','bad',data=image[:4104]+b'!'+image[4105:],ok=False)
    assert b'PART 16384 boot' in run('payload-dumper','--list','-',data=payload())
    run('payload-dumper','-','ota',data=payload())
    assert (work/'ota/boot.img').read_bytes() == pattern + bytes(block) + b'A'*block + b'B'*block
    assert (work/'ota/dtbo.img').read_bytes() == pattern
    run('payload-dumper','-p','boot','-','only',data=payload())
    assert list((work/'only').iterdir()) == [work/'only/boot.img']
    run('payload-dumper','-p','boot','--single','-','single.img',data=payload())
    assert (work/'single.img').read_bytes() == (work/'ota/boot.img').read_bytes()
    assert b'checksum mismatch' in run('payload-dumper','-','wrong',data=payload(mismatch=True),ok=False)
    assert not (work/'wrong').exists()
    for kind in (0, 1, 8):
        for final in (True, False):
            corrupt = payload(bad_op=kind, final_hash=final)
            assert b'checksum mismatch' in run('payload-dumper','-','conflict',data=corrupt,ok=False)
            assert not (work/'conflict').exists() and not list(work.glob('conflict.part-*'))
    for mode, data in [('ops', payload(final_hash=False)), ('final', payload(op_hash=False))]:
        run('payload-dumper','-',mode,data=data)
        assert (work/mode/'boot.img').read_bytes() == (work/'ota/boot.img').read_bytes()
    listing = subprocess.run([exe,'payload-dumper','--list','-'],input=payload(bad_op=0),
                             cwd=work,capture_output=True,check=True,timeout=12)
    assert b'Metadata only' in listing.stderr and b'PART 16384 boot' in listing.stdout
    print('PASS OTA independent operation and partition hashes, metadata scope and rollback')
    assert b'output write failed' in run('payload-dumper','-','missing',data=payload(),scratch=work/'absent',ok=False)
    assert not (work/'missing').exists()
    assert not list(private.iterdir())
    for data in (payload(delta=True),payload(mismatch=True),payload()[:-12],b'x'*32):
        run('payload-dumper','-','bad',data=data,ok=False)
        assert not (work/'bad').exists()
    run('img2simg','-','bad',data=b'xxx',ok=False)
    run('img2simg','-','v.img',data=image,ok=False)
    assert (work/'v.img').read_bytes() == b'v'*block
    assert not list(work.glob('*.part-*'))
    print('PASS RAW round trip, LP raw/sparse, non-linear extents, OTA XZ/BZ2/ZERO, private OTA scratch, hashes, selection, cleanup')


if __name__ == '__main__':
    with tempfile.TemporaryDirectory() as directory:
        main(Path(directory))
