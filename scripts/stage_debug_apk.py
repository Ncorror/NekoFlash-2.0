"""Stage the single DEV APK using the version AGP wrote into the build."""
import argparse
import json
import os
import re
import shutil
from pathlib import Path


def stage(source, destination, env):
    metadata = json.loads((source / "output-metadata.json").read_text(encoding="utf-8"))
    engine = env.get("NEKOFLASH_ENGINE_PREVIEW") == "true"
    preview = env.get("NEKOFLASH_TERMINAL_PREVIEW") == "true"
    package = "ru.forum.adbfastboottool.dev" + (".engine" if engine else ".terminal" if preview else "")
    if metadata["applicationId"] != package or metadata["variantName"] != "debug":
        raise ValueError("Expected the NekoFlash DEV package")
    item, = metadata["elements"]
    name = item["versionName"]
    filename = item["outputFile"]
    if not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9._-]*-dev", name):
        raise ValueError("Unexpected DEV version")
    if Path(filename).name != filename or not filename.endswith(".apk"):
        raise ValueError("Invalid APK file name")
    number = (env.get("GITHUB_RUN_NUMBER") or env.get("NEKOFLASH_BUILD_NUMBER") or "").strip()
    if number:
        attempt = (env.get("GITHUB_RUN_ATTEMPT") or "1").strip()
        retry = "" if attempt == "1" else f"-r{attempt}"
        if not name.endswith(f".{number}{retry}-dev") or item["versionCode"] != 1_000_000 + int(number):
            raise ValueError("DEV version does not match this workflow run")
    destination.mkdir(parents=True, exist_ok=True)
    product = "NekoFlash-Engine" if engine else "NekoFlash-Terminal" if preview else "NekoFlash"
    target = destination / f"{product}-{name.removesuffix('-dev')}-debug.apk"
    shutil.copyfile(source / filename, target)
    print(f"DEV {name} (versionCode {item['versionCode']}) -> {target.name}")
    return target


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("source", type=Path)
    cli.add_argument("destination", type=Path)
    args = cli.parse_args()
    stage(args.source, args.destination, os.environ)
