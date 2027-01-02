# NekoFlash 2.0 — Swordfish archive

**Updated:** 2 January 2027

## Independent read pilot

Reference [beta2.10](https://github.com/Ncorror/NekoFlash-2.0/commit/941d3bf754a857725f5b19f0ed3a60bb342db2ff) · [CI](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53275003809) · APK SHA-256 `815ac6eecc212fdd2d1b685aec56e4dfc17a72d7114f79eb0a0faeccec6e66ab`.

Build with `./gradlew -PcandidateOnly :verifyPreviewModuleGraph :candidate:testDebugUnitTest :candidate:assembleDebug`.
The original app is excluded. Both APKs compile the same read adapters from shared/read/java.
Candidate owns a separate sandbox, journal and session. Its command box accepts only `:inventory` and
`:inventory refresh` against a fixture. The document picker hashes a real local stream once.
No USB, native payload, writes to targets, URI grant migration or automatic replay. Return to the
reference APK to roll back. Candidate history and file access stay isolated.

**Frozen at [Candidate 1](https://github.com/Ncorror/NekoFlash-2.0/commit/61374067717fed39086968353b36298ecd0d8c3c)** · [CI #11](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53306776584) passed 4/4 jobs. 978 JVM tests, API 26/34 installed tests including recreation and receipt restoration after force-stop. Candidate APK SHA-256 `58a9b214dd7777fc249e2844938570d93a900d6d606b303f16082b175d5a2285`.

The inventory fixture models a device. The hash test reads an APK resource. Manual Android document selection, physical rotation, real USB read qualification and
USBFS 16 KiB alignment remain separate. Kroka Edition stays frozen.

Development continues on `next` with independent history. Keep G1, G2, Stage 3.1 and this pilot as reference material. Do not merge this branch into main or next. Release and validation entries below are historical.

## Experimental development baseline

The independent experimental history starts at [7aa8328](https://github.com/Ncorror/NekoFlash-2.0/commit/7aa8328abd7716d1dba08257ad86f41caeacfed7), with the exact tree of [beta2 main 98934821](https://github.com/Ncorror/NekoFlash-2.0/tree/989348217a6c1b428e73920d3e02f9e78780ef32). See the [architecture and parity inventory](ARCHITECTURE.md). The first preview CI is push-only, isolated by application ID and excludes signing and publishing. [Experimental CI #1](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53173503628) at `3df20315b7d4f5e0a850b01e210d523167de6c4d` passed all four jobs: 863 JVM tests, 49 installed tests each on API 26 and 34, 8 filesystem checks, zero Lint findings. API 34's first attempt stopped during instrumentation without test output; its retry on the same APK passed. [Preview tester kit](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53173503628/artifacts/18417358720), APK SHA-256 `5f5cc216644a426aa40b2953f88e7ebf1e867bb26e3972a8caa4a74d99437273`. No physical run.

Pilot 1 extracted pure JVM inventory modeling, planning and a field-specific partition-size codec into `:engine`, retaining the existing transport lock and one session owner. Manual GUI refresh was the only inventory wire entry; `:inventory` displayed session-scoped cached evidence. The first run failed one new assertion because coroutine debug stacktrace recovery copied the exception wrapper. The assertion now checks its message and original exception provenance, with the original cancellation/receipt checks intact. [Experimental CI #3](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53190835224) at `8aed628f277ed116ae31563bc9b0369c7361d61d`: four jobs passed, 870 app + 10 engine JVM tests, 50 installed tests each on API 26 and 34, 8 filesystem checks, Lint zero. [Preview tester kit](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53190835224/artifacts/18423641358), APK SHA-256 `c5d5c6e8583f802a04bb19b4fa4132a67e5aaf2bad883c47b7daf112dfbd11a0`. The [active experimental branch ruleset](https://github.com/Ncorror/NekoFlash-2.0/rules/31053023) prohibits deletion and force pushes, with no bypass actors. No physical run.

Stage 2.2 passed [Experimental CI #7](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53207912963) at `afac0ef520b6f0e784b958dd3133474a06d421d3`: 897 JVM tests, 51 installed tests on each API, eight filesystem checks, zero Lint findings. [APK-only kit](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53207912963/artifacts/18429447544), APK SHA-256 `3bbfd0e2c1f9283cf0be640ade94ed32277d2cc0f77d9269b230673fe761edcb`. G1 is accepted programmatically; hardware and G2 are separate.

Stage 2.2.1 adapts file-selection feedback from [PR #128](https://github.com/Ncorror/NekoFlash-2.0/pull/128) without merging histories. Persistent UI-only diagnostics, bounded typed format evidence, explicit converter-mode and directory choices, and SAF cancellation/rejection distinctions remain separate from admission, device transport and full native validation. [Experimental CI #8](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53265353560) at `7f8f6063542524c316d50010ff3975ca0fbe63a5` passed four jobs: 906 JVM tests, 52 installed tests on each API, eight filesystem checks and zero Lint findings. [APK-only kit](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53265353560/artifacts/18452169001), APK SHA-256 `fd127d7c293f10fb0147d002a10e3da9f21c2f18c835aa35455c4b3e11e99ff8`. Programmatic acceptance confirmed; physical acceptance deferred to a combined campaign.

G2 candidate: service-owned inventory is the first vertical slice of a typed operation evidence ledger. Journal append/force precedes successful result publication; progress is non-durable; startup observes evidence and never replays work. Existing device admission and physical transport are retained; all actual device-write operations remain on their prior paths. Synthetic evidence tests are not write-operation qualification. See [architecture](ARCHITECTURE.md) and [combined physical checklist](HARDWARE_VALIDATION.md). Candidate CI is separate from the #8 control.


G2 [Experimental CI #9](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53270671893) at `6d67ff6c3efbad618b85540d3159cd3f105011e4`: all four jobs, 936 JVM tests, 53 installed tests on each API, eight filesystem checks, Lint zero. [APK-only kit](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53270671893/artifacts/18456045720), APK SHA-256 `0df8134d43c24f16d14cb2579aa67e4b2ca193f01432b71dd90e2f2f3d456307`. G2 accepted programmatically, hardware remains deferred. Stage 3.1 candidate adds bounded retained storage, historical lookup and actual local SAF hash with typed byte/digest receipt and optional comparison. No device write migration. New candidate CI and physical acceptance are distinct.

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
