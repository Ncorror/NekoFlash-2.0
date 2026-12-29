"""Regression: removing the name isn't enough when a reader still holds the partial image."""
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
# Include long, genuinely non-FILL runs: img2simg must allocate output blocks.
DATA = bytes(range(256)) * (2 * 1024 * 1024 // 256)


def check_encoder(exe, work, interrupt):
    destination = work / "qa.img"
    # This file must survive *all* failed attempts: ignore another user's data.
    previous = work / "previous.img"
    previous.write_bytes(b"untouched")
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
            assert not destination.exists() and not partial.exists()
            st = os.fstat(held.fileno())
            assert st.st_size == 0 and st.st_blocks == 0, (interrupt, st.st_size, st.st_blocks)
    assert previous.read_bytes() == b"untouched"


def main():
    with tempfile.TemporaryDirectory() as d:
        work = Path(d)
        exe = work / "images"
        subprocess.run(["g++", "-std=c++17", "-Wall", "-Wextra", "-Werror", "-O2",
                        ROOT / "app/src/main/cpp/image_tools.cpp", "-lz", "-o", exe], check=True)
        for interrupt in (False, True):
            check_encoder(exe, work, interrupt)
        print("PASS img2simg: failed and interrupted staging files release held blocks")


if __name__ == "__main__":
    main()
