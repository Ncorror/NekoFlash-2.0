# NekoFlash 2.0 — current status

**Updated:** 31 December 2026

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

## Historical roadmap for 6.0.0

1. **Application polish and reliability (implemented, hardware checks pending).** Review Russian and English app messages, theme consistency, Flash and its queue, Sideload, Unlock, the terminal and device files. Address connection lifecycle, cancellation and recovery. Remove redundant UI code while preserving expert operations and raw device output.
2. **Pre-release preparation (source review complete, hardware checks pending).** Audit dependencies, resource use and security. Align the website, documentation, release notes and test scenarios with the candidate.
3. **Validation and Beta 1.** PR #123 is merged. Complete the remaining hardware checks and resolve regressions before preparing a public 6.0.0-beta1.
4. **Release.** Triage tester feedback, fix blockers, verify a release candidate and publish 6.0.0 when ready.

DEV signing stays unchanged. The earlier comparison baseline was [DEV 961](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50015092902) at `55bb8c0`. The 10 sp default was committed in `6e2f1f9` after that build.

### Stage 1 · 17 December 2026

- Wi-Fi keeps the form and service hint through rotation, never the PIN. Manual entry supersedes pending automatic pairing. An obsolete discovery callback cannot restore a lost endpoint.
- The file browser shares an in-flight LIST across rotation. It restores the selection and scroll anchor by name in the same folder and session. Uploads and downloads never restart automatically. Both connection changes are in `c1e40e2`.
- `d69286c` moved 106 interface and operation messages to RU/EN resources, including the offline ADB notice from DEV 961. On API 26–32 session messages and service notifications follow the app language. Device output stays verbatim.
- Quick Flash shows the image size and hides the slot picker for exact targets such as `boot_a` and `xbl_ab`. The previous choice returns for ordinary partition names. Queue controls have accessible labels with the target partition.
- Sideload shows readiness after ZIP selection. Starting still requires explicit confirmation. Unlock uses themed controls and keeps advanced options expanded through progress updates and rotation. Existing account and device checks still apply.
- Script confirmations explain data loss and bootloader changes in both languages. A repeated service cancellation wakes the transport once. Service loss during cleanup is still recorded. Failed service startup releases terminal script ownership.
- After process loss, an in-progress checkpoint produces a single interruption notice, even at 100% transfer. The app does not repeat the operation. Previous results stay in reports. A new process ignores saved cancellation, dismissal and dialog state from the previous session.
- Sideload checks Android read grants before restoring a ZIP. If access expired, the app requests another selection and leaves the file untouched. A valid grant alone cannot guarantee that the provider still has the file.
- The follow-up to `9288078` handles an unknown image length in Quick Flash and uses the same byte count formatting as workspace import. Partition and slot resolution are unchanged.
- Terminal controls allow longer labels and retain the expanded tools row when the screen is recreated for the same session and target. The closed terminal no longer updates an invisible preview. ANSI colors are reused across rows.
- 33 new RU/EN string pairs cover USB, Fastboot, Mi Unlock, Recovery, diagnostics and file selection. The operation center reads the leading severity marker. Conflicting `-s` selectors in a script stop that command before USB dispatch. Bootloader replies stay intact.

Stage 1 ends at `2749694`. Regression scenarios include restart after interruption, a stale ZIP grant, reopening terminal output and restoring its controls.

### Stage 2 · 17 December 2026

[Application and documentation](https://github.com/Ncorror/NekoFlash-2.0/commit/59a57ae0dad139e1cadad1029c6dd26adbb2034e) in [PR #123](https://github.com/Ncorror/NekoFlash-2.0/pull/123)

- Sharing a log grants access to a temporary filtered copy only. Added RU/EN coverage for serial mismatches, USB and Wi-Fi details and Mi identifiers. Full ZIP exports and raw logs stay intact. Terminal Copy all and selection mark clipboard contents sensitive.
- Log initialization snapshots the existing rows before attempting writes. A write failure can append a warning without invalidating the iteration. UI observers receive snapshots outside the writer lock. Terminal rendering avoids a duplicate bounded copy and sharing reuses the filter across lines.
- Updated both READMEs, privacy and security notes, the unreleased changelog, [device checks](HARDWARE_VALIDATION.md) and the English and Russian help and ADB guides. The [Pages workflow](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50604610843) deployed the website on 20 December. The signed download remains Alpha 15.
- Direct dependencies use fixed versions (12 runtime, 4 test). JitPack is restricted to the two wireless ADB modules. No library versions changed. The previous Wrapper JAR matched Gradle 8.4. The replacement and the distribution pin now both match [Gradle 8.13 checksums](https://gradle.org/release-checksums/). Build and release workflows check the Wrapper JAR before running Gradle. CI also prints the release runtime dependency graph and rejects unresolved entries.
- Static review found matching argument lists for 854 EN/RU strings. The 18 Pages templates reproduced the existing published HTML before edits. With the new text, 156 internal page and fragment links resolved, 29 JSON-LD blocks parsed and the sitemap covered all 18 pages.

### Stage 3 · 18 December 2026

The [hardware log](HARDWARE_VALIDATION.md#beta-1-validation-queue--pr-123) records the phone results and remaining checks.

- [DEV 962](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50159990533) passed 570 JVM tests. Lint found eleven typography issues. The fix preserves literal command-line flags and corrects three ellipses.
- [DEV 963](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50371627204) at `971dc2e` passed 572 JVM tests. The release dependency report confirmed all four Bouncy Castle modules at 1.87. Five Lint findings in two new JARs blocked that build before the emulator jobs. Review of BC [EST](https://github.com/bcgit/bc-java/blob/r1rv87/pkix/src/main/java/org/bouncycastle/est/jcajce/JcaJceUtils.java) and [BCJSSE](https://github.com/bcgit/bc-java/blob/r1rv87/tls/src/main/java/org/bouncycastle/jsse/BCX509ExtendedTrustManager.java) identified an unused EST helper and four abstract method declarations. [adb-kt 1.0.13](https://github.com/rhythmcache/adb-kt/blob/v1.0.13/lib/src/main/kotlin/io/github/rhythmcache/adb/pairing/PairingTlsSocket.kt) uses lightweight TLS. The existing Lint exceptions now match only the two reviewed Gradle cache paths, including their artifact hashes. Source checks flag direct EST and BCJSSE use. Wireless pairing and device authentication are unchanged.
- Terminal snapshots with a live prompt use a single detached array. Log sharing skips regex passes when required delimiters are absent. A local JDK 21 comparison with DEV 961 used two warmups and seven samples. Median thread allocations fell from 48.12 to 12.05 MB for 1,000 snapshots with 3,000 rows and a prompt, 88.61 to 30.99 MB for 150 plain-text conversions and 75.00 to 57.50 MB for one filtered 8,192-line export. These are cumulative allocations for the synthetic workloads. Phone memory and UI timings require separate measurements.
- The installed-app suite sends 3,200 rows each with the terminal closed and open, checks the most recent 3,000 and verifies all 8,192 lines of a filtered copy. The instrumentation log records heap samples, process PSS and available frame timings. See the 20 December snapshot below for the baseline used on hardware.
- [DEV 965](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50373920749) at `8cc7b5d` passed 572 JVM tests with clean Lint. Direct references in the compiled application and wireless adapter used lightweight TLS, with no direct calls to EST or BCJSSE. Both API 26 and 34 passed 31 of 32 tests, including the 10 sp default, a saved zoom across recreation, a single localized storage warning after two failures and the load test. The second cold launch in the restore test opened Welcome. The test now simulates Continue for each new session and retains the checkpoint and all result assertions. No change to production startup.

- [DEV 966](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50376252805) at `c00ed25` passed all 572 JVM tests, Lint and the cold-start checks on both APIs. API 26 passed 32/32. After a runner checkout retry, API 34 passed 31/32. A landscape keyboard left a 100 px window, the console body measured zero and an existing command reply was invisible. The follow-up uses the resized height to cover the USB bar temporarily and, if necessary, move the terminal header alongside input. The rotation test now checks the editor and rendered reply before dismissing the keyboard as well as after.

## Beta 1 P1 stabilization · 29 December 2026

The stabilization candidate is isolated on `fix/beta1-p1-stabilization`, created from Engine 1026 / `59bb1223f0677f91683a925ca1e0cf114700572d`. [Control draft #125](https://github.com/Ncorror/NekoFlash-2.0/pull/125), `feature/terminal-engine-v3`, `main`, public signing and the signed Alpha15 release stay unchanged. Do not merge or publish the candidate until CI and the hardware validation gate pass.

The 12 P1 audit fixes are implemented in this candidate; verification is scoped rather than implying all physical-device combinations passed:

- **FUN-01/02/03:** freeze exact erase targets (including slot A/B, all and explicit names) across confirmation. Fetch verifies strict partition-size hex and exact range/backup length before replacing the old backup. Flash validates and consumes one private, unlinked snapshot, including Native USBFS descriptor and both Java modes. Snapshot space is checked before mutation (one source or all unique queue sources plus the largest sparse packet); insufficient space fails without a flash. No source path is reopened after validation.
- **FUN-04/06:** prepare every unique queue image and check all CRC/size/space constraints before the first write. Keep completed packet receipts when interrupted; only unstarted rows are skipped, and unresolved in-flight changes are explicitly interrupted. Host plan preparation also precedes mutations.
- **FUN-07 / ARCH-01:** exact known-length ADB DATA before DONE; stage to a remote sibling and publish only after confirmed completion and rename. Legacy peers with a usable shell remain supported; unverifiable SYNC-only or incompatible rename peers fail closed, because SYNC SEND can truncate an existing path and has no atomic rename. Interrupted transfers may leave an explicitly identified staging file; no unsafe retry. Pull cancellation and local atomic publication use one commit gate and cancellation-aware final SHA, retaining a valid checkpoint and previous destination before commit.
- **ARCH-02/03:** UI teardown releases only UI-owned jobs; the service-owned ROM script survives loss of its Activity. Bridge callbacks remain owned until they actually exit, including a non-interruptible blocking callback; foreground cleanup cannot falsely declare USB idle. Explicit cancel and reconnect safety remain.
- **FUN-05:** lpunpack extraction validates the complete sparse container and declared header/intermediate/trailing CRCs, lengths, chunks and EOF before publishing selected partitions. Metadata-only listing stays explicit; fast logarithmic CRC for skips avoids materializing large holes. Errors, cancellation and provider read failures do not publish output; RAW/OTA selection remains supported.
- **REL-01/02:** pinned LibreSSL/libtls helper validates the Android trust anchors, chain, name and certificate dates for bundled wget. HTTP, direct HTTPS and DNS remain available; unsupported plaintext HTTP-proxy tunnelling for encrypted destinations fails closed, not as insecure success. The previous DNS/vfork corrections remain. The signed release workflow checks and attaches both exact corresponding-source archives; signing, versioning and release controls are unchanged. No release was published.

Verification in the isolated Dot development environment: individual host JVM suites, controlled loopback fake transports, independent baseline-vs-candidate checks, native sparse corruption and cancellation fixtures, four-ABI NDK API 26 image-tool linking, pinned terminal TLS positive and negative loopback tests and RU/EN/source/security/documentation gates. This is not a real phone result. GitHub Actions for the separate draft is the authoritative Android JVM/installed-app/Lint/APK gate. Hardware checks remain mandatory: USB/Wi-Fi ADB push/pull with SHA-256, disconnect/reconnect, shell/terminal/background/rotation, file provider edge cases, sparse extraction and cancellation, and read-only Fastboot. Never test erase or flash against an actual phone in this stage.

Next-stage audit queue (not claimed resolved by the P1 phase): FUN-08 (64-bit pull length), FUN-09 (Sideload maxdata), FUN-10 (Sideload idle versus disconnect), FUN-11 (shell idle timeout), FUN-12 (Wi-Fi hostname matching), FUN-13 (script sparse limit), FUN-14 (legacy PM result); ARCH-04 (stale disconnect generation), ARCH-05 (main-thread SAF metadata), ARCH-06 (cancellable preview), ARCH-07 (main-thread diagnostic I/O), ARCH-08 (descriptor cleanup on fsync failure); ARCH-09 (diagnostic session name collision, P3). Any incidental improvement is not accepted without its own regression scope.

## Beta 1 second stabilization stage · 29 December 2026

The existing [draft #126](https://github.com/Ncorror/NekoFlash-2.0/pull/126) continues on `fix/beta1-p1-stabilization` from Engine 1029 / `780f68636d089534829d21d686f3bca0014c8d70`. Control Engine 1026, draft #125, `feature/terminal-engine-v3` and `main` are not modified; the 1029 commit remains an ancestor for rollback/comparison. No merge or release publication in this stage.

Hardware report for 1029 (Android 14/API 34 ARM64 host, Poco X3 Pro vayu Android 12 target): 10/10 image-tool checks, corrupt CRC rejection, DNS/HTTP/HTTPS and rejection of self-signed TLS, local terminal/background/Ctrl+C, real USB and Wi-Fi Push/Pull 32 MiB with matching SHA-256, zero-length replacement, wireless idle/active shell/background/lock, and three cancelled pulls with connection still usable and no corrupt published output. Physical USB cable dropout is not classified as a software fault. The timing of keypress-to-cancel was not captured: the logs establish three operation durations and a real 30-second data wait followed by fallback, not the exact time from keypress. The initial failed pairing and isolated TLS EOF/changed port have no proven physical root cause in the supplied logs.

Second-stage implementations and automated regression scope (not a second physical-device result):

- **Ctrl+C / FUN-08/11/14:** wake the operation consumer only, preserve reader/connection, retire stale stream IDs, abort remote/local SHA and prevent post-cancel SYNC fallback; keep real timeouts and durable checkpoint publication/cancellation. Confirm LST2 64-bit size before checkpoint ranges; v1 STAT uses streaming/modulo validation only. User shell can remain silent between complete frames; control probes/partial frames retain deadlines. Every Package Manager install/create/write/commit step requires an unambiguous exit/success receipt even on legacy shell. Stage/byte/speed/ETA meter for terminal transfers updates the existing status line rather than adding repetitive logs or a cancel button.
- **FUN-12 / Wi-Fi:** cold identity creation is single-flight, pairing binds the actual dialled numeric address to full GUID/IPv6 scope, with categorized redacted failures; bounded transient connect retry before PIN exchange, no replay of invalid PIN. A selected known device can follow a refreshed port only for the same unambiguous service/address; no automatic login to unrelated devices or infinite retry. Real initial hardware failure and isolated transport EOF remain unproven, so the next run should capture the new safe diagnostic categories.
- **FUN-09/10/13:** negotiated maxdata caps individual ADB WRTE; ACK all fragments before coverage. Separate bounded open/ACK/Recovery idle/session limits; normal Recovery pauses are not detach. Preserve DONE/verdict evidence and cancellation. ROM script short `-S` already forwarded in 1029; long `--sparse-limit` now accepted, shared verified flash-plan/wire parity tested.
- **ARCH-04–09:** USB teardown is ownership/generation guarded before shutdown and state publication; picker metadata uses a single cancellable IO query, and sparse preview uses cancellable provider input; diagnostic and operation journal filesystem work goes through ordered IO with durable PREPARING/RUNNING before commands and foreground retained through final fsync. Both evidence descriptors close even on sync error; diagnostic sessions reserve distinct names atomically. These changes cover the audited paths, not a claim that every possible disk access in the app has moved off main.
- **Terminal:** use APK-bundled Bash for local command lines (system sh fallback/explicit sh and su preserved); recognize one quoted outer ADB script argument after host redirection parsing, with RU/EN help and examples. No terminal cancel button restored.

Independent QA baseline reproduced seven failures on the exact 1029 tree (including cold competing stores, silent shell, stalled DATA cancellation, 4KiB maxdata, live Recovery pause, fsync descriptor leak and literal brace expansion); candidate host scenarios pass. New installed-app Binder/provider cases raise the unchanged strict test-count gate from 40 to 42 per emulator. Retest on hardware: first cold pairing with recorded category, Wi-Fi reconnect port rotation, 256 MiB pull cancellation during DATA/SHA/publication and subsequent resume, >4 GiB pull with SHA-256, quiet one-shot shell, quoted ADB/local Bash, full P1 smoke regression, slow provider/file selection/diagnostic export. Verify Recovery and Fastboot only on a designated safe test setup; no actual destructive phone operations performed by this development stage.

## Beta 1 third stabilization stage · 30 December 2026

[Draft #126](https://github.com/Ncorror/NekoFlash-2.0/pull/126) continues on `fix/beta1-p1-stabilization` from Engine 1035 / `0d29982350285b75e8b71894f6db3cf2adb46e58`. The [1035 CI run](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52617071048) passed all four jobs, including 703 JVM tests, strict Android Lint and 42 installed tests each on API 26 and 34. This commit remains the comparison and rollback point. Control branch `feature/terminal-engine-v3`, draft #125, `main` and signed release are unchanged. No merge or release publication is authorized.

### Engine 1035 physical-device evidence

User and Reina report Android 14/API 34 arm64-v8a host with POCO X3 Pro M2102J20SG (vayu, Android 12) target. These results belong to **1035**, not a later APK:

- **Local terminal / USB ADB shell:** bundled Bash 5.2.37, brace expansion, loops, variables and sleep pass. Quoted ADB script with escaped variables works over USB; prior exit 127 does not reproduce. A 35-second silent command completes.
- **Wi-Fi:** first pairing succeeds quickly; after disabling wireless debugging, reconnect succeeds without a new code. Both phones locked: all WIFI_BG_1 through WIFI_BG_120, WIFI_BG_DONE and exit 0 received; WakeLock acquired and released, no recorded reconnect during that test. WIFI_SLEEP_OK (exit 0) after idle.
- **256 MiB pull / Ctrl+C:** three cancellations, approximately 0.15 s visible response on video, no earlier data-read timeout, connection remains usable. Checkpoints 42,467,328 / 49,020,928 / 60,817,408 bytes; final background transfer 268,435,456 bytes and independent SHA-256 match. Successful publication removes .part.
- **Interrupted Wi-Fi push:** disabling debugging during 256 MiB send produces failure, never false success. Status becomes disconnected; terminal remains responsive, shell works after reconnect, no incomplete final file or staging remnants in the inspected folder. The user-facing duplicate diagnostics remain a usability defect.
- **TLS / native images:** trusted example.com accepted; self-signed.badssl.com rejected with certificate verification failure and exit 1. check.sh 10/10 including lpunpack, simg2img, img2simg, integrity/round-trip and corrupt CRC rejection.
- **Tools converter:** both directions, generated name, Open folder, reverse byte comparison, corrupt CRC rejection with Russian error and no invalid output. 44-byte Sparse FILL (NEKO) expands to exactly 5,368,709,120 bytes, SHA-256 `4b960ad3237a101ed12359177df4f61e91f1d372d10893f39402b68bb4148caf`; converting back yields byte-identical 44-byte Sparse. Background conversion succeeds (BACKGROUND_OK); collision produces -1. Cancelling a repeated 5 GiB conversion preserves previous outputs, creates no incomplete final file and leaves the .nekoflash-import-* directory empty.
- **Remaining observations:** free-space readout temporarily shows 191.03 GiB after cancel despite filesystem reporting 194G and eventually returns to 193.8 GiB; RAW → Sparse progress describes processed input as written bytes; one Wi-Fi loss emits several internal and generic messages. The filesystem readings use different display units/rounding; the exact cause of the physical transient is not established by those readings alone.

### Stage 3 implementation and verification

- **Converter space and cleanup:** the importer now drains the native writer and progress reader and the registered provider-close work before sampling the output volume with StatFs on IO and publishing a terminal success, cancellation or failure. Returning from the result dialog and replay after recreation re-read the current folder. A stale asynchronous folder reading cannot overwrite the selected destination. Native rollback acts on the invocation's owned, unpublished inode only; no truncation of the earlier result, no artificial sleep to estimate available blocks. Native writers release allocated blocks even when a second descriptor holds the discarded inode; CRC and validation gates remain. Late cancellation is ordered with publication. Synthetic fixtures prove retained-file blocks and stale UI state on 1035, not the exact physical filesystem timing.
- **Progress:** RAW to Sparse now labels consumed input as Processed / Обработано; Sparse to RAW and the two extraction modes still report bytes written. RU/EN known totals retain percent, rate and ETA; unknown encoder input size shows only measured bytes and rate. The completed single-file result reports the actual output size (44 bytes in the 5 GiB FILL example), not bytes consumed.
- **Transport errors:** internal protocol evidence and exception causes go to diagnostics, while real command stdout/stderr and Fastboot device replies remain visible. Each admitted operation has its own causal receipt; an actual loss gets one localized outcome and reconnect guidance, with prior completed items/parts, unconfirmed publication or command, and skipped steps where applicable. Distinguish live-peer no-ACK/refusal/read deadline, unconfirmed USB write, deliberate Stop, physical detach and confirmed final receipt. No indiscriminate text/time deduplication, no automatic repeat of a potentially executed Fastboot command, no new terminal cancel button. Quick, Mass and script aggregate receipts without claiming script exit 0 proves a failed Fastboot command succeeded.
- **Independent regression:** the same four JVM scenarios on the exact 1035 code failed for the four expected assertions (both languages, stale result-dialog space, real TLS-loopback ADB Push/FGS with four duplicated errors). The first integrated candidate passed all four, preserving two identical real stderr messages and their binary spool. Native tests independently reproduced retained blocks during decoder/encoder/late sparse-super CRC rollback; fixed host fixtures preserve earlier destinations and release blocks. Additional fake USB/Fastboot, stream timeout, late EXIT and cancellation cases are automated; no new physical-device test implied. Full strict GitHub Actions remains the final integration gate.

## Beta 1 stabilization stage 4 · 30 December 2026

[Draft #126](https://github.com/Ncorror/NekoFlash-2.0/pull/126) continues from Engine 1039 / `e39ef6016079ecfcac60f3cb5812dd276cb5cd01`. [1039 CI](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52640271717) passed all four jobs: 738 JVM tests, 42 installed-app tests on each of API 26 and 34, independent filesystem checks and zero Lint findings. Its APK SHA-256 is `6e93d8d050c5d4f76d591bd6de2daef01d2b6fe2b6991e735dbd2b277f665edc`. Keep that commit available for rollback and comparison; no merge or release publication. The control branch, PR #125, main and public signing remain untouched.

### Engine 1039 physical-device evidence

User and Reina report the following, scoped to Engine 1039 only. The supplied diagnostic ZIP identifies the same build and records the physical Fastboot session (its USB snapshot reports Android 12/API 31 vayu host; earlier API 34 observations are not attributed to this archive); the ADB Pull throughput and 5 GiB Push result are tester observations, not a phase-timing profile in that archive.

- **All three stage 3 target fixes PASS:** RAW to Sparse says Обработано; Sparse to RAW says Записано. Cancelling a repeated 5 GiB conversion restored 193.96 GiB free, agreeing with df at its display precision. No partial result, empty temporary directory. Intentional Wi-Fi Push loss shows one Russian actionable message, no WRTE/SYNC internals; reconnect and ADB Shell work, no residual file in the examined destination.
- **ADB USB Push >4 GiB PASS:** 5,368,709,120 bytes, source and destination SHA-256 matched `4b960ad3237a101ed12359177df4f61e91f1d372d10893f39402b68bb4148caf`.
- **ADB USB Pull >4 GiB NOT yet passed:** same 5 GiB source, 67.8 MiB received, displayed 2.7 MiB/s and ETA 30:58 at 32 s; Ctrl+C worked. The displayed rate is a snapshot, not an end-to-end average. No full-size reverse transfer or final SHA was observed. Do not equate this with the native Fastboot DATA rate or claim the bottleneck is proven by the log.
- **Physical Fastboot PASS for command receipts:** POCO X3 Pro M2102J20SG (vayu), unlocked bootloader, legacy A-only, is-userspace=no, max-download-size=805306368. Two separate 128 MiB recovery.img writes at 23:43:19–22 and 23:43:28–31 both returned final OKAY. Native USBFS 2×256 KiB payload rates 42.33 and 42.30 MiB/s (previous label MB/s); native DATA elapsed 3019 and 3022 ms. Separate flash-command round trips were 311100 and 328515 µs (device command/response latency, not DATA). This is not ADB Pull throughput. reboot-recovery returned OKAY at 23:43:58 (3736 µs round trip); boot into Recovery not independently confirmed.
- **New observations:** a generic 0A9D:FF40 interface class/subclass/protocol 255/255/0 was prematurely presented as Fastboot at 23:39:06; read-only getvar:product sent once, three empty reads and no valid Fastboot response. The extra interrupt IN endpoint is not proof of another particular protocol. At 23:41:33 canonical 18D1:D00D Fastboot handshake confirmed vayu. The later reboot was followed by the cable-loss message despite OKAY. Screenshots show stale active flash button without a device, duplicate file/target/slot text and irrelevant A-only slot selector, generic operation titles, technical pipeline and stale ETA in user progress, and mismatched reboot icons.

### Stage 4 implementation and regression scope

- **ADB Pull:** the 1039 checkpoint path opened a shell, ran toybox dd, waited for EXIT/CLSE and synchronized the local file for each 256 KiB range (20,480 for 5 GiB). Over USB the candidate uses an initial small checkpoint and subsequent bounded windows up to 4 MiB (1,281 helpers for 5 GiB); Wi-Fi retains 256 KiB range cadence because a controlled TLS loopback profile with Nagle enabled regressed with longer ranges. Both use an explicit 64 KiB remote block, bounded write buffering and direct consumption of payload segments. Android USB IN requests may use 64 KiB on API 28+, with the documented 16 KiB bound on API 26/27. No change to Push, USB OUT or negotiated ADB acknowledgement semantics; one transport reader. The atomic committed-offset cursor is advanced only after the exact range, EXIT and data fsync; older 256 KiB checkpoints can be recovered, incomplete new windows roll back to verified offset, final source STAT and SHA still gate publication. On Wi-Fi keep per-range data fsync but batch cursor sync every 15 completed 256 KiB ranges (3.75 MiB); save exact last accepted range on orderly stop, a process kill may replay at most that window but cannot claim an unconfirmed tail. One per-file diagnostic profile includes remote/local hash, setup, reads, queue age, ACK, output calls, data/cursor fsync and elapsed timings; overlapping stage timers cannot be added as independent wall time. Physical per-stage bottleneck and after-speed remain to be measured. Controlled 16 MiB three-run medians (same virtual peer, 64 KiB frames, 3 ms/helper setup, actual digest/I/O): simulated USB API34 0.336 → 0.148 s (47.58 → 108.14 MiB/s, 64 → 5 helpers, 1350 → 523 IN payload calls); TLS peer with Nagle 10.131 → 9.385 s (1.58 → 1.70 MiB/s), TCP_NODELAY 0.479 → 0.516 s (33.38 → 31.01 MiB/s, overlapping samples). Reject 4 MiB Wi-Fi variant (Nagle median 11.767 s). Local GNU dd/ext4 disk-only 64 MiB five balanced runs, all 25 hashes correct: old 0.880 s, Wi-Fi grouped cursor 0.713 s, USB 0.182 s; metadata per-range cursor was 1.359 s. Storage variance prevents a universal speed claim; see `tests/bench_adb_pull_disk.py`. These are software fixtures, not cable or radio measurements.
- **USB and Fastboot:** vendor-specific generic USB functions are unverified unless explicitly probed for the selected exact attachment/interface; canonical and Android-subclass descriptors still auto-connect, valid Fastboot FAIL is not a malformed handshake. No VID blacklist. Expected detach is scoped to a confirmed final reboot OKAY on the original protocol, consumed once and expires in 10 s; a subsequent command invalidates it. A superseding USB attach still drains the old protocol's receipt and actual in-flight Java/native I/O. Real detach, FAIL and unconfirmed responses retain error semantics. No automatic replay.
- **Flash forms and reboot:** selected filenames in fields, size/format underneath, replacement/verification on IO, offline file selection retained. Enable writes only with live ready transport, validated inputs and no busy operation, and bind confirmations and service admission to exact protocol/source/resolved targets. Positive legacy A-only evidence or slot count and contradictory A/B evidence are evaluated; Virtual A/B/unknown retain slot choice. Reboot menu stays a common list with four themed 24 dp vector icons. Dialog cannot retarget another attached peer or survive Activity teardown. Only pending SAF metadata reads may resume after recreation, never the confirmation or write operation. Queue persistence uses the single ordered IO writer; a pending or failed durable save blocks execution rather than doing fsync on the UI thread. Same-process VM replacement re-acknowledges the unsaved immutable form on the shared FIFO; process death restores only last durable edits and never replays operations.
- **Operation center and notifications:** typed transfer bytes, IEC sizes/rates, localized stage changes and only meaningful ETA while transferring. Partition write waits for a separate OKAY; the final receipt distinguishes actual image size and cumulative DATA bytes/time, concrete partition/filename and accepted reboot command (not verified boot). Technical native pipeline, buffer and wire details remain in diagnostics. Notification phase changes bypass the ordinary rate-sample debounce; declined/partially completed attempts do not become success. Operation-owned warnings remain distinct from final duplicate outcomes and stale prior-operation messages.

### Engine 1041 CI evidence

[CI 1041](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52842965433) built the APK and passed 807/807 JVM tests (zero failures, errors or skips), strict Lint (zero issues) and all build-job guards. The installed-app suite reported OK (43 tests) on both API 26 and 34, including the new ADB Pull cursor regression. Both emulator jobs stopped at the stale exact-count assertion expecting 42; their independent filesystem verifier and final tester-kit packaging therefore had not run. Update the guard to the new exact count of 43 without weakening it, and rerun every CI job.

### Remaining hardware gate

Retest the specific changed ADB Pull path on USB and Wi-Fi with cancellation/resume and independent SHA-256 including a full 5 GiB USB Pull. Record comparable throughput and diagnostic measurements, excluding initial/final hashing and distinguishing total elapsed. Recheck generic/real USB recognition, accepted reboot versus actual loss or FAIL, and confirm actual Recovery boot separately. Validate A-only and A/B/Virtual A/B UI, offline/connected button states, long filenames and rotation, RU/EN and light/dark progress, notifications and menu on target hardware. Physical destructive operations require separate authorization; no new destructive tests executed during development. Previous faulty cable detach is hardware evidence, not an established application defect. Earlier untested hardware combinations remain open.

## Beta 1 stabilization stage 5 · 31 December 2026

[Engine 1042](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52869094913), HEAD `31112251fff1d1457b5525aaf6b016ad3cba40f4`, completed all four CI jobs: 807 JVM tests, 43 installed-app tests on each API 26 and 34, eight independent filesystem round-trips and zero Lint findings. Its APK SHA-256 is `9ee155db0b4678ad3ff1acc5c0f5895a2e6f5e7f1d4d20eb9210d3081c0c2cde`. Preserve this commit as the rollback boundary. Continue only [Draft #126](https://github.com/Ncorror/NekoFlash-2.0/pull/126); main, control branch and #125 remain unchanged.

### Hardware observations in 1042

The tester's video shows the Mass Flash mapping editor does not summon the keyboard for unknown image names, the queue/Plan/actions compete for available height (especially landscape), Quick retains a previously selected image with no clear control, source choice adds an unnecessary intermediate panel, and Sideload accepts a debug APK as a selected ZIP candidate. The second phone is not presently available: only offline UI/selection findings are confirmed; the Stage 4 full USB Pull / Recovery boot / transport performance gate remains open.

### Stage 5 acceptance

All source-input entry points should go directly to Android SAF; local workspace remains available for output, reports, diagnostics and the terminal. The temporary form must survive backgrounding, configuration change and returning from SAF, never silently reappear on a new independent task or from legacy 1042 metadata. Success may clear exactly the used selection; error, cancellation and pending/unverified recovery verdict must preserve the retry source. Never erase the input file, replay an operation or retarget a reviewed source to a different USB session. Mass one/multiple mapping, duplicate consent and clear-all must retain ordering and existing slot-aware admission. Sideload validates a non-APK structurally valid update ZIP, including supported legacy and modern layouts, on IO and rechecks the exact stream before sending; Recovery retains final signature and compatibility authority. Native tool and source-guard CI remain mandatory.

### Implementation and regression evidence

- Quick, single/multiple Mass, Sideload, one-shot direct flash and temporary boot now enter system SAF without an intermediate source menu; conversion mode inputs use SAF including the local split-super folder fallback. Workspace import/output remains independent. Source labels preserve spaces and neutralize control characters; import filenames retain their separate path-safety policy.
- Single and multiple Mass selections use the same mapping including live/preset targets, manual entry, exact filename suggestions, duplicate confirmation and editing; ordered source identity is preserved. The editable controls exist before dialog installation (IME attach), with explicit adjustResize; long labels and scrolling are supported. Queue header actions and clear-all confirmation remain reachable in narrow/landscape layouts.
- Shared 48dp clear controls reset data/preview and invalidate outstanding requests; Android's callback slots are drained before reuse. Selecting a replacement fences even the previous ready action until result/Back. Sideload rejects unrelated ZIP, malformed/empty/encrypted ZIP and disguised APK, accepts the legacy updater and payload/properties layouts, validates ZIP64 structure on IO and checks the same descriptor before ADB OPEN. Transfer completion is not an installation verdict.
- Form metadata is task-owner scoped, same-task restore rechecks sources and handles the mandatory Welcome step; independent launch discards only temporary UI state, even while an unrelated service continues. Exact verified Quick/Mass success clears consumed sources only; no automatic replay or deletion of inputs. Failure/cancellation retain retry choices, unless the user independently begins a new task. A process kill in the narrow gap between confirmed write and UI-journal cleanup can leave a source label in a recovered same task; it never replays the operation.
- Independent #1042 baseline: four independently reproduced RED contracts (three direct SAF entry points and independent task reset after explicitly completing Welcome); background and rotation retained choices. Local full first run 850 tests; 844 passed, four host-only missing fsck tools, two test-fixture failures (asynchronous dialog click and new task not past Welcome); both corrected and passed targeted follow-up. API26 converter fixture verifies the merged signature permission before granting it only in Robolectric. Lint false positive on the string argument resolved with explicit typed label, and clear contentDescription explicit; zero Lint findings in focused run. Full CI will require 47 installed tests and 86 screenshots on both API 26 and 34, including real DocumentsUI and IME. The script's native host checks passed 16/16 with 1042 bundled Bash/BusyBox/helper and source-built converters including loopback TLS accepted/rejected; not an Android device result.

[CI 1043](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52935181164): the build job passed all 851 JVM tests (zero failures/errors/skips), strict Lint (zero issues), and native/source guards. Both installed-app runs executed all 47 tests, but API 34 failed two and API 26 failed three, so the final tester package was not released. Logcat confirms the converter fixture launched a new Main without the mandatory Welcome approval after finishing the previous task; explicitly complete the gate before asserting that the new Main is empty. The actual 320px Russian large-font screenshot revealed an unwanted wrap in the Tools tab; allocate extra width to the longer translated label without shrinking the user's text. On API 26 the mapping test did not observe a real keyboard through dialog decor insets; request IME after a genuine click in an enabled editor and verify keyboard visibility with actual platform input-method state as an independent fallback, while retaining focus, real typing, scrolling, and screenshot assertions. The full exact-count/86-image and filesystem gates remain mandatory.

[CI 1044](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52940554492): build passed; the earlier fresh-task converter and Tools label assertions now passed, as did the Android 8 real IME test. The next landscape assertion identified the two Mass picker buttons clipped by the fixed footer (API 26/34 screenshots: 30/32 of 48 pixels visible). Put the picker row first in the scrollable landscape header, keeping Plan/Clear with the queue heading. API 34's mapping test typed into the first actual editor but not the last; the log records a window hide during the IME transition. Wait for an unobscured, stable screen rectangle after scrolling, then perform a real tap and require that the last editor is the focused, served input before typing; retain both text and real IME assertions. Disable extract/fullscreen editing in the mapping dialog to retain the scrollable form. No gates removed; full CI must be repeated.

[CI 1045](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52945751859): build and API 34 passed (47/47 installed tests, 86 actual screenshots, all four filesystem fsck checks). API 26 passed the landscape geometry test, but its instrumented runner terminated during the mapping test before returning any result for it. Verified logcat shows a fatal `UiAutomationConnection$1.run` EPIPE in the shell process while dumping input-method state: the test had short-circuited the response via `useLines { any ... }` and closed the pipe before the platform writer finished. Read the full finite dumpsys stream before matching; all real click/focus/IME/typing/scroll assertions and strict gates are preserved. Repeat full CI.

Hardware tests still required: offline selection/mapping/IME/cancellation, clear/re-pick/recreation/new launch and RU/EN theme/font/orientation; Sideload valid/invalid packages without sending; targeted Stage 4 hardware transport checks when the second phone is available. The standalone `scripts/nf-stage5-offline.sh` prepares safe synthetic fixtures and native self-tests, never flashes, erases or needs a second phone.

## Development snapshot

### DEV 968 and main · 20 December 2026

[PR #123](https://github.com/Ncorror/NekoFlash-2.0/pull/123) merged as [ded05ff](https://github.com/Ncorror/NekoFlash-2.0/commit/ded05ff9e49046b34814b2e7f331c9cfa37c08d2). Its source tree matches [661a0f6](https://github.com/Ncorror/NekoFlash-2.0/commit/661a0f6b3cec5e60b69b8ded86f0755dd5a31024), the [DEV 968](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50466733591) phone baseline. The build passed all 574 JVM tests and 32 installed tests on each of API 26 and 34. Android Lint reported no issues. [Main CI 969](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50604610891) verified the merge independently.

The [device record](HARDWARE_VALIDATION.md#beta-1-validation-queue--pr-123) covers local and ADB shells, cancellation, wireless transfer and intentional disconnection. The tester confirmed USB transfer and background operation separately. The public signed build remains Alpha 15.

### Inline terminal v2 · 21 December 2026 · prototype

The [terminal experiment](TERMINAL_INLINE_V2.md) is isolated on `feature/terminal-inline-v2` and uses the merged source baseline above. Its preview APK is labelled **NekoFlash Terminal**, package `ru.forum.adbfastboottool.dev.terminal`. DEV 968 remains installed for comparison. No changes to USB/ADB/Fastboot command dispatch, logs or production signing are required. [Draft #124](https://github.com/Ncorror/NekoFlash-2.0/pull/124) remains separate pending phone comparison.

[Preview 972](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50634347175) at `cb6f1e6` passed 576 JVM tests, Android Lint with no findings, and all 33 installed tests on each of API 26 and 34. Its debug APK and DEV 968 have different package IDs, file providers and app-defined permissions. Reviewing the Android 14 capture exposed a partially repeated shell echo despite one correct command result. The follow-up expands the local PTY editing width, shortens the private HOME prompt in the view and distinguishes carriage-return redraws from completed lines. An installed test now checks the rendered echo and result together.

[Preview 973](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50636166542) at `db48103` passed 578 JVM tests and 33 installed tests per emulator (API 26 and 34). On Android 16, the USB test with a POCO X3 Pro completed ADB → bootloader Fastboot → ADB. The log retained all 150 lines. Local `su` opened a shell and exited with code 0. No UID was measured inside that session. Phone testing also exposed a lost draft on busy submission, a misleading LOCAL label during reboot and hard-to-reach input and keys.

[Preview 976](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50775476615) at `84a45b3` passed 580 JVM tests, lint and 34 installed tests per emulator. On Android 16, typed `exit` returned from `su`, while the separate exit button left the terminal unresponsive. The recording also showed no system Bash. The diagnostic archive does not establish a signal failure.

The follow-up removes the forced exit from interactive sessions, hangs up the PTY before nonblocking reaping, labels shell prompts, exposes the actual connection in a full-height console, defaults to one key row and allows selection across rows. Recheck root exit and re-entry on the phone, drag selection under live output, and switch between USB, Wi-Fi and Fastboot. Keep PR #124 open for phone validation.

### Terminal paste · 22 December 2026

On Android 14, preview 980 handled UTF-8, ANSI output, directory changes, local file operations and timed commands. The recording showed a keyboard clipboard suggestion executing immediately and the long-press menu opening a chooser for the same command. Input commits previously treated a separate CR or LF as Enter.

Keyboard and menu paste now keep the draft editable without a chooser. Each explicit Send admits the first command and leaves later lines in the editor. Interactive shells insert single lines without trailing line breaks. Multiline clips stay in the current editor until tapped one line at a time. Hold the status line to discard the remainder. No clipboard Enter is sent. The installed tests cover IME edits, selection replacement, shell bytes and explicit Send. Recheck both paths with Gboard on a physical phone.

### Wireless debugging on a second phone · 22 December 2026

[Preview 980](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50888024721) at `250e88a` was the baseline for code pairing. In [preview 981](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/51147320559), 585 of 587 JVM tests passed. The same layout assertion on API 26 and 34 expected the automatic code field to be hidden. Its replacement checks immediate input, disabled submission before discovery, manual switching and code clearing. [Preview 982](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/51148763525) at `103da2a` passed all 587 JVM tests and lint. API 34 passed all 38 installed tests, but CI still expected 36. API 26 passed the new terminal and Wi-Fi scenarios but timed out after Recents and rebooted before the suite finished. [Preview 983](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/51151560590) at `c836ab1` passed 587 JVM tests, lint and all 38 installed tests on each emulator. The previous matcher required a suffix after an already complete device GUID. [Android adbd](https://android.googlesource.com/platform/packages/modules/adb/+/refs/heads/main/daemon/mdns.cpp) can publish the complete GUID unchanged, leaving a successful pairing waiting indefinitely.

The dialog accepts the six digits while discovery runs. The connection must match the paired host and GUID and use a separate live CONNECT port. Ambiguous results never auto-connect. Explicit reconnect uses a fresh service lookup. Only the last service name is added to private preferences. Manual diagnostics remain under Advanced.

A phone screenshot showed a persistent error in both the connection header and the device card after Wi-Fi disconnected. A closed wireless ADB socket now releases the current session, clears device metadata and restores the idle state on Home and in the terminal. Diagnostics retain the reason. A loopback TLS test covers peer closure, reconnect, a late failure from the old connection and manual disconnect on API 26 and 34.

[Preview 984](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/51160545244) at `74b009f` passed the new test on API 34. On API 26, Robolectric did not grant the merged AndroidX receiver permission at startup. The next queue test also failed after that startup left a stale session. The fixture now grants the test permission on older SDKs and clears the session even if activity startup fails.

On two phones, turn off wireless debugging on the second phone, check that the idle status returns, reconnect and disconnect from NekoFlash. Check both discovery orders, old pairing advertisements, two nearby phones, the wrong code, a changed connection port after toggling wireless debugging, blocked multicast and reconnect after app restart. The installed pairing test simulates discovery and transport callbacks. Keep the existing terminal, USB and Fastboot checks open.

### Terminal cleanup · feature/terminal-engine-v3

Build 988 (`2face92`) is the historical VT experiment. The branch now uses the inline screen from #124 (build 985) for every session. The separate Engine debug package stays for side-by-side testing. Removed the VT renderer, native resize hooks, switch, bundled Termux sources and VT-only tests. Removed unused private parsers and unreachable duplicate handlers from LocalShell. Shell expressions including pipelines still use Android sh. No changes to ADB or Fastboot routing.

[Build 989](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/51867606809) at `4cc1490` passed 589 JVM tests, clean lint and both installed suites. The packaged APK no longer contains Termux classes or assets.

### Interactive ADB on the inline screen

Shell v2 receives the current window size in a separate packet (ID 5). Only the owning session can change it. Legacy shell retains unframed input. The dispatcher wait for interactive input is 16 ms, with original transport and acknowledgement timeouts. TLS loopback tests cover the two protocol modes, UTF-8 input, Ctrl+C, Ctrl+D and teardown. On hardware, run `adb shell`, then `stty size` before and after rotation, interrupt `sleep 10`, and exit. Check both USB and wireless connections.

### Cleanup after [build 990](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/51869119787)

Commit `cf4c66e` passed 591 JVM tests, lint and 38 installed tests on each of API 26 and 34. Cleanup keeps the header search as the single entry to commands and history, removes unused transport wrappers, and keeps the diagnostic JSON schema. The one-shot shell now always tracks its working directory. Terminal checks still pending on phones include Gboard paste, rotation, local su/exit, and real USB and Wi-Fi ADB resize, interrupt and disconnect. Preview builds retain ordinary debug signing.

### Interactive shell editing and progress

Starting from Engine 992 (034dfcdd), live output tracks the cursor within the current line. Split ANSI controls, foreground colors, carriage returns and erase operations update a single preview. Completed lines enter the transcript. No separate VT screen.

Device check — in sh, bash or su, edit a command with Left and Backspace, interrupt sleep with Ctrl+C, and check that shell variables survive a trip to the home screen and back. Repeat in adb shell over USB and Wi-Fi.

Engine 993 (ec64b66) on Android 14 arm64 — device checks passed for sh, Ctrl+C, progress, RGB and indexed colors, direct and nested KernelSU with retained parent state, and Bash 5.1.0 (TERM=xterm). Physical ADB and extended background checks remain open.

Live and completed shell rows share prompt and command colors. Explicit ANSI foreground colors override the theme until reset.

### Terminal editing after Engine 994 (9042b5e)

Tab completes a shared prefix or a local path at the caret. Search replaces the current line. History restores the original selection. Pinch to change the saved text size. Verify pinch and Gboard on hardware alongside the deferred background and ADB checks.

### Multiple terminal sessions · feature/terminal-engine-v3

Engine 996 (7c38e81) passed 598 JVM tests, lint and both installed suites. The session switcher keeps per-session shell state, drafts, selections, command history and transcripts in the ViewModel. Local processes remain active when hidden. The USB or wireless transport belongs to one operation at a time. Only its session receives interactive device input. Storage and diagnostic files remain shared.

Tap the number to create, select or close an idle session. Hold to cycle. Closing the panel preserves sessions. Ending the task or killing the process does not provide persistent shells. Hardware checks remain deferred for Gboard, long background runs and ADB over USB and wireless.

### Terminal tools · Engine

[Engine 998](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52032573896) at c45c189 passed 601 JVM tests, lint and 38 installed tests each on API 26 and 34. This is the multi-session baseline.

Step 4 adds standalone GNU Bash and BusyBox to the local PATH. Build with Python 3 on Linux x86_64 using `python3 scripts/build_terminal_tools.py` or Gradle preBuild. Keep terminal-tools-source.tar.gz alongside the APK. The installed suite checks a Bash array, compressed pipeline and loopback HTTP. For musl the active network DNS list is refreshed on launch unless Android Private DNS is active. Stable preview signing was skipped. Release signing is unchanged.

[Engine 1006](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52095293385) at f8a6020 passed 601 JVM tests, clean lint and 38 installed tests on each emulator. Android 14 arm64 hardware confirmed Bash 5.2.37, arrays and a gzip round trip. The phone exposed a 200-row cutoff in ordinary shell output at mkfs.ext2. Stream all completed rows, retaining a rolling 3,000-row screen history. Check the unfiltered BusyBox listing through zcip.

Engine 1007 (6fc2f48) passed 601 JVM tests and 38 installed tests per emulator with clean lint. Android 14 ARM64 passed the seven shell checks including a 407-entry BusyBox list and 3,200-line pipeline. Two Bash sessions retained separate variables and Ctrl+C returned to Bash. Long background operation, direct scrolling, external DNS/HTTPS, physical ADB and Fastboot remain open.

Logs and diagnostics now keeps current log, all logs, more options and ZIP export together. Session summary, trace, JSON, folder, cleanup and build information are under More options. Copy and clear remain in terminal settings.

[Engine 1008](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52164541534) at 7fe6733 passed 601 JVM tests, clean lint and 38 installed tests on each emulator. The next UI pass uses flat secondary actions in terminal settings, USB, Wi-Fi and device files. Device files appear when ADB supports browsing. Selecting a file reveals its download destination. Settings reuse a single row layout for app and community links.

### Local images · PR #125

[Engine 1018](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52323737893) at eae60c1 passed 603 JVM tests, clean lint and 38 installed tests each on API 26 and 34. Physical Android 14 ARM64 returned 15/18 CLI and 10/14 targeted OTA checks. Both codecs passed through pipes and all private HOME cases passed. Only compressed extraction to Download failed, including the bad hash case. The compact log did not record the failing syscall.

Reproduced the four failures by refusing early unlink of open scratch files on shared storage. The terminal now uses its private TMPDIR and the panel passes the application cache directory for packed operations. Final image staging stays beside the destination. [Engine 1019](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/52370930928) at 18cdd3e passed the physical Android 14 ARM64 retest with 14/14 OTA checks, 18/18 terminal checks and 7/7 SHA-256 matches for files created in Tools. The kit label identifies the original 1018 fixtures.

Engine 1021 at 7c2362e passed 603 JVM tests, clean lint and 38 installed tests per emulator (API 26 and 34). On Android 14 ARM64 the device run confirmed collision-safe conversion, both folder shortcuts, two-partition extraction and two cancellations. Host verification of a manually indexed 54-piece set matched 11 GiB RAW and nine partition hashes.

Host validation at 6e45ce3 passed automatic indexing of all 54 pieces, conversion to 11 GiB RAW, independent SHA-256 checks on all nine extracted partitions and rejection of the set without its last piece.

Engine 1023 (f40c471) passed 603 JVM tests and 38 installed tests each on API 26 and 34. On a physical phone the system picker returned to Tools without selecting the first super part. Tools now checks the primary storage document ID and offers a local folder choice if the descriptor cannot identify the folder. Physical Android 14 retest on Engine 1024 (8a3a96c) confirmed detection of three parts. Extraction of this set remains unconfirmed.

The Mass footer shares the manual Fastboot reboot menu with Quick. Landscape uses a labelled power icon. Both controls are disabled during active operations. Completing the queue never triggers this menu.

Quick and Mass use matching slot buttons with independent targets. Sideload offers Android documents and workspace ZIP files. Sending still requires separate confirmation in Recovery.

Quick and Mass now share the Tools surface, headings, selectors and binary sizes. Quick shows the target for a selected image, explicit or non-default slot, or invalid name. Queue slot and execution stay accessible while scrolling.

**RU** Для разделённого super положи все части в одну локальную папку и выбери super.img.0 в «Инструментах» для конвертации Sparse → RAW или извлечения разделов. Приложению нужен доступ к соседним файлам. Открывать ZIP не нужно, если части уже распакованы.

**EN** In Tools select the first local super.img.0 or sparsechunk.0 for Sparse → RAW or partition extraction. The app indexes sibling files by sparse block address and streams the result. Requires a readable local directory, consecutive zero-based numbers, matching geometry and full coverage of slot 0 linear extents. Overlaps, unsupported checksummed fragments and partial sets are rejected. A directory cannot prove firmware provenance. Use files from one archive. CLI still requires a complete image and rejects named fragments. Standard input has no filename.

**RU** В «Прошивка → Инструменты» нажми на строку «Sparse → RAW» и выбери режим. Для одного раздела укажи имя файла. Для нескольких укажи имя новой папки. При совпадении имён добавляется номер. Доступ к устройству по USB и root не нужны. Для теста сравни исходник с результатом обратного преобразования, проверь выбор разделов и отмену во время записи.

**EN** In Flash → Tools, tap the direction selector. Choose a file, then the partitions if extracting. A single partition produces a file. Multiple partitions produce a new directory. No USB, root or automatic flashing. The shell uses the same native programs.

- `img2simg raw.img sparse.img` converts nonempty RAW input aligned to 4096 bytes. Repeated words use FILL, including zeros. No implicit padding.
- `lpunpack --list super.img` lists a single-device RAW or sparse super image. `lpunpack -p system_a super.img super_out` extracts the selected partition. Slot 0 is the default. CLI accepts `--slot N`.
- `payload-dumper --list payload.bin` lists a full CrAU v2 payload. `payload-dumper payload.bin ota_out` extracts all. REPLACE, BZ2, XZ, ZERO and DISCARD are supported. Source-based deltas and split super images are rejected. Supply payload.bin directly, outside its ZIP.
- Both extractors accept repeated `-p NAME` and require a new output directory in the terminal. Allow space for the result and one compressed operation. Payload partition hashes are checked when provided. No OTA signature verification is implied.

### Sparse to RAW

Engine preview in PR #125. One standalone NDK decoder handles Android sparse v1 RAW, FILL, DONT_CARE (zero bytes), extended headers and CRC32. Uses 64-bit lengths, bounded buffers and a free-space check. ARM64 build 1012 passed 18 local checks. The picker produced the expected sizes, rejected CRC and truncation errors and handled two cancellations. Output hashes from that picker run were not verified. Recheck the new Tools panel on hardware. No automatic flash.

**RU** В локальном терминале или Bash выполни `simg2img input.img output.img`. Для отмены нажми Ctrl+C. Выбери новое имя для результата. В «Прошивка → Инструменты → Конвертер образов» выбери Sparse, проверь размер RAW и свободное место в двоичных единицах, при необходимости измени имя и папку. Нажми «Конвертировать». По умолчанию результат сохраняется в `Download/NekoFlash/<имя>_raw.img`. При совпадении имён приложение добавит номер. Кнопка отмены доступна в окне прогресса. Понадобится место под полный RAW.

**EN** In the local terminal or Bash run `simg2img input.img output.img` with a new destination. Press Ctrl+C to cancel. In Flash → Tools → Image converter, select a sparse image. Check the expanded size and free space in binary units, optionally change the name and local output folder and tap Convert. The default destination is `Download/NekoFlash/<name>_raw.img` with a numeric suffix on conflict. Cancel in the progress dialog. Allow space for the fully expanded RAW file.

### Terminal follow-up · 17 December 2026

The terminal now defaults to 10 sp when no zoom preference is stored. The output and transcript share the selected size. Existing manual choices and the 9–20 sp range are unchanged. This change follows [DEV 961](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/50015092902) at `55bb8c0`. See the DEV 968 phone results above.

On Android 16 (API 36, arm64), a phone screenshot confirms that `local su -c id` returned `uid=0(root)` in a KernelSU context. The ADB command was rejected with no device connected. Remote root and interactive sessions remain unverified on hardware. That build still showed the disconnected ADB notice in English in the Russian UI.

The existing Stop button becomes Exit during a live session. It interrupts the session without appending text to a partial line. Clear screen keeps command history and log files. Expand the ZIP preview before saving to see the current file count, total size and up to 20 entry names. The archive is created later and includes all eligible records, including the latest diagnostic flush.

Baseline DEV 958 (1dcc90f). An ambiguous ADB OPEN no longer replays a shell command. Legacy timeout is an error. Interrupted redirection keeps the original file and stores nonempty fragments as separate .partial files. Explicit Stop still saves a streaming capture. Nonzero exit codes remain visible. A local command has closed stdin and a cancellable process group.

Use the magnifier for recent commands, examples and local paths. The keyboard button reveals navigation, zoom and interactive keys. Enter `sh` for a persistent local session or `adb shell` for device input. Enter `exit` to leave the shell. Edit pasted commands inline and press Enter for each line. A local `su` session requires an existing accessible su provider. The SU? label indicates a request only. From normal input compare `local su -c id` and `adb shell su -c id` on separately authorized phones. Check for uid=0. No automatic root request or bundled root binary.

Host simulations reproduced the prior replay, incomplete redirects and child surviving cancellation. After correction a Linux JNI probe retained a UTF-8 variable, interrupted sleep without ending the PTY, and preserved exit 7. Both redirect modes kept the previous file with zero and partial output. Still require real hardware checks for root approval/denial, keyboard, background/resume, USB and Wi-Fi interruption. Test with temporary files. No device write is required for these checks.

### Interface audit — 16 December 2026

The baseline [DEV build 950](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49621153173) passed Android CI. The review covered 71 screenshots per API on Android 8 and 14, including Recents, rotation, 130% text, both themes, all five tabs, secondary dialogs and simulated operation results.

- The old terminal banner cut off text before display. The buffer now starts with one wrapping summary. The toolbar opens a separate reference, keeps zoom and logs visible, and supports fragment selection with optional line wrapping. Terminal output in the gallery is a display fixture.
- [DEV 956](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49773544951) passed 558 JVM tests and 31 installed tests on each API with clean Lint. Review of the 73 images per API caught repeated battery warnings after recreation and English terminal notices in the Russian UI on API 26. The follow-up guards startup notices, reads the app locale for the introduction and clear message, and uses the installed version in the startup log. A JVM probe reproduced silent clipping at 205 lines and 9,000 characters. The local shell preview now reserves a separate warning row and preserves the command exit status.
- Manual Wi-Fi input keeps pairing and connection ports separate. An unavailable folder offers Retry, and an empty folder still permits uploads. The storage button grows with its label. Sideload groups the preparation instructions.
- Before release, verify both themes and large text on a phone, including terminal keyboard, selection, zoom, Back and Recents. Check pairing, host background and return with the network on. Send a harmless file, download it into the host workspace, compare both hashes and confirm the displayed paths. Keep intentional network loss separate from backgrounding.
- Emulator evidence does not establish live USB, recovery, flashing or OEM power-management behavior. Use the existing field test ledger for hardware results. Keep signed release evidence separate from DEV checks.

### Beta 1 numbering and website — 15 December 2026

[PR #123](https://github.com/Ncorror/NekoFlash-2.0/pull/123) prepared `6.0.0-beta1` (release code 239). The signed download remains Alpha 15. For CI, the DEV version appends the workflow run number and a retry marker from attempt 2, for example `6.0.0-beta1.601-r2-dev`. Its separate package uses version code 1,000,000 plus the run number. Retries keep that code. Local builds can set `NEKOFLASH_BUILD_NUMBER`. The tester APK filename comes from the built variant metadata. Check the version in Settings → About NekoFlash. The session summary retains the source SHA and run ID.

The website mirror declares one WebSite identity for both languages, keeps SoftwareApplication tied to the signed release, and uses the app's orange launcher artwork across the site. Search providers control when and how the site name appears.

The [previous UI build](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49532181596) at `5060f31` passed 558 JVM tests, clean Lint and 31 installed tests on each emulator. The Home captures matched before and after Recents on both APIs. Real-device checks are still pending.

### Theme and screen gallery — 14 December 2026

PR [#122](https://github.com/Ncorror/NekoFlash-2.0/pull/122) merged as `25c40ee`. Its [main build](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49167924744) passed 554 JVM tests, Lint, 31 installed tests per API and verified APK packaging. The seven reviewed branches were removed after the merge. The signed release is unchanged.

Settings now offers Light, Dark and Auto in one row. Auto keeps the existing system preference. The CI walkthrough exercises all three choices, recreation, the system Recents view and return to the same task. The two Android filesystem evidence archives contain the PNGs in `android-interface-ui/` and `android-source-ui/`. Files, queues and operation states in the gallery are emulator fixtures. Account sign-in, vendor permission prompts, live targets and device-specific launchers still need phone checks. Do not start a flash or unlock just to preview a screen.

The [first gallery run](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49378885435) at `fc51c07` provides the comparison baseline. The revision at `5060f31` extended the Wi-Fi and file browser styling to settings, source selection, terminal output, reports, confirmation dialogs and the operation center. Permissions and session details can expand in place. The complete transcript and session summary remain available for copying. Check these flows in both themes and with large text before release.

### Home and connection panel — 13 December 2026

All five pages have a dedicated Wi-Fi shortcut beside Terminal. The status panel still offers Device files and USB diagnostics. Home always shows the device fields. Connecting fills in the available values, tapping the card expands transport and partition details, and disconnecting clears the target values. The launcher and splash use an orange palette derived from the app accent and the original cat artwork. The inactive Start Sideload button uses the same disabled colors as Quick Flash. Wireless connection changes now check for unfinished operations under the same lock used to start a transfer. A wireless connection was established on a real phone. Automatic discovery runs only with the Wi-Fi dialog open and the activity started.

PR [#121](https://github.com/Ncorror/NekoFlash-2.0/pull/121) merged as `ebfb00d`. Its [post-merge run](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/47564132005) passed the build, JVM tests and API 34. On API 26 the landscape terminal input had zero height after recreation. PR [#122](https://github.com/Ncorror/NekoFlash-2.0/pull/122) now saves whether the keyboard was dismissed and restores that choice before the window gains focus. The rotation test checks the draft, keyboard, editor, Send and Close at 130% font size.

The phone test on 13 December used a `creek` target running Android 16 over Wireless ADB. Three socket aborts followed host backgrounding by five seconds. Both 524,309-byte uploads completed, once to `/sdcard` and once to `/sdcard/Download`. The latter matched the test file's SHA-256. The archive contained no download back to the host. A foreground connected-device service now keeps established ADB and Fastboot sessions active while the screen is in the background. The Wi-Fi dialog prioritizes code-based pairing and hides raw ports during normal use. Device files opens Downloads in Android system mode, shows both device and host paths, and requires a separate download tap.

The [retest build](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49158728683) at `8f566c4` passed 552 JVM tests, Android Lint and 31 installed tests per API (26 and 34). A second physical run on 13 December kept a single Wi-Fi session through multiple background transitions. The tester switched off Wi-Fi before the final disconnect. All five recorded operations succeeded (three listings and two uploads). The SHA-256 from the host Downloads directory belonged to the original file. No reverse transfer was logged.

The updated connection dialogs separate automatic discovery, manual connection and pairing. Selecting a file replaces the upload action with an explicit download to this phone. Whole-folder downloads require confirmation. Successful transfers report the destination. The USB panel, terminal controls and wireless error messages use the app palette and language.

Branch review found no outstanding changes in the five branches of IQ-HARRY7’s fork. The old integration branch from PR #118 has the same tree as `9baf726`, already merged via #119. The remaining five old fix and discovery branches are ancestors of `ebfb00d`.

Before a release candidate:

- Check the launcher mask and contrast on a physical phone in both themes. Review the narrow Russian layout with large text, particularly the lower navigation and the Wi-Fi pairing form with the keyboard open. Review the remaining icon styles in Unlock.
- On onyx → vayu verify OTG, Wi-Fi pairing/reconnect and a small file round trip with matching SHA-256. Switch between Android, recovery and Fastboot to confirm that Home shows values for the current target only. [Hardware evidence](HARDWARE_VALIDATION.md)
- Check file-browser folder restoration across rotation, stopping wireless discovery in the background, and cancellation of child processes started by ROM scripts. Prior hardware results are scoped to the builds recorded in the ledger.

### Post-PR119 stabilization — 25 November 2026 (merged, automated tests green)

- @IQ-HARRY7's PRs [#117](https://github.com/Ncorror/NekoFlash-2.0/pull/117) and [#119](https://github.com/Ncorror/NekoFlash-2.0/pull/119) remain credited. [PR #120](https://github.com/Ncorror/NekoFlash-2.0/pull/120) was merged into main as `e99be4b2` after [GitHub Actions #919](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/45630673826) completed **SUCCESS**: main build/JVM/Lint, installed-app API 26 and 34, and verified tester APK packaging.
- API 34's initial run failed **before emulator startup** on a corrupted Android SDK image ZIP; rerunning only failed jobs succeeded. The earlier terminal rotation/visible-output failure from PR #119 did not recur in the successful API 34 test run.
- [PR #115](https://github.com/Ncorror/NekoFlash-2.0/pull/115) also merged into main as `4c47c703`, removing the redundant **Other** selector from Quick Flash while retaining professional `--slot=other` CLI support.
- PR #120 uses shared host flash preflight/resparse, FBE-aware wipe and slot resolution for script Fastboot; corrects userspace Fastboot reboot/slot order, explicit partition names, and script cancellation/session binding. It supports composed `-w` operations with host-plan options and VBMeta flags.
- The opt-in system shell executes Android-available host commands, redirection and user scripts without extra `su`/`run-as` stubs; Android OS permissions apply. Script exit codes remain authoritative and handled Fastboot failures are logged.
- Automated evidence does **not** establish physical USB hardware qualification. Outstanding: complete child-process cancellation, A/B and non-A/B devices, full ROM scripts/wipes, Wireless ADB discovery/pair/connect, OTG and sideload regression tests before any new public signed release.
- Signed [Alpha15](https://github.com/Ncorror/NekoFlash-2.0/releases/tag/v6.0.0-alpha15) remains unchanged.

The local terminal and its review are in `main` through PRs [#107](https://github.com/Ncorror/NekoFlash-2.0/pull/107), [#108](https://github.com/Ncorror/NekoFlash-2.0/pull/108) and [#110](https://github.com/Ncorror/NekoFlash-2.0/pull/110). [GitHub Actions passed on `a665837`](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/45174261292).

PR [#111](https://github.com/Ncorror/NekoFlash-2.0/pull/111) added the ADB Wi-Fi, device-file browser and multi-image Mass Flash changes to `main` at `2c919c3`. Follow-up PR [#112](https://github.com/Ncorror/NekoFlash-2.0/pull/112) fixed stale async directory results in the device-file browser and added a Robolectric regression for API 26/34; it was merged to `main` at `677d45e`. [PR #112 GitHub Actions run 861](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/45256287638) passed build, installed mkfs API 26/34 and verified tester-APK packaging. This is **automated verification**, not physical-device qualification of the new workflows. The signed public release remains Alpha15.

### Wireless ADB discovery — 24 November 2026 (merged, hardware verification pending)

PR [#114](https://github.com/Ncorror/NekoFlash-2.0/pull/114) merged at `b0c7d2a`. [GitHub Actions #881](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/45289128881) **PASS**: 540/540 JVM tests, zero Android Lint issues, API 26 + API 34 installed-app tests, and verified tester APK packaging. The Robolectric runtime dependency is pinned to the canonical Maven Central host after a prior HTTP 429 on repo1.maven.org. This is not a physical-device pairing/connect PASS; the signed public Alpha15 remains unchanged.

- Add foreground-only discovery of Android 11+ Wireless debugging endpoints using Android NSD (`_adb-tls-pairing._tcp.` and `_adb-tls-connect._tcp.`). This does **not** replace the existing tested TLS pairing client or ADB socket transport.
- A shorter dialog shows detected IP/port endpoints, asks for the six-digit pairing code and selects the matching connection endpoint by the GUID returned from pairing. It never silently connects to an unrelated discovered device; users can still select a connection manually.
- The former manual IP/connection/pairing port fields remain available in a collapsible advanced section for restricted networks, VPN/multicast issues and older targets. Discovery stops and releases its multicast lock when the dialog closes.
- Mass Flash's default null slot override now reads **Current** (EN **Current / exact**), retaining the existing exact partition identifiers and avoiding any forced slot switch; explicit A/B/all overrides remain unchanged.
- Source references reviewed: Shizuku `AdbMdns.kt` (NSD callbacks), Android ADB Wi-Fi architecture documentation. No upstream code copied wholesale.
- Test coverage: GUID-to-mDNS endpoint-selection unit tests and Android build/lint/instrumentation are green. Real host/target Wi-Fi pairing, reconnect, VPN/mDNS fallback and small-screen UI remain to be validated before the next signed release.

### UI review — 23–24 November 2026 (merged, not yet in the signed release)

PR [#113](https://github.com/Ncorror/NekoFlash-2.0/pull/113) was merged at `c9e4c04`. [GitHub Actions #875](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/45278414841): **PASS** (538/538 JVM tests; Android Lint zero warnings/errors; Android API 26/34 installed-app tests; verified tester APK packaging). The Android instrumentation includes large-font portrait/landscape screen coverage. Real phone tests of these new workflows remain pending.

- Mass Flash slot selection is a full-width highlighted action fixed above the scrolling image queue in portrait. In short landscape viewports, the same highlighted selector shares the fixed bottom action row with Execute so the RecyclerView has room for its editable form. This preserves the selected slot and keeps both actions accessible.
- Wireless ADB pairing/connection and remote Device files were moved from the Sideload page to Home. The existing handlers, connection checks, and file transfers are unchanged.
- Sideload now only displays Recovery mode guidance, the selected ZIP with Clear, Choose ZIP and Start Sideload. The repeated result disclaimer and redundant Import button were removed from this page.
- Workspace Import remains directly reachable under Settings → Service, as a fallback for file providers that cannot supply a seekable ZIP; the older Fastboot-only import button is in an inactive legacy card. Actual device transfer and installation status still depend on Recovery evidence.
- Automated Android CI and emulator layout validation passed; manual tests on the donor/target phones remain pending. The signed public Alpha15 is unchanged.

### Unreleased workflows added in PR #111

- Mass Flash can select multiple Android files, map images to queue rows, and select a slot for the queue. The **Plan** action reads targets from the connected Fastboot session and shows the resulting order, repeated targets, and unresolved rows. Explicit partition names such as `boot_a` and `xbl_ab` stay literal. Quick Flash resolves the selected slot at execution and uses explicit slot suffixes as written.
- The ADB device file browser lists remote folders, pulls files or folders into the workspace, and sends Android documents to the selected remote folder. Terminal Push and Pull accept multiple sources with a common destination.
- ADB over Wi-Fi pairs with the target's Android 11+ Wireless debugging service. Pairing and connection use the ports shown on the target. When a device disconnects during an accepted reboot, the Wi-Fi connection ends and the operation records the accepted reboot.

Earlier local verification of `a291271` passed 536 JVM tests, built the Debug APK and the instrumentation APK, and completed Android Lint with zero errors and 14 warnings. The JVM suite includes a loopback fixture for ADB over TLS and cases for the resolved flash plan. The merged PR #111 includes later lint fixes. The verified PR #112 tester kit is available as an Actions artifact; real-device qualification of Wireless debugging pairing/connect/reconnect, file-browser Push/Pull, and Mass Flash's target preview/non-destructive plan is **pending**. Device and build coverage is recorded in [HARDWARE_VALIDATION.md](HARDWARE_VALIDATION.md).

## Public website

PR #103 integrated donor-phone ADB stdout redirection by @IQ-HARRY7, preserving the original contributor commit. PR #104 included the feature in alpha15. A tester APK passed `>` and `>>`, large `logcat` captures and cancellation with partial output over USB OTG from POCO F7 to POCO X3 Pro.

PRs #97–#99 (audit, Settings community links and vector brand icons) and PRs #100–#101 (Xiaomi Unlock diagnostics and completion on the final device response) are merged.

- Public website: [English](https://ncorror.github.io/NekoFlash-2.0/) · [Русский](https://ncorror.github.io/NekoFlash-2.0/ru/).
- **15 December 2026** — [GitHub Pages deployment](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49630284940) published 18 localized pages from `9ae40ba`. Both home pages, language navigation and the Russian terminal gallery were checked in a browser. The public download is still the signed Alpha15.
- [Website automation](../.github/workflows/pages.yml) renders the public subset of `docs/` from `main` and uses the latest normal release. It preserves the separate Pages branch. See [publishing instructions](README.md#public-site).
- **16 December 2026** — [Website CI](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49633018435) and [Android CI](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49633018527) passed for `13ce7a6`. The website job verified the Alpha15 APK checksum and signing certificate. [Pages deployed](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/49686069695) the HTML ownership file in `04f0d40`. Version 11 of the previous site keeps existing links working and points all 18 canonical URLs to GitHub Pages.
- Google Search Console verified the GitHub Pages URL prefix and queued the English and Russian home pages for priority crawling. The [sitemap](https://ncorror.github.io/NekoFlash-2.0/sitemap.xml) contains 18 URLs. The initial Sitemaps report showed “Couldn't fetch” and 0 pages. A live Google URL inspection then fetched the XML successfully. On 16 December both home pages were indexed with matching canonical URLs. The Sitemaps report still showed zero discovered pages. Recheck that report after Google retries. The November results below only apply to the previous host.

### Previous site history

- **Published 19 November:** Site version 9 (source `54ecb0700fcd44b352dec7962fe0470aec421134`) updated the English and Russian download and help pages to alpha15. Static checks passed for all 18 canonical routes and the localized APK, SHA-256 and release links. Native publication returned `succeeded`.
- **Published 18 November:** Site version 8 (source `c0f32bd24b944ed5de689b3347df661fba71a501`) points EN/RU download and help pages to the verified Alpha14 APK and SHA-256. Both Xiaomi guides describe completion on the final device response without a mandatory return to Fastboot. Static checks passed for all 18 sitemap URLs, canonical URLs, local links and Google verification; native publication returned `succeeded`.
- **Published 15 November:** Site version 7 (source `56896c9291e1229543cddbb5ee8867351589230d`) points both localized download pages to the verified alpha13 APK and SHA-256.
- **Published 14 November:** the existing public Site moved to **version 6**, hosting source `307639a924a50751e9cbbbaf71493f6a73e453fb`. The approved banner is the first content below the header. The repeated large promotional headline, eyebrow and introductory paragraph below it have been replaced by a compact download block with a functional heading, APK/GitHub actions, compatibility and release/checksum information. EN/RU narrow layouts and both published home pages were checked. The existing project, public address and audience were preserved; the native publication returned `succeeded`.
- The GitHub `docs/` mirror and live Site now include **18 localized URLs**: both home/help pages, guide indexes and six workflows per language (Android flashing without a PC, ADB without a PC, Fastboot from Android, Recovery/TWRP, ADB Sideload and Xiaomi unlock without a PC).
- **Live browser validation:** all 18 sitemap pages render with matching canonical URLs, headings and the approved Open Graph image. The public sitemap lists 18 unique URLs. The Google verification URL returns the exact expected verification text; `googlee972052e7ba1ecb2.html` remains in the deployed root. Direct HTTP crawling from the executor returned 403, so status/header crawling is not claimed.
- **Gallery and branding:** the approved promotional WebP banner is published on both home pages. Six real English `.dev` screenshots are explicitly identified as development-build captures; four original Russian alpha12 screenshots are retained. English tab selection and language switching were checked live. The initial Home tab now displays the Home image and matching alt text. The existing `site-data.json` / `scripts/render_site.py` workflow preserves these changes when regenerated.
- **Responsive and SEO checks:** narrow EN/RU layouts, the banner, gallery navigation and guide links were checked in the browser. The 1200×630 public `/assets/og-image.png` loads. Local internal-link/fragment checks, sitemap uniqueness, canonical/image metadata checks and JavaScript syntax validation passed. Both READMEs retain the approved banner without the redundant icon above the heading; links now lead directly to the published new guides.
- **README polish (14 November):** both localized READMEs now provide six repository-native SVG action buttons (direct signed APK, SHA-256 file, releases, website, Telegram and guides), three-step connection instructions, a capabilities table, real localized screenshots and six workflow guides. Release-integrity and validation details are collapsible. Button download targets were verified against the alpha12 release assets; local SVG/image/relative-link checks passed. The site banner loads eagerly as the first main section, and the narrow EN/RU layout keeps the download action within the first screen.
- **Google Search Console:** URL-prefix ownership was confirmed on 14 November. After version 4 publication, `sitemap.xml` was resubmitted and Google displayed **“Файл Sitemap отправлен”**. The report still showed **12 discovered pages** from the previous processing pass; processing all 18 URLs and actual search-engine inclusion are **not yet confirmed**. Performance/indexing overview reports are still processing data.
- The earlier manual indexing request for `/ru/` was rejected with “Quota exceeded” on 14 November. No new manual indexing request was sent during this publication.
- **Next step:** check Search Console's discovered-page and indexing reports after Google processes the updated sitemap. Prepared 4PDA/Telegram promotion remains a separate action; no forum post or group message was sent during publication.
- The [4PDA BBCode draft](4PDA_POST_RU.bbcode) requests additional hardware coverage for Xiaomi Unlock. The POCO F5 run that followed the earlier `20036` response is now documented below.

## Mi Unlock result handling — 17 November 2026

Starting with Alpha14, NekoFlash completes Mi Unlock on the final OKAY response to oem unlock, after the unlock payload has been accepted. That terminal receipt is persisted before cleanup; a subsequent USB detach or service shutdown cannot replace it with cancellation. The user can let the phone erase data and boot Android without returning to Fastboot for the normal success path.

An absent final response remains unconfirmed; an explicit FAIL keeps the complete device reason and stage. Xiaomi response codes/text, server-provided waiting hours (including 20036), region guidance and session-expiration handling are retained. The optional later Fastboot check is only for unresolved/legacy attempts, is bound to device identity, and cannot overwrite another task's GUI result. The unlock request and device command are never automatically replayed.

This change first shipped in Alpha14. It passed on POCO F5 in the signed Alpha15 build on 22 November: `oem unlock` returned final `OKAY` before USB detach and the app reported success. Later diagnostic Fastboot attachment confirmed that `unlocked` had changed from `no` to `yes`.

## Hardware disposition

These field results apply to the builds and devices documented in [HARDWARE_VALIDATION.md](HARDWARE_VALIDATION.md).

| Area | Result |
| --- | --- |
| vayu `fastboot format userdata` | FIELD PASS; Android subsequently booted |
| vayu `fastboot -w` including metadata/cache | FIELD PASS; Android setup screen reached |
| Fastboot handshake/reboot/Mass Flash on tested rigs | FIELD PASS |
| Recovery/Sideload transport and accepted status handling | FIELD PASS within documented verification boundary |
| X3 Pro host → X3 Pro target 128 MiB Pull/Push and SHA-256 | FIELD PASS |
| POCO F7/onyx host long inbound ADB | Intermittent host-specific USB receive failure; checkpoint/resume robustness implemented |
| Xiaomi sign-in/session workflow | FIELD PASS for login/session acquisition; unlock itself was not executed in the cited sign-in test |
| Xiaomi Unlock on POCO F5 (`marble`) | FIELD PASS on signed Alpha15 over USB OTG, with final `OKAY` and confirmed `unlocked=yes` |
| Quick Flash Recovery on POCO F5 (`marble`) | FIELD PASS for two `flash:recovery` writes and `reboot-recovery`. With “All slots” selected, the bootloader returned `FAILGetVar Variable Not found` for `has-slot:recovery` and the app used `flash:recovery`. A/B recovery writes remain unverified. |
| Terminal rotation/input/header | FIELD PASS for the reproduced regression scenario |

## Known limitations

- Hardware qualification applies only to tested device/firmware combinations.
- POCO F7/onyx can intermittently fail long inbound USB transfers as host. Power/VBUS sensitivity is plausible but not proven because voltage/current were not instrumented.
- Raw diagnostics are intentionally complete and may contain sensitive identifiers/paths.
- Xiaomi WebView authentication cookies persist until explicit Logout; this is intentional session behavior and must be considered on shared host phones.

See [REPOSITORY_SECURITY.md](REPOSITORY_SECURITY.md) for release approval and GitHub settings evidence.

## Next development rule

Do not reopen old REV/TestBook/audit checklists as current work. New work starts from current `main`, current issues and reproducible evidence.
