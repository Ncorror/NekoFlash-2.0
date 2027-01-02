#!/usr/bin/env python3
"""No Android SDK needed: order/duplicate/limit invariants for the approved mass-flash queue."""
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[1]
subprocess.run(['python3', str(root/'tests/check_rev6.py')], cwd=root, check=True)
policy = (root/'app/src/main/java/ru/forum/adbfastboottool/FlashOperationDraft.kt').read_text()
vm = (root/'app/src/main/java/ru/forum/adbfastboottool/DeviceViewModel.kt').read_text()
assert 'MAX_QUEUE_ITEMS' not in policy, 'Legacy queue cap must not truncate the operator plan'
assert '.take(FlashOperationDraftPolicy.MAX_QUEUE_ITEMS)' not in policy
assert 'draft.items.forEach { existing -> next[existing.partition] = existing }' in policy
# Audit the edited orchestration file as an explicit checkpoint, not an unguarded exception.
import hashlib
# Git blob identity pins the narrow orchestrator change; protocol files remain
# guarded by LEGACY-SOURCE-SHA256.json in REV5.
raw_vm = (root/'app/src/main/java/ru/forum/adbfastboottool/DeviceViewModel.kt').read_bytes()
expected_blob = 'b80db90bf4aa40edaa29d0dd6a70a698c5a06d45'
def git_blob_sha(data):
    return hashlib.sha1(b'blob ' + str(len(data)).encode() + b'\0' + data).hexdigest()

# The source file is pinned as a complete Git blob. A reviewed terminal
# extension is accepted below only with explicit admission, cancellation,
# workspace isolation, and confirmation invariants asserted.
vm_blob = git_blob_sha(raw_vm)
# Only the optional conversion options and their forwarding change in this VM.
if vm_blob == '92249045e4cc99073c3f44ab4df93d04db82ed91':
    baseline = raw_vm.replace(b'workspace: File, sparse: Boolean = false, outputName: String? = null, image: ImageTask? = null)', b'workspace: File)', 1)
    baseline = baseline.replace(b'workspaceImport.start(uri, workspace, sparse, outputName, image)', b'workspaceImport.start(uri, workspace)', 1)
    vm_blob = git_blob_sha(baseline)
    assert vm_blob == 'af70049f464786e62709e8ad5ff318be6f2443bf'


# REV31 allows ONE exact raw-shell evidence directory argument in the ADB
# constructor. Rebuild the old blob in memory; unrelated orchestration edits
# and changes elsewhere in DeviceViewModel must continue to fail this guard.
# REV51 reviews the complete DeviceViewModel snapshot with lossless
# persistent event logging. Pin the exact Git blob; unknown changes still fail.
rev51_lossless_vm_blob = '1c31cf4e1b024e3a602aa2445f8d8ebfc82ad9f3'
# REV52 review: only admission before FGS and Fastboot-plan mode check
# were added to this exact orchestrator blob. Unknown changes still fail.
rev52_admission_vm_blob = 'a0e2f3c6ef4271a124bcf80a7280d55edbb9de3b'
rev52_explicit_transport_vm_blob = '25c0302750d40cf713833339dc492289bbec3aae'
# REV55 reviews a narrow Sideload Recovery-transition postcondition with
# strict same-device and same-attempt binding. Pin the COMPLETE source blob.
rev55_recovery_transition_vm_blob = '34c22e904c731594084ccd725ffeb6516f235aa7'
# Narrow reviewed 11 Nov addition: non-destructive, connection-scoped Android
# release metadata fetch. Complete new blob remains pinned here.
rev56_android_release_vm_blob = '1c2f535d8a4b99baf9e30df180e5e75e1dd2eb36'
# REV57: preserve near-complete Sideload verification when Recovery USB detach
# races with the generic transport-shutdown cancellation path.
rev57_sideload_verdict_vm_blob = '9029971de3792a2a4ef04760e29b20fa8c5f412b'
# Mi Unlock diagnostics add connection-scoped error reporting to this exact blob.
mi_unlock_diagnostics_vm_blob = 'f408c6b03977b508de737183feaae869722a50bb'
# REV59: host-side stdout redirect; pin the entire reviewed ViewModel blob.
rev59_shell_redirect_vm_blob = '90bb79853e6221d20b9006477175c4ed35fa2e33'
# Local terminal commands share admission with USB and workspace operations.
local_terminal_vm_blob = 'f729ec96acd1b48a069df24390acf8dd8cde67e9'
# Local copies and overwrite confirmation survive an Activity configuration change.
retained_local_terminal_vm_blob = '5115ac3dbe1ea7c40a7122de33d921df10bcf082'
# Multi-file transfers, device file listing, Wireless debugging, and batch Mass Flash selection.
adb_workflows_vm_blob = '9a8a81aa6b4aaf9cd106f752195fd591455439c4'
# Queue slot selection and ordered physical flash targets.
mass_flash_slots_vm_blob = 'dbdd17dcec9508eb3831e0608d5fb8901f1c3699'
# EXEC-TEST welcome banner plus ViewModel-owned, confirmation-gated rm support.
merged_local_terminal_vm_blob = 'dfe58474085a5cb4678b56176d5b734007967f07'
# PR #108 review: propagate nonzero exit status without claiming false success.
reviewed_terminal_exit_vm_blob = 'f763572f3a83f76f26a13d9194d699fcaea0ad47'
# Combined Mass Flash and ADB workflows with the terminal changes on main.
integrated_workflows_vm_blob = 'c308da05c4846f6f308d6035e656fa9af726186e'
# Live slot resolution, Mass Flash plan/report, and ADB session and browser follow-ups.
workflow_followups_vm_blob = 'fdb0b9dbf32f44bdef2fc037aaa2abb221df9a3f'
# Reviewed merge of the workflow-followups source with the EXEC-TEST terminal/ROM-script source.
merged_workflows_terminal_vm_blob = 'ce79e1734ceac7e1dd6a00a1b0a7e4acdfe81658'
# Reviewed fix: the localized no-Fastboot string already contains its error label.
localized_transport_error_vm_blob = '0425e625bbb42988a046c274aca2d28ab54b2f19'
reviewed_kotlin_warning_cleanup_vm_blob = '928a7fc2118ac8962fbd7d8700cc56d61c4b41ff'
# Post-PR119 reviewed script safety changes; keep all previous integrity checks.
reviewed_script_stabilization_vm_blob = '3292fcf7217904e8cab7250b29edda389451486f'
native_device_shell_vm_blob = '3365c6ef56bcc35e2e3b67c300f7376757904856'
# Includes the wireless result callback and session-bound browser navigation.
# Beta1 P1: reviewed queue preflight, exact source pinning, service lifetime and transfer commit.
p1_stabilized_vm_blob = 'ecf32138f5222abd01e0cb14a677bda73ecb4da4'
# Stage 3: precise transport-operation receipts and localized failure routing; old guards still apply.
stage3_vm_blob = '4c9763ee60c249b51afd16167cde7ac6f8be8826'
# Stage 4: exact reviewed snapshot retains receipt, source, queue, and lifecycle guards.
stage4_vm_blob = '766c497d5b1ccbcc5df966990e28ddc4f5bfef1e'
# Stage 5: exact reviewed snapshot; all Stage 4 safety assertions remain active.
stage5_vm_blob = '4ad5eb5233b91d55cc6aad4c04d389c39eac3d36'
stage0_vm_blob = '4c39804d27c35efe3b80adbde2dc5f2f95f60c4d'
reviewed_tools_vm_blob = 'd78b696947e52d6abe91d39054962bd4e1ab8968'
# Pilot 1: byte-pinned inventory publication and existing owner binding; retain all prior guards.
pilot_inventory_vm_blob = '93d1431cde5027f171eb56e18c80f807ebf1feb4'
# Reviewed session-owner integration; retain complete snapshot and previous assertions.
stage22_session_vm_blob = '0f1f2c8b7d29a33e0a7a811ee1423b5826d40684'
# G2 read-only evidence integration; exact reviewed blob, all prior session and flash assertions retained.
g2_inventory_vm_blob = 'f35219b5a80490338408216b292073642dc97ce2'
# Stage 3.1 shared admission and local read-only hash; preserve all previous assertions.
g31_vm_blob = '56f85150b9a04466ccae27a4d16c17b75a5242f6'
terminal_shell_local_workspace_vm_blobs = (p1_stabilized_vm_blob, stage3_vm_blob, stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob, 'c0a2aae38657346749fd303f4652e8c98095169a', '6e882000b768dce9a2544c6565ba5b16200e0d0d', 'f5c49281e6a6a9c519a715a952e55cf228f76392',
    # Wireless error presentation and post-transfer receipts. Transport admission is unchanged.
    '28fdb36c55273d63bd1426e663e9d4f60dcd7098',
    # App-localized terminal clear notice on Android 8–12. Verify the one-line delta too.
    '5ba21289cfd81415ef3a6e83231e37dc169913f5',
    # Localized preview limit notice. No execution or transport change in the ViewModel.
    '763ba93f4c06a4dc9a1b9270e9c3dda980ab103d',
    # PTY session, live row and one-shot exit status. Keep all workspace/admission checks.
    'a1acad9bfa2fd6f71a90da71bd3886f717d8abbd',
    # Share an in-flight directory read only within one live ADB protocol and path.
    '40795775f049a1ea1d910a9cfc51793a5fa8d5eb',
    # Bilingual session messages. Preserve USB admission and issued command payloads.
    '30418df8ece27cf4717c79c9f140b8f3a1866801',
    # Clear script ownership on every completion and localize script confirmations.
    '8d9235f03c39c352b5663949d89f88d665099874',
    # One-shot restart notice, shared serial selection and localized diagnostics.
    '8fbfd7a68a9a682d388d6dd30f737493d16b37d8',
    # Copy the startup journal once and deliver UI snapshots outside the writer lock.
    '13491e14c06eb24a1c753e43b97bc904b9e78d93',
    # Track one-shot route/time and bind interrupts to the running owner.
    '32720660c7df2395f020f456457a1d3cbee95e81',
    # Local PTY prompt formatting and explicit missing-Bash result only.
    'd7d61710e07fee3ce87484621d14b3eab4b6b87d',
    # Wi-Fi reader EOF releases the current session. Preserve operation admission and USB errors.
    'd709847e114fdd33fb94528c0c1766194b451ac2',
    'af70049f464786e62709e8ad5ff318be6f2443bf')
if vm_blob in ('763ba93f4c06a4dc9a1b9270e9c3dda980ab103d', '5ba21289cfd81415ef3a6e83231e37dc169913f5'):
    before = raw_vm.replace(b'        truncationNotice = { TerminalWelcomeMessage.truncated(application) },\n',
                            b'', 1)
    assert git_blob_sha(before) == '5ba21289cfd81415ef3a6e83231e37dc169913f5'
    before = before.replace(b'appendTerminalLocked(TerminalWelcomeMessage.cleared(getApplication<Application>()))',
                            b'appendTerminalLocked(text(R.string.log_cleared))', 1)
    assert git_blob_sha(before) == '28fdb36c55273d63bd1426e663e9d4f60dcd7098'

workflow_followups_vm_blobs = (workflow_followups_vm_blob, merged_workflows_terminal_vm_blob, localized_transport_error_vm_blob, reviewed_kotlin_warning_cleanup_vm_blob, reviewed_script_stabilization_vm_blob, native_device_shell_vm_blob)
mass_flash_slots_vm_blobs = (mass_flash_slots_vm_blob, integrated_workflows_vm_blob)
terminal_exit_vm_blobs = tuple(blob for blob in (reviewed_terminal_exit_vm_blob, integrated_workflows_vm_blob, *workflow_followups_vm_blobs) if blob != native_device_shell_vm_blob)
shell_redirect_vm_blobs = (
    rev59_shell_redirect_vm_blob, local_terminal_vm_blob, retained_local_terminal_vm_blob,
    adb_workflows_vm_blob, mass_flash_slots_vm_blob, merged_local_terminal_vm_blob, *terminal_exit_vm_blobs,
    merged_workflows_terminal_vm_blob, localized_transport_error_vm_blob, reviewed_kotlin_warning_cleanup_vm_blob, reviewed_script_stabilization_vm_blob,
)
adb_operation_count = {
    adb_workflows_vm_blob: 8, mass_flash_slots_vm_blob: 8, integrated_workflows_vm_blob: 8,
    workflow_followups_vm_blob: 9, merged_workflows_terminal_vm_blob: 9,
    localized_transport_error_vm_blob: 9,
    reviewed_kotlin_warning_cleanup_vm_blob: 9,
    reviewed_script_stabilization_vm_blob: 9, native_device_shell_vm_blob: 9,
    **dict.fromkeys(terminal_shell_local_workspace_vm_blobs, 9),
}.get(vm_blob, 7)
# Mi Unlock terminal OKAY receipt; durable success before USB detach, exact reviewed snapshot.
mi_unlock_terminal_vm_blob = '50d14ede8d84159c93835ee82d29a9b930869ca2'
# Reviewed universal terminal navigation, private HOME, system shell, persisted binary mode, and foreground Fastboot script bridge.
terminal_shell_v2_vm_blob = '517359a09f5ca61de9f2e2cf7d226a51b6ad656c'
# Build fix: use the AndroidViewModel application context for the vbmeta cache.
terminal_shell_v2_cache_context_vm_blob = 'ef5bf1292287c16a5570d58e5fcf09ffe465c724'
terminal_shell_v2_vm_blobs = (
    terminal_shell_v2_vm_blob, terminal_shell_v2_cache_context_vm_blob, native_device_shell_vm_blob,
    merged_workflows_terminal_vm_blob, localized_transport_error_vm_blob, reviewed_kotlin_warning_cleanup_vm_blob, reviewed_script_stabilization_vm_blob,
    *terminal_shell_local_workspace_vm_blobs,
)
if vm_blob in (rev51_lossless_vm_blob, rev52_admission_vm_blob, rev52_explicit_transport_vm_blob, rev55_recovery_transition_vm_blob, rev56_android_release_vm_blob, rev57_sideload_verdict_vm_blob, mi_unlock_diagnostics_vm_blob, mi_unlock_terminal_vm_blob, *shell_redirect_vm_blobs, *terminal_shell_v2_vm_blobs):
    journal_body = vm.split('private fun logInternal(')[1].split('fun logFileOnly(')[0]
    if vm_blob in (stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob):
        assert 'appendCompactMessageLocked(message, declaredLevel, alreadyInResult)' in journal_body
        assert 'operationPanelAlerts.record(activeServiceOperation?.id, message, classification.level, alreadyInResult)' in vm
        assert 'appendRawToLogFile(formatLogLine(message))' in vm
    else:
        assert 'appendCompactMessageLocked(message, declaredLevel)' in journal_body
    assert 'if (duplicate)' not in journal_body
    assert 'recordDuplicateSuppressed()' not in journal_body
    if vm_blob in (rev52_admission_vm_blob, rev52_explicit_transport_vm_blob, rev55_recovery_transition_vm_blob, rev56_android_release_vm_blob, rev57_sideload_verdict_vm_blob, mi_unlock_diagnostics_vm_blob, mi_unlock_terminal_vm_blob, *shell_redirect_vm_blobs, *terminal_shell_v2_vm_blobs):
        admission = vm.split('private fun startOperation(')[1].split('val gen = operationGeneration.incrementAndGet()')[0]
        assert 'UsbOperationAdmission.allowed(' in admission
        assert 'FlashOperationService.submit' not in admission
        # A missing transport must stop the operation locally, in either app language.
        rejected = admission.split('if (!UsbOperationAdmission.allowed(', 1)[1]
        assert 'RequiredTransport.FASTBOOT -> text(R.string.error_no_fastboot)' in rejected
        assert 'RequiredTransport.ADB -> text(R.string.error_no_adb)' in rejected
        assert 'RequiredTransport.ANY_USB -> text(R.string.notice_no_transport)' in ' '.join(rejected.split())
        assert 'log(DiagnosticLogPolicy.Level.ERROR, text(R.string.notice_command_rejected,' in rejected
        assert rejected.rstrip().endswith('return null\n            }')
        assert 'requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT' in vm
        if vm_blob in (rev52_explicit_transport_vm_blob, rev55_recovery_transition_vm_blob, rev56_android_release_vm_blob, rev57_sideload_verdict_vm_blob, mi_unlock_diagnostics_vm_blob, mi_unlock_terminal_vm_blob, *shell_redirect_vm_blobs):
            expected_fastboot_calls = 13 if vm_blob in terminal_shell_v2_vm_blobs else 12
            assert vm.count('requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT') == expected_fastboot_calls
            assert vm.count('requiredTransport = UsbOperationAdmission.RequiredTransport.ADB') == adb_operation_count
            assert vm.count('startOperation(') == expected_fastboot_calls + adb_operation_count + 1
    if vm_blob in (rev55_recovery_transition_vm_blob, rev56_android_release_vm_blob, rev57_sideload_verdict_vm_blob, mi_unlock_diagnostics_vm_blob, mi_unlock_terminal_vm_blob, *shell_redirect_vm_blobs):
        policy_path = root/'app/src/main/java/ru/forum/adbfastboottool/SideloadRecoveryTransitionPolicy.kt'
        policy = policy_path.read_text()
        # Ensure the reviewed recovery switch cannot be promoted into a false
        # install SUCCESS, and is bound to the completed same-USB attempt.
        assert vm.count('observePendingSideloadRecoveryTransition(proto)') == 1
        assert 'sameUsbSerial = pending.serial != null && pending.serial == currentUsbSerial()' in vm
        assert 'OperationOutcomeKind.VERIFY_PENDING' in vm.split('private fun observePendingSideloadRecoveryTransition(')[1].split('private fun verifyPendingSideloadIfReady(')[0]
        assert 'before.vendorId == after.vendorId' in policy
        assert 'before.deviceCodename.equals(after.deviceCodename, true)' in policy
        assert 'before.productName.equals(after.productName, true)' in policy
        assert 'transferFinished' in policy
        assert 'fun sideloadZip(' in (root/'app/src/main/java/ru/forum/adbfastboottool/AdbProtocol.kt').read_text()
    if vm_blob in (rev56_android_release_vm_blob, rev57_sideload_verdict_vm_blob, mi_unlock_diagnostics_vm_blob, mi_unlock_terminal_vm_blob, *shell_redirect_vm_blobs):
        probe = 'proto.captureShellCommand("getprop ro.build.version.release"'
        assert vm.count(probe) == 1
        if vm_blob in workflow_followups_vm_blobs:
            connect = vm.split('private fun connectAdbLocked(')[1].split('private suspend fun awaitNativeUsbfsIdle')[0]
            assert connect.index(probe) < connect.index('_connectionState.postValue(ConnectionState.ADB)')
        assert 'proto.peerMode == AdbProtocol.PeerMode.DEVICE' in vm
        assert 'generation == connectionGeneration.get()' in vm
        assert vm.count('_adbAndroidRelease.postValue(null)') >= 3
        assert '_adbAndroidRelease.postValue(release)' in vm
    if vm_blob in (rev57_sideload_verdict_vm_blob, mi_unlock_diagnostics_vm_blob, mi_unlock_terminal_vm_blob, *shell_redirect_vm_blobs, *terminal_shell_v2_vm_blobs):
        finish = vm.split('private fun finishServiceOperation(')[1].split('private fun releaseOperationWakeLock(')[0]
        assert 'reported is OperationOutcome.VerifyPending -> reported' in finish
        assert finish.index('reported is OperationOutcome.VerifyPending -> reported') < finish.index('cause is CancellationException')
    if vm_blob in shell_redirect_vm_blobs or vm_blob in terminal_shell_v2_vm_blobs:
        assert 'fun runAdbShell(command: String, redirect: AdbProtocol.ShellRedirect? = null)' in vm
        assert vm.count('AdbProtocol.ShellRedirect') == 1
        assert vm.count('redirect = redirect') == 1
        assert vm.count('requiredTransport = UsbOperationAdmission.RequiredTransport.ADB') == adb_operation_count
    if vm_blob in terminal_shell_v2_vm_blobs:
        local_shell = (root/'app/src/main/java/ru/forum/adbfastboottool/LocalShell.kt').read_text()
        assert 'initialHome = localTerminalHome' in vm
        if vm_blob == native_device_shell_vm_blob:
            assert 'private val transcript = TerminalTranscript().apply {' in vm
            assert 'initialLines = emptyList<String>()' in vm
            assert 'onShellOutput = ::appendLocalTerminalOutput' in vm
            assert 'terminalPreferences' not in vm
            assert 'device_binaries_enabled' not in vm
            assert 'NEKO_USE_DEVICE_BINARIES' not in vm
            assert 'TerminalWelcomeMessage.build(application)' in vm
            assert 'internal fun logLocalTerminal(message: String) = log("> $message")' in vm
        elif vm_blob in terminal_shell_local_workspace_vm_blobs:
            assert 'val transcript = TerminalTranscript().apply {' in vm
            assert 'initialLines = emptyList<String>()' in vm
            assert 'line = if (explicitLocal) "local $command" else command' in vm
            assert 'onShellOutput = { line ->' in vm and 'logLocalTerminal("[Local] $line")' in vm
            assert 'output.lines.forEach { logLocalTerminal("[Local] $it") }' in vm
            assert 'TerminalWelcomeMessage.build(application)' in vm
            assert 'internal fun logLocalTerminal(message: String) = log("> $message")' in vm
        else:
            assert 'initialDeviceBinariesEnabled = terminalPreferences.getBoolean("device_binaries_enabled", false)' in vm
            assert 'putBoolean("device_binaries_enabled", enabled)' in vm
            assert 'TerminalWelcomeMessage.build(application, deviceBinariesEnabled = localShell.isDeviceBinariesEnabled)' in vm
        assert 'fun configureHome(homeDirectory: File, publicWorkspace: File?)' in local_shell
        assert 'Files.createSymbolicLink(alias.toPath(), shared.toPath())' in local_shell
        assert 'internal fun submitLocalTerminalScriptCommand(' in vm
        assert 'prepareFastbootSession = false' in vm
        assert 'requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT' in vm
        if vm_blob in (p1_stabilized_vm_blob, stage3_vm_blob, stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob):
            assert 'callbackLifetime: Job' in vm and 'lifetime.ensureActive()' in vm
            assert 'cancelUiOwnedTerminalJobs()' in vm and 'cancelActiveOperation()' in vm
            assert 'localScriptExecutionActive' not in vm
        else:
            assert 'localScriptExecutionActive' in vm and 'cancelActiveOperation()' in vm
        assert 'private val localTerminalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)' in vm
        assert 'confirmDelete = ::requestLocalDelete' in vm
        assert 'FastbootVbmeta.createPatchedCopy(' in vm
        assert 'values[index] == "--disable-verity"' in vm
        assert 'values[index] == "--disable-verification"' in vm
        assert 'FastbootShellBridge' in vm
        start_operation = vm.split('private fun startOperation(')[1].split('/** Persist the received terminal result')[0]
        assert start_operation.count('): ServiceOwnedOperation? {') == 1
        assert '): Boolean {' not in start_operation
        assert 'return false\n                return null' not in start_operation
        assert 'return true\n            return task' not in start_operation
        assert start_operation.count('return task') == 1
        if vm_blob in (localized_transport_error_vm_blob, reviewed_kotlin_warning_cleanup_vm_blob, reviewed_script_stabilization_vm_blob):
            assert 'log(DiagnosticLogPolicy.Level.ERROR, "$reason Command was not sent.")' in start_operation
            assert 'log(DiagnosticLogPolicy.Level.ERROR, "ERROR: $reason Command was not sent.")' not in start_operation
        script_submit = vm.split('internal fun submitLocalTerminalScriptCommand(')[1].split('private suspend fun requestLocalOverwrite(')[0]
        assert script_submit.index('val started = startOperation(') < script_submit.index('if (!started) localScriptServiceOwned = false')
        assert script_submit.index(') {') < script_submit.index('if (!started) localScriptServiceOwned = false')
        assert '} != null\n            if (!started) localScriptServiceOwned = false' in script_submit
    if vm_blob in (merged_local_terminal_vm_blob, reviewed_terminal_exit_vm_blob):
        assert vm.count('requiredTransport = UsbOperationAdmission.RequiredTransport.ADB') == adb_operation_count
    if vm_blob in (merged_local_terminal_vm_blob, *terminal_exit_vm_blobs):
        assert 'internal val localShell = LocalShell { StatFs(it.absolutePath).availableBytes }' in vm
        assert 'TerminalWelcomeMessage.build(application).forEach(::append)' in vm
        assert 'private val localTerminalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)' in vm
        assert 'private suspend fun requestLocalDelete(file: File): Boolean' in vm
        assert 'confirmDelete = ::requestLocalDelete' in vm
        local_admission = vm.split('internal fun launchLocalTerminalCommand(')[1].split('internal fun cancelLocalTerminalCommand()')[0]
        assert 'localTerminalOperation != null' in local_admission
        assert 'hasUnfinishedUsbOperation()' in local_admission
        assert 'workspaceImport.isBusy' in local_admission
        assert 'internal fun answerLocalDelete(request: LocalDeleteRequest, delete: Boolean)' in vm
        if vm_blob in terminal_exit_vm_blobs:
            assert 'when (output.exitCode)' in vm
            assert '0 -> logLocalTerminal("✓ ' in vm
            assert '130 -> logLocalTerminal("! ' in vm
            assert 'R.string.local_terminal_exit_code' in vm
    if vm_blob in terminal_shell_local_workspace_vm_blobs:
        assert 'initialHome = localTerminalHome' in vm
        assert 'TerminalWelcomeMessage.build(application)' in vm
        assert 'private val localTerminalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)' in vm
        assert 'internal fun submitLocalTerminalCommand(raw: String, command: String, workspace: File?)' in vm
        assert 'line = if (explicitLocal) \"local $command\" else command' in vm
        assert 'onShellOutput = { line ->' in vm and 'logLocalTerminal(\"[Local] $line\")' in vm
        assert 'output.lines.forEach { logLocalTerminal(\"[Local] $it\") }' in vm
        assert 'confirmDelete = ::requestLocalDelete' in vm
    if vm_blob in (reviewed_kotlin_warning_cleanup_vm_blob, reviewed_script_stabilization_vm_blob, *terminal_shell_local_workspace_vm_blobs):
        assert 'setActiveOption!!' not in vm
        assert 'current?.outcome != OperationOutcomeKind.VERIFY_PENDING' not in vm
    if vm_blob == reviewed_script_stabilization_vm_blob:
        script = vm.split('private fun executeScriptFastbootCommand(')[1].split('internal fun submitLocalTerminalScriptCommand(')[0]
        assert 'executeFastbootHostPlan(proto, plan, sparseLimit, checkCancelled)' in script
        assert 'listOf("userdata", "cache")' not in script
        assert 'proto.resolveSlotPartitionTargets(partition, requestedSlot)' in script
        assert 'FastbootHostSyntax.compose(primary, wipe = true' in script
        assert 'listOf("reboot", "fastboot") -> "reboot:fastboot"' in script
        assert 'val targetPartitions = if (explicitTarget) listOf(partition)' in script
        assert 'FastbootVbmeta.createPatchedCopy(' in script
        assert 'flashImage(proto, targetPartition, FirmwareSource.WorkspaceFile' in script
        assert 'fun beginScriptOperation()' in script and 'proto.cancel()' in script
        assert 'firstFastbootFailure.compareAndSet(null,' in vm
        assert 'firstFastbootFailure.get()?.let {' in vm
        assert 'Script exit 0 is authoritative' in vm
        assert 'scriptGeneration == connectionGeneration.get()' in vm
        assert 'val outcome = when (verb)' in script
        assert 'if (setActiveRequested && outcome.exitCode == 0' in script
        assert 'executeScriptFastbootCommand(arguments, directory, proto, checkLocalSession)' in vm
        assert 'localFastboot === fastbootProtocol && localSession == connectionGeneration.get()' in vm
elif vm_blob != expected_blob:
    reviewed_change = (
        b'                keyDirectory = adbKeyDir,\n'
        b'                // The exact binary shell streams live beside the public\n'
        b'                // compact/trace logs, so a tester can include them in a ZIP.\n'
        b'                // No rotation, sanitization or automatic pruning of raw bytes.\n'
        b'                rawShellLogsDir = File(workspaceRoot ?: getApplication<Application>().filesDir, "logs"),\n'
    )
    original = b'                keyDirectory = adbKeyDir,\n'
    assert raw_vm.count(reviewed_change) == 1, 'Unreviewed ADB evidence path change'
    # REV45 moves the unchanged conservative disk-space condition into a
    # documented helper. The preflight must still happen *before* any flash.
    # Normalize exactly this reviewed call-site change; all other VM edits
    # remain forbidden by the original Git blob integrity check.
    sparse_before = b'                require(directory.usableSpace >= image.largestPartBytes) {\n'
    sparse_after = b'                require(hasImmediateSparseSpace(directory, image.largestPartBytes)) {\n'
    assert raw_vm.count(sparse_after) == 1, 'Unexpected REV45 sparse preflight call-site'
    protected_vm = raw_vm.replace(reviewed_change, original, 1)
    protected_vm = protected_vm.replace(sparse_after, sparse_before, 1)
    assert git_blob_sha(protected_vm) == expected_blob, (
        'DeviceViewModel changed outside the reviewed REV31 evidence path'
    )
assert 'queue.sortedBy' not in vm
if vm_blob in (p1_stabilized_vm_blob, stage3_vm_blob, stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob):
    batch = (root/'app/src/main/java/ru/forum/adbfastboottool/PreparedFlashBatch.kt').read_text()
    assert batch.index('sources.getOrPut(key(step)) { prepare(index, step) }') < batch.index('preflight(i, step, sources.getValue(key(step)))') < batch.index('write(i, step, sources.getValue(key(step)))')
    assert 'batch.execute(resolved' in vm and 'prepared.sizeBytes != item.source.expectedSizeBytes' in vm
    assert 'val nativeFormatter by lazy {' in vm and 'nativeFormatter.generate(spec, destination, cancel)' in vm
else:
    assert 'ordered.forEachIndexed' in vm
if vm_blob in workflow_followups_vm_blobs or vm_blob in terminal_shell_local_workspace_vm_blobs:
    assert 'val ordered = draft.items' in vm and 'MassFlashPlan.resolve(draft)' in vm
    assert ('batch.execute(resolved' in vm if vm_blob in (p1_stabilized_vm_blob, stage3_vm_blob, stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob) else 'resolved.forEachIndexed' in vm) and 'publishQueueSteps(resolved)' in vm
    assert 'proto.resolveSlotPartitionTargets(partition, slot)' in vm
elif vm_blob in mass_flash_slots_vm_blobs:
    assert 'val ordered = items.filter' in vm and 'ordered.flatMapIndexed' in vm
    assert 'resolved.forEachIndexed' in vm and 'publishQueueSteps(resolved)' in vm
    assert 'resolveTargets(item.partition, slot, proto::resolveSlotPartitionTargets)' in vm
else:
    assert 'val ordered = queue' in vm and 'ordered.mapIndexed' in vm
if vm_blob in (merged_workflows_terminal_vm_blob, localized_transport_error_vm_blob, reviewed_kotlin_warning_cleanup_vm_blob, reviewed_script_stabilization_vm_blob):
    assert 'when (output.exitCode)' in vm
    assert '0 -> logLocalTerminal("✓ ' in vm
    assert '130 -> logLocalTerminal("! ' in vm
    assert 'R.string.local_terminal_exit_code' in vm
assert 'fun moveFlashQueueDraftItem' in vm and 'fun removeFlashQueueDraftItem' in vm
assert 'testImplementation(\'junit:junit:4.13.2\')' in (root/'app/build.gradle').read_text()
# Stable, reviewed Home replacement; all other original page/protocol hashes stay guarded.
home_path = root/'app/src/main/res/layout/page_home.xml'
from xml.etree import ElementTree as ET
home = ET.parse(home_path).getroot()
a = '{http://schemas.android.com/apk/res/android}'
home_ids = [node.attrib.get(a+'id','') for node in home.iter()]
for expected in ['tvHomeCodename','tvDeviceAndroidValue','cardHomeDeviceInfo','homeAdvancedInfo','homeDetailsArrow','tvDeviceMaxDownloadValue','tvDeviceTransportDetails']:
    assert home_ids.count('@+id/'+expected) == 1, expected
activity = (root/'app/src/main/java/ru/forum/adbfastboottool/MainActivity.kt').read_text()
assert 'initializeOperationCenterDialog()' in activity and 'parent.removeView(cardOperationCenter)' in activity
assert 'val cancelButton = cardOperationCenter.findViewById' in activity
assert 'switchTab("home")' not in activity.split('private fun openOperationCenter()')[1].split('private fun requestOperationCancelFromUi()')[0]
flash_path = root/'app/src/main/res/layout/page_fastboot.xml'
raw_flash = flash_path.read_bytes()
expected_flash_blob = '382822aeb5920f9f73910d0b04e1a55011e4bc05'
mass_flash_slots_layout_blob = '3ce51efd1195fe07fbaf9421d958ea8336a5283e'
light_theme_quick_flash_blob = 'bf1ae3bda442c8dd3ce5b01e176f155171a5dfef'
# REV45 makes exactly four non-personal text inputs opt out of Autofill.
# Strip ONLY those reviewed attributes before comparing against the original
# protected REV7 layout; every other layout change still fails integrity.
reviewed_fields = (b'edQuickManualPartition', b'edGetvarKey',
                   b'edToolPartition', b'edToolLogicalPartition')
normalized_lines = raw_flash.splitlines(keepends=True)
for field in reviewed_fields:
    matches = [i for i, line in enumerate(normalized_lines)
               if b'<EditText android:id="@+id/' + field + b'"' in line]
    assert len(matches) == 1, 'Missing or duplicated REV45 Autofill field: ' + field.decode()
    index = matches[0]
    attr = b' android:importantForAutofill="no"'
    assert normalized_lines[index].count(attr) == 1, 'Unexpected REV45 Autofill configuration'
    normalized_lines[index] = normalized_lines[index].replace(attr, b'', 1)
# Local tools are visible. The previously hidden device commands stay hidden.
assert b'<include layout="@layout/panel_sparse" />' in raw_flash
original_flash = b''.join(normalized_lines)
# The approved Mass Flash selector now stays above the scrolling queue.
# Keep the full new file pinned while retaining normalized older snapshots.
approved_sticky_slot_flash_blob = 'cd07dd0ab9b6efffe2bb6a8b4ecc239a800581cb'
# PR 123 restyles the workflow controls without changing their IDs, initial states or order.
converter_flash_blob = '0112a948ccba29655f907072a52385fba9dfa5f5'
workflow_panel_flash_blob = '0b415720f6dd63304b6a736c7a39c61c75d2f9fd'
stage5_flash_layout_blob = '69e7503771512c030d5d812fdf3e143f106a5a7d'
selection_feedback_layout_blob = 'f0c6426e04e610639c6273da2d1113ff5a214792'
assert git_blob_sha(original_flash) in (expected_flash_blob, mass_flash_slots_layout_blob, light_theme_quick_flash_blob) or (
    git_blob_sha(raw_flash) in (approved_sticky_slot_flash_blob, workflow_panel_flash_blob, converter_flash_blob, stage5_flash_layout_blob, selection_feedback_layout_blob, '802a673409066d2143c5b3c511a51258a000f059', '790d769e5bd32bfdbae5958a368991d560ca61a3')
), 'Unexpected Fastboot layout change'
flash = ET.parse(flash_path).getroot()
flash_ids = [node.attrib.get(a+'id','') for node in flash.iter()]
for key in ['fastbootQuickSection','fastbootMassSection','fastbootToolsSection','btnQuickExecute','btnMassExecute','toolBlockInfo','toolBlockPartitions','toolBlockSlots','toolBlockDynamic']:
    assert flash_ids.count('@+id/'+key) == 1, key
assert 'setupFastbootWorkflowUi()' in activity
if vm_blob in (stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob):
    assert 'viewModel.executeReviewedFlashQueue(original, effective, receipt)' in activity
    assert 'reviewed.transport !== proto' in vm
    assert '!reviewed.matches(proto, resolved.map { it.target })' in vm
else:
    assert 'viewModel.executeFlashQueueDraft()' in activity
assert 'viewModel.setActiveSlotAndVerify("a")' in activity
assert 'fun setActiveSlotAndVerify(slot: String)' in vm and 'getVar("current-slot")' in vm
print('PASS REV7: queue order, duplicate replacement, no silent 32-item truncation, moving, removal')

if vm_blob in (stage3_vm_blob, stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob):
    assert 'proto.onDiagnostic = ::logFileOnly' in vm
    assert 'proto.observeOperation {' in vm
    if vm_blob in (stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob):
        assert 'private val operationLaunchLock get() = deviceSessions.admissionLock' in vm
        assert 'transportNotices.start(deviceSessions.currentGeneration, id, failureAction)' in vm
        assert 'val held = deviceSessions.heldResources()' in vm
        assert 'held.adb?.cancelForTransportShutdown()' in vm
        assert 'deviceSessions.clearDrained(held)' in vm
    else:
        assert 'transportNotices.start(connectionGeneration.get(), id, failureAction)' in vm
        assert 'adbProtocol?.cancelForTransportShutdown()' in vm
    assert 'transportNotices.finish(task.id,' in vm
    assert 'proto.sessionFailureFor(error)' in vm
    assert (root/'app/src/test/java/ru/forum/adbfastboottool/Stage3QaTerminalLossTest.kt').is_file()

if vm_blob in (stage4_vm_blob, stage5_vm_blob, stage0_vm_blob, reviewed_tools_vm_blob, pilot_inventory_vm_blob, stage22_session_vm_blob, g2_inventory_vm_blob, g31_vm_blob):
    assert 'expectedProtocol = reviewed?.transport' in vm
    assert 'expectedAdbProtocol = expectedProtocol' in vm
    assert 'expectedAdbProtocol !== adbProtocol' in vm
    assert 'draftWrite = checkpointWriter.submit {' in vm
    assert 'durableSnapshot?.get()' in vm
    assert 'private val checkpointWriter = DeviceSessionStore.checkpointWriter' in vm
    assert 'inheritPendingFormSelections(previous: DeviceViewModel)' in vm
    assert 'documentLoads.snapshotPending()' in activity
    assert 'restorePendingFirmwareMetadata(savedInstanceState?.getBundle("flash_picker_metadata"))' in activity
    assert (root/'app/src/test/java/ru/forum/adbfastboottool/Stage4QaInteractionTest.kt').is_file()
