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
    # Retain the app suite and require both extracted JVM modules, plus the
    # actual declared/resolved dependency graph from Gradle (not string matching).
    app_test = "        run: ./gradlew :app:testDebugUnitTest --no-daemon --stacktrace --console=plain\n"
    assert jobs.count(app_test) == 1
    jobs = jobs.replace(app_test, app_test.replace(
        ":app:testDebugUnitTest", ":verifyPreviewModuleGraph :engine:test :device:test :app:testDebugUnitTest"))
    summary = "          print('JUnit summary:', dict(totals))\n"
    assert jobs.count(summary) == 1
    jobs = jobs.replace(summary, summary + """          assert totals['tests'] >= 929 and not any(totals[k] for k in ('failures', 'errors', 'skipped')), totals
          for module, minimum in (('engine', 30), ('device', 11)):
              module_results = list(Path(f'{module}/build/test-results/test').glob('TEST-*.xml'))
              assert module_results, f'{module} JUnit reports missing'
              module_totals = Counter()
              for report in module_results:
                  suite = ET.parse(report).getroot()
                  module_totals.update({key: int(suite.get(key, '0')) for key in ('tests', 'failures', 'errors', 'skipped')})
              assert module_totals['tests'] >= minimum and not any(module_totals[k] for k in ('failures', 'errors', 'skipped')), (module, module_totals)
              print(f'{module.capitalize()} JUnit summary:', dict(module_totals))
""")
    for app_report, module_report in (
        ("            app/build/test-results/testDebugUnitTest/*.xml\n", "test-results/test/*.xml"),
        ("            app/build/reports/tests/testDebugUnitTest/\n", "reports/tests/test/"),
        ("            app/build/test-results/testDebugUnitTest/\n", "test-results/test/"),
    ):
        assert jobs.count(app_report) == 1
        jobs = jobs.replace(app_report, app_report + "".join(
            f"            {module}/build/{module_report}\n" for module in ("engine", "device")))
    # The preview must exercise the complete baseline plus its installed tests.
    installed_count = "assert 'OK (49 tests)' in s and 'FAILURES' not in s"
    assert jobs.count(installed_count) == 1
    jobs = jobs.replace(installed_count, installed_count.replace("49 tests", "55 tests"))
    # Real target-process termination on both emulators, after the unchanged full suite.
    death_anchor = "            python3 tests/verify_android_filesystems.py --output android-mkfs-images\n"
    assert jobs.count(death_anchor) == 1
    jobs = jobs.replace(death_anchor, death_anchor + '            bash tests/stage31_process_death.sh "${{ env.DEV_PACKAGE }}"\n')
    evidence_paths = "android-mkfs-images android-source-ui android-interface-ui; do"
    assert jobs.count(evidence_paths) == 1
    jobs = jobs.replace(evidence_paths, "android-mkfs-images android-source-ui android-interface-ui android-stage31-death; do")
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
    anchor = "      - name: Kotlin JVM queue and diagnostic regression tests\n"
    assert jobs.count(anchor) == 1
    extra = """      - name: Build and verify independent candidate without app
        run: |
          ./gradlew -PcandidateOnly :verifyPreviewModuleGraph :candidate:testDebugUnitTest :candidate:assembleDebug :candidate:assembleDebugAndroidTest :candidate:lintDebug --no-daemon --console=plain
          python3 tests/check_candidate.py
          cd candidate/build/outputs/apk
          sha256sum debug/candidate-debug.apk androidTest/debug/candidate-debug-androidTest.apk > SHA256SUMS
      - name: Upload independent candidate
        uses: actions/upload-artifact@b7c566a772e6b6bfb58ed0dc250532a479d7789f # v6
        with:
          name: NekoFlash-Candidate-${{ github.sha }}
          path: candidate/build/outputs/apk/
          if-no-files-found: error
"""
    jobs = jobs.replace(anchor, extra + anchor)
    anchor = "      - name: Prepare emulator access and independent fsck tools\n"
    assert jobs.count(anchor) == 1
    extra = """      - uses: actions/download-artifact@37930b1c2abaa49bbe596cd826c3c89aef350131 # v7
        with:
          name: NekoFlash-Candidate-${{ github.sha }}
          path: emulator-candidate
"""
    jobs = jobs.replace(anchor, extra + anchor)
    anchor = "            bash tests/stage31_process_death.sh \"${{ env.DEV_PACKAGE }}\"\n"
    assert jobs.count(anchor) == 1
    extra = """            adb shell am force-stop "${{ env.DEV_PACKAGE }}"
            (cd emulator-candidate && sha256sum -c SHA256SUMS)
            adb install emulator-candidate/debug/candidate-debug.apk
            adb install emulator-candidate/androidTest/debug/candidate-debug-androidTest.apk
            adb shell am instrument -w ru.forum.adbfastboottool.dev.candidate.test/androidx.test.runner.AndroidJUnitRunner | tee candidate-test.txt
            grep -Fq 'OK (1 test)' candidate-test.txt
            adb shell am force-stop ru.forum.adbfastboottool.dev.candidate
            adb shell am start -W -n ru.forum.adbfastboottool.dev.candidate/ru.forum.adbfastboottool.candidate.CandidateActivity
            python3 tests/check_candidate.py --restored
"""
    jobs = jobs.replace(anchor, anchor + extra)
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
    # Supplemental source guard: actual Gradle projects, dependencies and
    # classpaths are verified by :verifyPreviewModuleGraph in the same CI job.
    import re
    for module in ("engine", "device"):
        sources = list((ROOT / module / "src/main").rglob("*.kt"))
        assert sources, f"{module} must have production Kotlin code, not an empty module"
        for source in sources:
            code = source.read_text(encoding="utf-8")
            assert not re.search(r"(?m)^\s*import\s+(?:android(?:x)?|java\.net|java\.io)\.", code), source
            if module == "engine":
                assert not re.search(r"\bru\.forum\.adbfastboottool\.device\.", code), source
            else:
                assert re.search(r"(?m)^package ru\.forum\.adbfastboottool\.device(?:\.[\w.]+)?\s*$", code), source
    print("PASS: experimental CI retains baseline test/debug jobs and has no release or deployment credentials")

if __name__ == "__main__":
    main()
