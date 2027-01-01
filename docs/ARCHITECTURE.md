# NekoFlash — architecture and regression inventory

Status: experimental baseline, not a released architecture. 1 January 2027.

## Baseline and evidence

- Control: [beta2 main snapshot](https://github.com/Ncorror/NekoFlash-2.0/tree/989348217a6c1b428e73920d3e02f9e78780ef32).
- Independent history: [root commit](https://github.com/Ncorror/NekoFlash-2.0/commit/7aa8328abd7716d1dba08257ad86f41caeacfed7), no parent; both commits have tree `17d6c07aa7db084fefd7feea7d8a84f24fe2fda7`. This proves identical file content, modes and paths at the starting point, not ongoing equality.
- [CI #1062](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53167628409): 863 JVM tests, zero failures/errors/skips; API 26 and 34 each 49 installed tests, 4/4 jobs. This is the control run on main. The experimental preview needs its own run and manifest identity check.
- [Hardware validation](HARDWARE_VALIDATION.md): short USB Pull and tester-reported Fastboot activity relate to #1046; full 5 GiB Pull, wireless resume and real Sideload remain unconfirmed for beta1 in this ledger. No new physical beta2 run has been recorded.
- Build baseline: :app only, Gradle 8.13, AGP 8.13.2, Kotlin 2.3.21, NDK 27.2.12479018, min/target/compile SDK 26/34/36, four supported ABIs. Preserve exact dependency and native-source provenance. The preview uses its existing separate application ID; release ID, version and signing are not modified. The shared external Download/NekoFlash workspace still needs a separate side-by-side isolation decision before physical preview testing.
- Static size baseline in the primary package: 175 Kotlin files, 38,493 lines; MainActivity 6,132, DeviceViewModel 4,528, AdbProtocol 4,112, FastbootProtocol 2,547 (17,319 lines, 45.0%). 139 JVM Kotlin test files and 17 instrumentation Kotlin source files. Size alone is not a defect.

## Current ownership and dependency map

The current single Android module contains all these components.

| Area | Entry / dependencies | State owner and invariant |
| --- | --- | --- |
| UI/navigation | MainActivity, TabController, ConsoleDockController, terminal editor | Five current View screens plus persistent console dock; screen forms are UI-task scoped, not owners of device operations. |
| Source selection | DocumentSelectionReader, MassPickerGate, workspace importer, image/sideload selectors | System SAF, generation/owner validation, clear without deleting original, previous selection survives picker cancellation. |
| Device connection | DeviceSessionStore, DeviceViewModel, DeviceConnectionService, USB inspector, Wi-Fi discovery | Process-scoped store; one live session generation; stale events cannot change new connection. |
| Long operations | FlashOperationService, ServiceOwnedOperation, UsbOperationAdmission | FGS acknowledgment before work starts, cancel request distinct from completed I/O, no release of owned resource before drain. |
| Results and recovery | OperationRecoveryStore, OrderedIo, OperationStartupRecovery | FIFO single writer, operation UUID, atomic checkpoint; interrupted work becomes evidence and is not replayed; restored result cannot replace new live state. Typed per-step receipts are future work. |
| ADB | AdbProtocol, AdbPacketDispatcher, AdbHeader, AdbCheckpointedPullPolicy, AdbTransferIntegrity, AdbWirelessClient | Single-reader stream routing, independent cancellation, integrity and partial-file publication; preserve exact device/session association. |
| Fastboot | FastbootProtocol, FastbootGetVarAllParser, FastbootPartitionProbePlanner, FastbootPartitionInventory, FastbootPlanExecutor | Sequential transactions and explicit supported topology; field-specific hex partition size vs max-size behavior; partial evidence differs from a confirmed success. |
| Terminal | MainActivity command routing, LocalShell, NativeTerminal, FastbootShellBridge, terminal UI | Local/ADB/Fastboot raw output and exit semantics; no auto-execution on paste; Ctrl+C, keyboard, history, background operation. |
| Images and archives | FirmwareSource, PreparedFlashSource/Batch, ImageTask, C/C++ image tools, SuperParts, SideloadPackage, PackageArchiveExtractor | Seekable pinned source for relevant operations; all inputs prepared and preflighted before use, Long byte counts; staged publication and cleanup. |
| Diagnostic/privacy | DiagnosticLogStore, DiagnosticEvidenceArchive, DiagnosticSessionTracker, ReportSanitizer | Durable facts and bounded logs, no new secret export; UI message distinct from technical diagnostic and real command output. |

## Function parity register

All rows are baseline scope, not claims that the preview implementation has passed.
The corresponding existing tests and their strict CI checks are retained.

| Function / preservation contract | Current verification anchor | Migration gate |
| --- | --- | --- |
| Device connection, explicit USB/Wi-Fi state, pairing and reconnect, topology & partition details | UsbOperationAdmissionTest, InterfacePolishAndroidTest, FastbootHostSyntaxTest, protocol and discovery policies | Stale generation cannot update current session; no new automatic device query. |
| Official/authorized unlock and account UI | Existing Unlock screen and account clients; installed UI screenshot | Keep existing supported behavior and consent boundaries; no bypass of OEM protections. |
| Device files, APK/OBB packages, push/pull and shell | AdbPullCursorAndroidTest, TerminalAndImportAndroidTest, PackageArchiveExtractorTest, transport policy tests | Retain Long counters, progress, partial/cancel semantics, previous files and exact SHA; no physical speed claims from host tests. |
| Quick and Mass source selection, manual targets, plan/reorder/duplicates, clear/retry | Stage5MappingImeAndroidTest, FirmwareSourcesAndroidTest, FlashFormPolicy and MassPickerGate tests | Preserve user choice/task scope and final reviewed target; no mutation at read-only pilot. |
| Sideload ZIP/ZIP64 package validation | Stage5SideloadPackageAndroidTest; SideloadPackage | APK including renamed APK rejected, recognized update accepted; installation result depends on Recovery and is not inferred from selection. |
| Local Bash/sh, terminal input, raw ADB/Fastboot output | TerminalAndImportAndroidTest, FastbootShellBridgeTest, terminal test suite | No changed exit/stdout semantics, no new cancel button; actual IME, rotation, paste, background. |
| RAW ↔ Sparse, Super, split supported fragments, Payload | SparseSuperIntegrityAndroidTest, tests/check_image_tools.py, check_p1_qa_lpunpack.py, native fixtures | CRC/length failures and cancellation leave prior outputs; LP single-physical-device scope, full OTA supported operations only; separate blob and output SHA checks are not a package signature check. |
| Settings, RU/EN, themes, accessibility, operation center, diagnostics | InterfacePolishAndroidTest, OperationCenterAndroidTest, OperationResultRestoreAndroidTest, check_i18n.py, check_docs.py | Keep UI/progress understandable and history/recovery safe; main thread free of heavy I/O. |
| Native binaries and distribution | Pinned build scripts, host filesystem and TLS checks, installed tests, APK verification | Preserve four ABIs, notices and two corresponding-source archives with distributed APK; release path remains separately controlled. |

## Target component boundaries (proposed, not yet implemented)

```
:app  ->  :engine, :device, :firmware
:device  ->  :engine
:firmware  ->  :engine
:engine  ->  pure Kotlin/JVM dependencies only
```

- :app is composition root and Android UI, foreground-service, SAF and notification adapter; four future product areas: Device (including existing authorised account/unlock), Firmware, Terminal, Tools. Retain the proven terminal View/PTY and UI accessibility.
- :engine owns narrow contracts, review/admission, state and typed outcomes. No Android imports or native transport, no generic command bus.
- :device owns the one target-session transport, preserves ADB's single-reader model and Fastboot's serial transactions.
- :firmware owns format/catalog/lease/storage logic without device access; defer creation until an actual functional image slice. Existing native tools and license notices survive migration.

### First read-only pilot: shared inventory use case

Pilot implementation: `:app -> :engine` only; no `:device` or `:firmware` module until a real slice justifies it. The existing source package is retained for compatibility while the Kotlin/JVM module owns `FastbootGetVarAllParser`, `FastbootPartitionInventory`, `FastbootPartitionProbePlanner`, `FastbootInventoryCollection` and `FastbootPartitionSizeCodec`. The transport adapter resolves typed read-only probe fields under the existing transaction lock. No transport, Android state, journal, storage or mutation executor is imported into this module. The partition-size codec replaces the existing identical hex parsing implementation; `max-download-size` / `max-fetch-size` are intentionally unchanged.

The explicit app terminal command `:inventory` reads the latest session-scoped manual GUI inventory only; it never sends a query, changes a device or replaces any raw Fastboot command. Unknown, incomplete, disconnected and cancelled outcomes are not positive authorization for any mutation. Existing source guards remain active; the preview workflow requires independent engine JUnit XML and the full app test suite, Lint, installed API26/API34 tests and package identity verification.


Current GUI path: MainActivity (inventory action) → DeviceViewModel.refreshFastbootDiagnostics → FastbootProtocol.collectPartitionInventory → FastbootGetVarAllParser, FastbootPartitionProbePlanner, FastbootPartitionInventory. The explicit refresh uses `getvar:all` and at most 24 targeted probes within inventory, not as the total diagnostics transaction budget. No automatic inventory request on connect, rotate or re-enter.

Existing terminal raw getvar is a different contract; it must not be silently replaced by the inventory path. A separate explicit read-only presentation of the shared snapshot can reuse the same use case without changing old raw output/exit behavior. Keep the field-specific `partitionBytes` codec distinct from transfer-capacity semantics; do not bring mutating command models into a read-only module.

Gate before new operation work:

1. Same semantic facts from GUI and the explicit terminal inventory view; one owner, one shared result, cancellation/stale generation cannot publish.
2. Fake transport records only approved read-only requests; no commands that change a device, no automatic extra requests. Distinguish partial, empty/unsupported, failure, timeout and disconnected outcomes; no guessed slot or false success.
3. No new Android dependency in :engine or cycles; preserve existing regression suite. New module test tasks and reports must be required in CI when they exist.
4. App and test APK identities must match the isolated preview package; API26/API34 and all existing checks pass on the same candidate SHA. Any actual device testing is separate.
5. Reject the design if it requires a second live session, duplicates the journal/operation executor or merely wraps all of the old monolith. Stop at this gate before any new write-capable paths.

## Measurement and rollback

Baseline data already exists for exact control CI and signed release in [STATUS.md](STATUS.md). Measure preview APK bytes, JVM/native/emulator results and CI duration for the exact run. Startup/RSS, frame times and physical throughput need a matched repeatable device setup; they are not yet measured for the preview. Keep Linux/virtual tests, emulator tests and real device tests distinct. Roll back each experimental commit independently; do not merge or publish this branch as a release. Preserve main, release tags, user data and source provenance.
