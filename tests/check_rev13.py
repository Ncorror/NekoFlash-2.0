#!/usr/bin/env python3
"""REV13: audited Fastboot SAF fd path, preserves original native transfer safety."""
from pathlib import Path
import hashlib
import subprocess

root = Path(__file__).resolve().parents[1]
subprocess.run(['python3', str(root/'tests/check_rev12.py')], cwd=root, check=True)
base = root/'app/src/main'
jvm = base/'java/ru/forum/adbfastboottool'
fastboot_file = jvm/'FastbootProtocol.kt'
native_file = base/'cpp/native_usbfs.cpp'
backend_file = jvm/'NativeUsbfsBackend.kt'
main = (jvm/'MainActivity.kt').read_text()
vm = (jvm/'DeviceViewModel.kt').read_text()
fastboot = fastboot_file.read_text()
native = native_file.read_text()
backend = backend_file.read_text()
firmware = (jvm/'FirmwareSource.kt').read_text()

def git_blob(path):
    data = path.read_bytes()
    return hashlib.sha1(b'blob ' + str(len(data)).encode() + b'\0' + data).hexdigest()

# Preserve REV13's byte-exact Fastboot transfer safety: REV29 permits ONE
# exact, narrowly scoped terminal empty-read-wait change only. Restore the
# original terminal block in memory and compare the full blob to REV13 SHA.
# Any other FastbootProtocol change (especially DATA/USB paths) still fails.
# REV41 changes only the post-DATA final-response wait in downloadAndRun.
# Undo that exact reviewed block *before* the original REV13+REV29 blob
# verification. Every other FastbootProtocol byte is still guarded.
rev41_original = "        val downloadDone = readUntilFinal(30000) ?: return false"
rev41_replacement = "        // The device can send INFO fragments before the final OKAY/FAIL.\n        // Keep the same 30-second overall budget as the flash path, but\n        // poll in cancellable slices rather than one long USB read.\n        val downloadDone = readUntilFinalWithRetry(\n            singleReadTimeoutMs = FastbootPostDownloadWaitPolicy.READ_SLICE_MS,\n            maxTotalTimeMs = FastbootPostDownloadWaitPolicy.FINAL_TIMEOUT_MS\n        ) ?: return false"
if rev41_replacement in fastboot:
    section = fastboot.split('fun downloadAndRun(file: File, commandAfterDownload: String)')[1].split('fun stageAndOemUnlockDetailed(')[0]
    assert section.count(rev41_replacement) == 1
    assert (jvm/'FastbootPostDownloadWaitPolicy.kt').is_file()
    assert (root/'app/src/test/java/ru/forum/adbfastboottool/FastbootPostDownloadWaitPolicyTest.kt').is_file()
    protected_fastboot = fastboot.replace(rev41_replacement, rev41_original, 1)
else:
    protected_fastboot = fastboot
# Stage 3 changes the destination of host-internal error text (not the deadline,
# USB write, or requirement to leave an unanswered device state unconfirmed).
# Keep the entire audited snapshot byte-pinned as well as the earlier checks.
stage3_failure_blob = '78af3939194662fa898118f74d72ca3022afb49a'
stage4_fastboot_blob = '753ee4cdb528c8d34f6ff43bd7a4c00fb31a4266'
# Stage 5: exact reviewed snapshot; all Stage 4 safety assertions remain active.
stage5_fastboot_blob = '53a66ff618638a18d9c22534432a1ba9862369b9'
stage0_fastboot_blob = 'e7a523556c8f61fa9a219f3e6c6dfcc39e71a5bc'
reviewed_tools_fastboot_blob = 'f7c1dd2a5476080746d9c526105af59e68acee36'
# Pilot 1: byte-pinned inventory-only adapter, same full SAF/DATA guards.
pilot_inventory_fastboot_blob = 'e18a004679dec6b784d30a75b14853af2e4fc5dc'
stage3_fastboot = git_blob(fastboot_file) in {stage3_failure_blob, stage4_fastboot_blob, stage5_fastboot_blob, stage0_fastboot_blob, reviewed_tools_fastboot_blob, pilot_inventory_fastboot_blob}
if stage3_fastboot:
    old_sink = '                onLog("❌ $message. USB OUT completed; no final OKAY/FAIL was received. Device state is UNCONFIRMED; do not resend the command.")'
    new_sink = old_sink.replace('onLog(', 'reportSessionDetail(', 1)
    assert protected_fastboot.count(new_sink) == 1
    protected_fastboot = protected_fastboot.replace(new_sink, old_sink, 1)
    assert 'onSessionFailure?.invoke(incident)' in fastboot
    assert (root/'app/src/test/java/ru/forum/adbfastboottool/P1IndependentFastbootWireTest.kt').is_file()

# REV81 tight, exact reverse-transform for a diagnostics-only correction. The
# terminal deadline, USB command writes and data path remain guarded by REV13.
# Any unexpected edit to this classifier or message still fails byte hash.
rev81_timeout_message = "                onLog(\"❌ $message. USB OUT completed; no final OKAY/FAIL was received. Device state is UNCONFIRMED; do not resend the command.\")"
rev81_original_message = "                onLog(\"❌ $message\")"
rev81_reason_guard = "            FastbootTerminalWaitPolicy.isUnansweredTerminalCommand(reason) ||\n                \"read failed\" in lower || \"response timeout\" in lower || \"wait\" in lower -> BrokenReasonCode.USB_IN_TIMEOUT"
rev81_original_reason_guard = "            \"read failed\" in lower || \"response timeout\" in lower || \"wait\" in lower -> BrokenReasonCode.USB_IN_TIMEOUT"
assert protected_fastboot.count(rev81_timeout_message) == 1
assert protected_fastboot.count(rev81_reason_guard) == 1
protected_fastboot = protected_fastboot.replace(rev81_timeout_message, rev81_original_message, 1)
protected_fastboot = protected_fastboot.replace(rev81_reason_guard, rev81_original_reason_guard, 1)
assert (jvm/'FastbootTerminalWaitPolicy.kt').is_file()
assert (root/'app/src/test/java/ru/forum/adbfastboottool/FastbootTerminalWaitPolicyTest.kt').is_file()

# REV92 changes only human-readable wait status. Reverse both exact substitutions
# before the frozen transport blob check; no deadline/read/write behavior is exempted.
rev92_terminal_wait = '                    onLog(FastbootTerminalWaitPolicy.waitMessage(clean, elapsedSec))'
rev92_terminal_original = '                    onLog("⏳ Fastboot is waiting for a response... ${elapsedSec} sec")'
rev92_shared_wait = '                    onLog(FastbootTerminalWaitPolicy.waitMessage(lastCommandName, elapsedSec))'
rev92_shared_original = '                    onLog("⏳ Waiting for device response... ${elapsedSec} sec")'
assert protected_fastboot.count(rev92_terminal_wait) == 1
assert protected_fastboot.count(rev92_shared_wait) == 1
protected_fastboot = protected_fastboot.replace(rev92_terminal_wait, rev92_terminal_original, 1)
protected_fastboot = protected_fastboot.replace(rev92_shared_wait, rev92_shared_original, 1)
policy = (jvm/'FastbootTerminalWaitPolicy.kt').read_text()
assert 'fun waitMessage(command: String?, elapsedSec: Long): String' in policy

# Mi Unlock staging alone now uses a tested typed result; existing DATA/USB adapters are retained.
# Pin the complete reviewed protocol snapshot, including every unchanged transport byte.
mi_unlock_terminal_blob = 'd2a7a89c8a85863313aa4b45418621141374f4ed'
reviewed_dead_parser_cleanup_blob = '830fc2b1dd1dbc9127a002f202e2c681b5351ec3'
# Beta1 P1: reviewed exact targets, prepared descriptor use and complete-fetch verification.
p1_fastboot_blob = 'e2590038ca7ada32189dd14ca0bdf832cfb911e4'
if git_blob(fastboot_file) not in {stage3_failure_blob, stage4_fastboot_blob, stage5_fastboot_blob, stage0_fastboot_blob, reviewed_tools_fastboot_blob, pilot_inventory_fastboot_blob, p1_fastboot_blob, '2b824e0ae6df1ef6dea7f608d5c048dec17a70bf', mi_unlock_terminal_blob, reviewed_dead_parser_cleanup_blob}:
    rev29_block = "        // Driver read failures can return immediately. Use monotonic time\n        // for the 120-second deadline and a short cancellable backoff on empty\n        // responses; do not resend commands or alter raw response logging.\n        val startedNs = System.nanoTime()\n        var infoLines = 0\n        var lastWaitLogSec = 0L\n\n        while (!cancelled) {\n            val elapsedMs = FastbootTerminalWaitPolicy.elapsedMs(startedNs, System.nanoTime())\n            if (elapsedMs >= FastbootTerminalWaitPolicy.COMMAND_DEADLINE_MS) {\n                val message = \"Terminal Fastboot command timed out: $clean\"\n                onLog(\"❌ $message\")\n                markSessionBroken(message)\n                return@withLock false\n            }\n\n            val readStartedNs = System.nanoTime()\n            val packet = readPacket(2000)\n            if (packet == null) {\n                val readFinishedNs = System.nanoTime()\n                val afterReadMs = FastbootTerminalWaitPolicy.elapsedMs(startedNs, readFinishedNs)\n                val elapsedSec = afterReadMs / 1000\n                if (elapsedSec / 10 != lastWaitLogSec / 10) {\n                    onLog(\"⏳ Fastboot is waiting for a response... ${elapsedSec} sec\")\n                    lastWaitLogSec = elapsedSec\n                }\n                val remainingMs =\n                    (FastbootTerminalWaitPolicy.COMMAND_DEADLINE_MS - afterReadMs).coerceAtLeast(0L)\n                val backoffMs = FastbootTerminalWaitPolicy.retryDelayMs(\n                    readFinishedNs - readStartedNs, remainingMs\n                )\n                if (backoffMs > 0L && !cancelled) {\n                    try {\n                        Thread.sleep(backoffMs)\n                    } catch (_: InterruptedException) {\n                        Thread.currentThread().interrupt()\n                        onLog(\"⚠️ Fastboot terminal wait interrupted\")\n                        return@withLock false\n                    }\n                }\n                continue\n            }\n\n"
    rev13_block = "        val startedMs = System.currentTimeMillis()\n        var infoLines = 0\n        var lastWaitLogSec = 0L\n\n        while (!cancelled) {\n            val elapsedMs = System.currentTimeMillis() - startedMs\n            if (elapsedMs >= 120_000L) {\n                val message = \"Terminal Fastboot command timed out: $clean\"\n                onLog(\"❌ $message\")\n                markSessionBroken(message)\n                return@withLock false\n            }\n\n            val packet = readPacket(2000)\n            if (packet == null) {\n                val elapsedSec = elapsedMs / 1000\n                if (elapsedSec / 10 != lastWaitLogSec / 10) {\n                    onLog(\"⏳ Fastboot is waiting for a response... ${elapsedSec} sec\")\n                    lastWaitLogSec = elapsedSec\n                }\n                continue\n            }\n\n"
    assert protected_fastboot.count(rev29_block) == 1, "Unexpected Fastboot terminal patch"
    protected_source = protected_fastboot.replace(rev29_block, rev13_block, 1).encode("utf-8")
    protected_hash = hashlib.sha1(
        b"blob " + str(len(protected_source)).encode() + b"\0" + protected_source
    ).hexdigest()
    assert protected_hash == '2b824e0ae6df1ef6dea7f608d5c048dec17a70bf', (
        "FastbootProtocol changed outside the audited REV29 terminal wait block"
    )
if git_blob(fastboot_file) in {reviewed_dead_parser_cleanup_blob, p1_fastboot_blob, stage3_failure_blob, stage4_fastboot_blob, stage5_fastboot_blob, stage0_fastboot_blob, reviewed_tools_fastboot_blob, pilot_inventory_fastboot_blob}:
    assert 'parseFastbootDataSize' not in fastboot, 'Unused legacy DATA-size parser returned'

assert git_blob(native_file) == 'fa4d1fc97e39c7ef598037281bae39fba0c48d97'
assert git_blob(backend_file) == '9cb1de4aebdf9a680f2a468c739d2324e4f59dfd'

# REV21 exposes the existing download limit to the host plan without changing DATA transfer.
# REV19 re-audits serial binding and the optional native total deadline.
# REV18 fetch integrity and literal targets remain covered.
# File APIs remain valid for terminal, Mass Flash and Mi Unlock.
assert 'fun flashPartitionDetailed(partition: String, file: File): FlashResult' in fastboot
assert 'flashPartitionDetailedInternal(partition, file, file.name, file.length(), null)' in fastboot
if git_blob(fastboot_file) in {p1_fastboot_blob, stage3_failure_blob, stage4_fastboot_blob, stage5_fastboot_blob, stage0_fastboot_blob, reviewed_tools_fastboot_blob, pilot_inventory_fastboot_blob}:
    assert 'transferDownloadPayload(file, "flash:$normalizedPartition", imageSize, prepared, sourceFd)' in fastboot
    assert 'withPayloadChannel(file, prepared)' in fastboot
else:
    assert 'transferDownloadPayload(file, "flash:$normalizedPartition")' in fastboot
assert 'fun runFlash(partition: String, file: File, slot: String? = null, expectedSerial: String? = null)' in vm
assert 'fun runFastbootDownloadAndRun(file: File, commandAfterDownload: String, expectedSerial: String? = null)' in vm

# Direct SAF requires native support and a read-only seekable descriptor, not a
# silent fallback to a different USB DATA transport or a workspace copy.
if git_blob(fastboot_file) in {p1_fastboot_blob, stage3_failure_blob, stage4_fastboot_blob, stage5_fastboot_blob, stage0_fastboot_blob, reviewed_tools_fastboot_blob, pilot_inventory_fastboot_blob}:
    prepared = (jvm/'PreparedFlashSource.kt').read_text()
    assert 'source.open(resolver)' not in fastboot and 'source.open(app.contentResolver)' in vm
    assert 'open().use { source ->' in prepared
    assert prepared.index('snapshot.write(block)') < prepared.index('FastbootFlashImage.prepare(opened,')
    assert 'ParcelFileDescriptor.dup(prepared.fileDescriptor)' in fastboot and 'return descriptor.use {' in fastboot
    assert 'if (prepared != null) return read(prepared.channel)' in fastboot
    assert 'proto.flashPartitionDetailed(partition, prepared)' in vm
else:
    assert 'source.open(resolver)' in fastboot
    assert 'return reader.use { opened ->' in fastboot
assert 'dataTransportMode != DataTransportMode.NATIVE_USBFS' in fastboot
assert 'transferDownloadPayloadNativeUsbfs(' in fastboot
assert 'sourceFd ?: -1' in fastboot
assert 'override val nativeFd: Int = descriptor.fd' in firmware
assert 'provider.openFileDescriptor(uri, "r")' in firmware

assert 'payloadFd: Int = -1' in backend
assert 'payloadFile?.absolutePath' in backend
assert 'payloadSizeBytes: Long = -1L' in backend
assert 'nativeBulkOutUrb(' in backend
assert 'jint supplied_payload_fd' in native
assert 'const int duplicated_fd = dup(supplied_payload_fd)' in native
assert 'payload_fd.reset(duplicated_fd)' in native
assert 'fstat(payload_fd.get(), &payload_stat)' in native
assert 'pread_exact(' in native
assert 'PendingUrbOwnershipGuard pending_urb_guard(slots)' in native
assert 'USBDEVFS_DISCARDURB' in native and 'USBDEVFS_REAPURBNDELAY' in native
assert 'poison_backend_noexcept()' in native

# Direct device document selection, preserving the workspace and exact reviewed targets.
assert 'registerQuickImageLauncher()' in main
assert 'startQuickImageDocumentPicker()' in main
assert 'readImageSelection("quick", result.data)' in main
assert 'ready(FirmwareSource.SafDocument(uri, name, metadata.bytes))' in main
assert 'documentLoads.read(key, uri, failed = {' in main
assert 'quickReadProblem = FilePickerProblem.UNREADABLE' in main
assert 'quickReadProblem = FilePickerProblem.restore(' in main
assert 'outState.putString("selection.quickProblem", quickReadProblem?.name)' in main
reader = (root/'app/src/main/java/ru/forum/adbfastboottool/DocumentSelectionReader.kt').read_text()
assert 'withContext(Dispatchers.IO)' in reader
assert 'arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null, signal' in reader
assert 'viewModel.selectQuickFlashSource(FirmwareSource.SafDocument' in main or 'viewModel.selectQuickFlashSource(source)' in main
assert 'val reviewedSource = withContext(Dispatchers.IO) { selection.source() }' in main
assert 'viewModel.previewQuickFlashTargets(proto, partition, chosenSlot)' in main
assert 'viewModel.runFlash(partition, reviewedSource, chosenSlot, expectedSizeBytes = selection.expectedSizeBytes, reviewed = receipt, consumeSelection = selection)' in main
assert '!reviewed.matches(proto, targets)' in vm
assert 'viewModel.runFlash(target, source, request.slot, expectedSizeBytes = bytes, reviewed = review)' in main
assert 'viewModel.runSafBoot(source, bytes, request.session)' in main
assert 'downloadAndRunInternal(null, prepared.displayName, prepared.sizeBytes, "boot", prepared' in fastboot
assert 'viewModel.addFlashQueueSources(mapped)' in main
assert 'Intent.ACTION_OPEN_DOCUMENT' in main
assert 'private fun chooseImageSource(' not in main and 'private fun showFileSelector(' not in main
assert 'private val folderName = "NekoFlash"' in main
print('PASS REV13: direct SAF via Native USBFS dup(fd), original File and URB safety, RU/EN')

if git_blob(fastboot_file) in (stage4_fastboot_blob, stage5_fastboot_blob, stage0_fastboot_blob, reviewed_tools_fastboot_blob, pilot_inventory_fastboot_blob):
    assert 'sessionState == SessionState.AWAITING_COMMAND_FINAL' in fastboot
    assert 'rebootDetach.accepted(command)' in fastboot
    assert 'transactionLock.tryLock(10, java.util.concurrent.TimeUnit.SECONDS)' in fastboot
    assert 'onWritingPartition(normalizedPartition)' in fastboot
    assert (root/'app/src/test/java/ru/forum/adbfastboottool/FastbootRebootDetachTest.kt').is_file()
