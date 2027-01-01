# NekoFlash 2.0 — current status

**Updated:** 1 January 2027

## Signed release

- Release: [v6.0.0-beta1](https://github.com/Ncorror/NekoFlash-2.0/releases/tag/v6.0.0-beta1)
- versionCode: `239`
- applicationId: `ru.forum.adbfastboottool`
- Release commit: `ad73800ddca444dd72663fe3097001e81b2dd406`
- APK SHA-256: `c8d88de39e8096ef7dd55228a02cfad0e2468f70f49e72a8eb9b6126b1657ace`
- Signing certificate SHA-256: `3d9d8ec98ff5a0aa5e72a257f02babe19c0ff91f0af431955aa9afe8901cf5b2`
- [Signed release workflow](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53020386864) and [main CI #1049](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53020386813) passed. GitHub Releases includes the APK, checksum and both corresponding-source archives.

## Beta 1 field results

PRs #124–126 merged. Build #1046 shares the release application source. Offline checks passed 15/15 with optional TLS skipped. A 256 MiB USB Pull matched both SHA-256 checks. Observed progress was 8–10 MiB/s. The tester confirmed Fastboot flashing. A complete 5 GiB Pull, wireless resume and a real Sideload installation remain unconfirmed for this build.

## Development snapshot

Release CI passed 851 JVM tests and 47 installed tests on each of API 26 and 34. The public gallery uses eight English dark-theme captures from [Android 14 CI #1054](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53058057716). The CI package is separate from the signed APK. Device examples and transfer rates are specific to their test conditions.

[Post-release CI #1050](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53026758051) lost API 26 instrumentation during test 24 of 47. The emulator log shows SurfaceFlinger starting again. Missing screenshots were reported afterwards. The interruption alone does not establish an application failure. [CI #1052](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53052518545) passed on both platforms. [CI #1053](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53055260188) added the English dark gallery and passed all 48 installed tests on each platform.

## Maintenance

Keep main for source and gh-pages for the public site. The two terminal branches, stabilization and theme gallery had no commits outside main at f299833. [Archived reports and prototype material](https://github.com/Ncorror/NekoFlash-2.0/tree/f299833a70f75da2b29d2a27afe06b1899b011ed/docs) remain in Git. [Hardware evidence](HARDWARE_VALIDATION.md) is scoped to the builds named there.

### Repository review · 1 January 2027

[Cleanup bd57cd6](https://github.com/Ncorror/NekoFlash-2.0/commit/bd57cd68dddecfb29c36af4e37b0f964f220153b) left the application tree identical to the release. All four merged branches were removed. The [published site](https://ncorror.github.io/NekoFlash-2.0/) matched all 37 generated files, with Google verification retained separately. The [device ledger](HARDWARE_VALIDATION.md) distinguishes completed transfers from cancellations.

The main maintenance risk is concentration of UI, lifecycle and protocol logic. MainActivity (6,259 lines), DeviceViewModel (4,492), AdbProtocol (4,143) and FastbootProtocol (2,547) together account for 45% of the Kotlin lines in the main package directory. Preserve the existing regression checks when moving responsibilities out of these files. The optional Gradle preview identities remain available for isolated local builds. No branch-specific routing remains in CI.
