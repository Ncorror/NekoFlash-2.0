#!/usr/bin/env python3
"""Verify the staged release archives without extracting or publishing them."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tarfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
import build_terminal_tools as terminal


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def verify(path, expected):
    if not path.is_file() or not path.stat().st_size:
        raise ValueError(f"Missing/empty {path}")
    # tar readers may stop at the two zero blocks before verifying the gzip CRC.
    subprocess.run(["gzip", "-t", path], check=True)
    with tarfile.open(path, "r:gz") as archive:
        members = archive.getmembers()
        if len(set(m.name for m in members)) != len(members):
            raise ValueError(f"Duplicate archive entry in {path}")
        for member in members:
            if not member.isfile() or not member.size:
                raise ValueError(f"Invalid source archive entry {member.name}")
            if member.name not in expected:
                raise ValueError(f"Unexpected source archive entry: {member.name}")
            with archive.extractfile(member) as stream:
                actual = hashlib.file_digest(stream, "sha256").hexdigest()
            if actual != expected[member.name]:
                raise ValueError(f"Source mismatch: {path.name}: {member.name}")
        missing = expected.keys() - {m.name for m in members}
        if missing:
            raise ValueError(f"{path.name} missing {sorted(missing)}")
    print(f"PASS {path.name}: {len(members)} verified members, SHA256 {digest(path)}")


def main(dist):
    fs = {p: digest(ROOT / p) for p in ("scripts/build_filesystem_tools.py",
          "app/src/main/cpp/simg2img.c", "app/src/main/cpp/image_tools.cpp", "app/src/main/cpp/super_part.h",
          "app/src/main/cpp/image_rollback.h",
          "vendor/filesystems/manifest.json", "vendor/filesystems/README.md")}
    specs = json.loads((ROOT / "vendor/filesystems/manifest.json").read_text())["sources"]
    fs.update({"source-cache/" + name + ".tar": spec["tar_sha256"] for name, spec in specs.items()})
    verify(dist / "filesystem-tools-source.tar.gz", fs)
    sources = {str(p.relative_to(ROOT)): digest(p) for p in terminal.INPUTS}
    sources.update({"build/terminal-tools/downloads/" + n: spec[0] for n, spec in terminal.SOURCES.items()})
    for abi in terminal.TARGETS:
        for member, local in terminal.CONFIGS.items():
            sources[abi + "/" + member] = digest(terminal.OUT / abi / local)
    verify(dist / "terminal-tools-source.tar.gz", sources)


if __name__ == "__main__":
    main(Path(sys.argv[1]))
