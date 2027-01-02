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

The baseline Android module contains the physical adapters, UI and service. The inventory engine and the session/inventory device slice are separated as described below.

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

## Component boundaries (incremental implementation)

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

First pilot (`8aed628f`): `:app -> :engine`, with inventory modeling/planning and the field-specific hex partition-size codec in pure Kotlin/JVM. The first pilot was accepted by [Experimental CI #3](https://github.com/Ncorror/NekoFlash-2.0/actions/runs/53190835224). No change to max-download-size/max-fetch-size, raw terminal Fastboot, transfer algorithms, or device-write paths.

Stage 2.2 implements a real third module; `:firmware` remains deferred until a separate working slice. The actual dependency DAG is `:app -> :engine`, `:app -> :device`, `:device -> :engine`. Both libraries are pure Kotlin/JVM: no Android SDK, native library, SAF, interface claim, or service lifetime is silently moved. Physical USB/OTG, Wi-Fi, JNI, ADB single-reader and Fastboot's transaction lock remain in the existing Android adapter, with the established draining protocol intact. This is a staged migration, not full transport extraction.

The `DeviceSessionOwner` is the authoritative published transport slot. A binding has an opaque identity and a process-local generation; advance invalidates old admissions immediately while retaining old resources so the physical adapter can finish cancellation/JNI/worker drain. A new binding cannot replace a held resource. Exact bound identity is required for release; a delayed callback may not clear a replacement. Owner mutations and service launch use the same admission monitor. Wire-lock callbacks may read the immutable volatile state without acquiring that monitor. No I/O is added to the owner. Activity/UI state is a projection, not a second owner. The process-owned `DeviceSessionStore` still provides the same ViewModel to the Activity and service.

The GUI refresh and explicit local terminal `:inventory refresh` share the existing `DeviceViewModel.refreshFastbootDiagnostics`/service admission and `FastbootInventoryReader`, whose port exposes only diagnostics, inventory and local transport health. There is one service operation and one attempt per admitted refresh; competing refreshes are rejected as busy, not queued or replayed. Each read is pinned to the same lease and service Job, checked before and after I/O and at Main publication. `:inventory` only presents current cached evidence, no query; the raw Fastboot terminal route is unchanged. The explicit refresh uses `getvar:all` and at most 24 targeted probes within inventory, not as the total diagnostics transaction budget. No automatic inventory request on connect, rotate or re-enter. A wire OKAY does not prove complete device metadata or permission to write; partial/unavailable and transport loss are distinct from a completed read, and previous-session evidence is not current authorization.

Stage 2.2.1 file selection: `DocumentPickerContract` preserves cancellation vs malformed successful results; `FilePickerProblem` is a symbolic same-form UI diagnostic, not a document grant. `SelectionFeedback` renders presentation severity using an explicit heading and restores the original styling; it is not an authoritative selection state. `ImageInputProbe.inspect` returns bounded content evidence, not execution admission: unknown, truncated, damaged, unsupported and recognized headers are distinct. Its mode mapping is an app adapter, and native image validators remain authoritative; changing converter mode is an explicit user action with the same URI and a new preview. The current two JVM library boundaries and read-only inventory are unaffected; no `:firmware` or G2 abstraction is created merely for UX.

### G2 operation evidence foundation (inventory vertical slice)

The previous `startOperation` is shared by Quick/Mass, terminal remote commands, Sideload, ADB transfer and tools; it admits the resource, creates a lazy service job, persists a presentation checkpoint and starts the foreground service. Local terminal and image tools have separate execution lifetimes. `finishServiceOperation` previously initialized a successful outcome even before a block reported an explicit result, and the final UI projection could precede checkpoint synchronization. The migration deliberately does not change write semantics or the independent file/converter runners in this slice.

```
GUI Refresh / terminal :inventory refresh
    -> DeviceViewModel.startOperation (existing admission monitor, exact lease)
    -> FlashOperationService foreground acknowledgement / service-owned Job
    -> InventoryOperationEvidence (worker, new operation + attempt binding)
       -> :engine OperationLedger (durable typed milestones)
       -> app-private FileOperationEventJournal (bounded length + CRC + force)
       -> :device FastbootInventoryReader (read-only existing protocol port)
    -> publish only after durable read evidence and current lease check
    -> Operation Center / terminal and existing presentation checkpoint
```

`:inventory` remains a cached read, not another executor or disk query. `:engine` owns the pure evidence reducer and identities, not USB, file I/O or Android; the app adapter persists evidence and the existing owner still holds the resource through drain. The operation ID is the service UUID, an independent attempt UUID identifies the read, and a process instance ID plus connection generation identifies its context. Stale keys cannot record a fact in another attempt; this bookkeeping identity never substitutes for the exact live device lease. No extra reads, wire callbacks, device-write APIs or worker queue are added.

Begin (reservation) and started are distinct; cancellation is a request, not completion. Partial, unavailable, cancelled, transport loss/unknown and complete read are distinct evidence. The synthetic composite-operation reducer also distinguishes transfer, intent, sent, acknowledgment, rejection and independent verification; acknowledgement is not independent verification. These states are tested without a physical command. Actual write, compound operation execution and resume policy are not migrated.

The append-only v1 journal records opaque IDs, event sequence and typed evidence, not command strings, raw tokens, partition names, URIs or device data. It is app-private, limited to 4 MiB / 8192 records; validation checks bounded framing and CRC, plus semantic transitions. On damage, unsupported format, full storage or sync failure it does not truncate/replay or present a new unconfirmed success. A restarted process inspects valid evidence; a begun but unstarted read and an interrupted read differ. History is evidence only; no restored inventory authorizes a write. The existing last-operation properties remain the UI projection for all old paths, with a dedicated schema 2 and required marker requiring matching G2 evidence for recovered inventory success. Schema 1 legacy records remain unchanged; a missing/invalid schema 2 marker is rejected rather than demoted to legacy. Retention/compaction, export UI and migrating legacy checkpoints need a separate gate; the pilot does not promise unlimited history or battery-power-loss directory durability. Progress samples are bounded in-memory evidence, not synced per byte or used as a terminal receipt.

The alternatives considered were a wholesale replacement of the service and resource owner (rejected: simultaneous lifecycle/transport risk), wrapping every old operation with a default success marker (rejected: no new proof), and this incremental vertical slice (chosen). File storage errors must be visible and prevent I/O or publication, not be swallowed. Tests use synthetic write facts, real multithreading and separate process failure where available. Hardware acceptance remains pending.


The council compared a thin wrapper without ownership (rejected as no architectural improvement), the three-module read-only slice (chosen), and immediate wholesale transport/JNI/Android extraction (deferred due to tightly coupled locks, ABI packaging and parity risks). Future extraction should follow small, reversible vertical scenarios with one owner, not file-count targets.

Gate before new operation work:

1. Same semantic facts from GUI and the explicit terminal inventory view; one owner, one shared result, cancellation/stale generation cannot publish.
2. Fake transport records only approved read-only requests; no commands that change a device, no automatic extra requests. Distinguish partial, empty/unsupported, failure, timeout and disconnected outcomes; no guessed slot or false success.
3. No new Android dependency in :engine or cycles; preserve existing regression suite. New module test tasks and reports must be required in CI when they exist.
4. App and test APK identities must match the isolated preview package; API26/API34 and all existing checks pass on the same candidate SHA. Any actual device testing is separate.
5. Reject the design if it requires a second live session, duplicates the journal/operation executor or merely wraps all of the old monolith. Stop at this gate before migrating any real write-capable path.

## Measurement and rollback

Baseline data already exists for exact control CI and signed release in [STATUS.md](STATUS.md). Measure preview APK bytes, JVM/native/emulator results and CI duration for the exact run. Startup/RSS, frame times and physical throughput need a matched repeatable device setup; they are not yet measured for the preview. Keep Linux/virtual tests, emulator tests and real device tests distinct. Roll back each experimental commit independently; do not merge or publish this branch as a release. Preserve main, release tags, user data and source provenance.

### Stage 3.1 — two read-only operation types, retained evidence storage

The second vertical slice is local file SHA-256 through Android SAF, with an optional expected digest. It does not open a device transport, execute a shell command, stage an image or mutate the source. A bounded streaming adapter counts actual `Long` bytes, handles nonseekable/short reads, checks known-size consistency, and closes the stream before recording a terminal hash receipt. Computing a digest without a supplied reference is **not** verification; exact match and mismatch are distinct. Byte count, actual digest and optional expected digest are committed in one typed frame. Timestamps are present on new v2 event records; legacy v1 remains readable with unknown time. The frame format remains compatible. No new firmware module or native dependency is needed for this slice.

The local controller is process-owned, not Activity-owned; the same admission monitor prohibits overlapping local hash and device service operations. The existing connectedDevice foreground-service type remains unchanged; local hashing does not pretend to own USB and does not request another foreground-service privilege. It may run while the process survives backgrounding; OS termination must be recovered as evidence, not resumed. The local form and history are projections; no second transport owner or write path is introduced. History reads are off the UI thread, bounded, and must not present an active attempt as recovered. The shared ledger is used by both inventory and hash. Inventory startup matches the exact operation ID even if a newer local read exists.

Storage choice: keep the v1 length/CRC file envelope rather than introduce a database migration. A stable app-private `.owner` lock and two-state evidence marker protect the entire validation/atomic-replacement sequence; initial nonempty evidence is forced before acknowledgment. A lost, zeroed or header-only journal after a committed record is distinguishable from fresh initialization while the marker survives. Total loss of application data (including the marker) is not detectable. The validated-tail cache uses file identity, size and modification time to avoid rereading old records on every append under the cooperating-owner protocol. Read/recovery/maintenance still verify every frame; arbitrary external same-metadata changes are not a supported writer protocol.

At capacity retain all unfinished, uncertain and modeled-write attempts and the 64 most recent settled read attempts, then include the incoming record in one fully validated atomic replacement. Incomplete staging is never authority; an error leaves the previous file intact. Active/staging bounds are 4 MiB each, 8192 events per authoritative file. No unbounded archive, automatic deletion of unresolved evidence, or replay. If all protected evidence alone fills capacity, admission of new journaled reads fails closed; other legacy app functions remain separate. A verified export/explicit administrative resolution path and full power-loss guarantees are further gates before real mutation migration. History UI shows recent retained receipts, not an unlimited audit trail. The application cannot distinguish deliberate deletion of both journal and independent marker from pristine installation.

The alternative segment chain reduces rewrite size but requires a manifest, crash ordering and an unresolved-history policy; SQLite provides transactions and indexed reads but would require a new migration/semantic-validation boundary. Neither removes the finite-storage dilemma for protected evidence. Keep the existing module graph, codec tests, API26/34 tests, strict source guards and no-real-write invariant. The experimental CI adds external host-driven process termination of the preview emulator app at durable stream/receipt barriers; each relaunch inspects evidence without replay. Physical acceptance remains separate.
