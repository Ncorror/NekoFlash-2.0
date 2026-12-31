"""Regression: removing the name isn't enough when a reader still holds the partial image."""
import os
from pathlib import Path
import subprocess
import select
import time
import tempfile

from check_p1_qa_lpunpack import sparse, CRC

ROOT = Path(__file__).resolve().parents[1]
# Include long, genuinely non-FILL runs: img2simg must allocate output blocks.
DATA = bytes(range(256)) * (2 * 1024 * 1024 // 256)


def check_encoder(exe, work, interrupt):
    destination = work / "qa.img"
    # An earlier result under the exact requested name must not be truncated or replaced.
    destination.write_bytes(b"untouched")
    with subprocess.Popen([exe, "img2simg", "-", destination], stdin=subprocess.PIPE,
                          stdout=subprocess.DEVNULL, stderr=subprocess.PIPE) as p:
        p.stdin.write(DATA)
        p.stdin.flush()
        partial, = work.glob("qa.img.part-*")
        with partial.open("rb") as held:
            assert os.fstat(held.fileno()).st_blocks > 0
            if interrupt:
                p.terminate()
            else:
                p.stdin.write(b"!")
            p.stdin.close()
            assert p.wait(8) == (130 if interrupt else 1), p.stderr.read()
            assert destination.read_bytes() == b"untouched" and not partial.exists()
            st = os.fstat(held.fileno())
            assert st.st_size == 0 and st.st_blocks == 0, (interrupt, st.st_size, st.st_blocks)



def check_extract(exe, work):
    # The selected vendor is completely written before the remaining container CRC
    # is validated. Keep a second reader pinned through this exact rollback.
    data = sparse(tail_crc=CRC ^ 1)
    target = work / "vendor.img"
    target.write_bytes(b"old vendor")
    with subprocess.Popen([exe, "lpunpack", "-p", "vendor_a", "--single", "-", target],
                          stdin=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0) as p:
        p.stdin.write(data[:-4])
        deadline = time.monotonic() + 8
        while True:
            assert select.select([p.stderr], [], [], max(0, deadline - time.monotonic()))[0], "no extraction progress"
            line = p.stderr.readline()
            assert line, "extractor exited before writing the selected partition"
            if line.split() == [b"RAW", b"4096", b"4096"]:
                break
        partial, = work.glob("vendor.img.part-*")
        with partial.open("rb") as held:
            assert os.fstat(held.fileno()).st_size == 4096
            p.stdin.write(data[-4:])
            p.stdin.close()
            assert p.wait(8) == 1 and b"CRC32" in p.stderr.read()
            assert target.read_bytes() == b"old vendor" and not partial.exists()
            st = os.fstat(held.fileno())
            assert st.st_size == 0 and st.st_blocks == 0, (st.st_size, st.st_blocks)


def check_hard_link(exe, work):
    # A name may be hard-linked by another local reader. The original inode
    # must not be truncated through the staged name when publication fails.
    destination = work / "qa.img"
    destination.write_bytes(b"untouched")
    retained = work / "retained.img"
    with subprocess.Popen([exe, "img2simg", "-", destination], stdin=subprocess.PIPE,
                          stdout=subprocess.DEVNULL, stderr=subprocess.PIPE) as p:
        p.stdin.write(DATA)
        p.stdin.flush()
        partial, = work.glob("qa.img.part-*")
        os.link(partial, retained)
        before = retained.read_bytes()
        assert before and os.stat(retained).st_nlink == 2
        # The writer is blocked reading another input block. Request cancel.
        p.terminate()
        p.stdin.close()
        assert p.wait(8) == 130, p.stderr.read()
        assert destination.read_bytes() == b"untouched" and not partial.exists()
        assert retained.read_bytes().startswith(before) and os.stat(retained).st_nlink == 1
        retained.unlink()


def main():
    with tempfile.TemporaryDirectory() as d:
        work = Path(d)
        exe = work / "images"
        subprocess.run(["g++", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-O2",
                        ROOT / "app/src/main/cpp/image_tools.cpp", "-lz", "-o", exe], check=True)
        for interrupt in (False, True):
            check_encoder(exe, work, interrupt)
        check_extract(exe, work)
        check_hard_link(exe, work)
        print("PASS encoder and extractor rollback: no held blocks, previous destination preserved")


if __name__ == "__main__":
    main()
