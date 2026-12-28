"""Independent byte-level RAW, sparse, LP and full OTA fixtures for the NDK CLI."""
import bz2
import hashlib
import lzma
import os
from pathlib import Path
import struct
import subprocess
import tempfile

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


def payload(delta=False, mismatch=False):
    packed = bytearray()

    def op(kind, data, *destinations):
        msg = field(1, kind) + field(2, len(packed)) + field(3, len(data))
        if data:
            msg += field(8, sha(data))
        packed.extend(data)
        for start in destinations:
            msg += field(6, field(1, start) + field(2, 1))
        return field(8, msg)

    def partition(name, raw, ops):
        info = field(1, len(raw)) + field(2, sha(raw if not mismatch else b'wrong'))
        return field(13, field(1, name) + field(7, info) + ops)

    boot = pattern + bytes(block) + b'A'*block + b'B'*block
    operations = op(4 if delta else 0, pattern, 0) + op(8, lzma.compress(b'B'*block + b'A'*block), 3, 2) + op(6,b'',1)
    manifest = field(3,block) + partition(b'boot',boot,operations)
    manifest += partition(b'dtbo',pattern,op(1,bz2.compress(pattern),0))
    return struct.pack('>4sQQI', b'CrAU',2,len(manifest),4) + manifest + b'sign' + packed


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
