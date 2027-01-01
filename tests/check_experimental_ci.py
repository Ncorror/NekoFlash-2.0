#!/usr/bin/env python3
"""Check that the experimental workflow preserves the baseline debug/test jobs.

The experimental workflow is intentionally push-only and never handles release
credentials. The existing main workflow remains the source of the test suite.
Regenerate the experimental projection after an intentional baseline change.
"""
from pathlib import Path
import argparse

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / ".github/workflows/build.yml"
EXPERIMENTAL = ROOT / ".github/workflows/experimental.yml"
BRANCH = "experimental/gldpsnfci11503"

def project(base: str) -> str:
    # Preserve the complete debug, installed-app and packaging jobs, removing
    # precisely the contiguous main-only signing block.
    jobs = base[base.index("\njobs:\n"):]
    start = jobs.index("      - name: Require and verify release signing key\n")
    finish = jobs.index("      - name: Show build errors if failed\n", start)
    removed = jobs[start:finish]
    guard = "if: ${{ github.event_name == 'workflow_dispatch' && inputs.sign_release && github.ref == 'refs/heads/main' }}"
    assert removed.count(guard) == 5, "Review baseline signing block before projecting"
    jobs = jobs[:start] + jobs[finish:]
    environment = (
        "    # Ordinary CI uses only public artifacts; manual signing needs approved release environment.\n"
        "    environment: ${{ github.event_name == 'workflow_dispatch' && inputs.sign_release && github.ref == 'refs/heads/main' && 'nekoflash-release' || 'nekoflash-ci' }}\n"
    )
    assert jobs.count(environment) == 1
    jobs = jobs.replace(environment, "")
    named_checkout = "        uses: actions/checkout@fbc6f3992d24b796d5a048ff273f7fcc4a7b6c09 # v5\n"
    unnamed_checkout = "      - uses: actions/checkout@fbc6f3992d24b796d5a048ff273f7fcc4a7b6c09 # v5\n"
    assert jobs.count(named_checkout) == 1 and jobs.count(unnamed_checkout) == 2
    jobs = jobs.replace(named_checkout, named_checkout + "        with:\n          persist-credentials: false\n")
    jobs = jobs.replace(unnamed_checkout, unnamed_checkout + "        with:\n          persist-credentials: false\n")
    gate = "          python3 tests/check_branch_cleanup.py\n"
    assert jobs.count(gate) == 1
    jobs = jobs.replace(gate, gate + "          python3 tests/check_experimental_ci.py\n")
    # The first extracted JVM module is mandatory in preview CI. Keep the
    # original app task and summary, add an independently checked engine suite.
    app_test = "        run: ./gradlew :app:testDebugUnitTest --no-daemon --stacktrace --console=plain\n"
    assert jobs.count(app_test) == 1
    jobs = jobs.replace(app_test, app_test.replace(":app:testDebugUnitTest", ":engine:test :app:testDebugUnitTest"))
    summary = "          print('JUnit summary:', dict(totals))\n"
    assert jobs.count(summary) == 1
    jobs = jobs.replace(summary, summary + """          engine_results = list(Path('engine/build/test-results/test').glob('TEST-*.xml'))
          assert engine_results, 'Engine JUnit reports missing'
          engine_totals = Counter()
          for report in engine_results:
              suite = ET.parse(report).getroot()
              engine_totals.update({key: int(suite.get(key, '0')) for key in ('tests', 'failures', 'errors', 'skipped')})
          assert engine_totals['tests'] > 0 and not any(engine_totals[k] for k in ('failures', 'errors', 'skipped')), engine_totals
          print('Engine JUnit summary:', dict(engine_totals))
""")
    for app_report, engine_report in (
        ("            app/build/test-results/testDebugUnitTest/*.xml\n", "            engine/build/test-results/test/*.xml\n"),
        ("            app/build/reports/tests/testDebugUnitTest/\n", "            engine/build/reports/tests/test/\n"),
        ("            app/build/test-results/testDebugUnitTest/\n", "            engine/build/test-results/test/\n"),
    ):
        assert jobs.count(app_report) == 1
        jobs = jobs.replace(app_report, app_report + engine_report)
    # New installed-app test is added, not substituted for an existing test.
    installed_count = "assert 'OK (49 tests)' in s and 'FAILURES' not in s"
    assert jobs.count(installed_count) == 1
    jobs = jobs.replace(installed_count, installed_count.replace("49 tests", "50 tests"))
    build_test_apk = "          ./gradlew :app:assembleDebugAndroidTest --no-daemon --console=plain\n"
    assert jobs.count(build_test_apk) == 1
    identity = """          python3 tests/check_experimental_apk_identity.py app/build/outputs/apk/debug/app-debug.apk app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
"""
    jobs = jobs.replace(build_test_apk, build_test_apk + identity)
    jobs = jobs.replace("            debug_build_log.txt \\\n            release_build_log.txt \\\n            apk-signature.txt\n", "            debug_build_log.txt\n")
    jobs = jobs.replace("            release_build_log.txt\n            apk-signature.txt\n", "")
    # Artifact names are run-scoped. Give the preview kit a separate visible name.
    jobs = jobs.replace("          name: NekoFlash-Tester-Kit\n", "          name: NekoFlash-Engine-Tester-Kit\n")
    header = f"""# Generated from build.yml by tests/check_experimental_ci.py --write
# Preview-only CI. No release credentials, tags, publishing or deployment.
name: Experimental Android CI

on:
  push:
    branches: [ "{BRANCH}" ]

concurrency:
  group: experimental-${{{{ github.workflow }}}}-${{{{ github.ref }}}}
  cancel-in-progress: true

permissions:
  contents: read

env:
  DEV_PACKAGE: ru.forum.adbfastboottool.dev.engine
  NEKOFLASH_ENGINE_PREVIEW: 'true'
"""
    result = header + jobs
    for forbidden in ("secrets.", "environment:", "contents: write", "pages: write",
                      "workflow_dispatch:", "pull_request:", "gh release create", "git push",
                      ":app:assembleRelease", "artifacts/release", "apk-signature.txt",
                      "release_build_log.txt"):
        assert forbidden not in result, f"Unsafe or irrelevant experimental workflow element: {forbidden}"
    assert result.count("persist-credentials: false") == 3
    return result

def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--write", action="store_true", help="Regenerate locally; review the resulting diff")
    args = parser.parse_args()
    expected = project(BASE.read_text(encoding="utf-8"))
    if args.write:
        EXPERIMENTAL.write_text(expected, encoding="utf-8")
    assert EXPERIMENTAL.read_text(encoding="utf-8") == expected, "Experimental CI drifted from baseline checks"
    # Architecture boundary guard supplements behavior tests. Reject unexpected
    # Android, USB, ADB or app-module imports/dependencies in this pure pilot.
    engine_sources = list((ROOT / "engine/src/main/kotlin").rglob("*.kt"))
    assert engine_sources, "Pure engine module is missing"
    engine_build = (ROOT / "engine/build.gradle").read_text(encoding="utf-8")
    assert "id('org.jetbrains.kotlin.jvm')" in engine_build
    assert "project(" not in engine_build and "com.android" not in engine_build
    import re
    for source in engine_sources:
        code = source.read_text(encoding="utf-8")
        assert not re.search(r"(?m)^\s*import\s+(?:android(?:x)?|java\.net|java\.io)\.", code), source
    print("PASS: experimental CI retains baseline test/debug jobs and has no release or deployment credentials")

if __name__ == "__main__":
    main()
