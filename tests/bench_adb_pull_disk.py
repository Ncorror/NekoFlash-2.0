#!/usr/bin/env python3
"""Optional LOCAL GNU dd/pipe/file/fsync microbenchmark; no Android, ADB, USB, radio or device.
Run: python3 tests/bench_adb_pull_disk.py /path/on/test/filesystem --mib 64 --repeats 3
Each trial uses fresh output, actual fsync(s), byte-count validation and SHA-256. No speed guard.
"""
import argparse
import hashlib
import os
from pathlib import Path
import statistics
import subprocess
import tempfile
import time

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("directory", type=Path)
parser.add_argument("--mib", type=int, default=64)
parser.add_argument("--repeats", type=int, default=3)
args = parser.parse_args()
if args.mib <= 0 or args.repeats <= 0:
    parser.error("mib and repeats must be positive")
total = args.mib * 1024**2
modes = ("legacy", "wifi_no_cursor_control", "wifi_cursor_each_control", "wifi", "usb")
samples = {name: [] for name in modes}


def sha(path):
    digest = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024**2), b""):
            digest.update(chunk)
    return digest.hexdigest()


with tempfile.TemporaryDirectory(prefix="neko-pull-bench-", dir=args.directory) as work:
    src, dst, cursor, stage = (Path(work) / name for name in ("source", "out", "cursor", "cursor-new"))
    with src.open("wb") as f:
        block = bytes(range(256)) * 4096
        for _ in range(args.mib):
            f.write(block)
        f.flush()
        os.fsync(f.fileno())
    expected = sha(src)

    def commit(offset):
        with stage.open("xb") as f:
            f.write(offset.to_bytes(8, "big") + ((2**64 - 1) ^ offset).to_bytes(8, "big"))
            f.flush()
            os.fsync(f.fileno())
        stage.replace(cursor)

    def run(mode):
        pos = data_syncs = cursor_syncs = 0
        journaled = mode in ("usb", "wifi", "wifi_cursor_each_control")
        last_cursor = 0
        started = time.monotonic_ns()
        with dst.open("xb") as out:
            if journaled:
                commit(0)
                cursor_syncs += 1
            while pos < total:
                window = 4 * 1024**2 if mode == "usb" and pos else 256 * 1024
                length = min(total - pos, window - pos % window)
                cmd = ["dd", "if=" + str(src), "iflag=count_bytes,skip_bytes",
                       "skip=" + str(pos), "count=" + str(length), "status=none"]
                if mode != "legacy":
                    cmd.append("bs=65536")
                with subprocess.Popen(cmd, stdout=subprocess.PIPE) as proc:
                    received = 0
                    while data := proc.stdout.read(65536):
                        out.write(data)
                        received += len(data)
                    if proc.wait() != 0 or received != length:
                        raise ValueError("dd failed or supplied the wrong range length")
                out.flush()
                os.fsync(out.fileno())
                data_syncs += 1
                pos += length
                if journaled and (mode != "wifi" or last_cursor == 0 or pos == total or pos - last_cursor >= 15 * 256 * 1024):
                    commit(pos)
                    last_cursor = pos
                    cursor_syncs += 1
        if journaled:
            cursor.unlink()
        if sha(dst) != expected:
            raise ValueError("SHA-256 mismatch")
        elapsed = (time.monotonic_ns() - started) / 1e9
        dst.unlink()
        print(f"{mode}: {elapsed:.3f}s {args.mib/elapsed:.2f} MiB/s dataSync={data_syncs} cursorSync={cursor_syncs}", flush=True)
        return elapsed

    # Rotate first position; a complete five-round cycle covers every ordinal position.
    for i in range(args.repeats):
        offset = i % len(modes)
        for mode in modes[offset:] + modes[:offset]:
            samples[mode].append(run(mode))
    for mode, times in samples.items():
        median = statistics.median(times)
        print(f"median {mode}: {median:.3f}s {args.mib/median:.2f} MiB/s")
    print(f"verified {args.mib} MiB SHA-256: {expected}")
