"""Check standalone packaging, executed contracts and cold restoration."""
from pathlib import Path
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from zipfile import ZipFile


def restored():
    for _ in range(8):
        dump = subprocess.check_output(["adb", "exec-out", "uiautomator", "dump", "/dev/tty"])
        if b"ba7816bf8f01cfea" in dump and b"READ_COMPLETE" in dump:
            return
        time.sleep(1)
    raise AssertionError("Previous read receipt missing after force-stop")


def packaging():
    root = Path("candidate/build")
    reports = (root / "test-results/testDebugUnitTest").glob("TEST-*.xml")
    suites = [ET.parse(p).getroot() for p in reports]
    assert sum(int(s.get("tests")) for s in suites) >= 8
    for suite in suites:
        assert all(int(suite.get(k)) == 0 for k in ("skipped", "errors", "failures"))
    with ZipFile(root / "outputs/apk/debug/candidate-debug.apk") as apk:
        assert not any(p.startswith("lib/") for p in apk.namelist())
        dex = b"".join(apk.read(p) for p in apk.namelist() if p.endswith(".dex"))
        assert b"CandidateActivity;" in dex
        for legacy in (b"MainActivity;", b"DeviceViewModel;", b"DeviceSessionService;"):
            assert legacy not in dex, legacy


if __name__ == "__main__":
    restored() if "--restored" in sys.argv else packaging()
    print("Candidate checks passed")
