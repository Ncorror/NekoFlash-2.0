package ru.forum.adbfastboottool

import ru.forum.adbfastboottool.device.DeviceSessionOwner
import ru.forum.adbfastboottool.device.FastbootInventoryReader

import android.app.Application
import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Handler
import android.os.Environment
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.LiveData
import androidx.lifecycle.map
import androidx.lifecycle.MutableLiveData
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancel
import kotlinx.coroutines.asContextElement
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lifecycle-владелец сеанса подключения и пользовательских операций NekoFlash.
 *
 * ViewModel сериализует подключение ADB/Fastboot, хранит наблюдаемое состояние экранов
 * и публикует прогресс. Mutation-команды передаются напрямую реальному protocol-слою;
 * ViewModel не вводит отдельные host-side разрешения поверх bootloader/ADB.
 */
class DeviceViewModel(application: Application) : AndroidViewModel(application) {

    enum class ConnectionState { NONE, CONNECTING, FASTBOOT, ADB, ERROR }


    enum class OperationOutcomeKind { SUCCESS, FAILED, CANCELLED, VERIFY_PENDING, INTERRUPTED }

    internal enum class LocalTerminalAdmission { STARTED, LOCAL_BUSY, USB_BUSY, WORKSPACE_BUSY }

    internal data class LocalCopyProgress(val copiedBytes: Long, val totalBytes: Long)

    internal class LocalOverwriteRequest(val file: File)
    internal class LocalDeleteRequest(val file: File)
    internal class LocalScriptConfirmationRequest(val message: String)

    sealed class OperationOutcome {
        object Success : OperationOutcome()
        data class Failed(val message: String) : OperationOutcome()
        data class Cancelled(val message: String) : OperationOutcome()
        data class VerifyPending(val message: String) : OperationOutcome()
        data class Interrupted(val message: String) : OperationOutcome()
    }

    private class OperationAbort(val outcome: OperationOutcome, val evidence: TransportFailureNotices.Evidence? = null) :
        RuntimeException(null, null, false, false)

    private class OperationContext(val operationId: String, val serviceJob: Job, val admittedAdb: AdbProtocol?, val action: TransportFailureNotices.Action,
                                   private val recordConfirmedSuccess: (String) -> Unit) {
        fun confirmSuccess(message: String) = recordConfirmedSuccess(message)

        fun failOperation(message: String): Nothing =
            throw OperationAbort(OperationOutcome.Failed(message))

        fun failTransport(message: String, evidence: TransportFailureNotices.Evidence): Nothing =
            throw OperationAbort(OperationOutcome.Failed(message), evidence)

        fun verificationPending(message: String): Nothing =
            throw OperationAbort(OperationOutcome.VerifyPending(message))
    }


    private val transportNotices = TransportFailureNotices()

    private val executionDirectory = File(application.filesDir, "execution-state")
    private val recoveryStore = OperationRecoveryStore(executionDirectory)
    private val operationEvidenceJournal = RetainedOperationEventJournal(File(executionDirectory, "g2-inventory.events"))
    private val operationLedger = ru.forum.adbfastboottool.engine.operation.OperationLedger(operationEvidenceJournal)
    private val inventoryEvidence = InventoryOperationEvidence(operationEvidenceJournal, operationLedger)
    private val checkpointLock = Any()
    private val checkpointWriter = DeviceSessionStore.checkpointWriter
    private val diagnosticWriter = OrderedIo("NekoFlash-diagnostic-journal")
    @Volatile private var persistedOperation: PersistedOperation? = null
    private var lastCheckpointAtMs = 0L
    @Volatile private var activeServiceOperation: ServiceOwnedOperation? = null
    @Volatile private var operationProgressSnapshot: OperationProgress? = null

    private val _connectionState   = MutableLiveData(ConnectionState.NONE)
    val connectionState: LiveData<ConnectionState> = _connectionState

    // Per-connection informational metadata. Never persist it across USB generations.
    private val _adbAndroidRelease = MutableLiveData<String?>(null)
    val adbAndroidRelease: LiveData<String?> = _adbAndroidRelease

    private val _operationActive   = MutableLiveData(false)
    val operationActive: LiveData<Boolean> = _operationActive

    internal val workspaceImport = WorkspaceImportController(application) { log(it) }
    internal val localTerminalHome = File(application.filesDir, "HOME")
    private val publicNekoWorkspace = File(
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
        "NekoFlash",
    )
    private fun createShell(application: Application) = LocalShell(
        availableSpace = { StatFs(it.absolutePath).availableBytes },
        initialHome = localTerminalHome,
        tools = application.applicationInfo.nativeLibraryDir?.let {
            TerminalTools(File(it), File(application.filesDir, "terminal-tools"),
                application.getSystemService(android.net.ConnectivityManager::class.java))
        },
        truncationNotice = { TerminalWelcomeMessage.truncated(application) },
    )
    private val _localTerminalRunning = MutableLiveData(false)
    val localTerminalRunning: LiveData<Boolean> = _localTerminalRunning
    private val _localTerminalCopyProgress = MutableLiveData<LocalCopyProgress?>(null)
    internal val localTerminalCopyProgress: LiveData<LocalCopyProgress?> = _localTerminalCopyProgress
    private val _localTerminalOverwrite = MutableLiveData<LocalOverwriteRequest?>(null)
    internal val localTerminalOverwrite: LiveData<LocalOverwriteRequest?> = _localTerminalOverwrite
    private val _localTerminalDelete = MutableLiveData<LocalDeleteRequest?>(null)
    internal val localTerminalDelete: LiveData<LocalDeleteRequest?> = _localTerminalDelete
    private val _localScriptConfirmation = MutableLiveData<LocalScriptConfirmationRequest?>()
    internal val localScriptConfirmation: LiveData<LocalScriptConfirmationRequest?> = _localScriptConfirmation

    internal fun importWorkspaceFile(uri: android.net.Uri, workspace: File, sparse: Boolean = false, outputName: String? = null, image: ImageTask? = null): Boolean = synchronized(operationLaunchLock) {
        if (viewModelCleared.get() || anyLocalRunning() || workspaceImport.isBusy || hasUnfinishedUsbOperation() || localFileHash.isBusy) {
            false
        } else {
            workspaceImport.start(uri, workspace, sparse, outputName, image)
        }
    }

    /** Share the launch lock so workspace cleanup cannot race a new operation. */
    fun runWorkspaceMaintenanceIfIdle(action: () -> Unit): Boolean = synchronized(operationLaunchLock) {
        if (workspaceImport.isBusy || anyLocalRunning() || connectionJob?.isCompleted == false ||
            hasUnfinishedUsbOperation() || localFileHash.isBusy
        ) return@synchronized false
        action()
        true
    }

    private val _operationSteps = MutableLiveData<List<OperationStep>>(emptyList())
    val operationSteps: LiveData<List<OperationStep>> = _operationSteps

    /**
     * Прогресс активной операции записи (для полноэкранного диалога прошивки).
     * null — операция без явного прогресса или не идёт.
     */
    enum class FlashProgressPhase { VERIFY, TRANSFER, WRITE }

    data class OperationProgress(
        val title: String,        // что прошивается, напр. "flash recovery_a"
        val percent: Int,         // 0..100, -1 = неопределённый (busy)
        val detail: String,       // linesа скорости/ETA или статус
        val finished: Boolean = false,  // operation завершена (показать результат)
        val success: Boolean = false,   // успех (для обратной совместимости UI)
        val outcome: OperationOutcomeKind? = null,
        val flashPhase: FlashProgressPhase? = null
    )

    // Only the transition detected on this process start deserves a new notice.
    // Compare the actual posted snapshot so a later result cannot inherit it.
    private val restartNotice = AtomicReference<OperationProgress?>(null)
    @Volatile private var restoredProgress: OperationProgress? = null
    internal fun wasRestored(progress: OperationProgress) = progress === restoredProgress
    internal fun takeRestartNotice(progress: OperationProgress): Boolean =
        restartNotice.compareAndSet(progress, null)

    private val _operationProgress = MutableLiveData<OperationProgress?>(null)
    val operationProgress: LiveData<OperationProgress?> = _operationProgress
    private data class FlashDisplayTarget(val partition: String, val name: String)
    @Volatile private var flashDisplayTarget: FlashDisplayTarget? = null
    private data class SparseProgress(val label: String, val before: Long, val elapsedNs: Long, val total: Long)
    @Volatile private var sparseProgress: SparseProgress? = null

    fun postOperationProgress(progress: OperationProgress?) {
        operationProgressSnapshot = progress
        _operationProgress.postValue(progress)
        val task = activeServiceOperation
        if (task == null) {
            // A later verified Recovery verdict can finalize the persisted pending result.
            if (progress?.finished == true && progress.outcome != null) synchronized(checkpointLock) {
                val current = persistedOperation
                if (current?.phase == PersistedOperationPhase.VERIFY_PENDING && current.title == progress.title) {
                    val updated = current.copy(detail = progress.detail, percent = progress.percent.coerceIn(-1, 100),
                        phase = PersistedOperationPhase.valueOf(progress.outcome.name))
                    persistedOperation = updated
                    if (updated != current) checkpointWriter.submit {
                        runCatching { recoveryStore.writeOperation(updated) }
                            .onFailure { logFileOnly("Recovery verdict checkpoint failed: ${it.message}") }
                    }
                }
            }
            return
        }
        if (progress == null || !task.tracksProgress) return
        synchronized(checkpointLock) {
            val current = persistedOperation ?: return
            if (current.id != task.id || current.phase != PersistedOperationPhase.RUNNING) return
            val updated = current.copy(detail = progress.detail, percent = progress.percent.coerceIn(-1, 100))
            persistedOperation = updated
            val now = SystemClock.elapsedRealtime()
            if (now - lastCheckpointAtMs >= 1000L) {
                lastCheckpointAtMs = now
                checkpointWriter.submit {
                    runCatching { recoveryStore.writeOperation(updated) }
                        .onFailure { logFileOnly("Operation progress checkpoint failed: ${it.message}") }
                }
            }
        }
    }

    private val _connectionInfo    = MutableLiveData<String?>(null)
    val connectionInfo: LiveData<String?> = _connectionInfo

    private val _fastbootDiagnostics = MutableLiveData<FastbootProtocol.DeviceDiagnostics?>(null)
    val fastbootDiagnostics: LiveData<FastbootProtocol.DeviceDiagnostics?> = _fastbootDiagnostics

    private sealed interface InventoryRead {
        data class Current(val delivery: InventoryReadDelivery,
                           val snapshot: FastbootPartitionInventory.Snapshot?,
                           val status: FastbootInventoryReader.Status) : InventoryRead
        // No retained protocol, service job, or partition names from a previous target.
        data object Stale : InventoryRead
    }
    private val _fastbootPartitionInventory = MutableLiveData<InventoryRead?>(null)
    val fastbootPartitionInventory: LiveData<FastbootPartitionInventory.Snapshot?> =
        _fastbootPartitionInventory.map { currentFastbootPartitionInventory() }

    private val _adbPeerMode = MutableLiveData<AdbProtocol.PeerMode?>(null)
    val adbPeerMode: LiveData<AdbProtocol.PeerMode?> = _adbPeerMode

    private val _transportSessionId = MutableLiveData<String?>(null)
    val transportSessionId: LiveData<String?> = _transportSessionId

    internal data class MiUnlockRejection(
        val accountId: String,
        val zone: String,
        val transportSessionId: String?,
        val product: String,
        val code: Int,
        val serverText: String?,
        val waitHours: Int?
    )

    private val _miUnlockRejection = MutableLiveData<MiUnlockRejection?>(null)
    internal val miUnlockRejection: LiveData<MiUnlockRejection?> = _miUnlockRejection

    private val flashDraftLock = Any()
    // Bound to the UI task, not the USB session nor the process-wide service.
    internal var formOwner = UUID.randomUUID().toString()
        private set
    private var formAttached = false
    private var flashDraftSnapshot = FlashOperationDraft()
    private val _flashOperationDraft = MutableLiveData(flashDraftSnapshot)
    val flashOperationDraft: LiveData<FlashOperationDraft> = _flashOperationDraft

    private val quickSourceLock = Any()
    private var quickSourceGeneration = 0L
    @Volatile private var quickSourceSnapshot = QuickFlashSourceState()
    private val _quickFlashSource = MutableLiveData(quickSourceSnapshot)
    internal val quickFlashSource: LiveData<QuickFlashSourceState> = _quickFlashSource
    private var queueSourceGeneration = 0L
    private val pendingQueueSources = mutableMapOf<String, Long>()
    private var queueInputError: String? = null
    private var draftWriteSequence = 0L
    private var draftWrite: java.util.concurrent.Future<Unit>? = null
    private var draftSaving = false
    private var draftSaveError: String? = null
    private val _queueSourceState = MutableLiveData(QueueSourceState())
    internal val queueSourceState: LiveData<QueueSourceState> = _queueSourceState

    private data class PendingUnlockVerification(
        val product: String,
        val serial: String?,
        val expectedUnlocked: Boolean,
        val operationLabel: String,
        val createdAtMs: Long
    )

    private data class PendingSideloadVerification(
        val attemptId: String,
        val packageName: String,
        val packageSize: Long,
        val serial: String?,
        val createdAtMs: Long,
        val boundary: RecoveryLogBoundary?,
        val transferFinished: Boolean,
        val sourceRecovery: SideloadRecoveryTransitionPolicy.Identity?,
        val recoveryTransitionObserved: Boolean,
        val choiceId: String?
    )

    private data class PreparedRecoveryLog(
        val serial: String,
        val boundary: RecoveryLogBoundary,
        val createdAtMs: Long
    )

    @Volatile private var preparedRecoveryLog: PreparedRecoveryLog? = null
    private val _installedSideloadChoice = MutableLiveData<String>()
    internal val installedSideloadChoice: LiveData<String> = _installedSideloadChoice
    @Volatile private var sideloadGuiAttemptId: String? = null

    private fun text(resId: Int, vararg args: Any): String =
        getApplication<Application>().withAppLanguage().getString(resId, *args)

    private fun String?.trimToNull(): String? = this?.trim()?.takeIf { it.isNotBlank() }

    private val initialLines = emptyList<String>()

    private var compactPublishScheduled = false
    private val publishCompact = Runnable {
        val snapshot = synchronized(logLock) {
            compactPublishScheduled = false
            lines.toList()
        }
        // LiveData invokes observers synchronously. Keep UI work outside the log lock.
        _logLines.value = snapshot
    }
    private fun scheduleCompactPublishLocked() {
        if (!compactPublishScheduled) {
            compactPublishScheduled = true
            mainHandler.postDelayed(publishCompact, CompactLogRenderPolicy.RENDER_DEBOUNCE_MS)
        }
    }
    private val _logLines = MutableLiveData(initialLines)
    val logLines: LiveData<List<String>> = _logLines

    // Only the UI owns drafts. PTY bytes are never copied into them.
    internal class TerminalDraft {
        val history = mutableListOf<String>()
        var index = 0
        var held = ""
        var anchor = 0
        var focus = 0
        var input = ""
        var start = 0
        var end = 0
        var scrollRow = -1
        var scrollOffset = 0
    }

    private class TerminalTab(val id: Int, val shell: LocalShell, application: Application) {
        val draft = TerminalDraft()
        val transcript = TerminalTranscript().apply {
            TerminalWelcomeMessage.build(application).forEach(::append)
        }
        @Volatile var pty: LocalPty? = null
        @Volatile var run: TerminalRun? = null
        var operation: LocalTerminalOperation? = null
    }

    private var nextTerminalId = 1
    @Volatile private var selected = TerminalTab(nextTerminalId++, createShell(application), application)
    private val tabs = mutableListOf(selected)
    // An IO coroutine may resume on a different worker after a switch or confirmation.
    private val terminalWorker = ThreadLocal<TerminalTab?>()
    private val owner get() = terminalWorker.get() ?: selected
    @Volatile private var transportTab: TerminalTab? = null
    internal val localShell get() = owner.shell
    private val transcript get() = owner.transcript
    internal val terminalId get() = selected.id
    internal val terminalDraft get() = selected.draft
    internal val otherTerminalOwnsTransport get() = transportTab?.let { it !== selected } == true
    internal data class TerminalInfo(val id: Int, val path: String, val running: String?)
    internal fun terminalTabs() = synchronized(operationLaunchLock) {
        tabs.map { TerminalInfo(it.id, it.shell.prompt(), it.pty?.shell ?: it.run?.target) }
    }

    // Main-thread operations. A switch never transfers ownership of a job or device.
    internal fun selectTerminal(id: Int?, closeCurrent: Boolean = false): Boolean {
        synchronized(operationLaunchLock) {
            val current = selected
            val next = if (id == null) {
                val app = getApplication<Application>()
                TerminalTab(nextTerminalId++, createShell(app), app)
            } else tabs.firstOrNull { it.id == id } ?: return false
            if (next === current) return false
            if (closeCurrent) {
                if (current.run != null || current.operation != null || current === transportTab) return false
                tabs.remove(current)
            }
            if (id == null) tabs.add(next)
            selected = next
        }
        if (id == null) refreshLocalTerminalHome()
        return true
    }

    internal fun publishSelectedTerminal() {
        _terminalSession.value = interactiveTarget()
        _terminalLines.value = terminalSnapshot()
    }

    private fun sessionChanged() {
        mainHandler.post { if (!viewModelCleared.get()) _terminalSession.value = interactiveTarget() }
    }

    private val _terminalLines = MutableLiveData(transcript.snapshot())
    internal val terminalLines: LiveData<List<String>> = _terminalLines
    private val terminalSubmission = ThreadLocal<Boolean>()
    private val submittedTarget = ThreadLocal<String>()

    // Keep only the route and monotonic time. The command can contain secrets.
    internal class TerminalRun(val target: String, val local: Boolean) {
        val transfer = TerminalTransferMeter()
        private val started = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - started) / 1_000_000L
        @Volatile var stopping = false
    }

    internal val terminalRun: TerminalRun? get() = owner.run

    internal fun interruptTerminal(owner: TerminalRun) = synchronized(operationLaunchLock) {
        if (terminalRun !== owner || interactiveIdentity() != null || owner.stopping) return@synchronized
        owner.stopping = true
        if (owner.local) cancelLocalTerminalCommand() else cancelActiveOperation()
    }
    @Volatile private var terminalOperationId: String? = null
    internal val isTerminalOperation: Boolean get() = terminalOperationId != null
    private var terminalPublishScheduled = false
    private val publishTerminal = Runnable {
        val snapshot = synchronized(logLock) {
            terminalPublishScheduled = false
            transcript.snapshot()
        }
        // LiveData invokes observers synchronously. Keep UI work outside the log lock.
        _terminalLines.value = snapshot
    }

    internal fun <T> withTerminalCommand(target: String? = null, action: () -> T): T {
        val previous = terminalSubmission.get()
        val previousTarget = submittedTarget.get()
        terminalSubmission.set(true)
        submittedTarget.set(target ?: previousTarget)
        return try { action() } finally {
            terminalSubmission.set(previous)
            submittedTarget.set(previousTarget)
        }
    }

    private fun appendTerminalLocked(message: String, tab: TerminalTab = owner) {
        tab.transcript.append(message)
        if (tab === selected) scheduleTerminalPublish()
    }
    private fun updatePtyPreview(line: String, tail: Int = 0, tab: TerminalTab = owner) = synchronized(logLock) {
        val output = tab.transcript
        if (output.preview == line && output.cursorTail == tail) return@synchronized
        output.preview = line
        output.cursorTail = tail
        if (tab === selected) scheduleTerminalPublish()
    }
    private fun scheduleTerminalPublish() {
        if (!terminalPublishScheduled) {
            terminalPublishScheduled = true
            val live = transcript.preview.isNotEmpty() || localPty != null || _terminalSession.value != null
            mainHandler.postDelayed(publishTerminal, if (live) 16L else CompactLogRenderPolicy.RENDER_DEBOUNCE_MS)
        }
    }
    internal fun terminalSnapshot(): List<String> = synchronized(logLock) { transcript.snapshot() }
    internal fun clearTerminal() {
        synchronized(logLock) {
            transcript.clear()
            appendTerminalLocked(TerminalWelcomeMessage.cleared(getApplication<Application>()))
        }
    }

    private val lines    = initialLines.toMutableList()
    private val operationPanelAlerts = OperationPanelAlerts()
    internal fun operationAlertLevel(message: String?): DiagnosticLogPolicy.Level? =
        operationPanelAlerts.level(persistedOperation?.id, message)
    private val logLock  = Any()
    private val logTimestamp = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss", Locale.US)
    private val operationStepLock = Any()
    private var operationStepSnapshot: List<OperationStep> = emptyList()
    /** Writer owns store; UI reads only immutable in-memory snapshots. */
    private class JournalTarget(val key: String) {
        var store: DiagnosticLogStore? = null
        @Volatile var compact: List<File> = emptyList()
        @Volatile var trace: List<File> = emptyList()
        @Volatile var summary: File? = null
    }
    @Volatile private var journalTarget: JournalTarget? = null
    private var journalEverOpened = false
    private var logStorageFailureNotified = false
    private var lastSummaryPersistAtMs: Long = 0L
    private var workspaceRoot: File? = null
    private var lastUsbSessionSnapshot: UsbSessionSnapshot? = null
    private var connectedUsbManager: UsbManager? = null
    private var activeTransportSessionId: String? = null
    private val transportSessionSequence = AtomicLong(0L)
    private val adbKeyDir: File = File(application.filesDir, "adbkeys")
    @Volatile internal var wirelessKeyRejected = false
        private set
    @Volatile internal var wirelessDialTransient = false
        private set
    private val wirelessAdbKeys = AdbKeyStore(File(application.filesDir, "adb-wifi-keys")) { logFileOnly(it) }

    private val deviceSessions = DeviceSessionOwner<FastbootProtocol, AdbProtocol>()
    // Only the active binding is visible to the UI/operations; drain uses heldResources().
    val fastbootProtocol: FastbootProtocol? get() = deviceSessions.captureFastboot()?.handle
    val adbProtocol: AdbProtocol? get() = deviceSessions.captureAdb()?.handle
    private val qualifiedFastbootGeneration: Long get() = deviceSessions.qualifiedFastbootGeneration

    @Volatile
    private var connectionJob: Job? = null
    @Volatile
    private var operationJob: Job? = null
    private val operationLaunchLock get() = deviceSessions.admissionLock
    private data class LocalTerminalOperation(val job: Job, val cancellation: ImportCancellation)
    private fun anyLocalRunning() = tabs.any { it.operation != null }
    private val filePrompt = Mutex()
    private val localTerminalScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private data class LocalOverwriteConfirmation(val request: LocalOverwriteRequest, val answer: CompletableDeferred<Boolean>)
    private var localOverwriteConfirmation: LocalOverwriteConfirmation? = null
    private data class LocalDeleteConfirmation(val request: LocalDeleteRequest, val answer: CompletableDeferred<Boolean>)
    private var localDeleteConfirmation: LocalDeleteConfirmation? = null
    private data class LocalScriptConfirmation(
        val request: LocalScriptConfirmationRequest,
        val answer: CompletableDeferred<Boolean>,
    )
    private var localScriptConfirmationState: LocalScriptConfirmation? = null
    @Volatile private var localScriptServiceOwned = false
    private val transportScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val transportTransitionMutex = Mutex()
    private val transportRestartRequired = AtomicBoolean(false)
    private val viewModelCleared = AtomicBoolean(false)
    @Volatile
    private var connectedUsbTarget: UsbDeviceInspector.Candidate? = null
    @Volatile
    private var pendingUsbTargetKey: String? = null
    @Volatile private var requestedUsbDevice: UsbDevice? = null
    @Volatile
    private var connectedDeviceInfo: String? = null
    private var operationWakeLock: PowerManager.WakeLock? = null

    private val operationGeneration = AtomicLong(0L)
    private val processSessionId: String = UUID.randomUUID().toString()
    private val localFileHash = LocalHashController(application.contentResolver, operationLedger, processSessionId)
    internal val localFileHashState get() = localFileHash.state
    internal val localFileHashPickerSession get() = processSessionId

    internal fun startLocalFileHash(uri: android.net.Uri, expectedSha256: String?): Boolean = synchronized(operationLaunchLock) {
        !viewModelCleared.get() && !hasUnfinishedUsbOperation() && !FlashOperationService.hasAdmittedOperation() &&
            !workspaceImport.isBusy && !anyLocalRunning() &&
            localFileHash.start(uri, expectedSha256)
    }

    internal fun cancelLocalFileHash() = localFileHash.cancel()

    /** Read an idle snapshot, never present an active attempt as recovered/unknown. */
    internal suspend fun readOperationHistory(): ru.forum.adbfastboottool.engine.operation.OperationRecovery? = withContext(Dispatchers.IO) {
        fun token() = if (viewModelCleared.get() || hasUnfinishedUsbOperation() ||
            FlashOperationService.hasAdmittedOperation() || localFileHash.isBusy) null
            else operationGeneration.get() to localFileHash.revision
        val before = synchronized(operationLaunchLock) { token() } ?: return@withContext null
        val history = ru.forum.adbfastboottool.engine.operation.OperationLedger.recover(operationEvidenceJournal)
        history.takeIf { synchronized(operationLaunchLock) { token() == before } }
    }
    private val diagnosticSessionTracker = DiagnosticSessionTracker(processSessionId, buildId = BuildConfig.BUILD_ID)


    internal fun refreshLocalTerminalHome() {
        if (!PermissionGate.hasStorage(getApplication())) return
        runCatching { localShell.configureHome(localTerminalHome, publicNekoWorkspace) }
    }

    init {
        refreshLocalTerminalHome()
        DiagnosticCrashMarker.install(File(application.filesDir, "diagnostics"), BuildConfig.BUILD_ID)
        restoreOperationState()
    }

    internal fun isLiveProgressFor(id: String, progress: OperationProgress): Boolean =
        !progress.finished && activeServiceOperation?.id == id && operationProgressSnapshot === progress

    internal fun lastPersistedOperation(id: String): PersistedOperation? = persistedOperation?.takeIf { it.id == id }

    private fun restoreOperationState() {
        checkpointWriter.submit {
            val result = try {
                Result.success(OperationStartupRecovery.read(recoveryStore, inventoryEvidence::hasDurableComplete,
                    { text(R.string.g2_inventory_journal_unconfirmed) }) {
                    text(R.string.rev20_interrupted_detail, it)
                })
            } catch (error: Exception) {
                Result.failure<OperationStartupRecovery.Snapshot?>(error)
            }
            if (result.isFailure || result.getOrNull() != null) {
                mainHandler.post { publishRestoredOperation(result) }
            }
        }
    }

    private fun publishRestoredOperation(result: Result<OperationStartupRecovery.Snapshot?>) {
        val snapshot = result.getOrNull()
        val record = snapshot?.record
        val progress = if (record != null) {
            val outcome = OperationOutcomeKind.valueOf(record.phase.name)
            OperationProgress(record.title, record.percent, record.detail,
                finished = true, success = outcome == OperationOutcomeKind.SUCCESS, outcome = outcome)
        } else {
            OperationProgress(text(R.string.rev20_operation_interrupted), -1, text(R.string.rev20_state_unreadable),
                finished = true, outcome = OperationOutcomeKind.INTERRUPTED)
        }
        // Admission uses this same lock. Even a lightweight operation without
        // progress owns its checkpoint. Restoration must never feed live writes.
        synchronized(operationLaunchLock) {
            if (viewModelCleared.get() || persistedOperation != null || activeServiceOperation != null ||
                operationProgressSnapshot != null) return
            persistedOperation = record
            restoredProgress = progress
            if (snapshot == null || snapshot.newlyInterrupted) restartNotice.set(progress)
            operationProgressSnapshot = progress
            _operationProgress.postValue(progress)
        }
        if (progress.outcome == OperationOutcomeKind.INTERRUPTED) log(progress.detail)
        result.exceptionOrNull()?.let { logFileOnly("Operation recovery: ${it.message}") }
    }

    // ─── ЛОГИРОВАНИЕ ─────────────────────────────────────────────────────────

    fun configureLogDirectory(workspacePath: File) {
        workspaceRoot = workspacePath

        // A lexical absolute path is sufficient for the Activity's configured workspace;
        // canonicalPath may touch slow external storage. Same-path rotations share the
        // pending owner even before its first open has completed.
        val key = workspacePath.absoluteFile.toPath().normalize().toString()
        synchronized(logLock) {
            if (journalTarget?.key == key) return
            val previous = journalTarget
            val target = JournalTarget(key)
            val initial = if (journalEverOpened || journalTarget != null) emptyList() else lines.toList()
            journalTarget = target
            logStorageFailureNotified = false
            val stamp = SimpleDateFormat("yyyy-MM-dd-HH-mm-ss", Locale.US).format(Date())
            diagnosticWriter.submit {
                try {
                    // Enqueued before all events captured by this target. No main/VM
                    // lock is held during mkdir, atomic basename reservation, or fsync.
                    val store = DiagnosticLogStore(File(workspacePath, "logs"), stamp)
                    target.store = store
                    store.appendCompact("# NekoFlash compact log\n# Created: $stamp\n" +
                        "# Session: $processSessionId\n# Build: ${BuildConfig.BUILD_ID}\n# Raw protocol traffic is stored in trace-*.txt\n\n")
                    store.appendTrace("# NekoFlash protocol trace\n# Created: $stamp\n" +
                        "# Session: $processSessionId\n# Build: ${BuildConfig.BUILD_ID}\n# This file may contain high-volume USB/Fastboot timing details.\n\n")
                    initial.forEach { store.appendCompact(formatLogLine(it)) }
                    target.compact = store.compactFiles()
                    target.trace = store.traceFiles()
                    target.summary = store.summaryPath
                    synchronized(logLock) {
                        journalEverOpened = true
                        if (journalTarget === target) {
                            target.compact.firstOrNull()?.let { log(text(R.string.notice_log_file, it.absolutePath)) }
                            log("ℹ️ " + text(R.string.rev11_log_trace_location_info))
                        }
                    }
                } catch (error: Exception) {
                    // Preserve a previously usable journal if a workspace switch failed.
                    target.store = previous?.store
                    val directory = File(workspacePath, "logs")
                    val detail = if (runCatching { directory.isDirectory }.getOrDefault(false)) {
                        text(R.string.rev11_log_store_failed, error.message ?: error.javaClass.simpleName)
                    } else text(R.string.rev11_log_folder_failed, directory.absolutePath)
                    synchronized(logLock) {
                        if (journalTarget === target) {
                            journalTarget = previous?.takeIf { it.store != null }
                            notifyLogStorageFailure(error, detail)
                        }
                    }
                }
            }
            persistSessionSummary()
        }
    }

    fun log(message: String) {
        logInternal(message, declaredLevel = null)
    }

    fun log(level: DiagnosticLogPolicy.Level, message: String) {
        logInternal(message, declaredLevel = level)
    }

    private fun logInternal(message: String, declaredLevel: DiagnosticLogPolicy.Level?, protocol: Boolean = false,
                            destination: TerminalTab? = null, alreadyInResult: Boolean = false) {
        synchronized(logLock) {
            val input = terminalSubmission.get() == true
            val visible = when {
                message.startsWith("⏳ USB shutdown requested (") -> null
                protocol && message.startsWith("⏳ Confirm the 'Allow USB debugging'") ->
                    text(R.string.terminal_usb_authorize)
                protocol && message.startsWith("⚠️ Bootloader reports unlocked=no.") ->
                    text(R.string.terminal_locked)
                protocol && isTerminalOperation && message.startsWith("✅ ADB reboot command accepted") ->
                    text(R.string.terminal_reboot)
                protocol && isTerminalOperation && message == "✅ Fastboot OKAY" ->
                    text(R.string.terminal_fastboot_ok)
                else -> TerminalTranscript.select(message, declaredLevel, input, protocol, isTerminalOperation)
            }
            visible?.let { appendTerminalLocked(it, destination ?: (if (protocol) transportTab else null) ?: owner) }
            // All emitted events, including identical consecutive messages, must
            // reach the on-disk beta journal. Only the live UI is bounded.
            if (message.trim().startsWith("💡")) {
                lines.removeAll { it.trim().startsWith("💡") }
            }
            appendCompactMessageLocked(message, declaredLevel, alreadyInResult)
        }
        applyDiagnosticBackpressure()
    }

    private fun applyDiagnosticBackpressure() {
        // Lossless verbose protocol logs must not fill memory at transport speed
        // on a slow volume. Only slow the producer off main and outside VM locks.
        if (diagnosticWriter.busy() && Looper.myLooper() != Looper.getMainLooper() &&
            !Thread.holdsLock(logLock) && !Thread.holdsLock(operationLaunchLock) && !Thread.holdsLock(checkpointLock)) {
            diagnosticWriter.yieldToWrites()
        }
    }

    /**
     * Raw protocol/timing trace, separated from the compact user log.
     * Trace segments are bounded and rotated independently.
     */
    fun logFileOnly(message: String) {
        synchronized(logLock) {
            diagnosticSessionTracker.recordTrace()
            appendRawToTraceFile(formatLogLine(message))
        }
        applyDiagnosticBackpressure()
    }

    private fun appendCompactMessageLocked(
        message: String,
        declaredLevel: DiagnosticLogPolicy.Level? = null,
        alreadyInResult: Boolean = false
    ) {
        lines.add(message)
        while (lines.size > 600) lines.removeAt(0)
        scheduleCompactPublishLocked()
        val classification = DiagnosticLogPolicy.classify(message, declaredLevel)
        operationPanelAlerts.record(activeServiceOperation?.id, message, classification.level, alreadyInResult)
        diagnosticSessionTracker.recordCompact(message, classification)
        appendRawToLogFile(formatLogLine(message))
        val now = System.currentTimeMillis()
        if (classification.level == DiagnosticLogPolicy.Level.ERROR ||
            now - lastSummaryPersistAtMs >= 30_000L
        ) {
            lastSummaryPersistAtMs = now
            persistSessionSummary()
        }
    }

    private fun appendRawToLogFile(text: String) {
        val target = journalTarget ?: return
        diagnosticWriter.submit {
            val store = target.store ?: return@submit
            try {
                store.appendCompact(text)
                val latest = store.currentCompactFile()
                if (latest != target.compact.lastOrNull()) target.compact = store.compactFiles()
            } catch (error: Exception) {
                android.util.Log.w("NekoFlash", "Unable to append compact diagnostic log", error)
                synchronized(logLock) { if (journalTarget === target) notifyLogStorageFailure(error) }
            }
        }
    }

    private fun appendRawToTraceFile(text: String) {
        val target = journalTarget ?: return
        diagnosticWriter.submit {
            val store = target.store ?: return@submit
            try {
                store.appendTrace(text)
                val latest = store.currentTraceFile()
                if (latest != target.trace.lastOrNull()) target.trace = store.traceFiles()
            } catch (error: Exception) {
                android.util.Log.w("NekoFlash", "Unable to append protocol trace", error)
                synchronized(logLock) { if (journalTarget === target) notifyLogStorageFailure(error) }
            }
        }
    }

    /** Show a real UI warning once; never claim diagnostic persistence succeeded. */
    private fun notifyLogStorageFailure(error: Exception, detail: String? = null) {
        if (logStorageFailureNotified) return
        logStorageFailureNotified = true
        val message = detail ?: text(R.string.notice_storage_write_failed, error.javaClass.simpleName)
        lines.add(message)
        while (lines.size > 600) lines.removeAt(0)
        appendTerminalLocked(message)
        scheduleCompactPublishLocked()
    }

    private fun persistSessionSummary() {
        synchronized(logLock) {
            val target = journalTarget ?: return
            val snapshot = diagnosticSessionTracker.snapshot()
            diagnosticWriter.submit {
                val store = target.store ?: return@submit
                try {
                    target.summary = store.writeSessionSummary(DiagnosticSessionTracker.toJson(snapshot))
                } catch (error: Exception) {
                    android.util.Log.w("NekoFlash", "Unable to persist diagnostic session summary", error)
                    synchronized(logLock) { if (journalTarget === target) notifyLogStorageFailure(error) }
                }
            }
        }
    }

    /** IO-only export barrier: the explicit flush and all preceding journal events are durable. */
    suspend fun awaitDiagnosticWrites() = withContext(Dispatchers.IO) { diagnosticWriter.barrier() }

    fun flushDiagnostics(reason: String, terminal: Boolean = false) {
        synchronized(logLock) {
            if (terminal) diagnosticSessionTracker.recordTermination(reason)
            appendRawToTraceFile(
                formatLogLine(
                    "[session-flush] reason=$reason terminal=$terminal " +
                        "transportSession=${activeTransportSessionId ?: "none"}"
                )
            )
            persistSessionSummary()
        }
    }

    private fun formatLogLine(message: String): String {
        val stamp = logTimestamp.format(java.time.LocalDateTime.now())
        return "[$stamp] $message\n"
    }

    // ─── ПОДКЛЮЧЕНИЕ ─────────────────────────────────────────────────────────

    private fun createTransportSessionId(candidate: UsbDeviceInspector.Candidate): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val sequence = transportSessionSequence.incrementAndGet().toString().padStart(3, '0')
        val vid = candidate.device.vendorId.toString(16).uppercase(Locale.US).padStart(4, '0')
        val pid = candidate.device.productId.toString(16).uppercase(Locale.US).padStart(4, '0')
        return "${stamp}_${candidate.descriptorMode}_${vid}-${pid}_$sequence"
    }

    private fun publishUsbSession(candidate: UsbDeviceInspector.Candidate, usbManager: UsbManager, sessionId: String, snapshot: UsbSessionSnapshot) {
        connectedUsbManager = usbManager
        activeTransportSessionId = sessionId
        _transportSessionId.postValue(sessionId)
        lastUsbSessionSnapshot = snapshot
        diagnosticSessionTracker.recordTransportSession(sessionId, candidate.descriptorMode, connectedDeviceInfo)
        persistSessionSummary()
        log("=== USB SESSION: $sessionId ===")
        log("USB: ${candidate.displaySubtitle()}")
        logFileOnly(snapshot.toText())
    }

    private fun writeUsbSessionReport(sessionId: String, snapshot: UsbSessionSnapshot) {
        val workspace = workspaceRoot
        if (workspace != null) {
            runCatching {
                val dir = File(workspace, "reports/usb-sessions")
                if (!dir.exists()) dir.mkdirs()
                File(dir, "usb-session-$sessionId.txt").writeText(snapshot.toText(), Charsets.UTF_8)
                File(dir, "usb-session-$sessionId.json").writeText(snapshot.toJson(), Charsets.UTF_8)
            }.onFailure { error ->
                log(text(R.string.notice_usb_snapshot, error.message ?: error.javaClass.simpleName))
            }
        }
    }

    fun connectDevice(
        usbManager: UsbManager,
        candidate: UsbDeviceInspector.Candidate,
        automatic: Boolean = false
    ) {
        if (automatic && candidate.needsManualProbe) {
            logFileOnly("Ignoring automatic probe of unverified USB interface: ${candidate.displaySubtitle()}")
            return
        }
        if (transportRestartRequired.get()) {
            log(text(R.string.notice_usb_locked))
            _connectionState.postValue(ConnectionState.ERROR)
            return
        }

        val current = connectedUsbTarget
        val state = _connectionState.value ?: ConnectionState.NONE
        if (requestedUsbDevice != null && (current?.stableKey == candidate.stableKey || pendingUsbTargetKey == candidate.stableKey) &&
            state in setOf(ConnectionState.CONNECTING, ConnectionState.ADB, ConnectionState.FASTBOOT)
        ) {
            logFileOnly("Duplicate USB connect ignored: ${candidate.stableKey} state=$state")
            return
        }

        // Publish the transition Job under the same lock used by startOperation.
        // CoroutineStart.LAZY removes the window where a new USB operation could
        // start after a transition was requested but before connectionJob became visible.
        synchronized(operationLaunchLock) {
            if (viewModelCleared.get()) return
            val generation = deviceSessions.advance()
            requestedUsbDevice = candidate.device
            pendingUsbTargetKey = candidate.stableKey
            _adbAndroidRelease.postValue(null)
            _fastbootDiagnostics.postValue(null)
            invalidateInventoryIfStale()
            _adbPeerMode.postValue(null)
            _connectionState.postValue(ConnectionState.CONNECTING)

            val transitionJob = transportScope.launch(start = CoroutineStart.LAZY) {
                transportTransitionMutex.withLock {
                    if (viewModelCleared.get() || generation != deviceSessions.currentGeneration) {
                        return@withLock
                    }
                    if (!shutdownCurrentTransportsSafely("new USB generation=$generation")) {
                        synchronized(operationLaunchLock) {
                            if (generation == deviceSessions.currentGeneration && pendingUsbTargetKey == candidate.stableKey) {
                                pendingUsbTargetKey = null
                            }
                        }
                        return@withLock
                    }
                    val sessionId = createTransportSessionId(candidate)
                    val snapshot = UsbSessionSnapshot.capture(sessionId, candidate)
                    val deviceInfo = buildDeviceInfo(candidate)
                    synchronized(operationLaunchLock) {
                        if (viewModelCleared.get() || generation != deviceSessions.currentGeneration || transportRestartRequired.get()) return@withLock
                        pendingUsbTargetKey = null
                        connectedUsbTarget = candidate
                        connectedDeviceInfo = deviceInfo
                        publishUsbSession(candidate, usbManager, sessionId, snapshot)
                        _connectionInfo.postValue(connectedDeviceInfo)
                        _fastbootDiagnostics.postValue(null)
                        invalidateInventoryIfStale()
                        _adbPeerMode.postValue(null)
                        _connectionState.postValue(ConnectionState.CONNECTING)
                    }
                    writeUsbSessionReport(sessionId, snapshot)
                    if (generation == deviceSessions.currentGeneration) connectCandidateLocked(usbManager, candidate, generation)
                }
            }
            connectionJob = transitionJob
            transitionJob.start()
        }
    }

    private val wirelessPairingClient by lazy { AdbWirelessClient(wirelessAdbKeys) }

    internal suspend fun prepareWirelessPairing() = withContext(Dispatchers.IO) {
        wirelessPairingClient.prepare()
    }

    internal suspend fun pairWirelessAdb(host: String, port: Int, code: String) = withContext(Dispatchers.IO) {
        val start = System.nanoTime()
        try {
            wirelessPairingClient.pairEndpoint(host, port, code).also {
                logFileOnly("Wireless pairing success; elapsedMs=" + (System.nanoTime() - start) / 1_000_000L)
            }
        } catch (error: WifiPairFailure) {
            // Never log raw messages, causes, PINs, keys or socket input.
            logFileOnly("Wireless pairing failed: " + error.kind.name + "; elapsedMs=" + (System.nanoTime() - start) / 1_000_000L)
            throw error
        }
    }

    /** Called under operationLaunchLock before changing the generation or touching the live transport. */
    private fun wirelessChangeError(): Int? = when {
        viewModelCleared.get() || transportRestartRequired.get() -> R.string.adb_wifi_restart_transport
        connectionJob?.isCompleted == false || hasUnfinishedUsbOperation() -> R.string.adb_wifi_transport_busy
        else -> null
    }

    internal fun disconnectWirelessAdb(expected: AdbProtocol): Int? = synchronized(operationLaunchLock) {
        wirelessChangeError()?.let { return@synchronized it }
        if (adbProtocol !== expected || !expected.isWireless) return@synchronized R.string.adb_device_files_connection_changed
        disconnectCurrent()
        null
    }

    internal fun connectWirelessAdb(host: String, port: Int, onResult: ((Boolean) -> Unit)? = null): Int? {
        synchronized(operationLaunchLock) {
            wirelessChangeError()?.let { return it }
            val generation = deviceSessions.advance()
            requestedUsbDevice = null
            wirelessKeyRejected = false
            wirelessDialTransient = false
            val endpoint = if (':' in host) "[$host]:$port" else "$host:$port"
            pendingUsbTargetKey = null
            _adbAndroidRelease.postValue(null)
            _fastbootDiagnostics.postValue(null)
            invalidateInventoryIfStale()
            _adbPeerMode.postValue(null)
            _connectionState.postValue(ConnectionState.CONNECTING)

            val transitionJob = transportScope.launch(start = CoroutineStart.LAZY) {
                transportTransitionMutex.withLock {
                    if (viewModelCleared.get() || generation != deviceSessions.currentGeneration) return@withLock
                    if (!shutdownCurrentTransportsSafely("new Wi-Fi ADB generation=$generation")) return@withLock
                    synchronized(operationLaunchLock) {
                        if (viewModelCleared.get() || generation != deviceSessions.currentGeneration || transportRestartRequired.get()) return@withLock

                        publishDisconnectedState("switch to Wi-Fi ADB")
                        connectedDeviceInfo = "Mode: ADB | Device: ${text(R.string.adb_wifi_endpoint, endpoint)}"
                        val sessionId = "wifi-adb-${transportSessionSequence.incrementAndGet()}"
                        activeTransportSessionId = sessionId
                        _transportSessionId.postValue(sessionId)
                        diagnosticSessionTracker.recordTransportSession(sessionId, "ADB", connectedDeviceInfo)
                        _connectionInfo.postValue(connectedDeviceInfo)
                        _connectionState.postValue(ConnectionState.CONNECTING)
                    }
                    connectAdbLocked(
                        AdbProtocol(
                            keyStore = wirelessAdbKeys,
                            host = host,
                            port = port,
                            rawShellLogsDir = File(workspaceRoot ?: getApplication<Application>().filesDir, "logs"),
                            onLog = { msg ->
                                val rejected = msg.startsWith("ERROR: ADB Wireless debugging connection failed:") &&
                                    msg.contains("certificate_unknown", ignoreCase = true)
                                if (rejected && generation == deviceSessions.currentGeneration) wirelessKeyRejected = true
                                // Preserve raw socket errors in the diagnostics. Show one actionable message.
                                if (rejected) {
                                    logFileOnly(msg)
                                    log(DiagnosticLogPolicy.Level.ERROR, text(R.string.adb_wifi_certificate))
                                } else logInternal(msg, declaredLevel = null, protocol = true)
                            },
                            onProgress = { percent, detail ->
                                if (generation == deviceSessions.currentGeneration) postAdbProgress(percent, detail)
                            }
                        ),
                        generation
                    )
                }
            }
            connectionJob = transitionJob
            if (onResult != null) {
                transitionJob.invokeOnCompletion { error ->
                    mainHandler.post {
                        onResult(error == null && generation == deviceSessions.currentGeneration &&
                            adbProtocol?.let { it.isWireless && it.isConnected } == true)
                    }
                }
            }
            transitionJob.start()
            return null
        }
    }

    /** Never called under a wire lock. Linearize a worker's UI publication with reconnect. */
    private inline fun publishForGeneration(generation: Long, publish: () -> Unit) {
        synchronized(operationLaunchLock) {
            if (!viewModelCleared.get() && generation == deviceSessions.currentGeneration) publish()
        }
    }

    private suspend fun connectCandidateLocked(
        usbManager: UsbManager,
        candidate: UsbDeviceInspector.Candidate,
        generation: Long
    ) {
        val device = candidate.device

        if (candidate.mode == UsbDeviceInspector.Mode.FASTBOOT) {
            val proto = FastbootProtocol(
                usbManager = usbManager,
                device = device,
                onLog = { msg -> logInternal(msg, declaredLevel = null, protocol = true) },
                onLogVerbose = { msg -> logFileOnly(msg) },
                onProgress = { metrics ->
                    val task = activeServiceOperation
                    if (task != null && task.tracksProgress && generation == deviceSessions.currentGeneration) {
                        val target = flashDisplayTarget
                        val sparse = sparseProgress
                        val overall = if (sparse == null) metrics else NativeTransferProgress.calculate(
                            sparse.before + metrics.confirmedBytes, sparse.total,
                            sparse.elapsedNs / 1_000_000L + metrics.elapsedMs)
                        val app = getApplication<Application>().withAppLanguage()
                        postOperationProgress(OperationProgress(target?.let { text(R.string.op_flash_target, it.partition) }
                            ?: task.title, overall.percent, app.flashTransferDetail(overall, target?.name, sparse?.label),
                            flashPhase = FlashProgressPhase.TRANSFER))
                    }
                },
                onWritingPartition = { partition ->
                    val task = activeServiceOperation
                    if (task != null && task.tracksProgress && generation == deviceSessions.currentGeneration) {
                        val detail = listOfNotNull(flashDisplayTarget?.name?.let { text(R.string.op_image, it) },
                            sparseProgress?.label, text(R.string.op_writing)).joinToString("\n")
                        postOperationProgress(OperationProgress(text(R.string.op_flash_target, partition), -1, detail,
                            flashPhase = FlashProgressPhase.WRITE))
                    }
                },
                preferredInterfaceIndex = candidate.interfaceIndex,
                onSessionFailure = { failure ->
                    // Invoked with the protocol transaction lock held. Record now, without
                    // acquiring the VM lock, and render an idle notice outside the callback.
                    if (!viewModelCleared.get() && generation == deviceSessions.currentGeneration &&
                        qualifiedFastbootGeneration == generation) {
                        transportNotices.observe(generation, fastbootCause(failure))?.let { idle ->
                            mainHandler.post {
                                if (!viewModelCleared.get() && generation == deviceSessions.currentGeneration)
                                    log(DiagnosticLogPolicy.Level.WARNING, linkMessage(idle))
                            }
                        }
                    }
                }
            )
            var published = false
            try {
                val connectStartedNs = System.nanoTime()
                if (!proto.connect()) {
                    publishForGeneration(generation) {
                        diagnosticSessionTracker.recordMilestone("fastboot.connect.failed", (System.nanoTime() - connectStartedNs) / 1_000_000L)
                        _connectionState.postValue(ConnectionState.ERROR)
                    }
                    return
                }
                diagnosticSessionTracker.recordMilestone("fastboot.connect", (System.nanoTime() - connectStartedNs) / 1_000_000L)
                if (viewModelCleared.get() || generation != deviceSessions.currentGeneration) return

                val qualifiedProduct = proto.qualifyConnection()
                if (qualifiedProduct == null) {
                    publishForGeneration(generation) {
                        _connectionState.postValue(ConnectionState.ERROR)
                        log(DiagnosticLogPolicy.Level.ERROR, text(R.string.notice_fastboot_handshake))
                    }
                    return
                }
                if (viewModelCleared.get() || generation != deviceSessions.currentGeneration) return

                val diagnostics = proto.refreshDiagnostics(force = true, knownProduct = qualifiedProduct)
                if (viewModelCleared.get() || generation != deviceSessions.currentGeneration) return
                val pendingUnlock = readPendingUnlockVerification()
                synchronized(operationLaunchLock) {
                    if (viewModelCleared.get() || generation != deviceSessions.currentGeneration) return
                    if (!proto.isConnected || proto.isSessionBroken) {
                        _connectionState.postValue(ConnectionState.ERROR)
                        log(DiagnosticLogPolicy.Level.ERROR, text(R.string.notice_fastboot_unconfirmed))
                        return
                    }
                    if (!deviceSessions.bindFastboot(generation, proto)) return
                    if (candidate.needsManualProbe) {
                        connectedDeviceInfo = buildDeviceInfo(candidate, qualified = true)
                        _connectionInfo.postValue(connectedDeviceInfo)
                    }
                    published = true
                    _adbPeerMode.postValue(null)
                    _connectionState.postValue(ConnectionState.FASTBOOT)
                    diagnosticSessionTracker.recordConnection("FASTBOOT", connectedDeviceInfo)
                    persistSessionSummary()
                    logConnectionStatus()
                    synchronized(logLock) { appendTerminalLocked(text(R.string.terminal_connected, "FASTBOOT")) }
                    _fastbootDiagnostics.postValue(diagnostics)
                    if (pendingUnlock != null) verifyPendingUnlockIfReady(diagnostics, pendingUnlock)
                }
            } finally {
                // Once bound, shutdown owns this handle even if a newer epoch has already
                // been requested. It must survive until the native/worker drain completes.
                if (!published && !proto.disconnect()) {
                    transportRestartRequired.set(true)
                    log(text(R.string.notice_fastboot_shutdown))
                    _connectionState.postValue(ConnectionState.ERROR)
                }
            }
        } else {
            val proto = AdbProtocol(
                usbManager = usbManager,
                device = device,
                keyDirectory = adbKeyDir,
                // The exact binary shell streams live beside the public
                // compact/trace logs, so a tester can include them in a ZIP.
                // No rotation, sanitization or automatic pruning of raw bytes.
                rawShellLogsDir = File(workspaceRoot ?: getApplication<Application>().filesDir, "logs"),
                onLog = { msg -> logInternal(msg, declaredLevel = null, protocol = true) },
                onProgress = { percent, detail ->
                    if (generation == deviceSessions.currentGeneration) postAdbProgress(percent, detail)
                },
                preferredInterfaceIndex = candidate.interfaceIndex
            )
            connectAdbLocked(proto, generation)
        }
    }

    private fun fastbootCause(failure: FastbootProtocol.SessionFailure) = TransportFailureNotices.Cause(
        TransportFailureNotices.Link.FASTBOOT_STOPPED, failure.commandMayHaveRun)

    private fun adbCause(proto: AdbProtocol, code: AdbPacketDispatcher.FailureCode) = TransportFailureNotices.Cause(
        when {
            !proto.isWireless && code == AdbPacketDispatcher.FailureCode.USB_OUT_FAILED ->
                TransportFailureNotices.Link.USB_OUT_UNCONFIRMED
            !proto.isWireless -> TransportFailureNotices.Link.USB_ADB_STOPPED
            code == AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED -> TransportFailureNotices.Link.WIFI_LOST
            else -> TransportFailureNotices.Link.WIFI_ADB_STOPPED
        })

    private fun linkMessage(cause: TransportFailureNotices.Cause): String {
        val reason = text(when (cause.link) {
            TransportFailureNotices.Link.WIFI_LOST -> R.string.adb_wifi_lost
            TransportFailureNotices.Link.WIFI_ADB_STOPPED -> R.string.link_wifi_adb_stopped
            TransportFailureNotices.Link.USB_ADB_STOPPED -> R.string.link_usb_adb_stopped
            TransportFailureNotices.Link.USB_OUT_UNCONFIRMED -> R.string.link_usb_write_unconfirmed
            TransportFailureNotices.Link.USB_DETACHED -> R.string.link_usb_detached
            TransportFailureNotices.Link.FASTBOOT_STOPPED -> R.string.link_fastboot_stopped
        })
        return if (cause.commandUnconfirmed) text(R.string.link_outcome_unknown, reason) else reason
    }

    private fun observeLinkFailure(generation: Long, cause: TransportFailureNotices.Cause,
                                   detachCancelsOwner: Boolean = false) {
        transportNotices.observe(generation, cause, detachCancelsOwner)?.let {
            log(DiagnosticLogPolicy.Level.WARNING, linkMessage(it))
        }
    }

    private fun interruptedMessage(action: TransportFailureNotices.Action,
                                   evidence: TransportFailureNotices.Evidence): String {
        val reason = linkMessage(evidence.cause)
        val message = text(when (action) {
            TransportFailureNotices.Action.TRANSFER -> R.string.link_transfer_interrupted
            TransportFailureNotices.Action.SHELL -> R.string.link_shell_interrupted
            TransportFailureNotices.Action.FASTBOOT, TransportFailureNotices.Action.OTHER -> R.string.link_operation_interrupted
        }, reason)
        val transfer = withTransferReceipt(message, evidence.completed, evidence.total, evidence.publicationUnconfirmed)
        return evidence.stepSummary?.let { text(R.string.link_detail, transfer, it) } ?: transfer
    }

    private fun withTransferReceipt(message: String, completed: Int?, total: Int?, publicationUnconfirmed: Boolean): String {
        val batch = if (completed != null && total != null)
            text(R.string.link_completed_sources, message, completed, total) else message
        return if (publicationUnconfirmed) text(R.string.link_publish_unconfirmed, batch) else batch
    }

    private fun OperationContext.verifyAdbResult(proto: AdbProtocol, result: AdbProtocol.OperationOutcome,
                                                  fallback: String) {
        if (result.success) return
        val code = result.transportFailure
        if (code != null) {
            failTransport(fallback, TransportFailureNotices.Evidence(adbCause(proto, code),
                result.completedSources, result.totalSources, result.publicationUnconfirmed))
        }
        // A stream can time out/close on an otherwise live connection. No disconnect
        // banner or automatic retry; retain operation and publication uncertainty.
        val detail = result.streamIssue?.let { issue ->
            val reason = text(when (issue) {
                AdbProtocol.StreamIssue.NO_ACK -> R.string.link_peer_no_ack
                AdbProtocol.StreamIssue.PEER_CLOSED -> R.string.link_peer_closed
                AdbProtocol.StreamIssue.READ_TIMEOUT -> R.string.link_read_timeout
            })
            text(if (action == TransportFailureNotices.Action.SHELL) R.string.link_shell_interrupted
                else R.string.link_transfer_interrupted, reason)
        } ?: fallback
        failOperation(withTransferReceipt(detail, result.completedSources, result.totalSources, result.publicationUnconfirmed))
    }

    private fun OperationContext.failFastbootResult(proto: FastbootProtocol, fallback: String,
                                                   summary: String? = null,
                                                   failure: FastbootProtocol.SessionFailure? = proto.sessionFailure): Nothing {
        if (failure == null) failOperation(summary?.let { text(R.string.link_detail, fallback, it) } ?: fallback)
        failTransport(fallback, TransportFailureNotices.Evidence(fastbootCause(failure), stepSummary = summary))
    }

    private fun planStopSummary(completed: List<String>, current: String, skipped: List<String>): String {
        val none = text(R.string.link_no_steps)
        return text(R.string.link_plan_receipt, completed.joinToString(" → ").ifBlank { none }, current,
            skipped.joinToString(" → ").ifBlank { none })
    }

    private fun postAdbProgress(percent: Int, detail: String) {
        val currentProgress = operationProgressSnapshot
        postOperationProgress(
            OperationProgress(
                title = currentProgress?.title ?: text(R.string.flash_progress_writing),
                percent = percent,
                detail = detail
            )
        )
    }

    private fun connectAdbLocked(proto: AdbProtocol, generation: Long) {
        var published = false
        proto.onDiagnostic = ::logFileOnly
        proto.onTransportFailure = { code, message ->
            synchronized(operationLaunchLock) {
                if (!viewModelCleared.get() && generation == deviceSessions.currentGeneration) {
                    if ((published || adbProtocol != null) && adbProtocol !== proto) return@synchronized
                    val reason = "ADB_READER_${code.name}"
                    logFileOnly("ADB transport stopped generation=$generation code=$code: $message")
                    observeLinkFailure(generation, adbCause(proto, code))
                    diagnosticSessionTracker.recordMilestone("adb.reader.failure", 0L)
                    if (proto.isWireless && code == AdbPacketDispatcher.FailureCode.DEVICE_DISCONNECTED) {
                        // The reader closed its socket. Release this session just as for reboot,
                        // without cancelling the operation that still owns its final result.
                        // EOF may arrive during the metadata probe, before adbProtocol is published.
                        deviceSessions.releaseAdb(generation, proto)
                        publishDisconnectedState(reason)
                        return@synchronized
                    }
                    diagnosticSessionTracker.recordTermination(reason)
                    _adbAndroidRelease.postValue(null)
                    persistSessionSummary()
                    _connectionState.postValue(ConnectionState.ERROR)
                }
            }
        }
        if (proto.isWireless) {
            proto.onExpectedRebootDisconnect = {
                synchronized(operationLaunchLock) {
                    if (!viewModelCleared.get() && generation == deviceSessions.currentGeneration && deviceSessions.releaseAdb(generation, proto)) {
                        // Reboot acceptance is resolved by the operation; only the connection ended.
                        publishDisconnectedState("expected Wi-Fi ADB reboot")
                    }
                }
            }
        }
        try {
            val connectStartedNs = System.nanoTime()
            if (!proto.connect()) {
                publishForGeneration(generation) {
                    if (proto.isWireless) wirelessDialTransient = proto.wirelessDialTransient
                    diagnosticSessionTracker.recordMilestone("adb.connect.failed", (System.nanoTime() - connectStartedNs) / 1_000_000L)
                    _connectionState.postValue(ConnectionState.ERROR)
                }
                return
            }
            diagnosticSessionTracker.recordMilestone("adb.connect", (System.nanoTime() - connectStartedNs) / 1_000_000L)
            if (viewModelCleared.get() || generation != deviceSessions.currentGeneration) return

            verifyPendingSideloadIfReady(proto, generation)
            // Recovery installers can boot straight back into SIDELOAD, not RECOVERY.
            // Record the switch as a postcondition; never infer ZIP install SUCCESS.
            observePendingSideloadRecoveryTransition(proto, generation)
            if (proto.peerMode == AdbProtocol.PeerMode.RECOVERY) {
                val serial = currentUsbSerial()
                val boundary = if (serial != null) proto.captureRecoveryLogBoundary() else null
                publishForGeneration(generation) {
                    preparedRecoveryLog = if (serial != null && boundary != null) {
                        PreparedRecoveryLog(serial, boundary, System.currentTimeMillis())
                    } else null
                }
            } else if (proto.peerMode != AdbProtocol.PeerMode.SIDELOAD) {
                publishForGeneration(generation) { preparedRecoveryLog = null }
            }
            // ADB stream consumers share the same packet queue. Finish this optional
            // read within the connection job before exposing the transport to commands.
            val release = if (proto.peerMode == AdbProtocol.PeerMode.DEVICE) {
                runCatching {
                    proto.captureShellCommand("getprop ro.build.version.release", readBudgetMs = 3_000)
                }.getOrNull()?.let { AndroidReleaseMetadataPolicy.parse(it.stdout, it.success, it.exitCode) }
            } else null
            synchronized(operationLaunchLock) {
                if (viewModelCleared.get() || generation != deviceSessions.currentGeneration || !proto.isConnected) return
                if (!deviceSessions.bindAdb(generation, proto)) return
                published = true
                _fastbootDiagnostics.postValue(null)
                invalidateInventoryIfStale()
                _adbPeerMode.postValue(proto.peerMode)
                _adbAndroidRelease.postValue(release)
                diagnosticSessionTracker.recordConnection("ADB", connectedDeviceInfo)
                persistSessionSummary()
                logConnectionStatus()
                synchronized(logLock) { appendTerminalLocked(text(R.string.terminal_connected, "ADB")) }
                _connectionState.postValue(ConnectionState.ADB)
            }
        } finally {
            // The bound transport is retired by the transition drain, not by this opener.
            if (!published) proto.disconnect()
        }
    }

    private suspend fun awaitNativeUsbfsIdle(): Boolean {
        while (true) {
            val state = NativeUsbfsBackend.backendState()
            if (!NativeUsbfsBackend.hasActiveTransfer && !state.nativeTransferActive) return true
            delay(TRANSPORT_IDLE_POLL_MS)
        }
    }

    /**
     * Two-phase transport shutdown. The Java UsbDeviceConnection is never
     * released while a blocking native USBFS call may still own submitted URBs.
     */
    private suspend fun shutdownCurrentTransportsSafely(reason: String): Boolean {
        // A re-enumeration may supersede the queued detach job before it takes this mutex.
        // Look up the receipt on the OLD protocol we are draining, not on the transition job.
        val held = deviceSessions.heldResources()
        val acknowledgedReboot = held.fastboot?.rebootDetach?.retire()
        if (acknowledgedReboot != null) {
            activeServiceOperation?.let { task ->
                logFileOnly("Awaiting Fastboot reboot finalization: $acknowledgedReboot; $reason")
                withTimeoutOrNull(ACCEPTED_REBOOT_FINALIZATION_MS) { task.finished.await() }
            }
        }
        val activeOperation = operationJob
        val serviceOperation = activeServiceOperation
        val nativeStateBefore = NativeUsbfsBackend.backendState()
        // isActive becomes false as soon as a Job enters Cancelling, while its
        // finally block or a blocking JNI call may still be running. Only
        // isCompleted proves that the operation no longer owns the transport.
        val needsDrain = serviceOperation != null || activeOperation?.isCompleted == false ||
            NativeUsbfsBackend.hasActiveTransfer || nativeStateBefore.nativeTransferActive

        if (needsDrain) {
            log("⏳ USB shutdown requested ($reason). First cancelling the operation and waiting for confirmed Native USBFS drain.")
            // Mark this as transport teardown before the job wakes. Only a genuine user interrupt
            // can authorize publication of intentionally truncated redirect output.
            held.adb?.cancelForTransportShutdown()
            activeOperation?.cancel(CancellationException("Transport shutdown requested: $reason"))
            held.fastboot?.cancel()
            // Closing the Wi-Fi socket wakes a blocked network read or write. USB still drains below.
            held.adb?.takeIf { it.isWireless }?.disconnect()

            val clean = withTimeoutOrNull(TRANSPORT_SHUTDOWN_TIMEOUT_MS) {
                activeOperation?.join()
                serviceOperation?.finished?.await()
                awaitNativeUsbfsIdle()
            } == true

            if (!clean) {
                transportRestartRequired.set(true)
                log(text(R.string.notice_usb_shutdown, TRANSPORT_SHUTDOWN_TIMEOUT_MS))
                _connectionState.postValue(ConnectionState.ERROR)
                return false
            }
        }

        val nativeStateAfter = NativeUsbfsBackend.backendState()
        if (!UsbTransportShutdownPolicy.canCloseUsb(
                kotlinTransferActive = NativeUsbfsBackend.hasActiveTransfer,
                nativeTransferActive = nativeStateAfter.nativeTransferActive
            )
        ) {
            transportRestartRequired.set(true)
            log(text(R.string.notice_usb_active))
            _connectionState.postValue(ConnectionState.ERROR)
            return false
        }

        val fastbootClosed = held.fastboot?.disconnect() ?: true
        if (!fastbootClosed) {
            transportRestartRequired.set(true)
            log(text(R.string.notice_fastboot_shutdown))
            _connectionState.postValue(ConnectionState.ERROR)
            return false
        }
        held.adb?.disconnect()
        deviceSessions.clearDrained(held)
        operationJob = null
        operationGeneration.incrementAndGet()

        // At this point any blocking operation has returned and its finally block
        // already had a chance to release these resources. The calls below only
        // clear stale state left by an interrupted non-native operation.
        releaseOperationWakeLock(logRelease = false)
        _operationActive.postValue(false)
        return true
    }

    private fun publishDisconnectedState(reason: String) {
        if (activeTransportSessionId != null) {
            diagnosticSessionTracker.recordTermination(reason)
            flushDiagnostics("DISCONNECT:$reason", terminal = false)
        }
        pendingUsbTargetKey = null
        connectedUsbTarget = null
        connectedUsbManager = null
        connectedDeviceInfo = null
        lastAdbFilesLocation = null
        activeTransportSessionId = null
        _transportSessionId.postValue(null)
        _connectionInfo.postValue(null)
        _adbAndroidRelease.postValue(null)
        _fastbootDiagnostics.postValue(null)
        invalidateInventoryIfStale()
        _adbPeerMode.postValue(null)
        _connectionState.postValue(ConnectionState.NONE)
        diagnosticSessionTracker.recordConnection("NONE", reason)
        persistSessionSummary()
    }

    fun currentUsbMode(): UsbDeviceInspector.Mode? = connectedUsbTarget?.mode
    fun currentUsbLogicalSignature(): String? = connectedUsbTarget?.logicalSignature
    fun currentUsbVendorId(): Int? = connectedUsbTarget?.device?.vendorId

    fun isCurrentUsbDevice(device: UsbDevice): Boolean {
        val current = requestedUsbDevice ?: return false
        return current.deviceName == device.deviceName && current.deviceId == device.deviceId &&
            current.vendorId == device.vendorId && current.productId == device.productId
    }

    private fun buildDeviceInfo(candidate: UsbDeviceInspector.Candidate, qualified: Boolean = false): String {
        val device = candidate.device
        val mode = if (qualified) candidate.mode.name else candidate.descriptorMode
        val name = device.productName ?: device.deviceName
        return "Mode: $mode | Device: $name | VID=${device.vendorId} | PID=${device.productId} | " +
            "interface=${candidate.interfaceIndex} | match=${candidate.matchKind.label}"
    }

    private fun setOperationSteps(steps: List<OperationStep>) {
        // Preserve the complete operation; the RecyclerView controls how many rows
        // are rendered at once. Truncating the model silently loses real steps.
        val completeSteps = steps.toList()
        synchronized(operationStepLock) { operationStepSnapshot = completeSteps }
        _operationSteps.postValue(completeSteps)
    }

    private fun markOperationStep(index: Int, status: OperationStepStatus, subtitle: String? = null,
                                  confirmed: Int? = null, parts: Long? = null) {
        val updated = synchronized(operationStepLock) {
            operationStepSnapshot.map { step ->
                if (step.index == index) step.copy(status = status, subtitle = subtitle ?: step.subtitle,
                    confirmedParts = confirmed ?: step.confirmedParts, totalParts = parts ?: step.totalParts) else step
            }.also { operationStepSnapshot = it }
        }
        _operationSteps.postValue(updated)
    }

    fun logConnectionStatus() {
        log(text(R.string.connection_status_header))

        val displayMode = when {
            fastbootProtocol?.isConnected == true -> {
                val fastbootd = when (fastbootProtocol?.currentDiagnostics()?.isUserspace?.trim()?.lowercase(Locale.ROOT)) {
                    "yes" -> true
                    "no" -> false
                    else -> null
                }
                ConnectionModeUiPolicy.resolve(ConnectionModeUiPolicy.Transport.FASTBOOT, fastbootd = fastbootd)
            }
            adbProtocol?.isConnected == true -> {
                val adbMode = when (adbProtocol?.peerMode) {
                    AdbProtocol.PeerMode.DEVICE -> ConnectionModeUiPolicy.AdbMode.SYSTEM
                    AdbProtocol.PeerMode.RECOVERY -> ConnectionModeUiPolicy.AdbMode.RECOVERY
                    AdbProtocol.PeerMode.SIDELOAD -> ConnectionModeUiPolicy.AdbMode.SIDELOAD
                    AdbProtocol.PeerMode.UNKNOWN, null -> ConnectionModeUiPolicy.AdbMode.UNKNOWN
                }
                ConnectionModeUiPolicy.resolve(ConnectionModeUiPolicy.Transport.ADB, adbMode = adbMode)
            }
            else -> when (_connectionState.value ?: ConnectionState.NONE) {
                ConnectionState.NONE -> ConnectionModeUiPolicy.DisplayMode.NO_DEVICE
                ConnectionState.CONNECTING -> ConnectionModeUiPolicy.DisplayMode.CONNECTING
                ConnectionState.FASTBOOT -> ConnectionModeUiPolicy.DisplayMode.FASTBOOT_UNKNOWN
                ConnectionState.ADB -> ConnectionModeUiPolicy.DisplayMode.ADB_UNKNOWN
                ConnectionState.ERROR -> ConnectionModeUiPolicy.DisplayMode.ERROR
            }
        }

        val modeLabel = ConnectionModeUiPolicy.logLabel(displayMode)
        log(text(R.string.state_label, modeLabel))

        val deviceInfo = connectedDeviceInfo
        if (deviceInfo == null) {
            log(text(R.string.device_not_connected))
        } else {
            val details = deviceInfo.substringAfter(" | ", missingDelimiterValue = "")
            log(text(R.string.shell_usb_mode, modeLabel) + if (details.isBlank()) "" else " | $details")
        }

        adbProtocol?.takeIf { it.isConnected }?.let { log(text(R.string.notice_peer_mode, it.peerMode.name)) }
        log(text(R.string.log_auto_saved, currentLogFile()?.absolutePath ?: text(R.string.log_folder_not_ready)))
    }

    fun currentDiagnosticDirectory(): File? = journalTarget?.let { File(it.key, "logs") }
    fun currentLogFile(): File? = journalTarget?.compact?.lastOrNull()
    fun currentLogFiles(): List<File> = journalTarget?.compact.orEmpty()
    fun currentTraceLogFiles(): List<File> = journalTarget?.trace.orEmpty()
    fun currentSessionSummaryFile(): File? = journalTarget?.summary
    fun currentDiagnosticSessionSummary(): DiagnosticSessionTracker.Snapshot = synchronized(logLock) {
        diagnosticSessionTracker.snapshot()
    }
    fun logSnapshot(): List<String> = synchronized(logLock) {
        lines.toList()
    }
    fun currentConnectionInfo(): String? = connectedDeviceInfo
    fun currentFastbootDiagnostics(): FastbootProtocol.DeviceDiagnostics? = fastbootProtocol?.currentDiagnostics()
    private fun currentInventoryRead(): InventoryRead.Current? =
        (_fastbootPartitionInventory.value as? InventoryRead.Current)?.takeIf {
            it.delivery.readable() && fastbootProtocol?.let { proto -> proto.isConnected && !proto.isSessionBroken } == true
        }

    /** A delayed transition must not erase a newer session's already published read. */
    private fun invalidateInventoryIfStale() {
        mainHandler.post {
            synchronized(operationLaunchLock) {
                if (_fastbootPartitionInventory.value is InventoryRead.Current && currentInventoryRead() == null) {
                    _fastbootPartitionInventory.value = InventoryRead.Stale
                }
            }
        }
    }

    /** Only completed current inventory can populate target suggestions and slot decisions. */
    fun currentFastbootPartitionInventory(): FastbootPartitionInventory.Snapshot? =
        currentInventoryRead()?.takeIf { it.status == FastbootInventoryReader.Status.COMPLETE }?.snapshot

    /** Partial evidence is inspectable, never action-authorizing. A display frame gets
     * status and rows from the same observation, without reading or retaining a device. */
    internal data class InventoryView(val snapshot: FastbootPartitionInventory.Snapshot?, val notice: Int?)
    internal fun inventoryView(): InventoryView = synchronized(operationLaunchLock) {
        val read = currentInventoryRead()
        val notice = when {
            fastbootProtocol?.isSessionBroken == true -> R.string.notice_fastboot_lost
            fastbootProtocol?.isConnected != true -> R.string.terminal_inventory_offline
            read == null && _fastbootPartitionInventory.value != null -> R.string.terminal_inventory_stale
            read == null -> R.string.terminal_inventory_not_read
            read.status == FastbootInventoryReader.Status.TRANSPORT_LOST -> R.string.notice_fastboot_lost
            read.status == FastbootInventoryReader.Status.UNAVAILABLE -> R.string.notice_inventory_partial
            read.status == FastbootInventoryReader.Status.PARTIAL -> R.string.terminal_inventory_incomplete
            else -> null
        }
        InventoryView(read?.snapshot, notice)
    }
    fun currentAdbDiagnostics(): AdbProtocol.DeviceDiagnostics? = adbProtocol?.currentDiagnostics()
    fun currentTransportSessionId(): String? = activeTransportSessionId
    fun currentBuildId(): String = BuildConfig.BUILD_ID

    /** Both GUI and terminal enter through the same admission monitor, with no pending queue. */
    fun refreshFastbootDiagnostics(): Boolean = synchronized(operationLaunchLock) {
        val lease = deviceSessions.captureFastboot()
        if (lease == null || !lease.handle.isConnected) {
            log(DiagnosticLogPolicy.Level.ERROR, text(R.string.notice_command_rejected, text(R.string.error_no_fastboot).trimEnd('.')))
            return@synchronized false
        }
        val proto = lease.handle
        val terminalRequest = terminalSubmission.get() == true
        startOperation(text(R.string.notif_fastboot_diagnostics), text(R.string.notif_updating_device), heavy = false,
            expectedProtocol = proto, inventoryPilot = true, requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            val delivery = InventoryReadDelivery(serviceJob) {
                !viewModelCleared.get() && deviceSessions.isCurrent(lease)
            }
            val port = object : FastbootInventoryReader.Port<FastbootProtocol.DeviceDiagnostics> {
                override fun refreshDiagnostics() = proto.refreshDiagnostics(force = true)
                override fun collectInventory(diagnostics: FastbootProtocol.DeviceDiagnostics) =
                    proto.collectPartitionInventory(diagnostics)
                override fun transportHealthy() = proto.isConnected && !proto.isSessionBroken &&
                    proto.currentSessionState != FastbootProtocol.SessionState.CLOSED
            }
            // This is the service IO worker. The journal stores only identity and typed
            // read facts, never cached targets. No second transport owner or queue.
            val receipt = try {
                inventoryEvidence.read(operationId, processSessionId, lease.generation,
                    { deviceSessions.isCurrent(lease) && port.transportHealthy() },
                    delivery::requireCurrent, port)
            } catch (error: InventoryOperationEvidence.StorageFailure) {
                logFileOnly("Inventory journal: ${error.stackTraceToString()}")
                failOperation(text(R.string.g2_inventory_journal_failed))
            }
            val inventory = receipt.snapshot
            var deliveredStatus = receipt.status
            // Check after the blocking call and again at delivery. The cancellation
            // or reconnect that won while Main was busy drops the entire old result.
            delivery.publishOn(Dispatchers.Main.immediate) {
                // Commit to observable state under the admission monitor (never the wire lock).
                // A background reconnect cannot interleave. Main observers may re-enter this
                // monitor on the same thread, so revalidate between synchronous notifications.
                synchronized(operationLaunchLock) {
                    delivery.requireCurrent()
                    if (!port.transportHealthy()) deliveredStatus = FastbootInventoryReader.Status.TRANSPORT_LOST
                    _fastbootPartitionInventory.value = InventoryRead.Current(delivery,
                        inventory.takeIf { deliveredStatus != FastbootInventoryReader.Status.TRANSPORT_LOST }, deliveredStatus)
                    delivery.requireCurrent()
                    _fastbootDiagnostics.value = receipt.diagnostics
                    delivery.requireCurrent()
                    if (!port.transportHealthy()) deliveredStatus = FastbootInventoryReader.Status.TRANSPORT_LOST
                    if (deliveredStatus == FastbootInventoryReader.Status.TRANSPORT_LOST) _connectionState.value = ConnectionState.ERROR
                }
            }
            delivery.requireCurrent()
            diagnosticSessionTracker.recordMilestone("fastboot.partition-inventory", receipt.collectionMs)
            if (inventory != null) {
                val topology = when (inventory.topology) {
                    FastbootPartitionInventory.SlotTopology.LEGACY_A_ONLY -> "legacy A-only (without A/B)"
                    FastbootPartitionInventory.SlotTopology.A_B -> "A/B"
                    FastbootPartitionInventory.SlotTopology.UNKNOWN -> "unknown"
                }
                val incomplete = inventory.entries.count { it.missingFields.isNotEmpty() }
                log(
                    "ℹ️ Partition inventory: ${inventory.entries.size}, " +
                        "topology=$topology, incomplete=$incomplete, " +
                        "point-queries=${inventory.pointQueryCount}, status=${inventory.finalStatus}"
                )
                // All non-informational warnings must be retained in diagnostics.
                inventory.warnings
                    .filter { it.severity != FastbootPartitionInventory.WarningSeverity.INFO }
                    .forEach { warning -> log("⚠️ Inventory ${warning.code}: ${warning.message}") }
            }
            delivery.requireCurrent()
            if (!port.transportHealthy()) deliveredStatus = FastbootInventoryReader.Status.TRANSPORT_LOST
            when (deliveredStatus) {
                FastbootInventoryReader.Status.TRANSPORT_LOST -> failFastbootResult(proto, text(R.string.notice_fastboot_lost))
                FastbootInventoryReader.Status.UNAVAILABLE -> failOperation(text(R.string.notice_inventory_partial))
                FastbootInventoryReader.Status.PARTIAL -> failOperation(text(R.string.terminal_inventory_incomplete))
                FastbootInventoryReader.Status.COMPLETE -> if (terminalRequest) {
                    appendLocalTerminalOutput(text(R.string.terminal_inventory_refreshed, checkNotNull(inventory).entries.size))
                } else Unit
            }
        } != null
    }

    // ─── ВЫПОЛНЕНИЕ КОМАНД ───────────────────────────────────────────────────

    /**
     * Полный процесс разблокировки загрузчика Xiaomi (официальный Mi Unlock).
     * Требует: устройство в fastboot + авторизованный Mi-аккаунт (auth).
     * Шаги: чтение product+token с устройства → nonce → clear → новый nonce → ahaUnlock →
     * staging encryptData + oem unlock.
     */
    fun runMiUnlock(
        auth: MiAccountClient.AuthResult,
        onAuthExpired: () -> Unit = {}
    ) {
        startOperation(text(R.string.notif_fastboot_command), "Mi Unlock", heavy = true, requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            _miUnlockRejection.postValue(null)
            val proto = fastbootProtocol
            if (proto?.isConnected != true) {
                val message = text(R.string.notice_mi_connect)
                log("❌ $message")
                failOperation(message)
            }

            log(text(R.string.notice_mi_read))
            val product = proto.getVar("product")?.replace(Regex("\\s"), "")
            if (product.isNullOrEmpty()) {
                val message = text(R.string.notice_mi_product)
                log("❌ $message")
                failOperation(message)
            }
            log("📱 product: $product")
            val transportSessionId = currentTransportSessionId()

            val serial = proto.currentDiagnostics()?.serialno?.trim()?.takeIf { it.isNotBlank() }
            val deviceToken = proto.readXiaomiUnlockToken()
            if (deviceToken.isNullOrEmpty()) {
                val message = text(R.string.notice_mi_token_missing)
                log("❌ $message")
                failOperation(message)
            }
            log("🔑 deviceToken received (${deviceToken.length} characters)")

            // Новая явная попытка отменяет только старый незавершённый verify-marker.
            clearPendingUnlockVerification()

            try {
                val client = MiUnlockClient(
                    host = auth.host,
                    ssecurity = auth.ssecurity,
                    serviceCookies = auth.serviceCookies,
                    userId = auth.userId,
                    deviceId = auth.deviceId
                )
                log("🌐 Mi Unlock transport: migate-auth + signed-query v3 (${BuildConfig.VERSION_NAME})")
                log("🌐 Requesting a nonce and checking whether unlock erases data...")
                val clearInfo = client.checkClear(product)
                if (clearInfo.notice.isNotEmpty()) log("ℹ️ ${clearInfo.notice}")
                log(when (clearInfo.clearsData) {
                    true -> "⚠️ Unlocking WILL ERASE device data"
                    false -> "ℹ️ Xiaomi reports that unlocking will not erase device data"
                    null -> "⚠️ Xiaomi did not report whether unlocking will erase device data"
                })

                log("🌐 Requesting a new nonce for the Xiaomi unlock request...")
                val encryptDataHex = client.requestUnlock(product, deviceToken)
                log(text(R.string.notice_mi_received))

                val bytes = hexToBytes(encryptDataHex)
                val file = File(getApplication<Application>().filesDir, "encryptData")
                file.outputStream().use { it.write(bytes) }
                val result = try {
                    proto.stageAndOemUnlockDetailed(file) {
                        confirmSuccess(text(R.string.mi_unlock_success_detail))
                    }
                } finally {
                    runCatching { file.delete() }
                }

                when (result) {
                    MiUnlockDeviceOperation.Result.Confirmed -> Unit
                    is MiUnlockDeviceOperation.Result.Failed ->
                        failOperation(text(R.string.mi_unlock_device_failed, result.stage.name, result.reason))
                    is MiUnlockDeviceOperation.Result.Unconfirmed -> {
                        // Optional later Fastboot evidence may resolve a lost reply. A received
                        // final OKAY never creates this marker or requires another Fastboot boot.
                        persistPendingUnlockVerification(product, serial)
                        verificationPending(text(R.string.mi_unlock_result_unconfirmed, result.reason))
                    }
                }
            } catch (abort: OperationAbort) {
                throw abort
            } catch (e: MiUnlockClient.SessionExpiredException) {
                val message = text(R.string.notice_mi_expired)
                log("❌ $message")
                postMainThread { onAuthExpired() }
                failOperation(message)
            } catch (e: MiUnlockClient.BusinessException) {
                val message = e.message ?: "Xiaomi code ${e.code}"
                log(text(R.string.notice_mi_error, message))
                e.waitHours?.let { log("ℹ️ " + text(R.string.mi_unlock_server_wait_hours, it)) }
                _miUnlockRejection.postValue(
                    MiUnlockRejection(auth.userId, auth.dataCenterZone, transportSessionId, product,
                        e.code, e.serverText, e.waitHours)
                )
                if (e.code == 20045) {
                    log(text(R.string.notice_mi_check_zone, auth.dataCenterZone))
                } else {
                    log(text(R.string.notice_mi_detail))
                }
                failOperation(message)
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                log(text(R.string.notice_mi_error, msg))
                val hasSpecificReason = msg.contains("Xiaomi code") ||
                    msg.contains("Xiaomi:") ||
                    msg.contains("code ")
                if (!hasSpecificReason) {
                    log(text(R.string.notice_mi_unspecified))
                } else {
                    log(text(R.string.notice_mi_detail))
                }
                failOperation(msg)
            }
        }
    }


    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.trim()
        require(clean.isNotEmpty()) { "Hex payload is empty" }
        require(clean.length % 2 == 0) { "Hex must have even length" }
        return ByteArray(clean.length / 2) { index ->
            val high = Character.digit(clean[index * 2], 16)
            val low = Character.digit(clean[index * 2 + 1], 16)
            require(high >= 0 && low >= 0) { "Invalid hex payload at byte $index" }
            ((high shl 4) + low).toByte()
        }
    }

    private fun postMainThread(block: () -> Unit) {
        mainHandler.post(block)
    }

    internal fun logLocalTerminal(message: String) = log("> $message")

    internal fun appendLocalTerminalOutput(message: String) {
        synchronized(logLock) { appendTerminalLocked(message) }
    }

    private fun executeScriptFastbootCommand(
        arguments: List<String>,
        workingDirectory: File,
        proto: FastbootProtocol,
        callbackLifetime: Job,
        checkCancelled: () -> Unit,
    ): FastbootShellBridge.Result {
        checkCancelled()
        fun beginScriptOperation(): Boolean {
            checkCancelled()
            val ready = proto.beginOperation()
            try {
                checkCancelled()
            } catch (error: Exception) {
                proto.cancel()
                throw error
            }
            return ready
        }
        fun wireResult(message: String, prefix: List<String> = emptyList()): FastbootShellBridge.Result {
            val incident = proto.sessionFailure
            if (incident != null) throw FastbootWireFailure(fastbootCause(incident), message).also { it.commandOutput = prefix }
            return FastbootShellBridge.Result(1, prefix + message)
        }
        fun usageError(message: String) = FastbootShellBridge.Result(2, listOf(message))
        if (arguments.isEmpty()) return FastbootShellBridge.Result(1, listOf(text(R.string.notice_fastboot_incomplete)))
        if (!proto.isConnected) return FastbootShellBridge.Result(1, listOf("❌ " + text(R.string.rom_script_disconnected)))

        var index = 0
        var serial: String? = null
        var wipe = false
        var force = false
        var filesystemOptions = emptySet<String>()
        var sparseLimit = 0L
        var setActiveRequested = false
        var disableVerity = false
        var disableVerification = false
        var slot: String? = null
        var setActiveOption: String? = null
        val values = arguments.toMutableList()
        while (index < values.size && values[index].startsWith('-')) {
            when {
                values[index] == "-s" -> {
                    val value = values.getOrNull(index + 1).orEmpty()
                    serial = try {
                        FastbootSerialSelection.select(serial, value)
                    } catch (_: IllegalArgumentException) {
                        val reason = if (value.isBlank()) R.string.notice_option_value else R.string.notice_serial_conflict
                        return usageError(text(reason, "-s"))
                    }
                    index += 2
                }
                values[index] == "-w" -> { wipe = true; index++ }
                values[index].startsWith("-S") || values[index] == "--sparse-limit" ||
                    values[index].startsWith("--sparse-limit=") -> {
                    val token = values[index]
                    val separate = token == "-S" || token == "--sparse-limit"
                    val raw = when {
                        separate -> values.getOrNull(index + 1) ?: return usageError(text(R.string.notice_option_value, token))
                        token.startsWith("--sparse-limit=") -> token.substringAfter('=')
                        else -> token.substring(2)
                    }
                    sparseLimit = try {
                        FastbootFlashImage.parseLimit(raw)
                    } catch (_: IllegalArgumentException) {
                        return usageError(text(R.string.notice_sparse_limit, raw))
                    }
                    index += if (separate) 2 else 1
                }
                values[index] == "--fs-options" || values[index].startsWith("--fs-options=") -> {
                    val raw = if (values[index] == "--fs-options") {
                        values.getOrNull(index + 1) ?: return usageError(text(R.string.notice_option_value, "--fs-options"))
                    } else values[index].substringAfter('=')
                    filesystemOptions = try {
                        filesystemOptions + FastbootHostSyntax.filesystemOptions(raw)
                    } catch (_: IllegalArgumentException) {
                        return usageError(text(R.string.notice_fs_options, raw))
                    }
                    index += if (values[index] == "--fs-options") 2 else 1
                }
                values[index] == "-i" || values[index] == "-p" -> {
                    return usageError(text(R.string.rom_script_option_device, values[index]))
                }
                values[index] == "--disable-verity" -> { disableVerity = true; index++ }
                values[index] == "--disable-verification" -> { disableVerification = true; index++ }
                values[index] == "--slot" -> {
                    slot = values.getOrNull(index + 1)
                        ?: return usageError(text(R.string.notice_option_value, "--slot"))
                    index += 2
                }
                values[index].startsWith("--slot=") -> {
                    slot = values[index].substringAfter('=')
                    index++
                }
                values[index] == "--set-active" || values[index] == "-a" -> {
                    setActiveRequested = true
                    index++
                }
                values[index].startsWith("--set-active=") -> {
                    setActiveRequested = true
                    setActiveOption = values[index].substringAfter('=')
                    index++
                }
                values[index] in setOf("--skip-reboot", "--verbose") -> index++
                values[index] == "--force" -> { force = true; index++ }
                else -> return usageError(text(R.string.rom_script_unknown_option, values[index]))
            }
        }
        val commandTokens = values.drop(index)
        val command = commandTokens.ifEmpty {
            when {
                setActiveRequested -> listOf("set_active") + listOfNotNull(setActiveOption ?: slot)
                wipe -> listOf("wipe")
                else -> emptyList()
            }
        }
        if (command.isEmpty()) return usageError(text(R.string.notice_fastboot_incomplete))
        val verb = command[0].lowercase(Locale.US)
        // Execute CLI combinations through the same host-plan composer used
        // by the interactive terminal. Plan preparation precedes USB mutation.
        val wipeSteps = if (wipe) {
            val primary = when (verb) {
                "wipe" -> emptyList()
                "flash" -> {
                    val partition = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "flash PARTITION FILE"))
                    val filename = command.getOrNull(2) ?: return usageError(text(R.string.rom_script_usage, "flash PARTITION FILE"))
                    if (command.size != 3 || !partition.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) {
                        return usageError(text(R.string.rom_script_usage, "flash PARTITION FILE"))
                    }
                    val file = File(filename).let { if (it.isAbsolute) it else File(workingDirectory, filename) }.canonicalFile
                    if (!file.isFile || !file.canRead()) return FastbootShellBridge.Result(1, listOf(text(R.string.notice_path_missing, file.path)))
                    listOf(FastbootExecutionStep.Flash(partition, file,
                        slot.takeUnless { FlashOperationDraftPolicy.isExplicitSlotTarget(partition) }))
                }
                "erase" -> {
                    val partition = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "erase PARTITION"))
                    if (command.size != 2 || !partition.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) {
                        return usageError(text(R.string.rom_script_usage, "erase PARTITION"))
                    }
                    listOf(FastbootExecutionStep.PartitionCommand("erase", partition,
                        slot.takeUnless { FlashOperationDraftPolicy.isExplicitSlotTarget(partition) }))
                }
                "reboot" -> {
                    val wire = when (command) {
                        listOf("reboot") -> "reboot"
                        listOf("reboot", "bootloader") -> "reboot-bootloader"
                        listOf("reboot", "fastboot") -> "reboot:fastboot"
                        else -> return usageError(text(R.string.rom_script_invalid_args, verb))
                    }
                    listOf(FastbootExecutionStep.Raw(wire))
                }
                "reboot-bootloader", "reboot-edl", "continue" -> listOf(FastbootExecutionStep.Raw(verb))
                "getvar" -> {
                    val name = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "getvar KEY"))
                    if (command.size != 2 || !name.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) {
                        return usageError(text(R.string.rom_script_usage, "getvar KEY"))
                    }
                    listOf(FastbootExecutionStep.Raw("getvar:$name"))
                }
                "set_active", "--set-active" -> if (setActiveRequested && commandTokens.isEmpty()) {
                    emptyList() // FastbootHostSyntax.compose adds the requested slot once.
                } else {
                    val active = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "set_active SLOT"))
                    listOf(FastbootExecutionStep.SetActive(active.removePrefix("_").lowercase(Locale.US)))
                }
                "boot" -> {
                    val filename = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "boot FILE"))
                    if (command.size != 2) return usageError(text(R.string.rom_script_usage, "boot FILE"))
                    val file = File(filename).let { if (it.isAbsolute) it else File(workingDirectory, filename) }.canonicalFile
                    if (!file.isFile || !file.canRead()) return FastbootShellBridge.Result(1, listOf(text(R.string.notice_path_missing, file.path)))
                    listOf(FastbootExecutionStep.Download(file, "boot"))
                }
                "flashing", "oem" -> listOf(FastbootExecutionStep.Raw(command.joinToString(" ")))
                else -> return usageError(text(R.string.rom_script_unknown_command, verb))
            }
            val active = setActiveOption?.removePrefix("_")?.lowercase(Locale.US) ?: slot
            FastbootHostSyntax.compose(primary, wipe = true, options = filesystemOptions,
                active = active, force = force, activeRequested = setActiveRequested)
        } else emptyList()

        if (serial != null) {
            if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
            val actual = FastbootSerialSelection.actual(currentUsbSerial()) { proto.getVar("serialno") }
            if (!FastbootSerialSelection.matches(serial, actual)) {
                return FastbootShellBridge.Result(1, listOf("❌ " + text(
                    R.string.rev19_fastboot_serial_mismatch, serial, actual ?: text(R.string.device_bool_unknown)
                )))
            }
        }

        // Only read-only slot queries precede confirmation. Execute exactly these wire
        // commands afterwards, including for `-w erase`; never resolve "other"/"all" twice.
        val eraseTargets = if (verb == "erase") {
            if (command.size != 2 || !command[1].matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) {
                return usageError(text(R.string.rom_script_usage, "erase PARTITION"))
            }
            if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
            proto.resolveDestructiveTargets(command[1], slot)?.takeIf { it.isNotEmpty() }
                ?: return wireResult(text(R.string.rom_script_target_unresolved, command[1]))
        } else emptyList()

        val subcommand = command.getOrNull(1)?.lowercase(Locale.US).orEmpty()
        val lockOrWipe = wipe || verb == "erase" ||
            (verb == "flashing" && subcommand !in setOf("get_unlock_ability", "get-bootloader-info")) ||
            (verb == "oem" && subcommand !in setOf("device-info", "getvar"))
        if (lockOrWipe) {
            val summary = when {
                verb == "erase" -> listOfNotNull(
                    text(R.string.rom_script_erase, eraseTargets.joinToString(", ")),
                    text(R.string.rom_script_wipe).takeIf { wipe }
                ).joinToString("\n")
                wipe -> text(R.string.rom_script_wipe)
                else -> text(R.string.rom_script_bootloader, command.joinToString(" "))
            }
            val approved = runCatching {
                runBlocking(callbackLifetime) {
                    withTimeoutOrNull(120_000L) { requestLocalScriptConfirmation(summary) } ?: false
                }
            }.getOrDefault(false)
            if (!approved) {
                return FastbootShellBridge.Result(130, listOf(text(R.string.rom_script_cancelled)))
            }
        }

        checkCancelled()
        if (wipe) {
            if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
            val vbmetaFlash = wipeSteps.filterIsInstance<FastbootExecutionStep.Flash>()
                .firstOrNull { it.partition in setOf("vbmeta", "vbmeta_a", "vbmeta_b") }
            val patchedVbmeta = if ((disableVerity || disableVerification) && vbmetaFlash != null) {
                FastbootVbmeta.createPatchedCopy(
                    source = vbmetaFlash.file,
                    temporaryDirectory = File(getApplication<Application>().cacheDir, "terminal-vbmeta"),
                    disableVerity = disableVerity,
                    disableVerification = disableVerification,
                )
            } else null
            try {
                val plan = wipeSteps.flatMap { step ->
                    when {
                        step is FastbootExecutionStep.PartitionCommand && step.prefix == "erase" ->
                            eraseTargets.map { FastbootExecutionStep.Raw("erase:$it") }
                        patchedVbmeta != null && step === vbmetaFlash ->
                            listOf((step as FastbootExecutionStep.Flash).copy(file = patchedVbmeta))
                        else -> listOf(step)
                    }
                }
                executeFastbootHostPlan(proto, plan, sparseLimit, checkCancelled) { error(it) }
            } finally {
                patchedVbmeta?.delete()
            }
            return FastbootShellBridge.Result(0, listOf("✅ Fastboot host plan completed"))
        }
        val outcome = when (verb) {
            "devices" -> {
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                val actual = currentUsbSerial() ?: proto.getVar("serialno") ?: "unknown"
                FastbootShellBridge.Result(0, listOf("$actual	fastboot"))
            }
            "getvar" -> {
                val key = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "getvar KEY"))
                if (!key.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) return usageError(text(R.string.rom_script_var_name, key))
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                if (key.equals("all", ignoreCase = true)) {
                    val snapshot = proto.getVarAll() ?: return wireResult("❌ getvar all failed or returned an incomplete response")
                    if (!snapshot.complete || !snapshot.finalStatus.equals("OKAY", true)) {
                        return wireResult("❌ getvar all was incomplete: ${snapshot.finalStatus}")
                    }
                    FastbootShellBridge.Result(0, snapshot.variables.toSortedMap().map { "(bootloader) ${it.key}: ${it.value}" })
                } else {
                    val value = proto.getVar(key) ?: return wireResult("❌ getvar:$key failed or returned no value")
                    FastbootShellBridge.Result(0, listOf("(bootloader) $key: $value"))
                }
            }
            "flash" -> {
                val partition = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "flash PARTITION FILE"))
                if (!partition.matches(Regex("[A-Za-z0-9_.:-]{1,128}"))) return usageError(text(R.string.notice_partition_invalid, partition))
                val imagePath = command.getOrNull(2) ?: return usageError(text(R.string.rom_script_usage, "flash PARTITION FILE"))
                if (command.size != 3) return usageError(text(R.string.rom_script_usage, "flash PARTITION FILE"))
                val requestedSlot = slot?.removePrefix("_")?.lowercase(Locale.US)
                if (requestedSlot != null && requestedSlot !in setOf("all", "other") &&
                    !(requestedSlot.length == 1 && requestedSlot[0] in 'a'..'z')) {
                    return usageError(text(R.string.notice_slot_invalid, requestedSlot))
                }
                val image = File(imagePath).let { if (it.isAbsolute) it else File(workingDirectory, imagePath) }.canonicalFile
                if (!image.isFile || !image.canRead()) return FastbootShellBridge.Result(1, listOf(text(R.string.notice_path_missing, image.path)))
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                val explicitTarget = FlashOperationDraftPolicy.isExplicitSlotTarget(partition)
                // Exact partition names win over --slot, consistent with Quick/Mass Flash.
                val targetPartitions = if (explicitTarget) listOf(partition)
                else proto.resolveSlotPartitionTargets(partition, requestedSlot)
                    ?: return wireResult(text(R.string.rom_script_target_unresolved, partition))
                val lines = mutableListOf<String>()
                val patchedVbmeta = if ((disableVerity || disableVerification) &&
                    partition in setOf("vbmeta", "vbmeta_a", "vbmeta_b")) {
                    FastbootVbmeta.createPatchedCopy(source = image,
                        temporaryDirectory = File(getApplication<Application>().cacheDir, "terminal-vbmeta"),
                        disableVerity = disableVerity, disableVerification = disableVerification)
                } else null
                try {
                    prepareFlashSource(proto, FirmwareSource.WorkspaceFile(patchedVbmeta ?: image),
                        sparseLimit, checkCancelled = checkCancelled).use { prepared ->
                        for (targetPartition in targetPartitions) {
                            if (!beginScriptOperation()) return wireResult("❌ Fastboot session is not ready before flash:$targetPartition", lines.toList())
                            val result = flashPreparedImage(proto, targetPartition, prepared, checkCancelled = checkCancelled)
                            if (!result.success) return wireResult("❌ ${formatFlashFailure(targetPartition, result)}", lines.toList())
                            val flagNote = if (patchedVbmeta != null) " (AVB flags updated in a private copy)" else ""
                            lines += "✅ flash $targetPartition: ${image.name} (${result.dataBytesTransferred} bytes)$flagNote"
                        }
                    }
                } finally {
                    patchedVbmeta?.delete()
                }
                FastbootShellBridge.Result(0, lines)
            }
            "erase" -> {
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                executeFastbootHostPlan(proto, eraseTargets.map { FastbootExecutionStep.Raw("erase:$it") },
                    0, checkCancelled) { error(it) }
                FastbootShellBridge.Result(0, eraseTargets.map { "✅ erased $it" })
            }
            "set_active", "--set-active" -> {
                val active = command.getOrNull(1)?.removePrefix("_")?.lowercase(Locale.US)
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                executeFastbootHostPlan(proto, listOf(FastbootExecutionStep.SetActive(active)), 0, checkCancelled) { error(it) }
                FastbootShellBridge.Result(0, listOf("✅ active slot updated through shared Fastboot host plan"))
            }
            "reboot", "reboot-bootloader", "reboot-edl", "continue" -> {
                val wire = when {
                    verb == "reboot" && command.getOrNull(1) == "bootloader" -> "reboot-bootloader"
                    verb == "reboot" && command.getOrNull(1) == "fastboot" -> "reboot:fastboot"
                    verb == "reboot" && command.size > 1 -> return usageError(text(R.string.rom_script_reboot_target, command.drop(1).joinToString(" ")))
                    else -> verb
                }
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                if (setActiveRequested) {
                    executeFastbootHostPlan(proto, listOf(
                        FastbootExecutionStep.SetActive(setActiveOption ?: slot)
                    ), 0, checkCancelled) { error(it) }
                }
                if (proto.sendCommand(wire)) FastbootShellBridge.Result(0, listOf("✅ $wire accepted"))
                else wireResult("❌ $wire failed")
            }
            "flashing", "oem" -> {
                val request = command.joinToString(" ")
                if (request.any { it.code !in 32..126 } || request.length > 256) {
                    return usageError(text(R.string.rom_script_invalid_args, verb))
                }
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                if (proto.runTerminalCommand(request)) FastbootShellBridge.Result(0, listOf("✅ $request"))
                else wireResult("❌ $request failed")
            }
            "boot" -> {
                val imagePath = command.getOrNull(1) ?: return usageError(text(R.string.rom_script_usage, "boot FILE"))
                val image = File(imagePath).let { if (it.isAbsolute) it else File(workingDirectory, imagePath) }.canonicalFile
                if (!beginScriptOperation()) return wireResult("❌ " + text(R.string.notice_fastboot_unready))
                if (proto.downloadAndRun(image, "boot")) FastbootShellBridge.Result(0, listOf("✅ boot ${image.name}"))
                else wireResult("❌ boot ${image.name} failed")
            }
            else -> usageError(text(R.string.rom_script_unknown_command, verb))
        }
        if (setActiveRequested && outcome.exitCode == 0 &&
            verb !in setOf("set_active", "--set-active", "reboot", "reboot-bootloader", "reboot-edl", "continue")
        ) {
            if (!beginScriptOperation()) return wireResult("❌ Fastboot is not ready to set the active slot", outcome.lines)
            executeFastbootHostPlan(proto, listOf(
                FastbootExecutionStep.SetActive(setActiveOption ?: slot)
            ), 0, checkCancelled) { error(it) }
            return outcome.copy(lines = outcome.lines + "✅ active slot updated")
        }
        return outcome
    }

    private val _terminalSession = MutableLiveData<String?>(null)
    internal val terminalSession: LiveData<String?> = _terminalSession
    private val localPty get() = owner.pty
    internal fun interactiveIdentity(): Any? = localPty ?: if (owner === transportTab) adbProtocol?.interactiveIdentity else null
    internal fun interactiveTarget(): String? = localPty?.let {
        if (it.shell == "su") "LOCAL · SU?" else "LOCAL · " + it.shell
    } ?: if (isInteractiveAdbShellActive()) "ADB · shell" else null

    internal fun sendTerminalKeys(bytes: ByteArray): Boolean {
        val session = localPty
        val accepted = if (session != null) session.offer(bytes) else sendInteractiveAdbShellBytes(bytes)
        if (!accepted) appendLocalTerminalOutput(text(R.string.terminal_input_rejected))
        return accepted
    }

    internal fun submitLocalTerminalCommand(raw: String, command: String, workspace: File?): LocalTerminalAdmission =
        launchLocalTerminalCommand(localTerminalScope) { cancellation ->
            logLocalTerminal("${localShell.prompt()} $raw")
            try {
                if (command in setOf("sh", "su", "bash")) {
                    val bashPath = if (command == "bash") {
                        localShell.systemBash()?.absolutePath ?: run {
                            appendLocalTerminalOutput(text(R.string.terminal_bash_missing))
                            appendLocalTerminalOutput("exit: 127")
                            return@launchLocalTerminalCommand
                        }
                    } else null
                    val session = LocalPty(command, bashPath)
                    owner.pty = session
                    sessionChanged()
                    try {
                        // Tag only recognised prompts from this local PTY. Never infer
                        // identity from the draft, a past su command or remote output.
                        fun display(line: String) = TerminalInput.shellPrompt(line, localTerminalHome.absolutePath, command)
                        val code = localShell.interactive(session, { value, tail -> updatePtyPreview(display(value), tail) }) {
                            appendLocalTerminalOutput(display(it))
                        }
                        appendLocalTerminalOutput("exit: $code")
                    } finally {
                        owner.pty = null
                        updatePtyPreview("")
                        sessionChanged()
                    }
                    return@launchLocalTerminalCommand
                }
                val explicitLocal = raw.trimStart().let {
                    it == "local" || (it.startsWith("local") && it.getOrNull(5)?.isWhitespace() == true)
                }
                var hasOutput = false
                val output = localShell.execute(
                    line = if (explicitLocal) "local $command" else command,
                    workspace = { workspace },
                    cancellation = cancellation,
                    confirmOverwrite = ::requestLocalOverwrite,
                    confirmDelete = ::requestLocalDelete,
                    onShellPreview = { updatePtyPreview(if (it.isEmpty()) "" else "> [Local] $it") },
                    onShellOutput = { line ->
                        hasOutput = true
                        logLocalTerminal("[Local] $line")
                    },
                )
                when {
                    output == null -> appendLocalTerminalOutput(text(R.string.local_terminal_workspace_unavailable))
                    output.streamedOutput -> {
                        val ms = terminalRun?.elapsedMs() ?: 0L
                        if (!hasOutput && output.exitCode == 0 && ms >= 400L) {
                            appendLocalTerminalOutput(text(R.string.terminal_elapsed_done, TerminalInput.clock(ms)))
                        }
                    }
                    output.lines.isEmpty() -> logLocalTerminal("[Local] ${localShell.prompt(output.directory)}")
                    else -> output.lines.forEach { logLocalTerminal("[Local] $it") }
                }
                if (output != null && output.exitCode != 0) appendLocalTerminalOutput("exit: ${output.exitCode}")
            } catch (cancelled: CancellationException) {
                appendLocalTerminalOutput("^C")
                throw cancelled
            } catch (error: Exception) {
                appendLocalTerminalOutput(error.message ?: error.javaClass.simpleName)
            }
        }

    internal fun submitLocalTerminalScriptCommand(
        raw: String,
        command: String,
        workspace: File?,
    ): LocalTerminalAdmission {
        return synchronized(operationLaunchLock) {
            if (anyLocalRunning()) return@synchronized LocalTerminalAdmission.LOCAL_BUSY
            if (workspaceImport.isBusy) return@synchronized LocalTerminalAdmission.WORKSPACE_BUSY
            if (viewModelCleared.get() || connectionJob?.isCompleted == false || hasUnfinishedUsbOperation()) {
                return@synchronized LocalTerminalAdmission.USB_BUSY
            }
            localScriptServiceOwned = true
            val started = startOperation(
                title = text(R.string.rom_script_title),
                text = text(R.string.rom_script_running, raw),
                heavy = true,
                prepareFastbootSession = false,
                requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT,
            ) {
                val proto = fastbootProtocol ?: failOperation(text(R.string.rom_script_disconnected))
                val scriptContext = kotlinx.coroutines.currentCoroutineContext()
                val scriptGeneration = deviceSessions.currentGeneration
                val firstFastbootFailure = AtomicReference<String?>(null)
                val scriptLoss = ScriptTransportReceipt()
                fun recordWireLoss(error: FastbootWireFailure): FastbootShellBridge.Result {
                    // A nonzero shim status is visible even if the script redirects output.
                    // Preserve real command output. Only our own synthetic connection error
                    // moves to the service result so it cannot print once here and again there.
                    logFileOnly("Fastboot script wire failure: ${error.stackTraceToString()}")
                    scriptLoss.record(error.evidence)
                    return FastbootShellBridge.Result(1, error.commandOutput)
                }
                val checkScriptSession = {
                    scriptContext.ensureActive()
                    check(proto === fastbootProtocol && scriptGeneration == deviceSessions.currentGeneration && proto.isConnected) {
                        text(R.string.rom_script_session_changed)
                    }
                }
                val startedAt = SystemClock.elapsedRealtime()
                fun elapsed(): String {
                    val milliseconds = SystemClock.elapsedRealtime() - startedAt
                    return if (milliseconds < 1_000L) text(R.string.local_terminal_milliseconds, milliseconds)
                    else text(R.string.local_terminal_seconds, milliseconds / 1_000.0)
                }
                try {
                    logLocalTerminal("${localShell.prompt()} $raw")
                    var lastProgressAt: Long? = null
                    val output = localShell.execute(
                        line = command,
                        workspace = { workspace },
                        cancellation = ImportCancellation(),
                        onCopyProgress = { copiedBytes, totalBytes ->
                            val now = SystemClock.elapsedRealtime()
                            val previous = lastProgressAt
                            if (previous == null || now - previous >= 100L || copiedBytes == totalBytes) {
                                _localTerminalCopyProgress.postValue(LocalCopyProgress(copiedBytes, totalBytes))
                                lastProgressAt = now
                            }
                        },
                        confirmOverwrite = ::requestLocalOverwrite,
                        confirmDelete = ::requestLocalDelete,
                        fastbootCommand = ScriptFastbootCommands(proto::cancel) { arguments, directory, lifetime ->
                            val result = try {
                                executeScriptFastbootCommand(arguments, directory, proto, lifetime) {
                                    lifetime.ensureActive()
                                    checkScriptSession()
                                }
                            } catch (cancelled: CancellationException) {
                                FastbootShellBridge.Result(130, listOf("Fastboot script cancelled"))
                            } catch (error: FastbootWireFailure) {
                                recordWireLoss(error)
                            } catch (error: Exception) {
                                val incident = proto.sessionFailureFor(error)
                                if (incident != null) recordWireLoss(FastbootWireFailure(fastbootCause(incident),
                                    error.message ?: error.javaClass.simpleName, error))
                                else FastbootShellBridge.Result(1, listOf(error.message ?: error.javaClass.simpleName))
                            }
                            if (result.exitCode != 0) {
                                firstFastbootFailure.compareAndSet(null, result.lines.firstOrNull() ?: "Fastboot exit ${result.exitCode}")
                            }
                            result
                        },
                        onShellOutput = ::appendLocalTerminalOutput,
                    ) ?: failOperation(text(R.string.local_terminal_workspace_unavailable))

                    when {
                        output.streamedOutput -> Unit
                        output.lines.isEmpty() -> logLocalTerminal(
                            text(R.string.local_terminal_working_directory, localShell.prompt(output.directory))
                        )
                        else -> output.lines.forEach(::logLocalTerminal)
                    }
                    // A script can handle an exit status or run another local command and end
                    // with zero. That does not constitute a receipt from the device.
                    scriptLoss.atExit(output.exitCode) { code -> text(R.string.link_script_exit, code) }?.let {
                        failTransport(text(R.string.rom_script_failed, output.exitCode), it)
                    }
                    if (output.exitCode != 0) {
                        logLocalTerminal("✕ ${text(R.string.local_terminal_failed, elapsed(), text(R.string.local_terminal_exit_code, output.exitCode))}")
                        failOperation(text(R.string.rom_script_failed, output.exitCode))
                    }
                    scriptContext.ensureActive()
                    firstFastbootFailure.get()?.let {
                        logLocalTerminal(text(R.string.rom_script_earlier_error, it))
                    }
                    logLocalTerminal("✓ ${text(R.string.local_terminal_finished, elapsed())}")
                    confirmSuccess(text(R.string.rom_script_completed))
                } catch (cancelled: CancellationException) {
                    logLocalTerminal("! ${text(R.string.local_terminal_cancelled, elapsed())}")
                    throw cancelled
                } catch (abort: OperationAbort) {
                    throw abort
                } catch (error: Exception) {
                    logLocalTerminal("✕ ${text(R.string.local_terminal_failed, elapsed(), error.message ?: error.javaClass.simpleName)}")
                    throw error
                } finally {
                    _localTerminalCopyProgress.postValue(null)
                }
            } != null
            if (!started) localScriptServiceOwned = false
            if (started) LocalTerminalAdmission.STARTED else LocalTerminalAdmission.USB_BUSY
        }
    }

    private suspend fun requestLocalOverwrite(file: File): Boolean = filePrompt.withLock {
        val confirmation = LocalOverwriteConfirmation(LocalOverwriteRequest(file), CompletableDeferred())
        synchronized(operationLaunchLock) {
            localOverwriteConfirmation = confirmation
            _localTerminalOverwrite.postValue(confirmation.request)
        }
        return try {
            confirmation.answer.await()
        } finally {
            synchronized(operationLaunchLock) {
                if (localOverwriteConfirmation === confirmation) {
                    localOverwriteConfirmation = null
                    _localTerminalOverwrite.postValue(null)
                }
            }
        }
    }

    internal fun answerLocalOverwrite(request: LocalOverwriteRequest, replace: Boolean) {
        val confirmation = synchronized(operationLaunchLock) {
            localOverwriteConfirmation?.takeIf { it.request === request }
        }
        confirmation?.answer?.complete(replace)
    }

    private suspend fun requestLocalDelete(file: File): Boolean = filePrompt.withLock {
        val confirmation = LocalDeleteConfirmation(LocalDeleteRequest(file), CompletableDeferred())
        synchronized(operationLaunchLock) {
            localDeleteConfirmation = confirmation
            _localTerminalDelete.postValue(confirmation.request)
        }
        return try {
            confirmation.answer.await()
        } finally {
            synchronized(operationLaunchLock) {
                if (localDeleteConfirmation === confirmation) {
                    localDeleteConfirmation = null
                    _localTerminalDelete.postValue(null)
                }
            }
        }
    }

    internal fun answerLocalDelete(request: LocalDeleteRequest, delete: Boolean) {
        val confirmation = synchronized(operationLaunchLock) {
            localDeleteConfirmation?.takeIf { it.request === request }
        }
        confirmation?.answer?.complete(delete)
    }

    private suspend fun requestLocalScriptConfirmation(message: String): Boolean {
        val confirmation = LocalScriptConfirmation(LocalScriptConfirmationRequest(message), CompletableDeferred())
        synchronized(operationLaunchLock) {
            localScriptConfirmationState?.answer?.complete(false)
            localScriptConfirmationState = confirmation
            _localScriptConfirmation.postValue(confirmation.request)
        }
        return try {
            confirmation.answer.await()
        } finally {
            synchronized(operationLaunchLock) {
                if (localScriptConfirmationState === confirmation) {
                    localScriptConfirmationState = null
                    _localScriptConfirmation.postValue(null)
                }
            }
        }
    }

    internal fun answerLocalScriptConfirmation(request: LocalScriptConfirmationRequest, approved: Boolean) {
        val confirmation = synchronized(operationLaunchLock) {
            localScriptConfirmationState?.takeIf { it.request === request }
        }
        confirmation?.answer?.complete(approved)
    }

    internal fun launchLocalTerminalCommand(
        scope: CoroutineScope,
        block: suspend (ImportCancellation) -> Unit
    ): LocalTerminalAdmission {
        val operation = synchronized(operationLaunchLock) {
            val tab = selected
            if (tab.operation != null || tab.run != null) return LocalTerminalAdmission.LOCAL_BUSY
            if (viewModelCleared.get() || connectionJob?.isCompleted == false ||
                (hasUnfinishedUsbOperation() && !otherTerminalOwnsTransport) || localScriptServiceOwned || localFileHash.isBusy) {
                return LocalTerminalAdmission.USB_BUSY
            }
            if (workspaceImport.isBusy) return LocalTerminalAdmission.WORKSPACE_BUSY

            val cancellation = ImportCancellation()
            val job = scope.launch(terminalWorker.asContextElement(tab), start = CoroutineStart.LAZY) { block(cancellation) }
            val local = LocalTerminalOperation(job, cancellation)
            tab.operation = local
            tab.run = TerminalRun(submittedTarget.get() ?: "LOCAL", local = true)
            _localTerminalRunning.postValue(true)
            job.invokeOnCompletion {
                synchronized(operationLaunchLock) {
                    // Keep the reservation through cancellation and temporary-file cleanup.
                    if (tab.operation === local) {
                        tab.operation = null
                        tab.run = null
                        _localTerminalRunning.postValue(anyLocalRunning())
                        sessionChanged()
                    }
                }
            }
            local
        }
        operation.job.start()
        return LocalTerminalAdmission.STARTED
    }

    internal fun cancelLocalTerminalCommand() {
        val operation = synchronized(operationLaunchLock) {
            // Resolve ownership and request cancellation under the same lock.
            // A later USB operation must never receive a stale terminal stop.
            if (localScriptServiceOwned && selected === transportTab) {
                cancelActiveOperation()
                return
            }
            selected.operation ?: return
        }
        if (operation.cancellation.cancel()) operation.job.cancel()
    }

    /** UI teardown releases only ordinary local commands/PTYs. A ROM script is
     * owned by the foreground service until explicit Stop or transport shutdown. */
    internal fun cancelUiOwnedTerminalJobs() {
        val jobs = synchronized(operationLaunchLock) { tabs.mapNotNull { it.operation } }
        jobs.forEach { if (it.cancellation.cancel()) it.job.cancel() }
    }

    fun runFastbootCommand(cmd: String, heavy: Boolean = true, expectedSerial: String? = null,
                           expectedProtocol: FastbootProtocol? = null) {
        val rebootTitle = fastbootRebootTitle(cmd)
        startOperation(
            getApplication<Application>().withAppLanguage().fastbootOperationTitle(cmd),
            if (rebootTitle != null) text(R.string.op_sending_reboot) else text(R.string.notif_executing, cmd),
            heavy = heavy,
            expectedFastbootSerial = expectedSerial,
            expectedProtocol = expectedProtocol,
            requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT
        ) {
            val proto = fastbootProtocol ?: failOperation(text(R.string.error_no_fastboot))
            if (!proto.isConnected) failOperation(text(R.string.error_no_fastboot))
            val ok = if (heavy) proto.sendCommand(cmd) else proto.runTerminalCommand(cmd)
            if (!ok) failFastbootResult(proto, text(R.string.rev11_fastboot_command_failed, cmd))
            if (rebootTitle != null) confirmSuccess(text(R.string.op_reboot_accepted))
        }
    }

    internal fun runFastbootTerminalPlan(steps: List<FastbootExecutionStep>, expectedSerial: String? = null,
                                         sparseLimit: Long = 0, reviewed: ReviewedFlashTargets? = null) {
        if (reviewed != null) {
            val step = steps.singleOrNull()
            require(step is FastbootExecutionStep.Format ||
                step is FastbootExecutionStep.PartitionCommand && step.prefix == "erase")
        }
        val heavy = steps.any { it !is FastbootExecutionStep.Raw && it !is FastbootExecutionStep.Inspect && it !is FastbootExecutionStep.PartitionCommand }
        val one = steps.singleOrNull()
        val title = when (one) {
            is FastbootExecutionStep.Raw -> getApplication<Application>().withAppLanguage().fastbootOperationTitle(one.command)
            is FastbootExecutionStep.Flash -> text(R.string.op_flash_target, one.partition)
            is FastbootExecutionStep.Download -> text(R.string.op_image_transfer)
            else -> text(R.string.notif_fastboot_command)
        }
        startOperation(title, text(R.string.rev21_preparing_plan),
            heavy = heavy, expectedFastbootSerial = expectedSerial, expectedProtocol = reviewed?.transport,
            requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            val proto = fastbootProtocol ?: failOperation(text(R.string.error_no_fastboot))
            if (!proto.isConnected) failOperation(text(R.string.error_no_fastboot))
            val context = kotlinx.coroutines.currentCoroutineContext()
            try {
                executeFastbootHostPlan(proto, steps, sparseLimit, { context.ensureActive() }, reviewed, ::failOperation)
                if (one is FastbootExecutionStep.Raw && fastbootRebootTitle(one.command) != null)
                    confirmSuccess(text(R.string.op_reboot_accepted))
            } catch (error: FastbootWireFailure) {
                failTransport(error.message.orEmpty(), error.evidence)
            }
        }
    }


    private class FastbootWireFailure(val causeOfLoss: TransportFailureNotices.Cause, fallback: String,
                                      original: Throwable? = null) : IOException(fallback, original) {
        var summary: String? = null
        var commandOutput: List<String> = emptyList()
        val evidence get() = TransportFailureNotices.Evidence(causeOfLoss, stepSummary = summary)
    }

    /** One shared preflight/formatter/USB execution path for interactive and scripted plans. */
    private fun executeFastbootHostPlan(
        proto: FastbootProtocol,
        steps: List<FastbootExecutionStep>,
        sparseLimit: Long,
        checkCancelled: () -> Unit,
        reviewed: ReviewedFlashTargets? = null,
        fail: (String) -> Nothing,
    ) {
        val cache = getApplication<Application>().cacheDir
        val needsImages = steps.any { it is FastbootExecutionStep.Format || it is FastbootExecutionStep.Wipe || it is FastbootExecutionStep.WipeSuper }
        // Admission is exclusive. Remove private images left by a killed process before creating this job's directory.
        if (needsImages) cache.listFiles()?.filter { it.isDirectory && it.name.matches(Regex("fastboot-host-[0-9a-f-]{36}")) }
            ?.forEach { checkCancelled(); check(it.deleteRecursively()) { "Could not remove interrupted Fastboot images" } }
        val directory = if (needsImages) File(cache, "fastboot-host-${UUID.randomUUID()}") else cache
        if (needsImages) check(directory.mkdirs()) { "Could not create private Fastboot image workspace" }
        try {
            // Capture loss at the exact failed wire call, not when a later local exception is caught.
            fun wireFailure(fallback: String) {
                proto.sessionFailure?.let { throw FastbootWireFailure(fastbootCause(it), fallback) }
            }
            fun failed(fallback: String): Nothing { wireFailure(fallback); fail(fallback) }
            val port = object : FastbootPlanPort {
                override fun getVar(name: String) = proto.getVar(name).also { if (it == null) wireFailure("getvar:$name") }
                override fun downloadLimitBytes() = proto.hostDownloadLimitBytes().also { if (it == null) wireFailure("getvar:max-download-size") }
                override fun targets(partition: String, slot: String?) = proto.resolveSlotPartitionTargets(partition, slot)
                    ?: failed(text(R.string.rev13_fastboot_slot_error, partition))
                override fun destructiveTargets(partition: String, slot: String?): List<String> {
                    val names = proto.resolveDestructiveTargets(partition, slot)
                        ?: failed(text(R.string.rev13_fastboot_slot_error, partition))
                    if (reviewed != null && !reviewed.matches(proto, names)) failed(text(R.string.flash_review_changed))
                    return names
                }
                override fun command(command: String) = proto.runTerminalCommand(command).also { if (!it) wireFailure(command) }
                override fun flash(partition: String, source: PreparedFlashSource) {
                    val result = flashPreparedImage(proto, partition, source, checkCancelled = checkCancelled)
                    if (!result.success) failed(formatFlashFailure(partition, result))
                }
                override fun download(file: File, command: String) {
                    if (!proto.downloadAndRun(file, command)) failed(text(R.string.rev11_fastboot_download_failed, command))
                }
                override fun fetch(partition: String, file: File) {
                    if (!proto.fetchPartition(partition, file)) failed(text(R.string.notice_fetch_failed, partition))
                }
                override fun inspect(partition: String) {
                    if (proto.inspectLogicalPartition(partition) == null) failed(text(R.string.rev11_fastboot_logical_info_failed, partition))
                }
            }
            // Pure getvar/erase/flash plans do not require a filesystem formatter.
            // Construct it only if preparation actually needs a generated image.
            val nativeFormatter by lazy {
                FastbootFilesystemFormatter(
                    BundledFilesystemTools.fromDirectory(File(getApplication<Application>().applicationInfo.nativeLibraryDir)),
                    nextData = AndroidImageExtents::nextData, log = ::log)
            }
            val formatter = FilesystemFormatter { spec, destination, cancel ->
                nativeFormatter.generate(spec, destination, cancel)
            }
            var stopSummary: String? = null
            val executor = FastbootPlanExecutor(port, formatter, directory, { checkCancelled() }, ::log, sparseLimit,
                onWireStop = { error, stop, detail ->
                    if (error !is FastbootWireFailure && proto.sessionFailureFor(error) == null) false else {
                        logFileOnly(detail)
                        stopSummary = planStopSummary(stop.completed, stop.current, stop.skipped)
                        true
                    }
                }) { detail ->
                activeServiceOperation?.takeIf { it.tracksProgress }?.let {
                    postOperationProgress(OperationProgress(it.title, -1, detail))
                }
            }
            try {
                executor.run(steps)
            } catch (error: Exception) {
                val wire = error as? FastbootWireFailure ?: proto.sessionFailureFor(error)?.let {
                    FastbootWireFailure(fastbootCause(it), error.message ?: error.javaClass.simpleName, error)
                } ?: throw error
                wire.summary = stopSummary
                throw wire
            }
        } finally {
            if (needsImages && !directory.deleteRecursively()) log("Could not remove temporary Fastboot images: ${directory.name}")
        }
    }


    /** A slot switch is complete only when the bootloader reports it back. */
    fun setActiveSlotAndVerify(slot: String) {
        require(slot == "a" || slot == "b") { "Invalid slot" }
        startOperation(
            text(R.string.notif_fastboot_command),
            text(R.string.notif_executing, "set_active:$slot"),
            requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT
        ) {
            val proto = fastbootProtocol ?: failOperation(text(R.string.error_no_fastboot))
            if (!proto.isConnected) failOperation(text(R.string.error_no_fastboot))
            if (!proto.sendCommand("set_active:$slot")) failFastbootResult(proto, text(R.string.rev11_slot_switch_failed, slot))
            val actual = proto.getVar("current-slot")?.trim()?.removePrefix("_")
                ?.lowercase(Locale.US)
            if (actual != slot) {
                val message = text(R.string.rev11_slot_switch_unverified, slot, actual ?: text(R.string.device_bool_unknown))
                if (actual == null && proto.sessionFailure != null) {
                    failFastbootResult(proto, message, planStopSummary(listOf("set_active:$slot"), "getvar:current-slot", emptyList()))
                }
                failOperation(message)
            }
            proto.currentDiagnostics()?.let { _fastbootDiagnostics.postValue(it) }
            log("✅ " + text(R.string.rev11_slot_switch_verified, slot))
        }
    }

    fun runFastbootDownloadAndRun(file: File, commandAfterDownload: String, expectedSerial: String? = null) {
        startOperation(text(R.string.op_image_transfer), text(R.string.op_image, file.name), expectedFastbootSerial = expectedSerial, requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            val proto = fastbootProtocol ?: failOperation(text(R.string.error_no_fastboot))
            if (!proto.downloadAndRun(file, commandAfterDownload)) {
                failFastbootResult(proto, text(R.string.rev11_fastboot_download_failed, commandAfterDownload))
            }
            confirmSuccess(text(R.string.op_download_receipt, file.name, commandAfterDownload))
        }
    }

    /** GUI-only SAF boot: verify and send an immutable snapshot, on the transport the user reviewed. */
    internal fun runSafBoot(source: FirmwareSource.SafDocument, expectedBytes: Long, expected: FastbootProtocol) {
        startOperation(text(R.string.op_image_transfer), text(R.string.op_image, source.displayName),
            expectedProtocol = expected, requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            val proto = fastbootProtocol?.takeIf { it === expected && it.isConnected }
                ?: failOperation(text(R.string.flash_review_changed))
            val context = kotlinx.coroutines.currentCoroutineContext()
            prepareFlashSource(proto, source, expectedSizeBytes = expectedBytes) { context.ensureActive() }.use { prepared ->
                context.ensureActive()
                if (!proto.bootPrepared(prepared)) failFastbootResult(proto, text(R.string.rev11_fastboot_download_failed, "boot"))
                confirmSuccess(text(R.string.op_download_receipt, source.displayName, "boot"))
            }
        }
    }

    fun inspectFastbootLogicalPartition(partition: String, expectedSerial: String? = null) {
        startOperation(text(R.string.notif_fastboot_diagnostics), text(R.string.notif_updating_device), heavy = false, expectedFastbootSerial = expectedSerial, requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            val proto = fastbootProtocol ?: failOperation(text(R.string.error_no_fastboot))
            if (proto.inspectLogicalPartition(partition) == null) {
                failFastbootResult(proto, text(R.string.rev11_fastboot_logical_info_failed, partition))
            }
        }
    }

    fun runFastbootPartitionCommand(wirePrefix: String, partition: String, slot: String? = null, expectedSerial: String? = null) {
        val label = "$wirePrefix $partition" + slot?.let { " --slot=$it" }.orEmpty()
        startOperation(getApplication<Application>().withAppLanguage().fastbootOperationTitle("$wirePrefix:$partition"),
            text(R.string.notif_executing, label), heavy = false, expectedFastbootSerial = expectedSerial, requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            val proto = fastbootProtocol ?: failOperation(text(R.string.error_no_fastboot))
            if (!proto.isConnected) failOperation(text(R.string.error_no_fastboot))
            val targets = (if (wirePrefix == "erase") proto.resolveDestructiveTargets(partition, slot)
                else proto.resolveSlotPartitionTargets(partition, slot))
                ?: failFastbootResult(proto, text(R.string.notice_apply_slot, partition))
            targets.forEachIndexed { index, target ->
                val wire = "$wirePrefix:$target"
                val summary = { planStopSummary(targets.take(index), wire, targets.drop(index + 1)) }
                val accepted = try { proto.sendCommand(wire) } catch (error: Exception) {
                    val incident = proto.sessionFailureFor(error) ?: throw error
                    failFastbootResult(proto, text(R.string.notice_fastboot_command, wirePrefix, target), summary(), incident)
                }
                if (!accepted) failFastbootResult(proto, text(R.string.notice_fastboot_command, wirePrefix, target), summary())
            }
        }
    }

    fun runAdbService(service: String) {
        val rebootTitle = if (AdbServiceCompletionPolicy.expectsOneWayDisconnect(service)) {
            when (val target = service.substringAfter(':').trim()) {
                "", "system" -> text(R.string.op_reboot_system)
                "bootloader" -> text(R.string.op_reboot_bootloader)
                "recovery" -> text(R.string.op_reboot_recovery)
                "fastboot" -> text(R.string.op_reboot_fastbootd)
                else -> text(R.string.op_adb_reboot_named, target)
            }
        } else null
        startOperation(rebootTitle ?: text(R.string.notif_adb_command), text(R.string.notif_executing, service), requiredTransport = UsbOperationAdmission.RequiredTransport.ADB) {
            val proto = adbProtocol ?: failOperation(text(R.string.error_no_adb))
            if (!proto.runService(service)) failOperation(text(R.string.notice_adb_service, service))
            if (AdbServiceCompletionPolicy.expectsOneWayDisconnect(service)) {
                confirmSuccess(text(R.string.op_adb_reboot_sent))
            }
        }
    }

    fun runAdbShell(command: String, redirect: AdbProtocol.ShellRedirect? = null) {
        val interactive = command.isBlank()
        val label = when {
            interactive -> text(R.string.notice_interactive_shell)
            redirect != null -> "shell $command > ${redirect.target.name}"
            else -> "shell $command"
        }
        // ВАЖНО: интерактивный shell — долгоживущий канал, в который пользователь
        // вводит команды через нижнюю строку. Ему НЕ нужен блокирующий полноэкранный
        // прогресс-диалог (heavy=true): диалог перекрывал ввод и после закрытия
        // shell (exit/CLOSED) продолжал висеть, а его «Отмена» не убирала его.
        // Запускаем как лёгкую операцию — терминал остаётся доступен, выход через
        // exit / adb shell-stop / кнопку Стоп. Разовая команда (adb shell <cmd>) —
        // по-прежнему heavy (короткая, ждём результат).
        startOperation(
            text(R.string.notif_adb_command),
            text(R.string.notif_executing, label),
            heavy = !interactive,
            requiredTransport = UsbOperationAdmission.RequiredTransport.ADB,
            failureAction = TransportFailureNotices.Action.SHELL
        ) {
            val proto = admittedAdb ?: failOperation(text(R.string.error_no_adb))
            if (interactive) {
                val tab = owner
                proto.onPtyPreview = { line, tail -> updatePtyPreview(line, tail, tab) }
                proto.onInteractiveChanged = { sessionChanged() }
            }
            try {
                verifyAdbResult(proto, proto.observeOperation { proto.ensureTransferConnected(); proto.runShellCommand(command, redirect = redirect) },
                    text(R.string.notice_adb_shell, label))
            } finally {
                if (interactive) {
                    proto.onPtyPreview = null
                    proto.onInteractiveChanged = null
                    updatePtyPreview("")
                    sessionChanged()
                }
            }
        }
    }

    fun isInteractiveAdbShellActive(): Boolean = owner === transportTab && adbProtocol?.hasInteractiveShell == true

    fun sendInteractiveAdbShellBytes(payload: ByteArray): Boolean {
        if (owner !== transportTab) return false
        val proto = adbProtocol
        return if (proto?.isConnected == true && proto.hasInteractiveShell) {
            proto.sendInteractiveShellBytes(payload)
        } else {
            log(text(R.string.rev15_shell_not_open))
            false
        }
    }

    fun sendInteractiveAdbShellInput(line: String) {
        if (owner !== transportTab) return
        val proto = adbProtocol
        if (proto?.isConnected == true && proto.hasInteractiveShell) {
            proto.sendInteractiveShellInput(line)
        } else {
            log(text(R.string.rev15_shell_not_open))
        }
    }

    fun interruptInteractiveAdbShell() {
        if (owner !== transportTab) return
        val proto = adbProtocol
        if (proto?.isConnected == true && proto.hasInteractiveShell) {
            proto.sendInteractiveShellInterrupt()
        } else {
            log(text(R.string.rev15_shell_not_open))
        }
    }

    fun sendInteractiveAdbShellEof() {
        if (owner !== transportTab) return
        val proto = adbProtocol
        if (proto?.isConnected == true && proto.hasInteractiveShell) {
            proto.sendInteractiveShellEof()
        } else {
            log(text(R.string.rev15_shell_not_open))
        }
    }

    fun stopInteractiveAdbShell() {
        if (owner !== transportTab) return
        val proto = adbProtocol
        if (proto?.isConnected == true && proto.hasInteractiveShell) {
            proto.stopInteractiveShell()
        } else {
            log(text(R.string.rev15_shell_already_closed))
        }
    }

    /** Bound only while the admitted terminal job runs. Never subscribe GUI or other tabs
     * to a shared transport; a recreated Activity reads the same command-owned snapshot. */
    private inline fun <T> withTerminalTransfer(proto: AdbProtocol, block: () -> T): T {
        val run = terminalWorker.get()?.run ?: return block()
        val previous = proto.onTransferProgress
        val observer: (AdbTransferProgress) -> Unit = { event ->
            run.transfer.accept(event, run.elapsedMs())
            previous?.invoke(event)
        }
        proto.onTransferProgress = observer
        return try { block() } finally {
            if (proto.onTransferProgress === observer) proto.onTransferProgress = previous
        }
    }

    fun runAdbPush(localFile: File, remotePath: String) = runAdbPush(listOf(localFile), remotePath)

    internal fun runAdbPush(localFiles: List<File>, remotePath: String) {
        val sourceNames = localFiles.joinToString(" ") { it.name }
        startOperation(text(R.string.notif_adb_command), text(R.string.notif_executing, "push $sourceNames $remotePath"), requiredTransport = UsbOperationAdmission.RequiredTransport.ADB,
            failureAction = TransportFailureNotices.Action.TRANSFER) {
            val proto = admittedAdb ?: failOperation(text(R.string.error_no_adb))
            val context = kotlinx.coroutines.currentCoroutineContext()
            verifyAdbResult(proto, withTerminalTransfer(proto) {
                proto.observeOperation { proto.ensureTransferConnected(); proto.pushPaths(localFiles, remotePath) { context.ensureActive() } }
            }, text(R.string.notice_adb_push))
        }
    }

    internal data class AdbPushLocation(val protocol: AdbProtocol, val directory: String)

    // The document picker can return to a recreated Activity in the same device session.
    internal var pendingAdbPushLocation: AdbPushLocation? = null
    @Volatile internal var lastAdbFilesLocation: AdbPushLocation? = null

    internal fun runAdbPushDocuments(documents: List<Uri>, location: AdbPushLocation): Boolean {
        return startOperation(
            text(R.string.adb_device_files_send_title),
            text(R.string.adb_device_files_sending, location.directory),
            requiredTransport = UsbOperationAdmission.RequiredTransport.ADB,
            failureAction = TransportFailureNotices.Action.TRANSFER
        ) {
            val protocol = location.protocol
            if (admittedAdb !== protocol) failOperation(text(R.string.adb_device_files_connection_changed))
            val context = kotlinx.coroutines.currentCoroutineContext()
            val resolver = getApplication<Application>().contentResolver
            val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            val sources = documents.mapIndexed { index, uri ->
                context.ensureActive()
                var name: String? = null
                var size: Long? = null
                runCatching {
                    resolver.query(uri, columns, null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) {
                            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                            if (nameIndex >= 0) name = cursor.getString(nameIndex)
                            if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                                size = cursor.getLong(sizeIndex).takeIf { it >= 0 }
                            }
                        }
                    }
                }
                context.ensureActive()
                val filename = name?.takeIf(AdbDeviceDirectory::isChildName)
                    ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf(AdbDeviceDirectory::isChildName)
                    ?: "document-${index + 1}"
                AdbProtocol.PushSource(filename, size, (System.currentTimeMillis() / 1000L).toInt()) {
                    context.ensureActive()
                    val descriptor = resolver.openAssetFileDescriptor(uri, "r")
                        ?: throw IOException("Could not open selected document: $filename")
                    val input = try { descriptor.createInputStream() } catch (error: Exception) {
                        descriptor.close()
                        throw error
                    }
                    CancellableProviderInputStream(input, descriptor.fileDescriptor) {
                        context.ensureActive()
                        protocol.ensureTransferConnected()
                    }
                }
            }
            verifyAdbResult(protocol, protocol.observeOperation {
                protocol.ensureTransferConnected()
                protocol.pushDocuments(sources, location.directory, context::ensureActive)
            }, text(R.string.notice_adb_push))
            val saved = sources.singleOrNull()?.let { AdbDeviceDirectory.child(location.directory, it.name) }
            confirmSuccess(text(R.string.adb_device_files_sent, saved ?: location.directory))
        } != null
    }

    fun runAdbPull(remotePath: String, localFile: File) {
        runAdbPull(listOf(remotePath), localFile)
    }

    internal fun runAdbPull(remotePath: String, localFile: File, expectedProtocol: AdbProtocol) =
        runAdbPull(listOf(remotePath), localFile, expectedProtocol)

    internal fun runAdbPull(remotePaths: List<String>, localFile: File, expectedProtocol: AdbProtocol? = null): Boolean {
        val sourceNames = remotePaths.joinToString(" ")
        val title = if (expectedProtocol == null) R.string.notif_adb_command else R.string.adb_device_files_download_title
        val detail = if (expectedProtocol == null) text(R.string.notif_executing, "pull $sourceNames")
            else text(R.string.adb_device_files_saving, localFile.name)
        return startOperation(text(title), detail, requiredTransport = UsbOperationAdmission.RequiredTransport.ADB,
            failureAction = TransportFailureNotices.Action.TRANSFER) {
            val proto = admittedAdb ?: failOperation(text(R.string.error_no_adb))
            if (expectedProtocol != null && proto !== expectedProtocol) failOperation(text(R.string.notice_adb_changed))
            val context = kotlinx.coroutines.currentCoroutineContext()
            verifyAdbResult(proto, withTerminalTransfer(proto) {
                proto.observeOperation { proto.ensureTransferConnected(); proto.pullFiles(remotePaths, localFile) { context.ensureActive() } }
            }, text(R.string.notice_adb_pull))
            confirmSuccess(text(R.string.adb_device_files_received, localFile.name))
        } != null
    }

    private class DirectoryRead(val protocol: AdbProtocol, val path: String) {
        val result = CompletableDeferred<List<AdbDeviceDirectory.Entry>?>()
    }

    // The service can still own LIST after a rotation cancels the previous UI waiter.
    // Share only the in-flight read for this connection and path. Never repeat a transfer.
    private var directoryRead: DirectoryRead? = null

    internal suspend fun listAdbDeviceFiles(
        protocol: AdbProtocol,
        path: String
    ): List<AdbDeviceDirectory.Entry>? {
        val read = synchronized(operationLaunchLock) {
            if (adbProtocol !== protocol || !protocol.isConnected) return null
            directoryRead?.takeIf { it.protocol === protocol && it.path == path }
                ?: startDirectoryRead(protocol, path) ?: return null
        }
        return read.result.await()?.takeIf { adbProtocol === protocol && protocol.isConnected }
    }

    private fun startDirectoryRead(protocol: AdbProtocol, path: String): DirectoryRead? {
        val read = DirectoryRead(protocol, path)
        var listing: List<AdbDeviceDirectory.Entry>? = null
        val task = startOperation(
            text(R.string.adb_device_files), path, heavy = false,
            requiredTransport = UsbOperationAdmission.RequiredTransport.ADB
        ) {
            if (adbProtocol !== protocol || !protocol.isConnected) failOperation(text(R.string.error_no_adb))
            listing = protocol.listDeviceFiles(path)
        } ?: return null
        directoryRead = read
        task.finished.invokeOnCompletion {
            synchronized(operationLaunchLock) {
                if (directoryRead === read) directoryRead = null
            }
            read.result.complete(if (task.job.isCancelled) null else listing)
        }
        return read
    }

    fun runAdbInstall(packageFile: File, options: List<String>) {
        startOperation(text(R.string.notif_adb_command), text(R.string.notif_executing, "install ${packageFile.name}"), requiredTransport = UsbOperationAdmission.RequiredTransport.ADB) {
            val proto = adbProtocol ?: failOperation(text(R.string.error_no_adb))
            if (!proto.isConnected) failOperation(text(R.string.error_no_adb))
            val context = kotlinx.coroutines.currentCoroutineContext()
            if (!proto.installPackage(packageFile, options) { context.ensureActive() }) failOperation(text(R.string.notice_install_apk))
        }
    }

    fun runAdbInstallMultiple(apkFiles: List<File>, options: List<String>) {
        val names = apkFiles.joinToString(" ") { it.name }
        startOperation(text(R.string.notif_adb_command), text(R.string.notif_executing, "install-multiple $names"), requiredTransport = UsbOperationAdmission.RequiredTransport.ADB) {
            val proto = adbProtocol ?: failOperation(text(R.string.error_no_adb))
            if (!proto.isConnected) failOperation(text(R.string.error_no_adb))
            if (!proto.installMultipleApks(apkFiles, options)) failOperation(text(R.string.notice_install_many))
        }
    }

    fun runFlash(partition: String, file: File, slot: String? = null, expectedSerial: String? = null) =
        runFlash(partition, FirmwareSource.WorkspaceFile(file), slot, expectedSerial)

    internal fun runFlash(partition: String, source: FirmwareSource, slot: String? = null,
        expectedSerial: String? = null, expectedSizeBytes: Long? = null, reviewed: ReviewedFlashTargets? = null,
        consumeSelection: FirmwareSelection? = null) {
        val selectedEpoch = synchronized(quickSourceLock) {
            quickSourceGeneration.takeIf { reviewed != null && consumeSelection != null &&
                quickSourceSnapshot.ready && quickSourceSnapshot.selection === consumeSelection }
        }
        val label = reviewed?.targets?.joinToString(", ") ?: (partition + slot?.let { " --slot=$it" }.orEmpty())
        startOperation(
            text(R.string.op_flash_target, label),
            text(R.string.op_preparing_image, source.displayName),
            expectedFastbootSerial = expectedSerial,
            expectedProtocol = reviewed?.transport,
            requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT
        ) {
            val proto = fastbootProtocol ?: failOperation(text(R.string.error_no_fastboot))
            if (!proto.isConnected) failOperation(text(R.string.error_no_fastboot))
            if (reviewed != null && reviewed.transport !== proto) failOperation(text(R.string.flash_review_changed))
            val targets = if (reviewed != null) {
                reviewedSlotTargets(proto, partition, slot) ?: failOperation(text(R.string.flash_review_changed))
            } else if (slot == null && FlashOperationDraftPolicy.isExplicitSlotTarget(partition)) {
                listOf(partition)
            } else {
                proto.resolveSlotPartitionTargets(partition, slot)
                    ?: failFastbootResult(proto, text(R.string.rev13_fastboot_slot_error, partition))
            }
            if (reviewed != null && !reviewed.matches(proto, targets)) failOperation(text(R.string.flash_review_changed))
            val context = kotlinx.coroutines.currentCoroutineContext()
            prepareFlashSource(proto, source, expectedSizeBytes = expectedSizeBytes) { context.ensureActive() }.use { prepared ->
                var dataBytes = 0L
                var dataNs = 0L
                targets.forEachIndexed { index, target ->
                    var confirmed = 0
                    fun summary() = text(R.string.link_detail,
                        planStopSummary(targets.take(index), target, targets.drop(index + 1)),
                        text(R.string.mass_flash_parts_confirmed, confirmed, prepared.image.partCount))
                    val result = try {
                        flashPreparedImage(proto, target, prepared, onPartConfirmed = { done, _ -> confirmed = done }) {
                            context.ensureActive()
                        }
                    } catch (error: Exception) {
                        val incident = proto.sessionFailureFor(error) ?: throw error
                        failFastbootResult(proto, error.message ?: error.javaClass.simpleName, summary(), incident)
                    }
                    if (!result.success) failFastbootResult(proto, formatFlashFailure(target, result), summary(),
                        failure = proto.sessionFailure.takeUnless { result.failureKind == FastbootProtocol.FlashFailureKind.VALIDATION })
                    dataBytes = Math.addExact(dataBytes, result.dataBytesTransferred)
                    dataNs = Math.addExact(dataNs, result.dataElapsedNs)
                }
                // DATA at 100% is not success. Every requested slot and sparse packet returned flash OKAY.
                check(targets.isNotEmpty())
                confirmSuccess(getApplication<Application>().withAppLanguage().flashReceipt(
                    targets, source.displayName, prepared.sizeBytes, dataBytes, dataNs))
                // Match the exact reviewed generation; a late receipt cannot erase a new choice.
                if (selectedEpoch != null) mainHandler.post {
                    if (synchronized(quickSourceLock) { quickSourceGeneration == selectedEpoch } && !viewModelCleared.get())
                        clearQuickFlashSource()
                }
            }
        }
    }

    private fun prepareFlashSource(proto: FastbootProtocol, source: FirmwareSource,
        sparseLimit: Long = 0, expectedSizeBytes: Long? = null, checkCancelled: () -> Unit): PreparedFlashSource {
        val app = getApplication<Application>()
        activeServiceOperation?.takeIf { it.tracksProgress }?.let {
            postOperationProgress(OperationProgress(it.title, -1, text(R.string.rev23_preparing_image, source.displayName),
                flashPhase = FlashProgressPhase.VERIFY))
        }
        return try {
            PreparedFlashSource.prepare(source.displayName, app.cacheDir, proto.hostDownloadLimitBytes(),
                sparseLimit, expectedSizeBytes, checkCancelled) { source.open(app.contentResolver) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            if (source is FirmwareSource.SafDocument) {
                throw java.io.IOException(text(R.string.rev13_direct_saf_failed,
                    error.message ?: error.javaClass.simpleName), error)
            }
            throw error
        }
    }

    /** Every entry point transfers from the same prepared image. */
    private fun flashPreparedImage(proto: FastbootProtocol, partition: String, prepared: PreparedFlashSource,
        onPartConfirmed: (completed: Int, total: Int) -> Unit = { _, _ -> },
        checkCancelled: () -> Unit): FastbootProtocol.FlashResult {
        flashDisplayTarget = FlashDisplayTarget(partition, prepared.displayName)
        return try {
            transferPreparedImage(proto, partition, prepared, onPartConfirmed, checkCancelled)
        } finally {
            flashDisplayTarget = null
        }
    }

    private fun transferPreparedImage(proto: FastbootProtocol, partition: String, prepared: PreparedFlashSource,
        onPartConfirmed: (Int, Int) -> Unit, checkCancelled: () -> Unit): FastbootProtocol.FlashResult {
        val app = getApplication<Application>()
        val image = prepared.image
        checkCancelled()
        if (!image.needsResparse) return proto.flashPartitionDetailed(partition, prepared).also {
            if (it.success) onPartConfirmed(1, 1)
        }
        val totalParts = Math.toIntExact(image.partCount)
        // Exclusive service admission makes it safe to remove only our interrupted part directories.
        app.cacheDir.listFiles()?.filter { it.isDirectory && it.name.matches(Regex("fastboot-sparse-[0-9a-f-]{36}")) }
            ?.forEach { checkCancelled(); check(it.deleteRecursively()) { "Could not remove interrupted sparse packets" } }
        val directory = File(app.cacheDir, "fastboot-sparse-${UUID.randomUUID()}")
        check(directory.mkdirs()) { "Could not create sparse packet workspace" }
        var sent = 0L
        var dataNs = 0L
        var completed = 0L
        var result = FastbootProtocol.FlashResult.ok()
        try {
            require(hasImmediateSparseSpace(directory, image.largestPartBytes)) {
                "Not enough temporary storage for a sparse packet: need ${image.largestPartBytes} bytes"
            }
            log("Resparse ${prepared.displayName}: ${image.partCount} packets, limit=${image.limitBytes}, expanded=${image.expandedBytes}, download=${image.downloadBytes}")
            image.forEachPart(directory) { part, index, total ->
                checkCancelled()
                val label = text(R.string.rev23_image_part, index, total)
                sparseProgress = SparseProgress(label, sent, dataNs, image.downloadBytes)
                log("$label → flash:$partition (${part.length()} bytes)")
                val current = proto.flashPartitionDetailed(partition, part)
                sent = Math.addExact(sent, current.dataBytesTransferred)
                dataNs = Math.addExact(dataNs, current.dataElapsedNs)
                if (current.success) {
                    completed++
                    onPartConfirmed(completed.toInt(), totalParts)
                }
                result = current.copy(dataBytesTransferred = sent, dataElapsedNs = dataNs,
                    message = if (current.success) current.message else "$label: ${current.message}. Completed packets: $completed/$total; no automatic retry.")
                current.success
            }
            return result
        } finally {
            sparseProgress = null
            if (!directory.deleteRecursively()) log("Could not remove sparse packet workspace: ${directory.name}")
            if (completed < image.partCount) log("Resparse stopped after $completed/${image.partCount} completed packets. Previous writes were not rolled back.")
        }
    }


    private fun formatFlashFailure(partition: String, result: FastbootProtocol.FlashResult): String {
        logFileOnly("flash:$partition stage=${result.stage} kind=${result.failureKind} " +
            "data_bytes=${result.dataBytesTransferred} broken=${result.sessionCorrupted}: ${result.message}")
        val reason = when {
            // Keep the bootloader's own FAIL text. A device rejection is not a USB failure.
            result.failureKind == FastbootProtocol.FlashFailureKind.PROTOCOL && !result.sessionCorrupted &&
                result.message.isNotBlank() -> result.message
            result.failureKind == FastbootProtocol.FlashFailureKind.CANCELLED -> text(R.string.operation_cancelled)
            result.stage == FastbootProtocol.FlashStage.SEND_FLASH ||
                result.stage == FastbootProtocol.FlashStage.WAIT_FLASH_FINAL -> text(R.string.op_flash_no_receipt)
            result.failureKind == FastbootProtocol.FlashFailureKind.SESSION_BROKEN -> text(R.string.op_flash_unready)
            result.stage == FastbootProtocol.FlashStage.VALIDATION -> text(R.string.op_flash_prepare_error)
            else -> text(R.string.op_flash_transfer_error)
        }
        return text(R.string.op_flash_error, partition, reason)
    }

    fun currentFlashOperationDraft(): FlashOperationDraft = synchronized(flashDraftLock) {
        flashDraftSnapshot
    }

    /** Called on main only for the first UI client. Never resets a running service,
     * transport, operation journal, user file or an explicitly exported plan. */
    internal fun attachForm(savedOwner: String?, resumeQuick: Boolean, resumeMass: Boolean) {
        // An unrelated active ADB/ROM/service operation is not evidence that a
        // new UI belongs to its old Android task. Its immutable inputs and job
        // live outside this form and must continue even when the form is reset.
        if (savedOwner != null && savedOwner == formOwner) {
            formAttached = true
            return
        }
        val restoring = !formAttached && savedOwner != null &&
            runCatching { UUID.fromString(savedOwner).toString() == savedOwner }.getOrDefault(false)
        formAttached = true
        formOwner = if (restoring) requireNotNull(savedOwner) else UUID.randomUUID().toString()
        val owner = formOwner
        val quickEpoch = synchronized(quickSourceLock) {
            quickSourceSnapshot = QuickFlashSourceState()
            ++quickSourceGeneration
        }
        _quickFlashSource.value = quickSourceSnapshot
        val draftEpoch = synchronized(flashDraftLock) {
            pendingQueueSources.clear()
            queueSourceGeneration++
            draftWriteSequence++
            draftSaving = false
            draftSaveError = null
            draftWrite = null
            flashDraftSnapshot = FlashOperationDraft()
            queueSourceGeneration to draftWriteSequence
        }
        _flashOperationDraft.value = flashDraftSnapshot
        publishQueueSourceState()
        checkpointWriter.submit {
            if (!restoring) {
                // Invalidate all #1042 legacy records and any older task, after its queued writes.
                runCatching { recoveryStore.forgetTemporaryForms() }.onFailure { logFileOnly("Clear form journal: ${it.message}") }
            } else {
                val quick = if (resumeQuick) runCatching { recoveryStore.readQuickSource(owner) }
                    .onFailure { log(text(R.string.rev24_source_save_failed, it.message ?: it.javaClass.simpleName)) }.getOrNull() else null
                val draft = if (resumeMass) runCatching { recoveryStore.readDraft(owner) }
                    .onFailure { log(text(R.string.rev20_draft_save_failed, it.message ?: it.javaClass.simpleName)) }.getOrNull() else null
                mainHandler.post {
                    if (viewModelCleared.get() || formOwner != owner) return@post
                    if (quick != null && synchronized(quickSourceLock) { quickSourceGeneration == quickEpoch }) {
                        checkQuickFlashSource(quick)
                    }
                    if (draft != null && synchronized(flashDraftLock) {
                            queueSourceGeneration == draftEpoch.first && draftWriteSequence == draftEpoch.second
                        }) publishFlashOperationDraft(draft, persist = false)
                }
            }
        }
    }

    /** Same-process owner handoff of the form only. A truly new task still resets it on attach. */
    internal fun inheritPendingFormSelections(previous: DeviceViewModel) {
        if (!previous.viewModelCleared.get() || getApplication<Application>() !== previous.getApplication<Application>()) return
        formOwner = previous.formOwner
        formAttached = previous.formAttached
        val (draft, pending) = synchronized(previous.flashDraftLock) {
            previous.flashDraftSnapshot to (previous.draftSaving || previous.draftSaveError != null)
        }
        publishFlashOperationDraft(draft, persist = pending)
        synchronized(previous.quickSourceLock) { previous.quickSourceSnapshot.selection }?.let(::checkQuickFlashSource)
    }

    /** Forget metadata only. Invalidate previous checks before queueing removal on the shared FIFO. */
    internal fun clearQuickFlashSource() {
        val cleared = synchronized(quickSourceLock) {
            if (viewModelCleared.get()) return
            quickSourceGeneration++
            QuickFlashSourceState().also {
                quickSourceSnapshot = it
                checkpointWriter.submit {
                    runCatching { recoveryStore.forgetQuickSource() }.onFailure { error ->
                        log(text(R.string.rev24_source_save_failed, error.message ?: error.javaClass.simpleName))
                    }
                }
            }
        }
        _quickFlashSource.value = cleared
    }

    internal fun hasQuickFlashSelection() = quickSourceSnapshot.selection != null

    internal fun currentQuickFlashSelection(): FirmwareSelection? =
        quickSourceSnapshot.takeIf { it.ready }?.selection

    internal fun selectQuickFlashSource(source: FirmwareSource) = checkQuickFlashSource(FirmwareSelection.from(source))

    internal fun refreshQuickFlashSource() {
        if (quickSourceSnapshot.checking || operationJob != null) return
        quickSourceSnapshot.selection?.let(::checkQuickFlashSource)
    }

    private fun checkQuickFlashSource(selection: FirmwareSelection) {
        val generation = synchronized(quickSourceLock) { ++quickSourceGeneration }
        publishQuickSource(generation, QuickFlashSourceState(selection, checking = true))
        transportScope.launch {
            // Persist the user's new choice even when its provider is temporarily unavailable.
            publishQuickSource(generation, QuickFlashSourceState(selection, checking = true), persist = true)
            try {
                var format: SelectedImageFormat? = null
                val checked = selection.verify(getApplication<Application>().contentResolver, { format = it }) {
                    coroutineContext.ensureActive()
                }
                publishQuickSource(generation, QuickFlashSourceState(checked, ready = true, format = format), persist = true)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                publishQuickSource(generation, QuickFlashSourceState(selection,
                    error = text(R.string.rev24_source_unavailable, selection.displayName, error.message ?: error.javaClass.simpleName)))
            }
        }
    }

    private fun publishQuickSource(generation: Long, state: QuickFlashSourceState, persist: Boolean = false) {
        // Submit in generation order. The worker may block on fsync, but no selecting
        // or rendering thread ever needs the worker's monitor. Only IO callers persist.
        val write = synchronized(quickSourceLock) {
            if (generation != quickSourceGeneration || viewModelCleared.get()) return
            val owner = formOwner
            if (persist) checkpointWriter.submit { recoveryStore.writeQuickSource(requireNotNull(state.selection), owner) } else null
        }
        val published = try {
            write?.get()
            state
        } catch (error: java.util.concurrent.ExecutionException) {
            val cause = error.cause ?: error
            val message = text(R.string.rev24_source_save_failed, cause.message ?: cause.javaClass.simpleName)
            log(message)
            state.copy(checking = false, ready = false, error = message)
        }
        synchronized(quickSourceLock) {
            if (generation != quickSourceGeneration || viewModelCleared.get()) return
            quickSourceSnapshot = published
        }
        mainHandler.post {
            if (synchronized(quickSourceLock) {
                    generation == quickSourceGeneration && !viewModelCleared.get() && quickSourceSnapshot === published
                }) _quickFlashSource.value = published
        }
    }

    /** Read/probe a document off the UI thread; stale picker results cannot replace a later choice. */
    internal fun addFlashQueueSource(partition: String, source: FirmwareSource) =
        addFlashQueueSources(listOf(partition to source))

    internal fun addFlashQueueSources(sources: List<Pair<String, FirmwareSource>>) {
        if (sources.isEmpty()) return
        val byTarget = sources.associate { (partition, source) -> partition.trim() to source }
        val generation = synchronized(flashDraftLock) {
            (++queueSourceGeneration).also { generation ->
                byTarget.keys.forEach { target -> pendingQueueSources[target] = generation }
            }
        }
        publishQueueSourceState()
        transportScope.launch {
            val resolver = getApplication<Application>().contentResolver
            val results = byTarget.mapValues { (target, source) ->
                coroutineContext.ensureActive()
                runCatching {
                    FirmwareSelection.from(source).verify(resolver) { coroutineContext.ensureActive() }
                        .queueItem(target)
                }
            }
            coroutineContext.ensureActive()
            mainHandler.post {
                if (viewModelCleared.get()) return@post
                val current = synchronized(flashDraftLock) {
                    results.filterKeys { target ->
                        if (pendingQueueSources[target] != generation) false
                        else {
                            pendingQueueSources.remove(target)
                            true
                        }
                    }
                }
                if (current.isEmpty()) return@post
                val errors = current.mapNotNull { (target, result) ->
                    result.exceptionOrNull()?.let { error ->
                        text(R.string.rev24_queue_add_failed, byTarget.getValue(target).displayName,
                            error.message ?: error.javaClass.simpleName)
                    }
                }
                addFlashQueueItems(current.mapNotNull { (_, result) -> result.getOrNull() })
                publishQueueSourceState(errors.takeIf { it.isNotEmpty() }?.joinToString("\n"))
                errors.forEach(::log)
            }
        }
    }

    private fun publishQueueSourceState(error: String? = null) {
        queueInputError = error
        refreshQueueSourceState()
    }

    private fun refreshQueueSourceState() {
        _queueSourceState.value = synchronized(flashDraftLock) {
            QueueSourceState(pendingQueueSources.keys.toSet(), queueInputError, saving = draftSaving, saveError = draftSaveError)
        }
    }

    private fun invalidatePendingQueueSource(partition: String? = null) {
        synchronized(flashDraftLock) {
            if (partition == null) pendingQueueSources.clear() else pendingQueueSources.remove(partition)
        }
        publishQueueSourceState()
    }

    fun addFlashQueueFile(partition: String, file: File) {
        invalidatePendingQueueSource(partition.trim())
        val item = runCatching { FlashOperationDraftPolicy.createItem(partition, file) }
            .getOrElse { error ->
                log(text(R.string.notice_add_queue, error.message ?: error.javaClass.simpleName))
                return
            }
        addFlashQueueItems(listOf(item))
    }

    private fun addFlashQueueItems(items: List<FlashQueueDraftItem>) {
        if (items.isEmpty()) return
        val next = runCatching { items.fold(currentFlashOperationDraft(), FlashOperationDraftPolicy::upsert) }
            .getOrElse { error ->
                log(text(R.string.notice_update_queue, error.message ?: error.javaClass.simpleName))
                return
            }
        publishFlashOperationDraft(next, persist = true)
        items.forEach { item -> log(text(R.string.flash_queue_updated_log, item.partition, item.displayName)) }
    }

    internal fun retargetFlashQueueItem(expected: FlashQueueDraftItem, destination: String, allowReplace: Boolean) {
        if (operationActive.value == true || synchronized(flashDraftLock) { pendingQueueSources.isNotEmpty() }) return
        val draft = currentFlashOperationDraft()
        val next = FlashOperationDraftPolicy.retarget(draft, expected, destination, allowReplace)
        if (next != draft) publishFlashOperationDraft(next, persist = true)
    }

    fun moveFlashQueueDraftItem(partition: String, direction: Int) {
        val next = FlashOperationDraftPolicy.move(currentFlashOperationDraft(), partition, direction)
        publishFlashOperationDraft(next, persist = true)
    }

    fun removeFlashQueueDraftItem(partition: String) {
        invalidatePendingQueueSource(partition)
        val next = FlashOperationDraftPolicy.remove(currentFlashOperationDraft(), partition)
        publishFlashOperationDraft(next, persist = true)
    }

    fun clearFlashQueueDraft() {
        invalidatePendingQueueSource()
        publishFlashOperationDraft(
            FlashOperationDraftPolicy.clear(currentFlashOperationDraft()),
            persist = true
        )
        log(text(R.string.flash_queue_cleared_log))
    }

    internal fun setFlashQueueSlot(slot: String?) {
        val draft = currentFlashOperationDraft()
        val selected = FlashOperationDraftPolicy.selectSlot(draft, slot)
        if (selected != draft) publishFlashOperationDraft(selected, persist = true)
    }

    private fun reviewedSlotTargets(proto: FastbootProtocol, partition: String, slot: String?): List<String>? {
        if (FlashOperationDraftPolicy.isExplicitSlotTarget(partition)) return listOf(partition)
        val resolved = proto.resolveSlotPartitionTargets(partition, slot) ?: return null
        // A successful base-name match alone cannot distinguish an unslotted partition
        // from an unsupported has-slot query. Keep legacy default compatibility, but
        // never promise 'current' on a proven A/B device, or silently ignore an override.
        if (resolved == listOf(partition) &&
            (slot != null || FlashFormPolicy.hasMultiSlotEvidence(proto.currentDiagnostics(), currentFastbootPartitionInventory())) &&
            !proto.getVar("has-slot:${partition.substringBefore(':')}").equals("no", ignoreCase = true)) return null
        return resolved
    }

    internal suspend fun previewQuickFlashTargets(proto: FastbootProtocol, partition: String, slot: String?) =
        previewTargets(proto) { reviewedSlotTargets(proto, partition, slot) }

    internal suspend fun previewToolTargets(proto: FastbootProtocol, partition: String) =
        previewTargets(proto) { proto.resolveDestructiveTargets(partition, null) }

    private suspend fun previewTargets(proto: FastbootProtocol, resolve: () -> List<String>?): ReviewedFlashTargets? =
        withContext(Dispatchers.IO) {
            val generation = deviceSessions.currentGeneration
            fun live() = synchronized(operationLaunchLock) {
                proto === fastbootProtocol && proto.isConnected && !proto.isSessionBroken &&
                    !hasUnfinishedUsbOperation() && !viewModelCleared.get() &&
                    connectionJob?.isCompleted != false && generation == deviceSessions.currentGeneration
            }
            if (!live()) return@withContext null
            val targets = resolve()
            ensureActive()
            targets?.takeIf { it.isNotEmpty() && live() }?.let { ReviewedFlashTargets(proto, it) }
        }

    internal suspend fun previewFlashQueueDraft(draft: FlashOperationDraft): List<MassFlashPlan.Step> =
        withContext(Dispatchers.IO) {
            val generation = deviceSessions.currentGeneration
            val proto = fastbootProtocol
            val steps = MassFlashPlan.resolve(draft) { partition, slot ->
                ensureActive()
                val available = synchronized(operationLaunchLock) {
                    !viewModelCleared.get() && generation == deviceSessions.currentGeneration &&
                        proto === fastbootProtocol && proto?.isConnected == true &&
                        connectionJob?.isCompleted != false && !hasUnfinishedUsbOperation()
                }
                // The existing resolver holds the Fastboot transaction lock for its getvar sequence.
                if (available && proto != null) reviewedSlotTargets(proto, partition, slot) else null
            }
            if (generation == deviceSessions.currentGeneration && proto === fastbootProtocol &&
                (proto == null || proto.isConnected)
            ) steps else MassFlashPlan.resolve(draft) { _, _ -> null }
        }

    fun executeFlashQueueDraft() {
        if (synchronized(flashDraftLock) { pendingQueueSources.isNotEmpty() }) {
            log(text(R.string.rev24_queue_checking, synchronized(flashDraftLock) { pendingQueueSources.keys.joinToString() }))
            return
        }
        val draft = currentFlashOperationDraft()
        if (draft.items.isEmpty()) {
            log(text(R.string.flash_queue_empty_log))
            return
        }
        runFlashQueue(draft)
    }

    private fun publishFlashOperationDraft(draft: FlashOperationDraft, persist: Boolean) {
        synchronized(flashDraftLock) {
            if (viewModelCleared.get()) return
            flashDraftSnapshot = draft
            if (persist) {
                val sequence = ++draftWriteSequence
                draftSaving = true
                draftSaveError = null
                val owner = formOwner
                draftWrite = checkpointWriter.submit {
                    var failure: String? = null
                    try { recoveryStore.writeDraft(draft, owner) }
                    catch (error: Exception) {
                        val message = text(R.string.rev20_draft_save_failed, error.message ?: error.javaClass.simpleName)
                        failure = message
                        log(message)
                        throw error
                    } finally {
                        mainHandler.post {
                            if (!viewModelCleared.get() && synchronized(flashDraftLock) {
                                    if (sequence != draftWriteSequence) false else {
                                        draftSaving = false
                                        draftSaveError = failure
                                        true
                                    }
                                }) refreshQueueSourceState()
                        }
                    }
                }
            }
        }
        refreshQueueSourceState()
        _flashOperationDraft.value = draft
    }

    internal fun retryFailedDraftSave() {
        if (synchronized(flashDraftLock) { draftSaveError != null && !draftSaving })
            publishFlashOperationDraft(currentFlashOperationDraft(), persist = true)
    }

    internal fun executeReviewedFlashQueue(original: FlashOperationDraft, effective: FlashOperationDraft, reviewed: ReviewedFlashTargets) {
        if (currentFlashOperationDraft() != original || synchronized(flashDraftLock) {
                draftSaving || draftSaveError != null || pendingQueueSources.isNotEmpty()
            } ||
            reviewed.transport !== fastbootProtocol || !reviewed.transport.isConnected) {
            log(text(R.string.flash_review_changed))
            return
        }
        runFlashQueue(effective, reviewed)
    }

    private fun runFlashQueue(draft: FlashOperationDraft, reviewed: ReviewedFlashTargets? = null) {
        val durableSnapshot = synchronized(flashDraftLock) { draftWrite }
        val ordered = draft.items
        val requested = MassFlashPlan.resolve(draft.copy(slot = null)) { _, _ -> null }
        fun publishQueueSteps(targets: List<MassFlashPlan.Step>) {
            setOperationSteps(targets.mapIndexed { index, item ->
                OperationStep(
                    index = index + 1,
                    total = targets.size,
                    title = text(R.string.op_flash_target, item.target ?: item.source.partition),
                    subtitle = "${item.source.displayName} · ${formatBytesShort(item.source.expectedSizeBytes)}",
                    status = OperationStepStatus.PENDING
                )
            })
        }

        val queueTitle = if (ordered.size == 1) text(R.string.op_flash_target, reviewed?.targets?.joinToString(", ") ?: ordered.single().partition)
            else text(R.string.op_flash_queue, ordered.size)
        startOperation(queueTitle, text(R.string.op_preparing_queue), expectedProtocol = reviewed?.transport, requiredTransport = UsbOperationAdmission.RequiredTransport.FASTBOOT) {
            fun failStep(index: Int, reason: String, incident: FastbootProtocol.SessionFailure? = null): Nothing {
                val previous = synchronized(operationStepLock) { operationStepSnapshot.getOrNull(index) }
                // A local cleanup error cannot retract a bootloader ACK. Preserve a completely
                // confirmed row, or show the exact confirmed prefix beside a later failure.
                if (previous?.status != OperationStepStatus.OK) {
                    val detail = if (previous != null && previous.confirmedParts > 0) {
                        "$reason · ${text(R.string.mass_flash_parts_confirmed, previous.confirmedParts, previous.totalParts)}"
                    } else reason
                    markOperationStep(index + 1, OperationStepStatus.FAILED, detail)
                }
                val summary = completeFlashQueueSteps(R.string.mass_flash_step_not_run)
                if (incident != null) failTransport(reason, TransportFailureNotices.Evidence(fastbootCause(incident),
                    stepSummary = summary))
                failOperation("$reason\n$summary")
            }

            // Non-UI callers can submit while the snapshot is still queued. Wait in the
            // operation worker, never on main, and never write with a failed save.
            try { durableSnapshot?.get() }
            catch (error: java.util.concurrent.ExecutionException) {
                val cause = error.cause ?: error
                failOperation(text(R.string.rev20_draft_save_failed, cause.message ?: cause.javaClass.simpleName))
            }
            publishQueueSteps(requested)
            try {
                val proto = fastbootProtocol
                if (proto?.isConnected != true) failStep(0, text(R.string.error_no_fastboot))
                if (reviewed != null && reviewed.transport !== proto) failStep(0, text(R.string.flash_review_changed))
                val context = kotlinx.coroutines.currentCoroutineContext()
                val resolved = MassFlashPlan.resolve(draft) { partition, slot ->
                    context.ensureActive()
                    if (reviewed != null) reviewedSlotTargets(proto, partition, slot)
                    else proto.resolveSlotPartitionTargets(partition, slot)
                }
                context.ensureActive()
                if (reviewed != null && !reviewed.matches(proto, resolved.map { it.target })) failStep(0, text(R.string.flash_review_changed))
                if (resolved != requested) publishQueueSteps(resolved)
                val unresolved = resolved.indexOfFirst { it.target == null }
                if (unresolved >= 0) {
                    failStep(unresolved, text(R.string.rev13_fastboot_slot_error, resolved[unresolved].source.partition),
                        proto.sessionFailure)
                }
                val repeated = MassFlashPlan.repeatedTargets(resolved)
                if (repeated.isNotEmpty()) log(text(R.string.mass_flash_repeated_targets, repeated.joinToString()))

                val app = getApplication<Application>()
                PreparedFlashBatch<String, PreparedFlashSource>().use { batch ->
                    batch.execute(resolved, key = { it.source.sourceUri }, prepare = { index, item ->
                        context.ensureActive()
                        try {
                            prepareFlashSource(proto, FirmwareSelection.from(item.source).source(),
                                expectedSizeBytes = item.source.expectedSizeBytes, checkCancelled = { context.ensureActive() })
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            failStep(index, text(R.string.rev24_source_unavailable, item.source.displayName,
                                error.message ?: error.javaClass.simpleName), proto.sessionFailureFor(error))
                        }
                    }, preflight = { index, item, prepared ->
                        context.ensureActive()
                        // The same URI may occur with conflicting saved sizes. Verify every row.
                        if (prepared.sizeBytes != item.source.expectedSizeBytes) {
                            failStep(index, text(R.string.mass_flash_size_changed, item.source.displayName))
                        }
                        if (prepared.image.needsResparse && !hasImmediateSparseSpace(app.cacheDir, prepared.image.largestPartBytes)) {
                            failStep(index, text(R.string.mass_flash_space_required, prepared.image.largestPartBytes))
                        }
                    }, write = { index, item, prepared ->
                        context.ensureActive()
                        val target = requireNotNull(item.target)
                        val stepNumber = index + 1
                        val parts = prepared.image.partCount
                        markOperationStep(stepNumber, OperationStepStatus.RUNNING, text(R.string.op_image, item.source.displayName), parts = parts)
                        log("=== FLASH QUEUE $stepNumber/${resolved.size}: $target ← ${item.source.displayName} ===")
                        val result = try {
                            flashPreparedImage(proto, target, prepared, onPartConfirmed = { done, total ->
                                val detail = text(R.string.mass_flash_parts_confirmed, done, total)
                                markOperationStep(stepNumber, if (done == total) OperationStepStatus.OK else OperationStepStatus.RUNNING,
                                    detail, confirmed = done, parts = total.toLong())
                                logFileOnly("flash:$target · $detail")
                            }, checkCancelled = { context.ensureActive() })
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            context.ensureActive()
                            val incident = proto.sessionFailureFor(error)
                            if (incident?.commandMayHaveRun == true) {
                                failFastbootResult(proto, error.message ?: error.javaClass.simpleName,
                                    completeFlashQueueSteps(R.string.mass_flash_step_not_run), incident)
                            }
                            failStep(index, text(R.string.mass_flash_step_error, target, error.message ?: error.javaClass.simpleName),
                                incident)
                        }
                        if (!result.success) {
                            context.ensureActive()
                            // Without the flash response the device may have performed the write.
                            if (result.failureKind == FastbootProtocol.FlashFailureKind.CANCELLED) {
                                throw CancellationException(result.message)
                            }
                            if (result.stage in setOf(FastbootProtocol.FlashStage.SEND_FLASH, FastbootProtocol.FlashStage.WAIT_FLASH_FINAL)
                                && result.failureKind in setOf(FastbootProtocol.FlashFailureKind.TRANSPORT, FastbootProtocol.FlashFailureKind.SESSION_BROKEN)) {
                                failFastbootResult(proto, formatFlashFailure(target, result),
                                    completeFlashQueueSteps(R.string.mass_flash_step_not_run))
                            }
                            failStep(index, formatFlashFailure(target, result), proto.sessionFailure.takeUnless {
                                result.failureKind == FastbootProtocol.FlashFailureKind.VALIDATION
                            })
                        }
                        val diagnostics = proto.currentDiagnostics()
                        if (diagnostics != null) {
                            _fastbootDiagnostics.postValue(diagnostics)
                            logFileOnly("flash:$target · ${diagnosticsBrief(diagnostics)}")
                        }
                        markOperationStep(stepNumber, OperationStepStatus.OK, text(R.string.op_flash_done, target))
                    })
                }
                val summary = completeFlashQueueSteps(R.string.mass_flash_step_not_run)
                log("✅ $summary")
                confirmSuccess(summary)
                val consumed = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<FlashQueueDraftItem, Boolean>())
                consumed.addAll(ordered)
                mainHandler.post {
                    // Preserve replacements/new rows. Data-class equality alone is insufficient:
                    // a user can remove and re-add the same image within one millisecond.
                    if (!viewModelCleared.get()) {
                        val current = currentFlashOperationDraft()
                        val remaining = current.items.filterNot(consumed::contains)
                        if (remaining.size != current.items.size)
                            publishFlashOperationDraft(current.copy(items = remaining, revision = current.revision + 1), persist = true)
                    }
                }
            } catch (cancelled: CancellationException) {
                log(completeFlashQueueSteps(R.string.mass_flash_step_not_run))
                throw cancelled
            }
        }
    }

    private fun completeFlashQueueSteps(skippedDetail: Int): String {
        val finalSteps = synchronized(operationStepLock) {
            operationStepSnapshot.map { step ->
                step.finalizeQueueStep({ text(skippedDetail) }) { done, total ->
                    text(R.string.mass_flash_interrupted, done, total)
                }
            }
        }
        setOperationSteps(finalSteps)
        return text(
            R.string.mass_flash_result,
            finalSteps.count { it.status == OperationStepStatus.OK },
            finalSteps.count { it.status == OperationStepStatus.FAILED },
            finalSteps.count { it.status == OperationStepStatus.SKIPPED },
            finalSteps.count { it.status == OperationStepStatus.INTERRUPTED }
        )
    }




    private fun formatBytesShort(bytes: Long): String = getApplication<Application>().withAppLanguage().imageSize(bytes)

    private fun diagnosticsBrief(diagnostics: FastbootProtocol.DeviceDiagnostics?): String {
        if (diagnostics == null) return "none"
        val parts = mutableListOf<String>()
        diagnostics.product?.takeIf { it.isNotBlank() }?.let { parts += "product=$it" }
        diagnostics.currentSlot?.takeIf { it.isNotBlank() }?.let { parts += "slot=$it" }
        diagnostics.unlocked?.takeIf { it.isNotBlank() }?.let { parts += "unlocked=$it" }
        diagnostics.secure?.takeIf { it.isNotBlank() }?.let { parts += "secure=$it" }
        diagnostics.antiRollback?.takeIf { it.isNotBlank() }?.let { parts += "anti=$it" }
        diagnostics.isUserspace?.takeIf { it.isNotBlank() }?.let { parts += "is-userspace=$it" }
        diagnostics.superPartitionName?.takeIf { it.isNotBlank() }?.let { parts += "super=$it" }
        return if (parts.isEmpty()) "empty" else parts.joinToString(", ")
    }


    private fun unlockVerificationPrefs() =
        getApplication<Application>().getSharedPreferences(MI_UNLOCK_VERIFY_PREFS, Context.MODE_PRIVATE)

    private fun persistPendingUnlockVerification(
        product: String,
        serial: String?,
        expectedUnlocked: Boolean = true,
        operationLabel: String = "Mi Unlock"
    ) {
        unlockVerificationPrefs().edit {
            putString(MI_UNLOCK_VERIFY_PRODUCT, product.trim())
            putString(MI_UNLOCK_VERIFY_SERIAL, serial?.trim())
            putBoolean(MI_UNLOCK_VERIFY_EXPECTED_UNLOCKED, expectedUnlocked)
            putString(MI_UNLOCK_VERIFY_OPERATION_LABEL, operationLabel)
            putLong(MI_UNLOCK_VERIFY_CREATED_AT, System.currentTimeMillis())
        }
    }

    private fun readPendingUnlockVerification(): PendingUnlockVerification? {
        val prefs = unlockVerificationPrefs()
        val product = prefs.getString(MI_UNLOCK_VERIFY_PRODUCT, null).trimToNull() ?: return null
        return PendingUnlockVerification(
            product = product,
            serial = prefs.getString(MI_UNLOCK_VERIFY_SERIAL, null).trimToNull(),
            expectedUnlocked = prefs.getBoolean(MI_UNLOCK_VERIFY_EXPECTED_UNLOCKED, true),
            operationLabel = prefs.getString(MI_UNLOCK_VERIFY_OPERATION_LABEL, null).trimToNull() ?: "Mi Unlock",
            createdAtMs = prefs.getLong(MI_UNLOCK_VERIFY_CREATED_AT, 0L)
        )
    }

    private fun clearPendingUnlockVerification() {
        unlockVerificationPrefs().edit { clear() }
    }

    private fun currentUsbSerial(): String? =
        runCatching { connectedUsbTarget?.device?.serialNumber }.getOrNull()?.takeIf { it.isNotBlank() }

    private fun sideloadVerificationPrefs() =
        getApplication<Application>().getSharedPreferences(SIDELOAD_VERIFY_PREFS, Context.MODE_PRIVATE)

    private fun persistPendingSideloadVerification(source: FirmwareSource, proto: AdbProtocol): PendingSideloadVerification {
        val serial = currentUsbSerial()
        val now = System.currentTimeMillis()
        val sourceRecovery = SideloadRecoveryTransitionPolicy.fromAdbBanner(
            proto.currentDiagnostics().remoteBanner,
            connectedUsbTarget?.device?.vendorId ?: -1,
            connectedUsbTarget?.device?.productId ?: -1
        )
        val prepared = preparedRecoveryLog
        preparedRecoveryLog = null // A boundary belongs to one accepted attempt only.
        val boundary = prepared?.takeIf {
            it.serial == serial && now - it.createdAtMs in 0L..SIDELOAD_VERIFY_TIMEOUT_MS
        }?.boundary
        val attempt = PendingSideloadVerification(
            UUID.randomUUID().toString(), source.displayName, source.sizeHint ?: -1L,
            serial, now, boundary, false, sourceRecovery, false, (source as? FirmwareSource.SafDocument)?.sideloadChoice?.id
        )
        sideloadGuiAttemptId = attempt.attemptId
        @Suppress("UseKtx")
        val saved = sideloadVerificationPrefs().edit().clear()
            .putString(SIDELOAD_VERIFY_ATTEMPT_ID, attempt.attemptId)
            .putString(SIDELOAD_VERIFY_CHOICE_ID, attempt.choiceId)
            .putString(SIDELOAD_VERIFY_PACKAGE, attempt.packageName)
            .putLong(SIDELOAD_VERIFY_PACKAGE_SIZE, attempt.packageSize)
            .putString(SIDELOAD_VERIFY_SERIAL, serial)
            .putLong(SIDELOAD_VERIFY_CREATED_AT, now)
            .putString(SIDELOAD_VERIFY_BOOT_ID, boundary?.bootId)
            .putLong(SIDELOAD_VERIFY_LOG_BYTES, boundary?.byteCount ?: -1L)
            .putString(SIDELOAD_VERIFY_LOG_HASH, boundary?.sha256)
            .putBoolean(SIDELOAD_VERIFY_TRANSFER_FINISHED, false)
            .putString(SIDELOAD_VERIFY_RECOVERY_NAME, sourceRecovery?.productName)
            .putString(SIDELOAD_VERIFY_RECOVERY_DEVICE, sourceRecovery?.deviceCodename)
            .putInt(SIDELOAD_VERIFY_RECOVERY_VID, sourceRecovery?.vendorId ?: -1)
            .putInt(SIDELOAD_VERIFY_RECOVERY_PID, sourceRecovery?.productId ?: -1)
            .putBoolean(SIDELOAD_VERIFY_RECOVERY_CHANGED, false)
            .commit()
        if (!saved) log(text(R.string.notice_save_sideload))
        return attempt
    }

    private fun markSideloadTransferFinished(attemptId: String) {
        val prefs = sideloadVerificationPrefs()
        if (prefs.getString(SIDELOAD_VERIFY_ATTEMPT_ID, null) != attemptId) return
        @Suppress("UseKtx")
        val saved = prefs.edit().putBoolean(SIDELOAD_VERIFY_TRANSFER_FINISHED, true).commit()
        if (!saved) log(text(R.string.notice_finish_sideload))
    }

    private fun readPendingSideloadVerification(): PendingSideloadVerification? {
        val prefs = sideloadVerificationPrefs()
        // Pre-REV19 markers have no attempt ID or unique device identity and cannot be upgraded into proof.
        val attemptId = prefs.getString(SIDELOAD_VERIFY_ATTEMPT_ID, null).trimToNull() ?: return null
        val packageName = prefs.getString(SIDELOAD_VERIFY_PACKAGE, null).trimToNull() ?: return null
        return PendingSideloadVerification(
            attemptId = attemptId,
            packageName = packageName,
            packageSize = prefs.getLong(SIDELOAD_VERIFY_PACKAGE_SIZE, -1L),
            serial = prefs.getString(SIDELOAD_VERIFY_SERIAL, null).trimToNull(),
            createdAtMs = prefs.getLong(SIDELOAD_VERIFY_CREATED_AT, 0L),
            boundary = RecoveryLogBoundary.parse(
                prefs.getString(SIDELOAD_VERIFY_BOOT_ID, null),
                prefs.getLong(SIDELOAD_VERIFY_LOG_BYTES, -1L).toString(),
                prefs.getString(SIDELOAD_VERIFY_LOG_HASH, null)
            ),
            transferFinished = prefs.getBoolean(SIDELOAD_VERIFY_TRANSFER_FINISHED, false),
            sourceRecovery = prefs.getString(SIDELOAD_VERIFY_RECOVERY_NAME, null)?.let { name ->
                SideloadRecoveryTransitionPolicy.Identity(
                    name,
                    prefs.getString(SIDELOAD_VERIFY_RECOVERY_DEVICE, null).orEmpty(),
                    prefs.getInt(SIDELOAD_VERIFY_RECOVERY_VID, -1),
                    prefs.getInt(SIDELOAD_VERIFY_RECOVERY_PID, -1)
                )
            },
            recoveryTransitionObserved = prefs.getBoolean(SIDELOAD_VERIFY_RECOVERY_CHANGED, false),
            choiceId = prefs.getString(SIDELOAD_VERIFY_CHOICE_ID, null)
        )
    }

    private fun clearPendingSideloadVerification(attemptId: String) {
        val prefs = sideloadVerificationPrefs()
        if (prefs.getString(SIDELOAD_VERIFY_ATTEMPT_ID, null) == attemptId) {
            prefs.edit { clear() }
        }
    }

    private fun adbBannerProperty(banner: String, key: String): String? {
        val marker = "$key="
        val start = banner.indexOf(marker)
        if (start < 0) return null
        return banner.substring(start + marker.length)
            .substringBefore(';')
            .trimToNull()
    }

    /**
     * A verified Recovery verdict finalizes the *same* pending Sideload GUI
     * operation. A recent unrelated operation must never be overwritten.
     * Unknown Recovery results remain unverified, never labelled SUCCESS.
     */
    private fun publishSideloadRecoveryVerdict(
        attemptId: String,
        message: String,
        outcome: OperationOutcomeKind
    ) {
        val current = _operationProgress.value
        val sideloadTitle = text(R.string.notif_adb_sideload)
        if (sideloadGuiAttemptId != attemptId || _operationActive.value == true || (
                current != null &&
                    !(current.title == sideloadTitle &&
                      current.outcome == OperationOutcomeKind.VERIFY_PENDING)
            )
        ) {
            logFileOnly("Recovery verdict saved in diagnostics; a different operation owns the GUI state.")
            return
        }
        postOperationProgress(
            OperationProgress(
                title = sideloadTitle,
                percent = if (outcome == OperationOutcomeKind.SUCCESS) 100 else -1,
                detail = message,
                finished = true,
                success = outcome == OperationOutcomeKind.SUCCESS,
                outcome = outcome
            )
        )
        persistSessionSummary()
    }

    /**
     * A Recovery ZIP may replace the running Recovery and return directly to
     * SIDELOAD mode. Strict same-boot /tmp/recovery.log validation must remain
     * authoritative for installation SUCCESS/FAILED. Observe a verified
     * environment switch separately, without replaying archived legacy logs.
     */
    private fun observePendingSideloadRecoveryTransition(proto: AdbProtocol, generation: Long) {
        if (proto.peerMode != AdbProtocol.PeerMode.RECOVERY &&
            proto.peerMode != AdbProtocol.PeerMode.SIDELOAD) return
        val pending = readPendingSideloadVerification() ?: return
        if (!pending.transferFinished || pending.recoveryTransitionObserved) return
        val ageMs = System.currentTimeMillis() - pending.createdAtMs
        if (pending.createdAtMs <= 0L || ageMs < 0L || ageMs > SIDELOAD_VERIFY_TIMEOUT_MS) return
        val observed = SideloadRecoveryTransitionPolicy.fromAdbBanner(
            proto.currentDiagnostics().remoteBanner,
            connectedUsbTarget?.device?.vendorId ?: -1,
            connectedUsbTarget?.device?.productId ?: -1
        )
        val transition = SideloadRecoveryTransitionPolicy.observe(
            pending.sourceRecovery, observed,
            sameUsbSerial = pending.serial != null && pending.serial == currentUsbSerial(),
            transferFinished = pending.transferFinished
        ) ?: return
        val prefs = sideloadVerificationPrefs()
        if (viewModelCleared.get() || generation != deviceSessions.currentGeneration ||
            prefs.getString(SIDELOAD_VERIFY_ATTEMPT_ID, null) != pending.attemptId ||
            prefs.getBoolean(SIDELOAD_VERIFY_RECOVERY_CHANGED, false)) return
        @Suppress("UseKtx")
        if (!prefs.edit().putBoolean(SIDELOAD_VERIFY_RECOVERY_CHANGED, true).commit()) {
            logFileOnly("Could not persist observed Recovery transition for Sideload ${pending.attemptId}")
            return
        }
        publishForGeneration(generation) {
            if (prefs.getString(SIDELOAD_VERIFY_ATTEMPT_ID, null) != pending.attemptId) return
            val detail = transition.detail(pending.packageName)
            log("ℹ️ $detail")
            publishSideloadRecoveryVerdict(
                pending.attemptId,
                detail,
                OperationOutcomeKind.VERIFY_PENDING
            )
        }
    }

    private fun verifyPendingSideloadIfReady(proto: AdbProtocol, generation: Long) {
        val pending = readPendingSideloadVerification() ?: return
        if (proto.peerMode != AdbProtocol.PeerMode.RECOVERY || !pending.transferFinished) return

        val ageMs = System.currentTimeMillis() - pending.createdAtMs
        if (pending.createdAtMs <= 0L || ageMs < 0L || ageMs > SIDELOAD_VERIFY_TIMEOUT_MS) {
            publishForGeneration(generation) {
                clearPendingSideloadVerification(pending.attemptId)
                log(text(R.string.notice_timeout_sideload))
            }
            return
        }

        if (pending.serial == null || pending.serial != currentUsbSerial()) {
            log(text(R.string.rev19_sideload_identity_unconfirmed))
            return
        }

        log("=== ADB SIDELOAD RESULT ===")
        log(text(R.string.notice_package, pending.packageName, pending.packageSize))
        val verification = proto.inspectRecoveryInstallResult(pending.boundary)
        // A recovery probe may block across detach. Do not clear the receipt or finish the
        // new session's UI using the old reader. No transport I/O occurs behind this gate.
        publishForGeneration(generation) {
            if (readPendingSideloadVerification()?.attemptId != pending.attemptId) return
            verification.source?.let { log(text(R.string.notice_recovery_source, it)) }
            verification.evidence?.takeIf { it.isNotBlank() }?.let { log(text(R.string.notice_recovery_evidence, it)) }

            when (verification.verdict) {
                RecoveryInstallVerifier.Verdict.SUCCESS -> {
                    clearPendingSideloadVerification(pending.attemptId)
                    pending.choiceId?.let(_installedSideloadChoice::postValue)
                    log(text(R.string.notice_recovery_ok, verification.message))
                    publishSideloadRecoveryVerdict(
                        pending.attemptId,
                        "Recovery confirmed installation: ${verification.message}",
                        OperationOutcomeKind.SUCCESS
                    )
                }
                RecoveryInstallVerifier.Verdict.FAILED -> {
                    clearPendingSideloadVerification(pending.attemptId)
                    val detail = buildString {
                        append(verification.message)
                        verification.evidence?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                    }
                    log(text(R.string.notice_recovery_error, detail))
                    publishSideloadRecoveryVerdict(
                        pending.attemptId,
                        "Recovery installation failed: $detail",
                        OperationOutcomeKind.FAILED
                    )
                }
                RecoveryInstallVerifier.Verdict.UNKNOWN -> {
                    log(text(R.string.rev19_sideload_attempt_unconfirmed))
                    logFileOnly("Sideload ${pending.attemptId}: ${verification.message}")
                }
            }
        }
    }

    private fun verifyPendingUnlockIfReady(diagnostics: FastbootProtocol.DeviceDiagnostics, pending: PendingUnlockVerification) {
        val ageMs = System.currentTimeMillis() - pending.createdAtMs
        if (pending.createdAtMs <= 0L || ageMs < 0L || ageMs > MI_UNLOCK_VERIFY_TIMEOUT_MS) {
            clearPendingUnlockVerification()
            log(text(R.string.notice_verify_timeout, pending.operationLabel))
            return
        }

        val currentProduct = diagnostics.product?.trim()
        if (!currentProduct.equals(pending.product, ignoreCase = true)) {
            logFileOnly(
                "Pending ${pending.operationLabel} verification ignored for another product: " +
                    "pending=${pending.product}, current=${currentProduct ?: "unknown"}"
            )
            return
        }

        val currentSerial = diagnostics.serialno?.trim()?.takeIf { it.isNotBlank() }
        if (pending.serial != null) {
            if (currentSerial == null) {
                logFileOnly(
                    "Pending ${pending.operationLabel} verification waits for serial identity: " +
                        "pending=${pending.serial}, current=unknown"
                )
                return
            }
            if (!pending.serial.equals(currentSerial, ignoreCase = true)) {
                logFileOnly(
                    "Pending ${pending.operationLabel} verification ignored for another serial: " +
                        "pending=${pending.serial}, current=$currentSerial"
                )
                return
            }
        }

        val actualUnlocked = FastbootValueParser.parseBoolean(diagnostics.unlocked)
        val expectedText = if (pending.expectedUnlocked) "yes" else "no"
        when (actualUnlocked) {
            pending.expectedUnlocked -> {
                clearPendingUnlockVerification()
                val message = "${pending.operationLabel} confirmed by device: getvar:unlocked=$expectedText"
                log("🎉 $message")
                val current = operationProgressSnapshot
                if (activeServiceOperation != null || _operationActive.value == true ||
                    current?.title != pending.operationLabel || current.outcome != OperationOutcomeKind.VERIFY_PENDING) {
                    logFileOnly("Unlock verification kept in diagnostics; another operation owns the GUI result.")
                    return
                }
                postOperationProgress(
                    OperationProgress(
                        title = pending.operationLabel,
                        percent = 100,
                        detail = message,
                        finished = true,
                        success = true,
                        outcome = OperationOutcomeKind.SUCCESS
                    )
                )
            }
            null -> log("ℹ️ ${pending.operationLabel} is waiting for final verification: getvar:unlocked is not available yet.")
            else -> {
                clearPendingUnlockVerification()
                val actualText = if (actualUnlocked) "yes" else "no"
                val message = "${pending.operationLabel} not confirmed: device reports getvar:unlocked=$actualText, expected $expectedText"
                log("❌ $message")
                val current = operationProgressSnapshot
                if (activeServiceOperation != null || _operationActive.value == true ||
                    current?.title != pending.operationLabel || current.outcome != OperationOutcomeKind.VERIFY_PENDING) {
                    logFileOnly("Unlock verification kept in diagnostics; another operation owns the GUI result.")
                    return
                }
                postOperationProgress(
                    OperationProgress(
                        title = pending.operationLabel,
                        percent = 0,
                        detail = message,
                        finished = true,
                        success = false,
                        outcome = OperationOutcomeKind.FAILED
                    )
                )
            }
        }
    }

    fun runSideload(file: File) = runSideload(FirmwareSource.WorkspaceFile(file))

    internal fun runSideload(source: FirmwareSource) = runSideload(source, adbProtocol)

    internal fun runSideload(source: FirmwareSource, expectedProtocol: AdbProtocol?) {
        startOperation(text(R.string.notif_adb_sideload), text(R.string.notif_sideload_sending, source.displayName), expectedAdbProtocol = expectedProtocol, requiredTransport = UsbOperationAdmission.RequiredTransport.ADB) {
            val proto = adbProtocol ?: failOperation(text(R.string.error_no_adb))
            if (!proto.isConnected) failOperation(text(R.string.error_no_adb))
            if (proto !== expectedProtocol) failOperation(text(R.string.flash_review_changed))
            if (proto.peerMode != AdbProtocol.PeerMode.SIDELOAD) {
                failOperation(text(R.string.rev12_sideload_mode_inactive, proto.peerMode.name))
            }
            // Admission comes first: a rejected second click cannot clear an active marker.
            val attempt = persistPendingSideloadVerification(source, proto)
            var awaitingVerdict = false
            try {
                val review = (source as? FirmwareSource.SafDocument)?.sideloadChoice?.review
                val result = try {
                    proto.sideloadZip(source, getApplication<Application>().contentResolver) { fd, stopped ->
                        val actual = SideloadPackage.inspect(source.displayName, source.sizeHint, fd) {
                            if (stopped()) throw CancellationException("Sideload validation stopped")
                        }
                        if (review != null && review != actual) throw SideloadPackage.Invalid(SideloadPackage.Problem.CHANGED)
                    }
                } catch (e: SideloadPackage.Invalid) {
                    failOperation(text(e.problem.label))
                } catch (e: IOException) {
                    logFileOnly("Sideload input preflight: ${e.javaClass.simpleName}")
                    failOperation(text(R.string.rev12_sideload_saf_unsupported))
                }
                when (result) {
                    AdbProtocol.SideloadResult.TransferComplete -> {
                        markSideloadTransferFinished(attempt.attemptId)
                        awaitingVerdict = true
                        verificationPending(text(R.string.rev12_sideload_verify_pending))
                    }
                    is AdbProtocol.SideloadResult.TransferClosedBeforeDoneDone -> {
                        markSideloadTransferFinished(attempt.attemptId)
                        awaitingVerdict = true
                        verificationPending(text(R.string.rev12_sideload_disconnect_pending, result.percent))
                    }
                    AdbProtocol.SideloadResult.Cancelled -> {
                        throw OperationAbort(OperationOutcome.Cancelled(text(R.string.rev12_sideload_cancelled)))
                    }
                    is AdbProtocol.SideloadResult.NotInSideloadMode -> {
                        failOperation(text(R.string.rev12_sideload_mode_inactive, result.mode.name))
                    }
                    is AdbProtocol.SideloadResult.Failed -> {
                        if (source is FirmwareSource.SafDocument && result.kind == AdbProtocol.SideloadFailureKind.FILE) {
                            logFileOnly("SAF direct read: ${result.message}")
                            failOperation(text(R.string.rev12_sideload_saf_unsupported))
                        }
                        failOperation(text(R.string.rev12_sideload_failed, result.kind.name, result.message))
                    }
                }
            } finally {
                if (!awaitingVerdict) clearPendingSideloadVerification(attempt.attemptId)
            }
        }
    }

    private fun hasUnfinishedUsbOperation(): Boolean = operationJob != null ||
        NativeUsbfsBackend.hasActiveTransfer || NativeUsbfsBackend.backendState().nativeTransferActive

    /**
     * Запускает ровно одну долгую USB-операцию. Новая операция не вытесняет
     * активную: сначала текущая должна завершиться либо пройти безопасную отмену
     * с подтверждённым возвратом native USBFS вызова.
     */
    private fun startOperation(
        title: String,
        text: String,
        heavy: Boolean = true,
        prepareFastbootSession: Boolean = true,
        expectedFastbootSerial: String? = null,
        expectedProtocol: FastbootProtocol? = null,
        expectedAdbProtocol: AdbProtocol? = null,
        inventoryPilot: Boolean = false,
        requiredTransport: UsbOperationAdmission.RequiredTransport = UsbOperationAdmission.RequiredTransport.ANY_USB,
        failureAction: TransportFailureNotices.Action = if (requiredTransport == UsbOperationAdmission.RequiredTransport.FASTBOOT)
            TransportFailureNotices.Action.FASTBOOT else TransportFailureNotices.Action.OTHER,
        block: suspend OperationContext.() -> Unit
    ): ServiceOwnedOperation? {
        synchronized(operationLaunchLock) {
            if (viewModelCleared.get()) {
                log(text(R.string.notice_usb_finishing))
                return null
            }
            if (transportRestartRequired.get()) {
                log(text(R.string.notice_usb_blocked))
                return null
            }
            if (connectionJob?.isCompleted == false) {
                log(text(R.string.notice_usb_changing))
                return null
            }
            // A review is valid only for the exact session the user saw. Admission and identity
            // share the lock, before a marker, FGS or any preparation can reach a replacement.
            if (expectedProtocol != null && expectedProtocol !== fastbootProtocol) {
                log(text(R.string.usb_session_changed))
                return null
            }
            if (expectedAdbProtocol != null && expectedAdbProtocol !== adbProtocol) {
                log(text(R.string.notice_adb_changed))
                return null
            }
            val sourceTab = selected.takeIf { terminalSubmission.get() == true }
            if (sourceTab?.operation != null || (sourceTab == null && anyLocalRunning())) {
                log(DiagnosticLogPolicy.Level.WARNING, text(R.string.local_terminal_usb_blocked))
                return null
            }
            // A completed Job can still be delivering its completion callbacks.
            // The reference is cleared only after state/resources have been finalized.
            if (localFileHash.isBusy) {
                log(text(R.string.local_hash_busy))
                return null
            }
            if (hasUnfinishedUsbOperation() || FlashOperationService.hasAdmittedOperation()) {
                log(text(R.string.notice_usb_busy))
                return null
            }
            if (!UsbOperationAdmission.allowed(
                    requiredTransport,
                    fastbootProtocol?.isConnected == true,
                    adbProtocol?.isConnected == true
                )) {
                // Android 14+ refuses connectedDevice FGS promotion if no
                // qualifying live transport/USB grant exists. Reject locally
                // before persisting PREPARING or starting a service. No command
                // is sent, and no stale Operation Center result is created.
                val reason = when (requiredTransport) {
                    UsbOperationAdmission.RequiredTransport.FASTBOOT -> text(R.string.error_no_fastboot)
                    UsbOperationAdmission.RequiredTransport.ADB -> text(R.string.error_no_adb)
                    UsbOperationAdmission.RequiredTransport.ANY_USB ->
                        text(R.string.notice_no_transport)
                }
                log(DiagnosticLogPolicy.Level.ERROR, text(R.string.notice_command_rejected, reason.trimEnd('.')))
                return null
            }
            val admittedAdbLease = deviceSessions.captureAdb()
            val admittedFastbootLease = deviceSessions.captureFastboot()
            val admittedAdb = admittedAdbLease?.handle
            val admittedFastboot = admittedFastbootLease?.handle
            // A new operation, even one still preparing its inputs, cannot inherit an old receipt.
            if (admittedFastboot?.rebootDetach?.start() == false) {
                log(text(R.string.notice_usb_changing))
                return null
            }
            val gen = operationGeneration.incrementAndGet()
            val id = UUID.randomUUID().toString()
            transportNotices.start(deviceSessions.currentGeneration, id, failureAction)
            sideloadGuiAttemptId = null
            val pending = PersistedOperation(id, title, text, System.currentTimeMillis(), -1, PersistedOperationPhase.PREPARING,
                inventoryPilot = inventoryPilot)
            // Legacy operations retain their established behavior. The inventory pilot
            // cannot earn success merely by returning from a service coroutine.
            val result = AtomicReference<OperationOutcome>(if (inventoryPilot)
                OperationOutcome.Failed(text(R.string.notice_inventory_partial)) else OperationOutcome.Success)
            val preparation = checkpointWriter.submit { recoveryStore.writeOperation(pending) }
            lateinit var task: ServiceOwnedOperation
            task = ServiceOwnedOperation(
                id, title, text, heavy,
                cancelTransport = {
                    synchronized(operationLaunchLock) {
                        if (activeServiceOperation?.id == id) {
                            if (inventoryPilot) checkpointWriter.submit {
                                runCatching { inventoryEvidence.recordCancelRequest(id) }
                                    .onFailure { logFileOnly("Inventory cancel checkpoint: ${it.message}") }
                            }
                            admittedFastboot?.cancel()
                            if (task.serviceLost) admittedAdb?.cancelForTransportShutdown() else admittedAdb?.cancel()
                        }
                    }
                },
                onFinished = { completed, cause ->
                    finishServiceOperation(completed, gen, result.get(), cause)
                },
                finishDispatcher = Dispatchers.IO
            ) {
                val context = OperationContext(task.id, task.job, admittedAdb, failureAction) { message -> confirmOperationSuccess(task, message) }
                try {
                    // This body can start only after the service acknowledges startForeground.
                    preparation.get()
                    coroutineContext.ensureActive()
                    val running = pending.copy(phase = PersistedOperationPhase.RUNNING)
                    checkpointWriter.submit { recoveryStore.writeOperation(running) }.get()
                    synchronized(checkpointLock) {
                        persistedOperation = running
                        lastCheckpointAtMs = SystemClock.elapsedRealtime()
                    }
                    coroutineContext.ensureActive()
                    acquireOperationWakeLock()
                    val fastboot = fastbootProtocol
                    if (expectedProtocol != null && (admittedFastbootLease == null || !deviceSessions.isCurrent(admittedFastbootLease)) ||
                        expectedAdbProtocol != null && (admittedAdbLease == null || !deviceSessions.isCurrent(admittedAdbLease))) {
                        context.failOperation(text(R.string.flash_review_changed))
                    }
                    if (prepareFastbootSession && fastboot?.isConnected == true && !fastboot.beginOperation()) {
                        context.failOperation(text(R.string.notice_fastboot_unready))
                    }
                    if (expectedFastbootSerial != null) {
                        if (fastboot?.isConnected != true) context.failOperation(text(R.string.error_no_fastboot))
                        val actual = FastbootSerialSelection.actual(currentUsbSerial()) { fastboot.getVar("serialno") }
                        if (!FastbootSerialSelection.matches(expectedFastbootSerial, actual)) {
                            context.failOperation(text(R.string.rev19_fastboot_serial_mismatch,
                                expectedFastbootSerial, actual ?: text(R.string.device_bool_unknown)))
                        }
                    }
                    coroutineContext.ensureActive()
                    withContext(terminalWorker.asContextElement(sourceTab)) { context.block() }
                    if (inventoryPilot && inventoryEvidence.completed(id)) result.set(OperationOutcome.Success)
                } catch (abort: OperationAbort) {
                    abort.evidence?.let {
                        logFileOnly("Operation $id failed: ${abort.outcome}; transport=${it.cause}")
                        synchronized(operationLaunchLock) { transportNotices.failed(id, it) }
                    }
                    result.set(abort.outcome)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    val message = error.message ?: error.javaClass.simpleName
                    admittedFastboot?.sessionFailureFor(error)?.let {
                        transportNotices.failed(id, TransportFailureNotices.Evidence(fastbootCause(it)))
                    }
                    result.set(OperationOutcome.Failed(message))
                    logFileOnly("Operation $id failed: ${error.stackTraceToString()}")
                }
            }
            transportTab = sourceTab
            terminalOperationId = id.takeIf { sourceTab != null }
            if (sourceTab != null) {
                val route = submittedTarget.get() ?: when (requiredTransport) {
                    UsbOperationAdmission.RequiredTransport.FASTBOOT -> "FASTBOOT"
                    else -> "ADB"
                }
                sourceTab.run = TerminalRun(route, local = false)
            }
            activeServiceOperation = task
            operationJob = task.job
            synchronized(checkpointLock) { persistedOperation = pending }
            if (heavy) postOperationProgress(OperationProgress(title, -1, text))
            _operationActive.postValue(true)
            diagnosticSessionTracker.recordOperationStarted(title)
            persistSessionSummary()
            try {
                FlashOperationService.submit(getApplication(), task)
            } catch (error: Exception) {
                task.rejectStartup(text(R.string.rev20_state_save_failed, error.message ?: error.javaClass.simpleName))
            }
            return task
        }
    }

    /** Persist the received terminal result before transport shutdown can cancel the Job. */
    internal fun confirmOperationSuccess(task: ServiceOwnedOperation, message: String) {
        check(task.confirmSuccess(message)) { "Operation cannot accept a terminal success receipt" }
        val durable = synchronized(checkpointLock) {
            val current = persistedOperation?.takeIf { it.id == task.id } ?: return
            val confirmed = current.copy(detail = message, percent = 100, phase = PersistedOperationPhase.SUCCESS)
            persistedOperation = confirmed
            checkpointWriter.submit { recoveryStore.writeOperation(confirmed) }
        }
        // Transport callback runs on IO and retains its real terminal receipt before returning.
        runCatching { durable.get() }
            .onFailure { logFileOnly("Confirmed operation checkpoint failed: ${it.message}") }
    }

    private fun finishServiceOperation(
        task: ServiceOwnedOperation,
        generation: Long,
        reported: OperationOutcome,
        cause: Throwable?
    ) {
        var durable: java.util.concurrent.Future<*>? = null
        synchronized(operationLaunchLock) {
            if (generation != operationGeneration.get()) {
                FlashOperationService.complete(task.id)
                return
            }
            val initial = when {
                task.startupFailure != null -> OperationOutcome.Failed(requireNotNull(task.startupFailure))
                // A real terminal response outranks a later detach/cancel/service cleanup.
                task.confirmedSuccessMessage != null -> OperationOutcome.Success
                task.serviceLost -> OperationOutcome.Interrupted(text(R.string.rev20_service_lost))
                // A Recovery-triggered USB detach can cancel this job after the
                // near-complete stream closure was observed. Keep VERIFY_PENDING,
                // never turn it into SUCCESS without installer evidence.
                reported is OperationOutcome.VerifyPending -> reported
                cause is CancellationException -> OperationOutcome.Cancelled(text(R.string.operation_cancelled))
                cause != null -> OperationOutcome.Failed(cause.message ?: cause.javaClass.simpleName)
                else -> reported
            }
            val resolution = transportNotices.finish(task.id,
                failed = initial is OperationOutcome.Failed, cancelled = initial is OperationOutcome.Cancelled)
            resolution?.independent?.let { logInternal(linkMessage(it), DiagnosticLogPolicy.Level.WARNING,
                destination = transportTab) }
            val outcome = if (resolution?.related != null) {
                OperationOutcome.Interrupted(interruptedMessage(resolution.action, resolution.related))
            } else initial
            val kind = when (outcome) {
                OperationOutcome.Success -> OperationOutcomeKind.SUCCESS
                is OperationOutcome.Failed -> OperationOutcomeKind.FAILED
                is OperationOutcome.Cancelled -> OperationOutcomeKind.CANCELLED
                is OperationOutcome.VerifyPending -> OperationOutcomeKind.VERIFY_PENDING
                is OperationOutcome.Interrupted -> OperationOutcomeKind.INTERRUPTED
            }
            val message = when (outcome) {
                OperationOutcome.Success -> task.confirmedSuccessMessage
                    ?: text(R.string.layout_operation_center_completed) // A last progress sample is not a final receipt.
                is OperationOutcome.Failed -> outcome.message
                is OperationOutcome.Cancelled -> outcome.message
                is OperationOutcome.VerifyPending -> outcome.message
                is OperationOutcome.Interrupted -> outcome.message
            }
            val successful = kind == OperationOutcomeKind.SUCCESS
            val percent = if (successful) 100 else lastPersistedOperation(task.id)?.percent ?: -1
            releaseOperationWakeLock(logRelease = true)
            synchronized(checkpointLock) {
                val record = persistedOperation?.takeIf { it.id == task.id }
                if (record != null) {
                    val finished = record.copy(detail = message, percent = percent, phase = PersistedOperationPhase.valueOf(kind.name))
                    persistedOperation = finished
                    durable = checkpointWriter.submit { recoveryStore.writeOperation(finished) }
                }
            }
            val finishedTab = transportTab
            if (terminalOperationId == task.id && finishedTab != null) {
                val terminalResult = when (kind) {
                    OperationOutcomeKind.SUCCESS -> text(R.string.rev26_terminal_completed)
                    OperationOutcomeKind.CANCELLED -> text(R.string.operation_cancelled)
                    OperationOutcomeKind.VERIFY_PENDING -> message
                    else -> null // Failure is emitted by the journal below.
                }
                synchronized(logLock) { terminalResult?.let { appendTerminalLocked(it, finishedTab) } }
                terminalOperationId = null
                finishedTab.run = null
                transportTab = null
                sessionChanged()
            }
            postOperationProgress(OperationProgress(task.title, percent, message, finished = true, success = successful, outcome = kind))
            if (kind == OperationOutcomeKind.FAILED || kind == OperationOutcomeKind.INTERRUPTED) {
                logInternal("❌ $message", null, destination = finishedTab, alreadyInResult = true)
            }
            diagnosticSessionTracker.recordOperationFinished(task.title, kind.name)
            persistSessionSummary()
        }
        // Keep the reservation, foreground service, and task.finished behind durable
        // finalization. UI admission/teardown remains responsive during this fsync.
        runCatching { durable?.get() }.onFailure {
            log(text(R.string.rev20_state_save_failed, it.message ?: it.javaClass.simpleName))
        }
        synchronized(operationLaunchLock) {
            FlashOperationService.complete(task.id)
            if (generation == operationGeneration.get()) {
                _operationActive.postValue(false)
                localScriptServiceOwned = false
                activeServiceOperation = null
                operationJob = null
            }
        }
    }

    private fun acquireOperationWakeLock() {
        try {
            val wl = getApplication<Application>()
                .getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NekoFlash:FlashOperation")
                .apply { setReferenceCounted(false); acquire(WAKE_LOCK_TIMEOUT_MS) }
            operationWakeLock = wl
            logFileOnly(text(R.string.wake_lock_acquired))
        } catch (e: Exception) {
            operationWakeLock = null
            log(text(R.string.wake_lock_error, e.message ?: e.javaClass.simpleName))
        }
    }

    private fun releaseOperationWakeLock(logRelease: Boolean) {
        val wl = operationWakeLock ?: return
        operationWakeLock = null
        try {
            if (wl.isHeld) wl.release()
            if (logRelease) logFileOnly(text(R.string.wake_lock_released))
        } catch (e: Exception) {
            if (logRelease) log(text(R.string.wake_lock_release_error, e.message ?: e.javaClass.simpleName))
        }
    }

    fun cancelActiveOperation() {
        synchronized(operationLaunchLock) {
            localScriptConfirmationState?.answer?.complete(false)
            val task = activeServiceOperation
            if (task == null || task.job.isCompleted) return
            task.cancel("Operation cancellation requested")
            if (!task.job.isCompleted) {
                postOperationProgress(operationProgressSnapshot?.copy(
                    detail = text(R.string.rev20_cancelling_cleanup)
                ))
            }
        }
    }

    // ─── ОТКЛЮЧЕНИЕ ──────────────────────────────────────────────────────────

    fun disconnectIfCurrentUsbDevice(device: UsbDevice): Boolean = synchronized(operationLaunchLock) {
        if (viewModelCleared.get() || !isCurrentUsbDevice(device)) return@synchronized false
        val generation = deviceSessions.currentGeneration
        logFileOnly(text(R.string.rev11_usb_disconnected, device.productName ?: device.deviceName))
        // Same receiver entry point from the Activity and the process-owned background session.
        val reboot = fastbootProtocol?.takeIf { generation == qualifiedFastbootGeneration }?.rebootDetach?.detach()
        if (reboot == null) {
            observeLinkFailure(generation, TransportFailureNotices.Cause(TransportFailureNotices.Link.USB_DETACHED),
                detachCancelsOwner = activeServiceOperation?.job?.let { !it.isCancelled && !it.isCompleted } == true)
        } else {
            // A wire receipt proves command acceptance, not successful boot into the new mode.
            logFileOnly("Expected USB detach after Fastboot OKAY: command=$reboot generation=$generation")
        }
        disconnectCurrent(reboot)
        true
    }

    fun disconnectCurrent() = disconnectCurrent(null)

    private fun disconnectCurrent(acceptedReboot: String?) {
        synchronized(operationLaunchLock) {
            requestedUsbDevice = null
            pendingUsbTargetKey = null
            val generation = deviceSessions.advance()
            val transitionJob = transportScope.launch(start = CoroutineStart.LAZY) {
                transportTransitionMutex.withLock {
                    disconnectIfLatest(generation, deviceSessions::currentGeneration,
                        drain = { shutdownCurrentTransportsSafely("disconnect generation=$generation") },
                        publish = {
                            synchronized(operationLaunchLock) {
                                if (generation == deviceSessions.currentGeneration) {
                                    publishDisconnectedState(acceptedReboot?.let { "expected Fastboot detach after $it OKAY" } ?: "disconnect")
                                }
                            }
                        })
                }
            }
            connectionJob = transitionJob
            transitionJob.start()
        }
    }

    override fun onCleared() {
        viewModelCleared.set(true)
        localFileHash.close()
        cancelUiOwnedTerminalJobs()
        localTerminalScope.cancel()
        workspaceImport.close()
        mainHandler.removeCallbacksAndMessages(null)
        flushDiagnostics("VIEWMODEL_CLEARED", terminal = true)
        synchronized(operationLaunchLock) {
            val generation = deviceSessions.advance()
            val transitionJob = transportScope.launch(start = CoroutineStart.LAZY) {
                transportTransitionMutex.withLock {
                    val clean = shutdownCurrentTransportsSafely("ViewModel cleared generation=$generation")
                    if (clean) publishDisconnectedState("ViewModel cleared")
                }
                transportScope.cancel()
            }
            connectionJob = transitionJob
            transitionJob.start()
        }
    }

    companion object {
        private const val WAKE_LOCK_TIMEOUT_MS = 6L * 60L * 60L * 1000L
        private const val ACCEPTED_REBOOT_FINALIZATION_MS = 2_000L
        private const val TRANSPORT_SHUTDOWN_TIMEOUT_MS = 100_000L
        private const val TRANSPORT_IDLE_POLL_MS = 10L
        private const val MI_UNLOCK_VERIFY_TIMEOUT_MS = 24L * 60L * 60L * 1000L
        private const val SIDELOAD_VERIFY_TIMEOUT_MS = 60L * 60L * 1000L
        private const val MI_UNLOCK_VERIFY_PREFS = "mi_unlock_verify"
        private const val SIDELOAD_VERIFY_PREFS = "sideload_verify"
        private const val MI_UNLOCK_VERIFY_PRODUCT = "product"
        private const val MI_UNLOCK_VERIFY_SERIAL = "serial"
        private const val MI_UNLOCK_VERIFY_EXPECTED_UNLOCKED = "expected_unlocked"
        private const val MI_UNLOCK_VERIFY_OPERATION_LABEL = "operation_label"
        private const val MI_UNLOCK_VERIFY_CREATED_AT = "created_at"
        private const val SIDELOAD_VERIFY_CHOICE_ID = "choice_id"
        private const val SIDELOAD_VERIFY_PACKAGE = "package_name"
        private const val SIDELOAD_VERIFY_PACKAGE_SIZE = "package_size"
        private const val SIDELOAD_VERIFY_ATTEMPT_ID = "attempt_id"
        private const val SIDELOAD_VERIFY_SERIAL = "serial"
        private const val SIDELOAD_VERIFY_BOOT_ID = "boot_id"
        private const val SIDELOAD_VERIFY_LOG_BYTES = "log_bytes"
        private const val SIDELOAD_VERIFY_LOG_HASH = "log_hash"
        private const val SIDELOAD_VERIFY_TRANSFER_FINISHED = "transfer_finished"
        private const val SIDELOAD_VERIFY_RECOVERY_NAME = "source_recovery_name"
        private const val SIDELOAD_VERIFY_RECOVERY_DEVICE = "source_recovery_device"
        private const val SIDELOAD_VERIFY_RECOVERY_VID = "source_recovery_vid"
        private const val SIDELOAD_VERIFY_RECOVERY_PID = "source_recovery_pid"
        private const val SIDELOAD_VERIFY_RECOVERY_CHANGED = "recovery_transition_observed"
        private const val SIDELOAD_VERIFY_CREATED_AT = "created_at"
    }
}
