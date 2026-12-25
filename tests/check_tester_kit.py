#!/usr/bin/env python3
"""Regression: tester kit is APK-only with verified source SHA-256."""
import hashlib, json, subprocess, sys, tempfile
from pathlib import Path

root = Path(__file__).resolve().parents[1]
workflow = (root / ".github/workflows/build.yml").read_text()
assert "tests/check_tester_kit.py" in workflow
assert "docs/insiders/testbook.html" not in workflow
for old in ("docs/insiders/testbook.html", "tests/check_insiders_testbook.py", "scripts/repack_insiders_release.sh"):
    assert not (root / old).exists(), old
sys.path.insert(0, str(root / "scripts"))
from stage_debug_apk import stage

with tempfile.TemporaryDirectory() as td:
    source, output = Path(td), Path(td) / "staged"
    (source / "app-debug.apk").write_bytes(b"fixture")
    for number, attempt, version, code in [
        ("", "1", "6.0.0-beta1", 239),
        ("600", "1", "6.0.0-beta1.600", 1000600),
        ("601", "1", "6.0.0-beta1.601", 1000601),
        ("601", "2", "6.0.0-beta1.601-r2", 1000601),
    ]:
        data = {"applicationId": "ru.forum.adbfastboottool.dev", "variantName": "debug",
                "elements": [{"versionCode": code, "versionName": version + "-dev", "outputFile": "app-debug.apk"}]}
        (source / "output-metadata.json").write_text(json.dumps(data))
        target = stage(source, output, {"GITHUB_RUN_NUMBER": number, "GITHUB_RUN_ATTEMPT": attempt})
        assert target.name == f"NekoFlash-{version}-debug.apk" and target.read_bytes() == b"fixture"
    preview_env = {"NEKOFLASH_TERMINAL_PREVIEW": "true", "GITHUB_RUN_NUMBER": "601", "GITHUB_RUN_ATTEMPT": "2"}
    try:
        stage(source, output, preview_env)
    except ValueError:
        pass
    else:
        raise AssertionError("Terminal preview must not overwrite DEV")
    data["applicationId"] = "ru.forum.adbfastboottool.dev.terminal"
    (source / "output-metadata.json").write_text(json.dumps(data))
    assert stage(source, output, preview_env).name == "NekoFlash-Terminal-6.0.0-beta1.601-r2-debug.apk"
    engine_env = {"NEKOFLASH_ENGINE_PREVIEW": "true", "GITHUB_RUN_NUMBER": "601", "GITHUB_RUN_ATTEMPT": "2"}
    data["applicationId"] = "ru.forum.adbfastboottool.dev.engine"
    (source / "output-metadata.json").write_text(json.dumps(data))
    assert stage(source, output, engine_env).name == "NekoFlash-Engine-6.0.0-beta1.601-r2-debug.apk"
    for package, run in [("ru.forum.adbfastboottool.dev", "602"), ("ru.forum.adbfastboottool", "601")]:
        data["applicationId"] = package
        (source / "output-metadata.json").write_text(json.dumps(data))
        try:
            stage(source, output, {"GITHUB_RUN_NUMBER": run, "GITHUB_RUN_ATTEMPT": "2"})
        except ValueError:
            pass
        else:
            raise AssertionError("Wrong run or production package accepted")

with tempfile.TemporaryDirectory() as td:
    base = Path(td)
    source, kit = base / "source", base / "kit"
    source.mkdir()
    name = "NekoFlash-6.0.0-alpha11-debug.apk"
    content = b"synthetic CI provenance fixture"
    (source / name).write_bytes(content)
    (source / "checksums-sha256.txt").write_text(hashlib.sha256(content).hexdigest() + "  " + name + "\n")
    pack = ["python3", str(root / "scripts/package_tester_kit.py"), str(source), str(kit), "--commit", "a"*40, "--run", "123"]
    verify = ["python3", str(root / "scripts/verify_tester_kit.py"), str(kit), "--source-artifact", str(source), "--commit", "a"*40]
    subprocess.run(pack, check=True)
    subprocess.run(verify, check=True)
    (kit / "testbook.html").write_text("not allowed")
    assert subprocess.run(verify, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0
    (kit / "testbook.html").unlink()
    (kit / name).write_bytes(b"corrupt")
    assert subprocess.run(verify, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode != 0
print("PASS tester kit: APK only, SHA-256 verified, no HTML or corruption")
