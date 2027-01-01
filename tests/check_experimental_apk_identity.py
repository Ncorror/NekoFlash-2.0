#!/usr/bin/env python3
"""Verify the actual isolated preview and instrumentation APK identifiers."""
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET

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
