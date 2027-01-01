#!/usr/bin/env python3
"""Verify the actual isolated preview and instrumentation APK identifiers."""
import hashlib
import os
from pathlib import Path
import struct
import subprocess
import sys
import xml.etree.ElementTree as ET
from zipfile import ZipFile

ANDROID = "{http://schemas.android.com/apk/res/android}"
EXPECTED = "ru.forum.adbfastboottool.dev.engine"
assert len(sys.argv) == 3, "Expected preview APK and instrumentation APK"
tool = Path(os.environ["ANDROID_HOME"]) / "cmdline-tools/latest/bin/apkanalyzer"

def manifest(path: str) -> ET.Element:
    return ET.fromstring(subprocess.check_output([str(tool), "manifest", "print", path], text=True))

app = manifest(sys.argv[1])
test = manifest(sys.argv[2])
assert app.get("package") == EXPECTED, f"Unexpected app package: {app.get('package')}"
assert test.get("package") == EXPECTED + ".test", f"Unexpected test package: {test.get('package')}"
instrumentation = test.findall("instrumentation")
assert len(instrumentation) == 1
assert instrumentation[0].get(ANDROID + "targetPackage") == EXPECTED
assert instrumentation[0].get(ANDROID + "name") == "ru.forum.adbfastboottool.NekoFlashAndroidTestRunner"
print("PASS: preview and instrumentation target the isolated Engine debug package")


# Verify the existing app CMake library remains present for every supported ABI.
# These are packaged binaries and class definitions; do not infer runtime RSS.
apk_path = Path(sys.argv[1])
abis = {'arm64-v8a': (2, 183), 'armeabi-v7a': (1, 40), 'x86': (1, 3), 'x86_64': (2, 62)}
with ZipFile(apk_path) as apk:
    for abi, (elf_class, machine) in abis.items():
        name = f'lib/{abi}/libnekoflash_usbfs.so'
        data = apk.read(name)
        assert data[:6] == b'\x7fELF' + bytes([elf_class, 1]), name
        assert struct.unpack_from('<HH', data, 16) == (3, machine), name
        print(f'Preview native transport: {abi} {len(data)} bytes sha256={hashlib.sha256(data).hexdigest()}')
    dex_files = [
        item for item in apk.infolist()
        if item.filename.startswith('classes') and item.filename.endswith('.dex')
    ]
    assert dex_files, 'Preview APK contains no DEX entries'
    class_defs = 0
    for dex in dex_files:
        with apk.open(dex) as stream:
            header = stream.read(112)
        assert len(header) == 112 and header[:4] == b'dex\n', dex.filename
        class_defs += struct.unpack_from('<I', header, 96)[0]
    print(f'Preview APK: {apk_path.stat().st_size} bytes, {len(dex_files)} DEX entries, '
          f'{class_defs} class definitions, {sum(item.file_size for item in dex_files)} raw DEX bytes')

for module in ('engine', 'device'):
    jars = list(Path(module, 'build', 'libs').glob('*.jar'))
    assert len(jars) == 1, (module, jars)
    jar = jars[0]
    with ZipFile(jar) as archive:
        classes = sum(name.endswith('.class') for name in archive.namelist())
    assert classes > 0, f'{module} JAR has no compiled classes'
    print(f'Preview {module} JAR: {jar.stat().st_size} bytes, {classes} class entries')
