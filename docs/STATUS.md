# NekoFlash 2.0 — current status

**Updated:** 1 January 2027

## Experimental development baseline

The independent experimental history starts at [7aa8328](https://github.com/Ncorror/NekoFlash-2.0/commit/7aa8328abd7716d1dba08257ad86f41caeacfed7), with the exact tree of [beta2 main 98934821](https://github.com/Ncorror/NekoFlash-2.0/tree/989348217a6c1b428e73920d3e02f9e78780ef32). See the [architecture and parity inventory](ARCHITECTURE.md). The first preview CI is push-only, isolated by application ID and excludes signing and publishing. [Experimental CI #1](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53173503628) at `3df20315b7d4f5e0a850b01e210d523167de6c4d` passed all four jobs: 863 JVM tests, 49 installed tests each on API 26 and 34, 8 filesystem checks, zero Lint findings. API 34's first attempt stopped during instrumentation without test output; its retry on the same APK passed. [Preview tester kit](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53173503628/artifacts/18417358720), APK SHA-256 `5f5cc216644a426aa40b2953f88e7ebf1e867bb26e3972a8caa4a74d99437273`. No physical run.

Pilot 1 extracts pure JVM inventory modeling, planning and a field-specific partition-size codec into `:engine`, retaining the existing transport lock and one session owner. Manual GUI refresh is the only inventory wire entry; `:inventory` displays existing session-scoped evidence only. Raw terminal commands remain separate. The original task, review, admission, USB transfer, signing and release behavior are not replaced. Local pilot verification: 10/10 independent engine tests, 13/13 terminal-routing tests, 3/3 queued publication tests, and 12/12 existing host-syntax tests on Kotlin 2.3.21/JVM 17; 960/960 independent differential cases preserved the baseline snapshot and typed query sequence. Existing REV27 checks, RU/EN and docs checks passed. Three scripted USB Robolectric regressions and one added installed-app test (50 expected per API) still need CI. Pilot acceptance requires its own CI, Lint, APK and artifact check, not the preceding green baseline. Branch deletion/force-push protection is a separate GitHub Settings verification; the branch listing reported `protected: false` before local pilot work. No physical tests were performed.

## Signed release

- Release: [v6.0.0-beta2](https://github.com/Ncorror/NekoFlash-2.0/releases/tag/v6.0.0-beta2)
- versionCode: `240`
- applicationId: `ru.forum.adbfastboottool`
- Release commit: `c72b929f704e553ad1b3fa4e0c2789e7f0996da5`
- APK SHA-256: `85e1c5816a6a6c262f7692535187b28428b68dba876d72f4cb94a1fbc2ef390f`
- Signing certificate SHA-256: `3d9d8ec98ff5a0aa5e72a257f02babe19c0ff91f0af431955aa9afe8901cf5b2`
- [Signed release workflow](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53162421482) and [main CI #1061](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53162421609) passed. GitHub Releases includes the APK, checksum and both corresponding-source archives.

## Beta 2 validation

[PR #127](https://github.com/Ncorror/NekoFlash-2.0/pull/127) unified Fastboot size parsing, bound erase and format to the confirmed target, moved startup journal recovery off the UI thread and verified OTA operation data independently from partition output. The ADB header codec, Fastboot option parser and journal recovery now have separate components.

CI #1061 passed 863 JVM tests and 49 installed tests on each emulator (API 26 and 34). No new physical-device run is recorded for beta2. The remaining architectural work is separate from this release.

The eight English dark-theme screenshots come from the API 34 run of [CI #1061](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53162421609). The evidence ZIP matched GitHub’s SHA-256 `9063b473749bdf464e880e0aeb7463d4deb986226ac400bfc5d6f8b279a9dbaf`. The terminal screenshot shows the test build identifier.

## Beta 1 field results

PRs #124–126 merged. Build #1046 shares the beta1 application source. Offline checks passed 15/15 with optional TLS skipped. A 256 MiB USB Pull matched both SHA-256 checks. Observed progress was 8–10 MiB/s. The tester confirmed Fastboot flashing. A complete 5 GiB Pull, wireless resume and a real Sideload installation remain unconfirmed for this build.

## Beta 1 CI and gallery history

Release CI passed 851 JVM tests and 47 installed tests on each of API 26 and 34. The previous gallery used eight English dark-theme captures from [Android 14 CI #1054](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53058057716). The CI package is separate from the signed APK. Device examples and transfer rates are specific to their test conditions.

[Post-release CI #1050](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53026758051) lost API 26 instrumentation during test 24 of 47. The emulator log shows SurfaceFlinger starting again. Missing screenshots were reported afterwards. The interruption alone does not establish an application failure. [CI #1052](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53052518545) passed on both platforms. [CI #1053](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53055260188) added the English dark gallery and passed all 48 installed tests on each platform.

## Beta 1 maintenance history

Keep main for source and gh-pages for the public site. The two terminal branches, stabilization and theme gallery had no commits outside main at f299833. [Archived reports and prototype material](https://github.com/Ncorror/NekoFlash-2.0/tree/f299833a70f75da2b29d2a27afe06b1899b011ed/docs) remain in Git. [Hardware evidence](HARDWARE_VALIDATION.md) is scoped to the builds named there.

### Repository review · 1 January 2027

[Cleanup bd57cd6](https://github.com/Ncorror/NekoFlash-2.0/commit/bd57cd68dddecfb29c36af4e37b0f964f220153b) left the application tree identical to the release. All four merged branches were removed. The [published site](https://ncorror.github.io/NekoFlash-2.0/) matched all 37 generated files, with Google verification retained separately. The [device ledger](HARDWARE_VALIDATION.md) distinguishes completed transfers from cancellations.

Before PR #127, the main maintenance risk was concentration of UI, lifecycle and protocol logic. MainActivity (6,259 lines), DeviceViewModel (4,492), AdbProtocol (4,143) and FastbootProtocol (2,547) together account for 45% of the Kotlin lines in the main package directory. Preserve the existing regression checks when moving responsibilities out of these files. The optional Gradle preview identities remain available for isolated local builds. No branch-specific routing remains in CI.
