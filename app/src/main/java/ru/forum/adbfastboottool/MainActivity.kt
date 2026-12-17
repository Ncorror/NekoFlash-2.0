package ru.forum.adbfastboottool

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.Spinner
import android.widget.ArrayAdapter
import android.widget.AdapterView
import android.widget.Toast
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.core.os.LocaleListCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.button.MaterialButtonToggleGroup
import com.google.android.material.card.MaterialCardView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetBehavior
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.lang.ref.WeakReference
import java.util.Locale

/**
 * Главный UI-контейнер NekoFlash.
 *
 * Activity связывает вкладки приложения с единственным [DeviceViewModel], но не владеет
 * USB-транспортом и не выполняет mutation напрямую. Долгоживущие подключения и операции
 * остаются во ViewModel/transport layer. UI выбирает действие и передаёт его в реальный
 * ADB/Fastboot transport без тестовых и host-side authorization прослоек.
 */
class MainActivity : AppCompatActivity() {

    private var selectedFastbootSection = 0

    private enum class MiAuthExchangeState { IDLE, LOADING, SUCCESS, ERROR }

    private lateinit var usbManager: UsbManager
    private lateinit var rvConsoleOutput: RecyclerView
    private lateinit var consoleLogAdapter: ConsoleLogAdapter
    private lateinit var etCommand: PtyInputEditText
    private lateinit var terminalControls: TerminalControls
    private lateinit var consoleDockController: ConsoleDockController
    private lateinit var tvStatus: TextView
    private var tvOtgStatus: TextView? = null
    private lateinit var cardOperationCenter: MaterialCardView
    private var operationCenterDialog: BottomSheetDialog? = null
    private var operationStepsDialog: androidx.appcompat.app.AlertDialog? = null
    private var operationCenterRestoredPosition = 0
    private var pausedOperationCenterPosition: Int? = null
    private lateinit var operationCenterScroll: OperationCenterScrollView
    private var autoShowGuiOperation: Boolean = false
    private lateinit var operationCenterDetails: View
    private lateinit var tvOperationCenterStatus: TextView
    private lateinit var tvOperationCenterLastEvent: TextView
    private lateinit var operationCenterProgressBar: ProgressBar
    private lateinit var tvOperationCenterProgress: TextView
    private lateinit var tvOperationCenterCurrentLabel: TextView
    private lateinit var tvOperationCenterHeadline: TextView
    private lateinit var tvOperationCenterPercent: TextView
    private lateinit var tvOperationCenterStepSummary: TextView
    private lateinit var tvOperationStepQueue: TextView
    private lateinit var btnOperationFullSteps: View
    private lateinit var cardOperationStrip: MaterialCardView
    private lateinit var tvOperationStripTitle: TextView
    private lateinit var tvOperationStripMeta: TextView
    private lateinit var tvOperationStripPercent: TextView
    private lateinit var operationStripProgressBar: ProgressBar
    private lateinit var btnOperationStripDismiss: MaterialButton
    private lateinit var viewModel: DeviceViewModel
    private var viewModelReady: Boolean = false

    private val operationStripHandler = Handler(Looper.getMainLooper())
    private var operationStripDismissedSignature: String? = null
    private var operationStripScheduledSignature: String? = null
    private var operationStripDeadlineSignature: String? = null
    private var operationStripDeadlineMs = 0L
    private var operationStripHideRunnable: Runnable? = null
    private var operationStepsVisibleForCurrentRun: Boolean = false
    private var operationRunObservedActive: Boolean = false
    private var operationRunTracksProgress: Boolean = false
    private var operationStoredProgressHidden: Boolean = false
    private var operationHiddenProgressFingerprint: String? = null
    private var operationCancelRequested: Boolean = false
    private var terminalShowsLocalCommand = false
    private var homeDetailsExpanded = false
    private var terminalWelcomePending = true
    private var followConsoleAfterCommand = false
    private var consoleFollowTail = false
    private var localOverwriteDialog: androidx.appcompat.app.AlertDialog? = null
    private var displayedLocalOverwrite: DeviceViewModel.LocalOverwriteRequest? = null
    private var localDeleteDialog: androidx.appcompat.app.AlertDialog? = null
    private var displayedLocalDelete: DeviceViewModel.LocalDeleteRequest? = null
    private var localScriptConfirmationDialog: androidx.appcompat.app.AlertDialog? = null
    private var displayedLocalScriptConfirmation: DeviceViewModel.LocalScriptConfirmationRequest? = null
    // Keep completed checkpoint evidence, but do not resurrect its strip after
    // an Activity cold launch (including force-stop and process recreation).
    private var hideRestoredTerminalResultOnColdLaunch: Boolean = false
    private var operationSessionId: String? = null

    private val actionUsbPermission: String by lazy { "$packageName.USB_PERMISSION" }
    private val folderName = "NekoFlash"
    private lateinit var workspacePath: File
    private lateinit var importFileLauncher: ActivityResultLauncher<Intent>
    private lateinit var sideloadZipLauncher: ActivityResultLauncher<Intent>
    // Selection is independent from execution: picking a ZIP never sends ADB writes.
    private var selectedSideloadSource: FirmwareSource.SafDocument? = null
    private lateinit var quickImageLauncher: ActivityResultLauncher<Intent>
    private lateinit var massImageLauncher: ActivityResultLauncher<Intent>
    private lateinit var massBatchImageLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var adbPushDocumentLauncher: ActivityResultLauncher<Array<String>>
    private var pendingMassPartition: String? = null
    private lateinit var miLoginLauncher: ActivityResultLauncher<Intent>
    private lateinit var diagnosticZipLauncher: ActivityResultLauncher<Intent>
    private var miAuth: MiAccountClient.AuthResult? = null
    private var miAuthExchangeJob: Job? = null
    private var miAuthExchangeState: MiAuthExchangeState = MiAuthExchangeState.IDLE

    // Управление вкладками вынесено в TabController (декомпозиция MainActivity).
    // by lazy — чтобы не обращаться к this в инициализаторе поля (leaking this).
    private val tabController by lazy { TabController(this) }
    // Совместимость: остальной код читает currentTab/selectedWindow как раньше.
    private val currentTab: String get() = tabController.commandContext
    private val selectedWindow: String get() = tabController.selectedWindow

    private var restoringWindowState = false
    private var overlayProtectionLogged = false
    private var redirectingToWelcome = false

    private data class PendingUsbConnect(
        val candidate: UsbDeviceInspector.Candidate,
        val automatic: Boolean
    )

    private val usbPermissionHandler = Handler(Looper.getMainLooper())
    private val usbPermissionTimeouts = mutableMapOf<Int, Runnable>()
    private val pendingUsbCandidates = mutableMapOf<Int, PendingUsbConnect>()

    private val modeSwitchHandler = Handler(Looper.getMainLooper())
    private val deviceOverviewHandler = Handler(Looper.getMainLooper())
    private val shortDeviceOverviewRefresh = Runnable {
        if (!isFinishing && !isDestroyed) updateDeviceOverview()
    }
    private val finalDeviceOverviewRefresh = Runnable {
        if (!isFinishing && !isDestroyed) updateDeviceOverview()
    }
    private var modeSwitchPreviousSignature: String? = null
    private var modeSwitchPreviousVendorId: Int? = null
    private var modeSwitchAttemptsRemaining = 0
    private var startupUsbDiscoveryDone = false
    private val startupUsbDiscoveryRunnable = Runnable { discoverAlreadyConnectedDevice() }
    private val modeSwitchRunnable = object : Runnable {
        override fun run() {
            if (modeSwitchAttemptsRemaining <= 0) return

            val candidate = UsbDeviceInspector.selectModeSwitchCandidate(
                usbManager.deviceList.values,
                modeSwitchPreviousSignature,
                modeSwitchPreviousVendorId
            )
            if (candidate != null) {
                modeSwitchAttemptsRemaining = 0
                // selectModeSwitchCandidate уже гарантировал другой логический профиль.
                viewModel.log(
                    "USB re-enumeration: found new mode ${candidate.mode.label} " +
                        "(interface=${candidate.interfaceIndex})"
                )
                requestUsbAccess(candidate, automatic = true)
                return
            }

            modeSwitchAttemptsRemaining -= 1
            if (modeSwitchAttemptsRemaining > 0) {
                modeSwitchHandler.postDelayed(this, MODE_SWITCH_SCAN_INTERVAL_MS)
            }
        }
    }

    private lateinit var massQueueUi: MassFlashQueueUi
    private var restoredMassQueueState: Bundle? = null
    private var massFlashPreviewDialog: androidx.appcompat.app.AlertDialog? = null

    private val commandHistory = mutableListOf<String>()
    private var historyIndex = -1

    private sealed class TerminalAction {
        data object LocalStatus : TerminalAction()
        data object OpenReportsFolder : TerminalAction()
        data class RawFastboot(val command: String) : TerminalAction()
        data class FastbootPlan(val steps: List<FastbootExecutionStep>, val sparseLimit: Long = 0) : TerminalAction()
        data class FastbootFlash(val partition: String, val file: File, val slot: String? = null) : TerminalAction()
        data class FastbootPartitionCommand(val wirePrefix: String, val partition: String, val slot: String? = null) : TerminalAction()
        data class FastbootDownloadAndRun(val file: File, val commandAfterDownload: String) : TerminalAction()
        data class FastbootLogicalInfo(val partition: String) : TerminalAction()
        data class FastbootFetch(val partition: String, val outputFile: File, val slot: String? = null) : TerminalAction()
        data class AdbService(val service: String) : TerminalAction()
        data class AdbShell(val command: String, val redirect: AdbProtocol.ShellRedirect? = null) : TerminalAction()
        data class AdbPush(val localFiles: List<File>, val remotePath: String) : TerminalAction()
        data class AdbPull(val remotePaths: List<String>, val localFile: File) : TerminalAction()
        data class AdbInstall(val packageFile: File, val options: List<String>) : TerminalAction()
        data class AdbInstallMultiple(val apkFiles: List<File>, val options: List<String>) : TerminalAction()
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                actionUsbPermission -> handleUsbPermissionResult(intent)
                UsbManager.ACTION_USB_DEVICE_DETACHED -> handleUsbDetached(intent)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.applySaved(this)
        applySavedLanguage()
        super.onCreate(savedInstanceState)
        selectedFastbootSection = savedInstanceState?.getInt("fastboot_section", 0) ?: 0
        pendingMassPartition = savedInstanceState?.getString("mass_picker_partition")
        restoredMassQueueState = savedInstanceState?.getBundle("mass_queue_ui")
        adbWifiDraft = AdbWifiDialog.Draft.fromBundle(savedInstanceState?.getBundle(STATE_ADB_WIFI_DRAFT))

        // Never trust exported Intent extras as an onboarding bypass. This
        // check also covers ACTION_USB_DEVICE_ATTACHED, activity recreation,
        // and a storage permission revoked after onboarding.
        if (!OnboardingGate.canEnterMain()) {
            redirectToWelcome(intent)
            return
        }
        // Keep navigation above the OS gesture/three-button bar. The existing
        // ConsoleDockController observes IME insets without consuming them.
        WindowCompat.setDecorFitsSystemWindows(window, true)
        setContentView(R.layout.activity_main)

        rvConsoleOutput = findViewById(R.id.rvConsoleOutput)
        val terminalTextSizeSp = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getFloat(PREF_TERMINAL_TEXT_SIZE_SP, TERMINAL_TEXT_SIZE_DEFAULT)
            .coerceIn(TERMINAL_TEXT_SIZE_MIN, TERMINAL_TEXT_SIZE_MAX)
        terminalWelcomePending = savedInstanceState == null
        consoleLogAdapter = ConsoleLogAdapter(terminalTextSizeSp, TerminalWelcomeMessage.build(application).single())
        rvConsoleOutput.apply {
            layoutManager = LinearLayoutManager(this@MainActivity).apply {
                stackFromEnd = false
            }
            adapter = consoleLogAdapter
            itemAnimator = null
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                    if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                        consoleFollowTail = false
                        followConsoleAfterCommand = false
                    } else if (newState == RecyclerView.SCROLL_STATE_IDLE &&
                        !recyclerView.canScrollVertically(1) && !hasSelectedConsoleText()
                    ) {
                        consoleFollowTail = true
                    }
                }
            })
            addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop && consoleFollowTail &&
                    ::consoleDockController.isInitialized && consoleDockController.isExpanded
                ) {
                    scrollConsoleToBottom()
                }
            }
        }
        etCommand = findViewById(R.id.etCommand)
        etCommand.configurePty(
            rawMode = { ::viewModel.isInitialized && viewModel.interactiveIdentity() != null },
            sink = { bytes -> viewModel.sendTerminalKeys(bytes) }
        )
        consoleDockController = ConsoleDockController(
            this,
            onExpanded = {
                val showWelcome = terminalWelcomePending && ::viewModel.isInitialized &&
                    viewModel.terminalSnapshot().size <= 2
                terminalWelcomePending = false
                flushConsoleRender(pinToBottom = !showWelcome, pinToTop = showWelcome)
            },
        ).also { it.initialize() }
        findViewById<View>(R.id.btnTerminalInfo).setOnClickListener { TerminalWelcomeMessage.showReference(this) }
        findViewById<View>(R.id.btnConsoleLogs).setOnClickListener { showLogsMenu() }
        findViewById<View>(R.id.btnTerminalZoomOut).setOnClickListener { changeTerminalTextSize(-1f) }
        findViewById<View>(R.id.btnTerminalZoomIn).setOnClickListener { changeTerminalTextSize(1f) }
        findViewById<View>(R.id.btnTerminalCopy).apply {
            contentDescription = getString(R.string.terminal_copy_description)
            tooltipText = getString(R.string.terminal_copy_description)
            setOnClickListener { copyTerminalOutput() }
            setOnLongClickListener {
                showSelectableTerminalTranscript()
                true
            }
        }
        updateTerminalTextSizeLabel()
        findViewById<View>(R.id.btnConsoleClose).setOnClickListener { consoleDockController.collapse() }
        findViewById<View>(R.id.btnTerminalStop).setOnClickListener {
            if (terminalShowsLocalCommand) viewModel.cancelLocalTerminalCommand()
            else requestOperationCancelFromUi()
        }
        findViewById<View>(R.id.terminalOperationStatus).setOnClickListener {
            if (!terminalShowsLocalCommand) openOperationCenter()
        }
        savedInstanceState?.getStringArrayList("rev26.terminal.history")?.let { commandHistory.addAll(it) }
        historyIndex = savedInstanceState?.getInt("rev26.terminal.historyIndex", commandHistory.size) ?: commandHistory.size
        tvStatus = findViewById(R.id.tvStatus)
        tvOtgStatus = findViewById(R.id.tvOtgStatus)
        cardOperationCenter = findViewById(R.id.cardOperationCenter)
        operationCenterDetails = findViewById(R.id.operationCenterDetails)
        operationCenterScroll = findViewById(R.id.operationCenterScroll)
        tvOperationCenterStatus = findViewById(R.id.tvOperationCenterStatus)
        tvOperationCenterLastEvent = findViewById(R.id.tvOperationCenterLastEvent)
        operationCenterProgressBar = findViewById(R.id.operationCenterProgressBar)
        tvOperationCenterProgress = findViewById(R.id.tvOperationCenterProgress)
        tvOperationCenterCurrentLabel = findViewById(R.id.tvOperationCenterCurrentLabel)
        tvOperationCenterHeadline = findViewById(R.id.tvOperationCenterHeadline)
        tvOperationCenterPercent = findViewById(R.id.tvOperationCenterPercent)
        tvOperationCenterStepSummary = findViewById(R.id.tvOperationCenterStepSummary)
        tvOperationStepQueue = findViewById(R.id.tvOperationStepQueue)
        btnOperationFullSteps = findViewById(R.id.btnOperationFullSteps)
        cardOperationStrip = findViewById(R.id.cardOperationStrip)
        tvOperationStripTitle = findViewById(R.id.tvOperationStripTitle)
        tvOperationStripMeta = findViewById(R.id.tvOperationStripMeta)
        tvOperationStripPercent = findViewById(R.id.tvOperationStripPercent)
        operationStripProgressBar = findViewById(R.id.operationStripProgressBar)
        btnOperationStripDismiss = findViewById(R.id.btnOperationStripDismiss)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        viewModel = DeviceSessionStore.attachUi(application)
        viewModelReady = true
        terminalControls = TerminalControls(this, viewModel, etCommand, commandHistory)
        viewModel.terminalSession.observe(this) { updateTerminalInputHint() }
        updateOtgStatus()
        operationSessionId = viewModel.currentDiagnosticSessionSummary().sessionId
        selectedSideloadSource = restoreSideloadSelection(savedInstanceState)
        // A non-null Bundle can also belong to a process Android has killed.
        // Only a screen recreated within the same execution session may keep
        // a live result visible; a disk-restored checkpoint stays in reports.
        hideRestoredTerminalResultOnColdLaunch =
            savedInstanceState?.getString(STATE_OPERATION_SESSION_ID) != operationSessionId
        operationStoredProgressHidden = savedInstanceState?.getBoolean(
            STATE_HIDE_STORED_OPERATION_PROGRESS,
            false
        ) ?: false
        operationHiddenProgressFingerprint = savedInstanceState?.getString(
            STATE_HIDDEN_OPERATION_PROGRESS_FINGERPRINT
        )
        operationCancelRequested = savedInstanceState?.getBoolean(
            STATE_OPERATION_CANCEL_REQUESTED,
            false
        ) ?: false
        operationStripDismissedSignature = savedInstanceState?.getString(
            STATE_OPERATION_STRIP_DISMISSED_SIGNATURE
        )
        if (!hideRestoredTerminalResultOnColdLaunch) {
            operationStripDeadlineSignature = savedInstanceState?.getString(STATE_OPERATION_STRIP_DEADLINE_SIGNATURE)
            operationStripDeadlineMs = savedInstanceState?.getLong(STATE_OPERATION_STRIP_DEADLINE_MS) ?: 0L
            operationCenterRestoredPosition = savedInstanceState?.getInt(STATE_OPERATION_CENTER_SCROLL) ?: 0
            operationStepsVisibleForCurrentRun = savedInstanceState?.getBoolean(STATE_OPERATION_STEPS_VISIBLE) ?: false
        }
        enableOverlayProtection()

        viewModel.logLines.observe(this) { lines ->
            updateOperationCenter(lines)
        }

        viewModel.terminalLines.observe(this) {
            renderLog(it)
            updateTerminalInputHint()
        }
        viewModel.workspaceImport.state.observe(this) { renderWorkspaceImport(it) }

        viewModel.connectionState.observe(this) { state ->
            if (DeviceConnectionService.keepsConnection(state)) DeviceConnectionService.start(this, viewModel)
            if (state != DeviceViewModel.ConnectionState.ADB) adbDeviceFilesDialog?.dismiss()
            refreshConnectionStatusLabel()
            updateOtgStatus()
            updateSideloadSelectionUi()
            updateDeviceOverview()
            if (selectedWindow == "unlock") buildUnlockPage()
        }

        viewModel.connectionInfo.observe(this) { updateDeviceOverview() }
        viewModel.adbAndroidRelease.observe(this) { updateDeviceOverview() }
        viewModel.fastbootDiagnostics.observe(this) {
            // Диагностика приходит после connectionState — переобновим точный режим.
            refreshConnectionStatusLabel()
            updateDeviceOverview()
            if (selectedWindow == "unlock") buildUnlockPage()
        }
        viewModel.fastbootPartitionInventory.observe(this) {
            updateDeviceOverview()
        }
        viewModel.adbPeerMode.observe(this) {
            // ADB transport один, но peer mode различается: system/recovery/sideload.
            refreshConnectionStatusLabel()
            updateSideloadSelectionUi()
            updateDeviceOverview()
        }
        viewModel.transportSessionId.observe(this) {
            updateDeviceOverview()
            if (selectedWindow == "unlock") buildUnlockPage()
        }
        viewModel.miUnlockRejection.observe(this) {
            if (selectedWindow == "unlock") buildUnlockPage()
        }

        viewModel.operationActive.observe(this) { active ->
            val rawProgress = viewModel.operationProgress.value
            if (active) {
                hideRestoredTerminalResultOnColdLaunch = false
                // Do not leak a completed queue's step list or result into a
                // later unrelated operation. Heavy operations publish a fresh
                // unfinished OperationProgress before operationActive=true;
                // lightweight diagnostics/commands intentionally do not.
                operationStepsVisibleForCurrentRun = false
                operationRunObservedActive = true
                val rawFingerprint = operationProgressFingerprint(rawProgress)
                val knownHiddenProgress = operationStoredProgressHidden &&
                    rawFingerprint != null && rawFingerprint == operationHiddenProgressFingerprint
                operationRunTracksProgress = rawProgress?.finished == false && !knownHiddenProgress
                operationStoredProgressHidden = !operationRunTracksProgress
                operationHiddenProgressFingerprint = if (operationStoredProgressHidden) {
                    rawFingerprint
                } else {
                    null
                }
                // Preserve a cancellation request across Activity recreation.
                // A genuinely new run reaches this branch only after the prior
                // inactive transition has reset operationCancelRequested.
                operationStripDismissedSignature = null
                cancelScheduledOperationStripHide()
                // Operations never force Console over the active task screen.
                // If it was left open, return it to the persistent compact dock;
                // the user can still reopen it explicitly while work is running.
                // Commands never close the terminal; its visibility belongs to the user.
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                // Авто-снижение яркости на время записи: экономит энергию
                // и снижает нагрев/троттлинг при долгой прошивке.
                if (!viewModel.isTerminalOperation) applyReducedBrightness()
            } else {
                if (operationRunObservedActive && !operationRunTracksProgress) {
                    // A lightweight operation has no result object of its own.
                    // Keep the previous heavy-operation result hidden instead
                    // of resurrecting stale 100%/FAILED state after completion.
                    operationStoredProgressHidden = true
                    operationCancelRequested = false
                }
                operationRunObservedActive = false
                if (rawProgress?.finished == true || operationStoredProgressHidden) {
                    operationRunTracksProgress = false
                    operationCancelRequested = false
                }
                autoShowGuiOperation = false
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                restoreBrightness()
            }
            updateDeviceOverview()
            updateSideloadSelectionUi()
            renderOperationProgressUi(rawProgress)
        }

        viewModel.localTerminalRunning.observe(this) { renderTerminalOperationStatus() }
        viewModel.localTerminalCopyProgress.observe(this) { renderTerminalOperationStatus() }
        viewModel.localTerminalOverwrite.observe(this, ::renderLocalOverwrite)
        viewModel.localTerminalDelete.observe(this, ::renderLocalDelete)
        viewModel.localScriptConfirmation.observe(this, ::renderLocalScriptConfirmation)
        viewModel.operationSteps.observe(this) { steps -> renderOperationSteps(steps) }
        viewModel.operationProgress.observe(this) { progress ->
            val operationIsActive = viewModel.operationActive.value == true
            if (operationIsActive && operationRunTracksProgress) {
                operationStoredProgressHidden = false
                operationHiddenProgressFingerprint = null
            } else if (operationIsActive && operationStoredProgressHidden && !operationRunTracksProgress) {
                // A lightweight run can mutate an older progress object while
                // cancellation is being requested. Remember that exact stale
                // snapshot so the next lightweight run cannot revive it.
                operationHiddenProgressFingerprint = operationProgressFingerprint(progress)
            }
            if (!operationIsActive && progress?.finished == true && !operationStoredProgressHidden) {
                operationRunTracksProgress = false
                operationHiddenProgressFingerprint = null
                operationCancelRequested = false
            }
            renderOperationProgressUi(progress)
        }

        registerUsbReceiver()
        registerImportLauncher()
        registerDirectSideloadLauncher()
        registerQuickImageLauncher()
        registerMassImageLauncher()
        registerMiLoginLauncher()
        diagnosticZipLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                result.data?.data?.let(::exportDiagnosticArchive)
            }
        }
        registerMassBatchImageLauncher()
        registerAdbPushDocumentLauncher()
        homeDetailsExpanded = savedInstanceState?.getBoolean(STATE_HOME_DETAILS_EXPANDED) == true
        setupButtons()
        setupFastbootWorkflowUi()
        initializeOperationCenterDialog()
        if (!hideRestoredTerminalResultOnColdLaunch && savedInstanceState?.getBoolean(STATE_OPERATION_CENTER_OPEN) == true) {
            cardOperationStrip.post { openOperationCenter() }
        }
        buildSettingsPage()
        restoreWindowState(savedInstanceState)
        updateDeviceOverview()
        checkPermissions()
        // The session keeps its transcript across configuration changes.
        if (savedInstanceState == null) {
            logBatteryOptimizationState()
            viewModel.log(getString(R.string.log_init_v20, BuildConfig.VERSION_NAME))
        }
        val scanAfterWelcome = intent.getBooleanExtra(
            WelcomeActivity.EXTRA_STARTUP_SCAN_AFTER_WELCOME,
            false
        )
        val attachHandled = handleAutoUsbIntent(intent)
        if (!attachHandled) {
            if (scanAfterWelcome) {
                intent.removeExtra(WelcomeActivity.EXTRA_STARTUP_SCAN_AFTER_WELCOME)
                viewModel.log("USB attach continued after the required welcome gate; running a safe startup scan.")
            }
            scheduleStartupUsbDiscovery()
        }
    }

    private fun redirectToWelcome(sourceIntent: Intent?) {
        if (redirectingToWelcome || isFinishing || isDestroyed) return
        redirectingToWelcome = true
        val launchedFromUsbAttach = sourceIntent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED
        startActivity(Intent(this, WelcomeActivity::class.java).apply {
            putExtra(WelcomeActivity.EXTRA_PENDING_USB_ATTACH, launchedFromUsbAttach)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (!OnboardingGate.canEnterMain()) {
            redirectToWelcome(intent)
            return
        }
        val scanAfterWelcome = intent.getBooleanExtra(
            WelcomeActivity.EXTRA_STARTUP_SCAN_AFTER_WELCOME,
            false
        )
        val attachHandled = handleAutoUsbIntent(intent)
        if (!attachHandled && scanAfterWelcome) {
            intent.removeExtra(WelcomeActivity.EXTRA_STARTUP_SCAN_AFTER_WELCOME)
            viewModel.log("USB attach continued after the required welcome gate; running a safe startup scan.")
            scheduleStartupUsbDiscovery()
        }
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        if (::consoleDockController.isInitialized) {
            // CoordinatorLayout restores the Material behavior after onStart,
            // without invoking its state callback. Reconcile only after that
            // restore, when ViewModel and transcript observers are ready.
            consoleDockController.restoreState(savedInstanceState)
        }
        if (viewModelReady && savedInstanceState?.getBoolean(STATE_ADB_WIFI_OPEN) == true) {
            openAdbWifiDialog(restoring = true)
        } else if (viewModelReady && savedInstanceState?.getBoolean(STATE_ADB_FILES_OPEN) == true &&
            viewModel.pendingAdbPushLocation == null) {
            viewModel.lastAdbFilesLocation?.takeIf { isAdbFilesProtocolCurrent(it.protocol) }?.let {
                val position = savedInstanceState.getBundle(STATE_ADB_FILES_POSITION)?.takeIf { state ->
                    state.getString("session")?.let { id -> id == viewModel.currentTransportSessionId() } == true
                }
                openAdbDeviceFiles(it.protocol, it.directory, position)
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("fastboot_section", selectedFastbootSection)
        outState.putString("mass_picker_partition", pendingMassPartition)
        if (::massQueueUi.isInitialized) outState.putBundle("mass_queue_ui", massQueueUi.saveFormState())
        outState.putBundle(STATE_ADB_WIFI_DRAFT, adbWifiDraft.toBundle())
        outState.putBoolean(STATE_ADB_FILES_OPEN, adbDeviceFilesDialog?.isShowing == true)
        adbDeviceFilesDialog?.takeIf { it.isShowing }?.let { files ->
            outState.putBundle(STATE_ADB_FILES_POSITION, files.savePosition().apply {
                putString("session", viewModel.currentTransportSessionId())
            })
        }
        outState.putBoolean(STATE_ADB_WIFI_OPEN, adbWifiDialog?.isShowing == true)
        selectedSideloadSource?.let { source ->
            outState.putString(STATE_SIDELOAD_URI, source.uri.toString())
            outState.putString(STATE_SIDELOAD_NAME, source.displayName)
            source.sizeHint?.let { outState.putLong(STATE_SIDELOAD_SIZE, it) }
        }
        outState.putBoolean(STATE_HOME_DETAILS_EXPANDED, homeDetailsExpanded)
        outState.putString(STATE_SELECTED_WINDOW, selectedWindow)
        outState.putString(STATE_OPERATION_SESSION_ID, operationSessionId)
        outState.putBoolean(STATE_HIDE_STORED_OPERATION_PROGRESS, operationStoredProgressHidden)
        outState.putString(STATE_HIDDEN_OPERATION_PROGRESS_FINGERPRINT, operationHiddenProgressFingerprint)
        outState.putBoolean(STATE_OPERATION_CANCEL_REQUESTED, operationCancelRequested)
        outState.putString(STATE_OPERATION_STRIP_DISMISSED_SIGNATURE, operationStripDismissedSignature)
        outState.putString(STATE_OPERATION_STRIP_DEADLINE_SIGNATURE, operationStripDeadlineSignature)
        outState.putLong(STATE_OPERATION_STRIP_DEADLINE_MS, operationStripDeadlineMs)
        val centerPosition = pausedOperationCenterPosition ?: visibleOperationCenterPosition()
        outState.putBoolean(STATE_OPERATION_CENTER_OPEN, centerPosition != null)
        outState.putBoolean(STATE_OPERATION_STEPS_VISIBLE, operationStepsVisibleForCurrentRun)
        if (centerPosition != null) outState.putInt(STATE_OPERATION_CENTER_SCROLL, centerPosition)
        if (::consoleDockController.isInitialized) consoleDockController.saveState(outState)
        outState.putStringArrayList("rev26.terminal.history", ArrayList(commandHistory))
        outState.putInt("rev26.terminal.historyIndex", historyIndex)
        super.onSaveInstanceState(outState)
    }

    private fun setupButtons() {
        findViewById<Button>(R.id.btnScan).setOnClickListener { updateOtgStatus(); scanForDevices() }
        findViewById<View>(R.id.usbPanel).setOnClickListener { showUsbPanel() }
        findViewById<View>(R.id.btnHeaderWifi).setOnClickListener { openAdbWifiDialog() }
        findViewById<View>(R.id.btnTerminalOpen).setOnClickListener {
            openConsole(requestCommandFocus = true)
        }
        // Импорт файла из угла блока прошивки (в контексте Fastboot).
        findViewById<View>(R.id.btnBlockImportFastboot).setOnClickListener { startImportFilePicker() }
        // Режим перезагрузки в блоке прошивки — то же меню, что было на главной.
        findViewById<View>(R.id.btnFlashRebootMode).setOnClickListener { showRebootMenu() }
        findViewById<Button>(R.id.btnHomeRefreshData).setOnClickListener { refreshDeviceDataFromUi() }
        findViewById<View>(R.id.cardHomeDeviceInfo).setOnClickListener {
            homeDetailsExpanded = !homeDetailsExpanded
            updateDeviceOverview()
        }
        findViewById<View>(R.id.btnOperationCenterMinimize).setOnClickListener { operationCenterDialog?.dismiss() }
        btnOperationFullSteps.setOnClickListener {
            val rows = viewModel.operationSteps.value.orEmpty().map(::formatOperationStep)
            if (rows.isNotEmpty()) {
                operationStepsDialog = ConnectionUi(this).dialog()
                    .setItems(rows.toTypedArray(), null)
                    .showPanel(getString(R.string.layout_operation_all_steps), R.drawable.ic_panel_list)
            }
        }
        findViewById<Button>(R.id.btnOperationCenterConsole).setOnClickListener {
            operationCenterDialog?.dismiss()
            openConsole(requestCommandFocus = false)
        }
        findViewById<View>(R.id.btnReportsMenu).setOnClickListener {
            operationCenterDialog?.dismiss()
            showReportsMenu()
        }
        findViewById<Button>(R.id.btnOperationCenterCancel).setOnClickListener { requestOperationCancelFromUi() }
        cardOperationStrip.setOnClickListener { openOperationCenter() }
        btnOperationStripDismiss.setOnClickListener {
            operationProgressSignature(viewModel.operationProgress.value)?.let { signature ->
                operationStripDismissedSignature = signature
            }
            cancelScheduledOperationStripHide()
            cardOperationStrip.visibility = View.GONE
        }

        findViewById<View>(R.id.btnFlashRecovery).setOnClickListener {
            startDirectFlash("recovery")
        }
        findViewById<View>(R.id.btnFlashBoot).setOnClickListener {
            startDirectFlash("boot")
        }
        findViewById<View>(R.id.btnFlashInitBoot).setOnClickListener {
            startDirectFlash("init_boot")
        }
        findViewById<View>(R.id.btnFlashVendorBoot).setOnClickListener {
            startDirectFlash("vendor_boot")
        }
        findViewById<View>(R.id.btnFlashDtbo).setOnClickListener {
            startDirectFlash("dtbo")
        }
        findViewById<View>(R.id.btnFlashVbmeta).setOnClickListener {
            startDirectFlash("vbmeta")
        }
        findViewById<View>(R.id.btnFlashManual).setOnClickListener {
            showManualQuickFlashTargetDialog()
        }

        // Selection and execution are separate: the picker is NEVER a flash trigger.
        findViewById<Button>(R.id.btnAdbSideload).setOnClickListener {
            // Direct SAF selection; no all-files workspace permission or copy.
            startDirectSideloadFilePicker()
        }
        findViewById<Button>(R.id.btnStartAdbSideload).setOnClickListener {
            startSelectedSideloadWithConfirmation()
        }
        findViewById<Button>(R.id.btnClearSideloadSelection).setOnClickListener {
            clearSideloadSelection()
        }
        updateSideloadSelectionUi()
        // Wireless ADB and remote files are Home shortcuts; workspace Import is in Settings.

        findViewById<Button>(R.id.btnCancel).setOnClickListener {
            requestOperationCancelFromUi()
        }

        findViewById<Button>(R.id.btnHistoryUp).setOnClickListener {
            if (viewModel.interactiveIdentity() != null) {
                viewModel.sendTerminalKeys("\u001B[A".toByteArray())
            } else navigateHistory(-1)
        }
        findViewById<Button>(R.id.btnHistoryDown).setOnClickListener {
            if (viewModel.interactiveIdentity() != null) {
                viewModel.sendTerminalKeys("\u001B[B".toByteArray())
            } else navigateHistory(1)
        }

        findViewById<Button>(R.id.btnSend).setOnClickListener {
            if (viewModel.interactiveIdentity() != null) {
                viewModel.sendTerminalKeys(byteArrayOf('\n'.code.toByte()))
            } else {
                handleCommandInput()
            }
        }
        etCommand.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND || actionId == EditorInfo.IME_ACTION_DONE) {
                if (viewModel.interactiveIdentity() != null) {
                    viewModel.sendTerminalKeys(byteArrayOf('\n'.code.toByte()))
                } else {
                    handleCommandInput()
                }
                true
            } else {
                false
            }
        }

        findViewById<Button>(R.id.tabHome).setOnClickListener { switchTab("home") }

        // Кнопка «Назад»: если мы не на главном экране — возвращаемся на него,
        // а не закрываем приложение. На главном — стандартный выход.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val current = tabController.selectedWindow
                viewModel.log("← Back pressed (current tab: $current)")
                when {
                    // Console owns IME and sheet-state navigation before pages.
                    consoleDockController.handleBack() -> Unit
                    // Не на главной — возвращаемся на главный экран.
                    current != "home" -> switchTab("home")
                    // На главной — сворачиваем в фон (не убивая процесс).
                    else -> moveTaskToBack(true)
                }
            }
        })
        findViewById<Button>(R.id.tabFastboot).setOnClickListener { switchTab("fastboot") }
        findViewById<Button>(R.id.tabAdb).setOnClickListener { switchTab("adb") }
        findViewById<Button>(R.id.tabSettings).setOnClickListener { switchTab("settings") }
        findViewById<Button>(R.id.tabUnlock).setOnClickListener {
            switchTab("unlock")
            buildUnlockPage()
        }
    }

    // ─── USB ─────────────────────────────────────────────────────────────────

    private fun registerUsbReceiver() {
        val filter = IntentFilter(actionUsbPermission).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun handleUsbPermissionResult(intent: Intent) {
        synchronized(this@MainActivity) {
            val device = intent.parcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)

            device?.let { cancelUsbPermissionTimeout(it.deviceId) }

            if (!intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                device?.let { takePendingUsbConnect(it) }
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: USB access denied by user")
                return
            }
            if (device == null) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_usb_missing_from_system))
                return
            }

            viewModel.log(getString(R.string.rev11_usb_access_granted))
            val pending = takePendingUsbConnect(device)
            analyzeAndConnectDevice(device, pending)
        }
    }

    private fun handleUsbDetached(intent: Intent) {
        val device = intent.parcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        if (device == null) {
            viewModel.log(getString(R.string.rev11_usb_disconnected_unknown))
            updateOtgStatus()
            return
        }

        pendingUsbCandidates.remove(device.deviceId)
        val isCurrent = viewModel.isCurrentUsbDevice(device)
        val wasFastboot = isCurrent && viewModel.currentUsbMode() == UsbDeviceInspector.Mode.FASTBOOT
        if (isCurrent) {
            val previousSignature = viewModel.currentUsbLogicalSignature()
                ?: UsbDeviceInspector.selectPrimaryCandidate(device, allowGenericFastboot = true)?.logicalSignature
            val previousVendorId = viewModel.currentUsbVendorId() ?: device.vendorId
            if (wasFastboot) {
                viewModel.log(
                    DiagnosticLogPolicy.Level.INFO,
                    "ℹ️ Fastboot detach confirmed: current USB generation is closed fail-closed. " +
                        "Reconnect the device before the next command."
                )
            } else {
                viewModel.log(getString(R.string.rev11_usb_disconnected, device.productName ?: device.deviceName))
            }
            viewModel.disconnectCurrent()
            startModeSwitchWatch(previousSignature, previousVendorId)
        } else {
            viewModel.logFileOnly(
                "USB detach ignored for unrelated device: ${device.deviceName} " +
                    "VID=${device.vendorId} PID=${device.productId}"
            )
        }
        updateOtgStatus()
    }

    private fun handleAutoUsbIntent(intent: Intent?): Boolean {
        if (intent?.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return false
        if (intent.getBooleanExtra(EXTRA_USB_INTENT_CONSUMED, false)) {
            // Activity могла быть пересоздана с тем же Intent. Сам Intent повторно
            // не обрабатываем, но возвращаем false, чтобы onCreate выполнил
            // одноразовое перечисление уже подключённых USB-устройств.
            return false
        }

        val device = intent.parcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        intent.putExtra(EXTRA_USB_INTENT_CONSUMED, true)

        if (device == null) {
            viewModel.log("⚠️ " + getString(R.string.rev11_usb_attach_missing))
            return true
        }

        cancelStartupUsbDiscovery()
        stopModeSwitchWatch()
        val candidate = UsbDeviceInspector.selectPrimaryCandidate(device, allowGenericFastboot = true)
        if (candidate == null) {
            viewModel.log("⚠️ " + getString(R.string.rev11_usb_unsupported_interface))
            viewModel.logFileOnly(UsbDeviceInspector.summarizeDevice(device))
            return true
        }
        requestUsbAccess(candidate, automatic = true)
        updateOtgStatus()
        return true
    }

    private fun requestUsbAccess(
        candidate: UsbDeviceInspector.Candidate,
        automatic: Boolean
    ) {
        val device = candidate.device
        pendingUsbCandidates[device.deviceId] = PendingUsbConnect(candidate, automatic)
        viewModel.log(
            "Requesting device access: ${device.productName ?: "Unknown"} " +
                "(VID=${device.vendorId}, PID=${device.productId}, mode=${candidate.mode.label}, " +
                "interface=${candidate.interfaceIndex}, match=${candidate.matchKind.label})"
        )

        if (usbManager.hasPermission(device)) {
            viewModel.log(getString(R.string.rev11_usb_already_authorized))
            pendingUsbCandidates.remove(device.deviceId)
            connectCandidate(candidate, automatic)
            return
        }

        val permissionIntent = Intent(actionUsbPermission).setPackage(packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(this, device.deviceId, permissionIntent, flags)
        scheduleUsbPermissionTimeout(device)
        usbManager.requestPermission(device, pi)
    }

    private fun analyzeAndConnectDevice(
        device: UsbDevice,
        pending: PendingUsbConnect? = null
    ) {
        val candidate = pending?.candidate
            ?.let { UsbDeviceInspector.rebindCandidate(device, it) }
            ?: UsbDeviceInspector.selectPrimaryCandidate(device, allowGenericFastboot = true)

        if (candidate == null) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: Device was not recognized as ADB/Fastboot")
            viewModel.logFileOnly(UsbDeviceInspector.summarizeDevice(device))
            return
        }
        connectCandidate(candidate, pending?.automatic ?: true)
    }

    private fun connectCandidate(
        candidate: UsbDeviceInspector.Candidate,
        automatic: Boolean
    ) {
        when (candidate.mode) {
            UsbDeviceInspector.Mode.ADB -> viewModel.log("Mode: ADB")
            UsbDeviceInspector.Mode.FASTBOOT -> viewModel.log("Mode: FASTBOOT")
        }
        if (candidate.matchKind != UsbDeviceInspector.MatchKind.CANONICAL) {
            viewModel.log(
                "ℹ️ Using ${candidate.matchKind.label} USB interface: " +
                    "class=${candidate.interfaceClass}, subclass=${candidate.interfaceSubclass}, " +
                    "protocol=${candidate.interfaceProtocol}, interface=${candidate.interfaceIndex}"
            )
        }
        viewModel.connectDevice(usbManager, candidate, automatic = automatic)
    }

    private fun scheduleUsbPermissionTimeout(device: UsbDevice) {
        cancelUsbPermissionTimeout(device.deviceId)
        val timeout = Runnable {
            usbPermissionTimeouts.remove(device.deviceId)
            pendingUsbCandidates.remove(device.deviceId)
            if (!usbManager.hasPermission(device)) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: no response to the USB permission request within 30 seconds. Reconnect the OTG cable and tap Search again.")
            }
        }
        usbPermissionTimeouts[device.deviceId] = timeout
        usbPermissionHandler.postDelayed(timeout, USB_PERMISSION_TIMEOUT_MS)
    }

    private fun cancelUsbPermissionTimeout(deviceId: Int) {
        val timeout = usbPermissionTimeouts.remove(deviceId) ?: return
        usbPermissionHandler.removeCallbacks(timeout)
    }

    private fun takePendingUsbConnect(device: UsbDevice): PendingUsbConnect? {
        pendingUsbCandidates.remove(device.deviceId)?.let { return it }
        val matchingEntry = pendingUsbCandidates.entries.firstOrNull {
            it.value.candidate.device.deviceName == device.deviceName
        } ?: return null
        pendingUsbCandidates.remove(matchingEntry.key)
        return matchingEntry.value
    }

    private fun scheduleStartupUsbDiscovery() {
        if (startupUsbDiscoveryDone) return
        startupUsbDiscoveryDone = true
        modeSwitchHandler.postDelayed(startupUsbDiscoveryRunnable, STARTUP_USB_SCAN_DELAY_MS)
    }

    private fun cancelStartupUsbDiscovery() {
        modeSwitchHandler.removeCallbacks(startupUsbDiscoveryRunnable)
    }

    private fun discoverAlreadyConnectedDevice() {
        val state = viewModel.connectionState.value ?: DeviceViewModel.ConnectionState.NONE
        if (state !in setOf(DeviceViewModel.ConnectionState.NONE, DeviceViewModel.ConnectionState.ERROR)) return

        val candidates = UsbDeviceInspector.findAutoConnectCandidates(usbManager.deviceList.values)
        val candidate = candidates.singleOrNull() ?: return
        viewModel.log(
            "USB startup-scan: found ${candidate.mode.label} device " +
                "(interface=${candidate.interfaceIndex})"
        )
        requestUsbAccess(candidate, automatic = true)
    }

    private fun startModeSwitchWatch(previousLogicalSignature: String?, previousVendorId: Int?) {
        cancelStartupUsbDiscovery()
        stopModeSwitchWatch()
        modeSwitchPreviousSignature = previousLogicalSignature
        modeSwitchPreviousVendorId = previousVendorId
        modeSwitchAttemptsRemaining = MODE_SWITCH_SCAN_ATTEMPTS
        modeSwitchHandler.postDelayed(modeSwitchRunnable, MODE_SWITCH_SCAN_INTERVAL_MS)
    }

    private fun stopModeSwitchWatch() {
        modeSwitchAttemptsRemaining = 0
        modeSwitchPreviousSignature = null
        modeSwitchPreviousVendorId = null
        modeSwitchHandler.removeCallbacks(modeSwitchRunnable)
    }

    private fun usbScanEvidence(
        devices: List<UsbDevice>,
        candidates: List<UsbDeviceInspector.Candidate>
    ): UsbScanDiagnostics.Evidence {
        val adbCandidates = candidates.filter { it.mode == UsbDeviceInspector.Mode.ADB }
        val permittedAdb = adbCandidates.map { it.device }.distinctBy { it.deviceId }
            .count { device -> runCatching { usbManager.hasPermission(device) }.getOrDefault(false) }
        return UsbScanDiagnostics.Evidence(
            hostFeatureAvailable = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST),
            deviceCount = devices.size,
            adbCandidateCount = adbCandidates.size,
            fastbootCandidateCount = candidates.count { it.mode == UsbDeviceInspector.Mode.FASTBOOT },
            permittedAdbDeviceCount = permittedAdb
        )
    }

    private fun scanForDevices() {
        cancelStartupUsbDiscovery()
        stopModeSwitchWatch()
        val devices = try {
            usbManager.deviceList.values.toList()
        } catch (error: SecurityException) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "USB enumeration denied by Android: ${error.message}")
            return
        }
        val candidates = UsbDeviceInspector.findAllCandidates(
            devices,
            includeGenericFastboot = true
        )
        viewModel.log(UsbScanDiagnostics.explain(usbScanEvidence(devices, candidates)))
        when {
            candidates.isEmpty() -> {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: no compatible ADB/Fastboot USB devices found")
                logUsbInventoryForTroubleshooting(devices)
            }
            candidates.size == 1 -> {
                val candidate = candidates.first()
                viewModel.log("Found device: ${candidate.displayTitle()} | ${candidate.displaySubtitle()}")
                connectManualCandidate(candidate)
            }
            else -> showUsbDeviceChooser(candidates)
        }
    }

    private fun showUsbDeviceChooser(candidates: List<UsbDeviceInspector.Candidate>) {
        val items = candidates.mapIndexed { index, candidate ->
            candidate.displayTitle(index + 1) + "\n" + candidate.displaySubtitle()
        }.toTypedArray()
        ConnectionUi(this).dialog()
            .setItems(items) { _, which ->
                val selected = candidates[which]
                viewModel.log("Selected: ${selected.displayTitle()} | ${selected.displaySubtitle()}")
                connectManualCandidate(selected)
            }
            .showPanel(getString(R.string.dialog_usb_choose_title), R.drawable.ic_connection_usb)
    }

    private fun connectManualCandidate(candidate: UsbDeviceInspector.Candidate) {
        stopModeSwitchWatch()
        if (candidate.matchKind != UsbDeviceInspector.MatchKind.GENERIC_FASTBOOT) {
            requestUsbAccess(candidate, automatic = false)
            return
        }

        ConnectionUi(this).dialog()
            .setMessage(
                getString(
                    R.string.usb_generic_fastboot_message,
                    candidate.displaySubtitle()
                )
            )
            .setPositiveButton(getString(R.string.continue_upper)) { _, _ ->
                viewModel.log("⚠️ Generic Fastboot candidate was selected manually by the user")
                requestUsbAccess(candidate, automatic = false)
            }
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .showPanel(getString(R.string.usb_generic_fastboot_title), R.drawable.ic_connection_usb)
    }

    private fun logUsbInventoryForTroubleshooting(devices: Collection<UsbDevice>) {
        if (devices.isEmpty()) {
            viewModel.log("USB inventory: Android does not see any USB devices. Check OTG and the data cable.")
            return
        }
        devices.forEach { device ->
            viewModel.log("USB found, but not ADB/Fastboot: ${device.productName ?: device.deviceName} VID=${device.vendorId} PID=${device.productId} interfaces=${device.interfaceCount}")
            viewModel.logFileOnly(UsbDeviceInspector.summarizeDevice(device))
        }
    }

    // ─── КОМАНДЫ ─────────────────────────────────────────────────────────────

    private fun handleCommandInput() = viewModel.withTerminalCommand { handleTerminalCommandInput() }

    private fun handleTerminalCommandInput() {
        val raw = etCommand.text.toString().trim()
        if (raw.isEmpty()) return
        if ('\n' in raw || '\r' in raw) {
            terminalControls.review(raw)
            return
        }
        if (raw.equals("adb", true) || raw.equals("fastboot", true)) {
            viewModel.appendLocalTerminalOutput(getString(R.string.terminal_bare, raw))
            return
        }
        followConsoleAfterCommand = true
        consoleFollowTail = true
        // Terminal commands never inherit a pending GUI Operation Center
        // request (for example after a rejected GUI action with no USB).
        autoShowGuiOperation = false
        etCommand.text?.clear()
        addToHistory(raw)

        val rawLower = raw.lowercase(Locale.US)
        if (isOpenReportsCommand(rawLower)) {
            viewModel.log("> $raw")
            openReportsFolder()
            return
        }

        when (val route = TerminalCommandRoutingPolicy.resolve(
            raw = raw,
            currentContext = currentTab,
            interactiveAdbShellActive = viewModel.isInteractiveAdbShellActive(),
        )) {
            is TerminalCommandRoutingPolicy.Route.Local -> runLocalTerminal(raw, route.command)
            is TerminalCommandRoutingPolicy.Route.Adb -> handleAdbTerminalCommand(route.command)
            is TerminalCommandRoutingPolicy.Route.Fastboot -> handleFastbootTerminalCommand(route.command)
            is TerminalCommandRoutingPolicy.Route.FastbootShell -> runLocalTerminal(raw, route.command)
            is TerminalCommandRoutingPolicy.Route.InteractiveAdb ->
                handleInteractiveAdbShellInput(raw, route.type, route.command)
        }
    }

    private fun handleInteractiveAdbShellInput(raw: String, type: String, cmd: String) {
        val cleanRaw = raw.trim()
        val cleanCmd = cmd.trim()
        val lowerRaw = cleanRaw.lowercase(Locale.US)
        val lowerCmd = cleanCmd.lowercase(Locale.US)

        val stopRequested = lowerRaw == ":close" ||
            lowerRaw == ":exit" ||
            lowerRaw == "adb shell-stop" ||
            lowerRaw == "adb shell-exit" ||
            (type == "adb" && (lowerCmd == "shell-stop" || lowerCmd == "shell-exit"))

        if (stopRequested) {
            viewModel.log("> $cleanRaw")
            viewModel.stopInteractiveAdbShell()
            return
        }

        val interruptRequested = lowerRaw == ":ctrl-c" ||
            lowerRaw == ":sigint" ||
            lowerRaw == ":interrupt" ||
            lowerRaw == "adb shell-ctrl-c" ||
            lowerRaw == "adb shell-interrupt" ||
            (type == "adb" && (lowerCmd == "shell-ctrl-c" || lowerCmd == "shell-interrupt"))

        if (interruptRequested) {
            viewModel.log("> $cleanRaw")
            viewModel.interruptInteractiveAdbShell()
            return
        }

        val eofRequested = lowerRaw == ":ctrl-d" ||
            lowerRaw == ":eof" ||
            lowerRaw == "adb shell-ctrl-d" ||
            lowerRaw == "adb shell-eof" ||
            (type == "adb" && (lowerCmd == "shell-ctrl-d" || lowerCmd == "shell-eof"))

        if (eofRequested) {
            viewModel.log("> $cleanRaw")
            viewModel.sendInteractiveAdbShellEof()
            return
        }

        val shellLine = when {
            type == "adb" && lowerCmd == "shell" -> ""
            type == "adb" && lowerCmd.startsWith("shell ") -> cleanCmd.substringAfterWord("shell").trimStart()
            type == "adb" -> cleanCmd
            else -> cleanRaw
        }

        if (shellLine.isBlank()) {
            viewModel.log("ℹ️ Interactive adb shell is already open. Enter a command or adb shell-stop to exit.")
            return
        }

        viewModel.sendInteractiveAdbShellInput(shellLine)
    }

    private fun runLocalTerminal(raw: String, command: String) {
        if (command == "clear") {
            viewModel.clearTerminal()
            return
        }
        val quickOutput = viewModel.localShell.quickOutput(
            command,
            resources.getStringArray(R.array.local_terminal_help).asList(),
        )
        if (quickOutput != null) {
            viewModel.logLocalTerminal("${viewModel.localShell.prompt()} $raw")
            if (quickOutput.clearTerminal) viewModel.clearTerminal()
            quickOutput.lines.forEach(viewModel::appendLocalTerminalOutput)
            return
        }

        val workspace = if (viewModel.localShell.requiresWorkspace(command)) viewModel.localTerminalHome else null
        submitLocalTerminal(raw, command, workspace)
    }

    private fun submitLocalTerminal(raw: String, command: String, workspace: File?) {
        val invokesShell = Regex("(?:^|&&|\\|)\\s*(?:local\\s+)?(?:sh|bash)\\s+").containsMatchIn(command)
        val admission = viewModel.withTerminalCommand {
            if (invokesShell && viewModel.fastbootProtocol?.isConnected == true) {
                viewModel.submitLocalTerminalScriptCommand(raw, command, workspace)
            } else {
                viewModel.submitLocalTerminalCommand(raw, command, workspace)
            }
        }
        when (admission) {
            DeviceViewModel.LocalTerminalAdmission.STARTED -> Unit
            DeviceViewModel.LocalTerminalAdmission.LOCAL_BUSY -> viewModel.logLocalTerminal(
                getString(R.string.local_terminal_wait_local, getString(R.string.terminal_stop_button))
            )
            DeviceViewModel.LocalTerminalAdmission.USB_BUSY ->
                viewModel.logLocalTerminal(getString(R.string.local_terminal_wait_usb))
            DeviceViewModel.LocalTerminalAdmission.WORKSPACE_BUSY ->
                viewModel.logLocalTerminal(getString(R.string.local_terminal_wait_import))
        }
    }

    private fun renderLocalOverwrite(request: DeviceViewModel.LocalOverwriteRequest?) {
        if (displayedLocalOverwrite === request) return
        localOverwriteDialog?.dismiss()
        localOverwriteDialog = null
        displayedLocalOverwrite = request
        if (request == null || isFinishing || isDestroyed) return

        localOverwriteDialog = ConnectionUi(this).dialog()
            .setMessage(getString(R.string.local_terminal_replace_message, viewModel.localShell.prompt(request.file)))
            .setPositiveButton(R.string.local_terminal_replace) { _, _ ->
                viewModel.answerLocalOverwrite(request, replace = true)
            }
            .setNegativeButton(R.string.terminal_stop_button) { _, _ ->
                viewModel.answerLocalOverwrite(request, replace = false)
            }
            .setOnCancelListener { viewModel.answerLocalOverwrite(request, replace = false) }
            .showPanel(getString(R.string.local_terminal_replace_title), R.drawable.ic_device_file)
    }

    private fun renderLocalDelete(request: DeviceViewModel.LocalDeleteRequest?) {
        if (displayedLocalDelete === request) return
        localDeleteDialog?.dismiss()
        localDeleteDialog = null
        displayedLocalDelete = request
        if (request == null || isFinishing || isDestroyed) return

        localDeleteDialog = ConnectionUi(this).dialog()
            .setMessage(getString(R.string.terminal_delete_message, viewModel.localShell.prompt(request.file)))
            .setPositiveButton(R.string.delete_upper) { _, _ ->
                viewModel.answerLocalDelete(request, delete = true)
            }
            .setNegativeButton(R.string.cancel_upper) { _, _ ->
                viewModel.answerLocalDelete(request, delete = false)
            }
            .setOnCancelListener { viewModel.answerLocalDelete(request, delete = false) }
            .showPanel(getString(R.string.terminal_delete_title), R.drawable.ic_panel_trash)
    }

    private fun renderLocalScriptConfirmation(request: DeviceViewModel.LocalScriptConfirmationRequest?) {
        if (displayedLocalScriptConfirmation === request) return
        localScriptConfirmationDialog?.dismiss()
        localScriptConfirmationDialog = null
        displayedLocalScriptConfirmation = request
        if (request == null || isFinishing || isDestroyed) return

        localScriptConfirmationDialog = ConnectionUi(this).dialog()
            .setMessage(request.message)
            .setPositiveButton(R.string.terminal_script_confirm_continue) { _, _ ->
                viewModel.answerLocalScriptConfirmation(request, approved = true)
            }
            .setNegativeButton(R.string.cancel_upper) { _, _ ->
                viewModel.answerLocalScriptConfirmation(request, approved = false)
            }
            .setOnCancelListener { viewModel.answerLocalScriptConfirmation(request, approved = false) }
            .showPanel(getString(R.string.terminal_script_confirm_title), R.drawable.ic_panel_terminal)
    }

    private fun updateTerminalInputHint() {
        if (::terminalControls.isInitialized) terminalControls.render()
        val hint = getString(when {
            viewModel.isInteractiveAdbShellActive() -> R.string.local_terminal_interactive_adb_hint
            viewModel.interactiveIdentity() != null -> R.string.terminal_local_live
            else -> R.string.layout_command_hint
        })
        if (etCommand.hint != hint) etCommand.hint = hint
    }

    private fun handleFastbootTerminalCommand(cmd: String) {
        viewModel.log("> fastboot $cmd")
        val request = parseFastbootCommand(cmd) ?: return
        val expectedSerial = request.serial
        when (val action = request.action) {
            TerminalAction.LocalStatus -> viewModel.logConnectionStatus()
            TerminalAction.OpenReportsFolder -> openReportsFolder()
            is TerminalAction.FastbootPlan -> viewModel.runFastbootTerminalPlan(action.steps, expectedSerial, action.sparseLimit)
            else -> error("Fastboot action was not normalized into one execution plan")
        }
    }

    private fun handleAdbTerminalCommand(cmd: String) {
        viewModel.log("> adb $cmd")
        when (val action = parseAdbCommand(cmd)) {
            null -> return
            TerminalAction.LocalStatus -> viewModel.logConnectionStatus()
            TerminalAction.OpenReportsFolder -> openReportsFolder()
            is TerminalAction.AdbService -> {
                if (viewModel.adbProtocol?.isConnected != true) {
                    viewModel.log(
                        DiagnosticLogPolicy.Level.ERROR,
                        "ERROR: ADB device is not connected. Command was not sent."
                    )
                } else {
                    viewModel.runAdbService(action.service)
                }
            }
            is TerminalAction.AdbShell -> {
                if (viewModel.adbProtocol?.isConnected != true) {
                    viewModel.log(
                        DiagnosticLogPolicy.Level.ERROR,
                        "ERROR: ADB device is not connected. Command was not sent."
                    )
                } else {
                    viewModel.runAdbShell(action.command, action.redirect)
                }
            }
            is TerminalAction.AdbPush -> viewModel.runAdbPush(action.localFiles, action.remotePath)
            is TerminalAction.AdbPull -> viewModel.runAdbPull(action.remotePaths, action.localFile)
            is TerminalAction.AdbInstall -> viewModel.runAdbInstall(action.packageFile, action.options)
            is TerminalAction.AdbInstallMultiple -> viewModel.runAdbInstallMultiple(action.apkFiles, action.options)
            is TerminalAction.FastbootPlan,
            is TerminalAction.RawFastboot,
            is TerminalAction.FastbootFlash,
            is TerminalAction.FastbootPartitionCommand,
            is TerminalAction.FastbootDownloadAndRun,
            is TerminalAction.FastbootLogicalInfo,
            is TerminalAction.FastbootFetch -> Unit
        }
    }

    private fun invalidTerminalFormat(format: String): TerminalAction? {
        viewModel.log("❌ Format: $format")
        return null
    }

    private data class FastbootTerminalOptions(
        val tokens: List<String>,
        val wireCommand: String,
        val slot: String? = null,
        val setActive: String? = null,
        val setActiveRequested: Boolean = false,
        val serial: String? = null,
        val wipe: Boolean = false,
        val force: Boolean = false,
        val filesystemOptions: Set<String> = emptySet(),
        val sparseLimit: Long? = null
    )

    private data class FastbootTerminalRequest(val action: TerminalAction, val serial: String?)

    private fun normalizeFastbootSlot(raw: String): String? {
        val slot = raw.trim().removePrefix("_").lowercase(Locale.US)
        if (slot.isBlank()) {
            viewModel.log("❌ Empty --slot value")
            return null
        }
        if (slot == "all" || slot == "other" || (slot.length == 1 && slot[0] in 'a'..'z')) {
            return slot
        }
        viewModel.log("❌ Invalid slot: $raw. Use a, b, all or other.")
        return null
    }

    private fun parseFastbootTerminalOptions(lexicalTokens: List<FastbootCommandLine.Token>): FastbootTerminalOptions? {
        val tokens = lexicalTokens.map { it.value }
        val commandTokens = mutableListOf<String>()
        val wireTokens = mutableListOf<String>()
        var slot: String? = null
        var setActive: String? = null
        var setActiveRequested = false
        var serial: String? = null
        var wipe = false
        var force = false
        var filesystemOptions = emptySet<String>()
        var sparseLimit: Long? = null
        var i = 0

        fun nextOptionValue(option: String): String? {
            val value = tokens.getOrNull(i + 1)
            if (value == null) {
                viewModel.log("❌ $option requires a value")
                return null
            }
            i += 1
            return value
        }

        while (i < tokens.size) {
            val token = tokens[i]
            if (token.equals("raw", ignoreCase = true) && commandTokens.isEmpty()) {
                commandTokens += tokens.drop(i)
                wireTokens += lexicalTokens.drop(i).map { it.literal }
                break
            }
            if (token == "--") {
                commandTokens += tokens.drop(i + 1)
                wireTokens += lexicalTokens.drop(i + 1).map { it.literal }
                break
            }
            val lower = token.lowercase(Locale.US)
            when {
                token == "-w" || lower == "--wipe" && !commandTokens.firstOrNull().equals("update-super", ignoreCase = true) -> wipe = true
                lower == "--fs-options" || lower.startsWith("--fs-options=") -> {
                    val value = if ('=' in token) token.substringAfter('=') else nextOptionValue(token) ?: return null
                    filesystemOptions = try { filesystemOptions + FastbootHostSyntax.filesystemOptions(value) }
                        catch (error: IllegalArgumentException) { viewModel.log("❌ ${error.message}"); return null }
                }
                lower == "--slot" -> {
                    val value = nextOptionValue("--slot") ?: return null
                    slot = normalizeFastbootSlot(value) ?: return null
                }
                lower.startsWith("--slot=") -> {
                    slot = normalizeFastbootSlot(token.substringAfter('=')) ?: return null
                }
                lower == "--set-active" || lower == "-a" -> {
                    setActiveRequested = true
                }
                lower.startsWith("--set-active=") -> {
                    setActiveRequested = true
                    setActive = normalizeFastbootSlot(token.substringAfter('=')) ?: return null
                }
                lower.startsWith("-a") && token.length > 2 -> {
                    setActiveRequested = true
                    val attached = token.substring(2).removePrefix("=")
                    setActive = normalizeFastbootSlot(attached) ?: return null
                }
                lower == "--disable-verity" || lower == "--disable-verification" -> {
                    viewModel.log(
                        "⚠️ $token — host-side vbmeta patching from desktop fastboot. " +
                            "NekoFlash does not patch vbmeta on the fly; flash an already prepared image."
                    )
                    return null
                }
                lower == "--force" -> force = true
                lower == "--skip-reboot" || lower == "--skip-secondary" || lower == "--verbose" || lower == "-v" -> {
                    viewModel.log("ℹ️ Option $token is not used by the terminal handler for a single USB command.")
                }
                token == "-S" || lower == "--sparse-limit" ||
                    token.startsWith("-S") && token.length > 2 || lower.startsWith("--sparse-limit=") -> {
                    val value = when {
                        lower.startsWith("--sparse-limit=") -> token.substringAfter('=')
                        token.length > 2 && token.startsWith("-S") -> token.substring(2)
                        else -> nextOptionValue(token) ?: return null
                    }
                    sparseLimit = try { FastbootFlashImage.parseLimit(value) }
                    catch (error: IllegalArgumentException) { viewModel.log("❌ ${error.message}"); return null }
                }
                token == "-s" || token.startsWith("-s") && token.length > 2 -> {
                    val value = if (token == "-s") nextOptionValue("-s") ?: return null else token.substring(2)
                    serial = try {
                        FastbootSerialSelection.select(serial, value)
                    } catch (error: IllegalArgumentException) {
                        viewModel.log("❌ ${error.message}")
                        return null
                    }
                }
                else -> {
                    commandTokens += token
                    wireTokens += lexicalTokens[i].literal
                }
            }
            i += 1
        }

        return FastbootTerminalOptions(
            commandTokens,
            wireTokens.joinToString(" "),
            slot,
            setActive,
            setActiveRequested,
            serial,
            wipe,
            force,
            filesystemOptions,
            sparseLimit
        )
    }

    private fun parseFastbootCommand(cmd: String): FastbootTerminalRequest? {
        val clean = cmd.trim()
        if (clean.isBlank()) return null
        val rawTokens = try {
            FastbootCommandLine.tokenize(clean)
        } catch (error: IllegalArgumentException) {
            viewModel.log("❌ ${error.message}")
            return null
        }
        if (rawTokens.isEmpty()) return null

        val parsedOptions = parseFastbootTerminalOptions(rawTokens) ?: return null
        if (parsedOptions.tokens.isEmpty() && !parsedOptions.wipe && parsedOptions.setActive == null) {
            viewModel.log("❌ Missing Fastboot command or slot")
            return null
        }
        val action = try {
            if (parsedOptions.tokens.isEmpty() && (parsedOptions.wipe || parsedOptions.setActive != null)) TerminalAction.FastbootPlan(emptyList())
            else parseFastbootAction(parsedOptions) ?: return null
        } catch (error: IllegalArgumentException) {
            viewModel.log("❌ ${error.message}")
            return null
        }
        if (action is TerminalAction.LocalStatus || action is TerminalAction.OpenReportsFolder) {
            if (parsedOptions.wipe || parsedOptions.force || parsedOptions.setActiveRequested || parsedOptions.sparseLimit != null) {
                viewModel.log("❌ Local status/reports cannot be combined with -w, --force, --set-active or -S")
                return null
            }
            return FastbootTerminalRequest(action, parsedOptions.serial)
        }
        val steps = when (action) {
            is TerminalAction.FastbootPlan -> action.steps
            is TerminalAction.RawFastboot -> {
                val op = action.command.substringBefore(' ').substringBefore(':')
                if (!op.matches(Regex("^-{0,2}[A-Za-z0-9][A-Za-z0-9._-]*$"))) {
                    viewModel.log("❌ Invalid Fastboot command: $op"); return null
                }
                listOf(FastbootExecutionStep.Raw(action.command))
            }
            is TerminalAction.FastbootFlash -> listOf(FastbootExecutionStep.Flash(action.partition, action.file, action.slot))
            is TerminalAction.FastbootPartitionCommand -> listOf(FastbootExecutionStep.PartitionCommand(action.wirePrefix, action.partition, action.slot))
            is TerminalAction.FastbootDownloadAndRun -> listOf(FastbootExecutionStep.Download(action.file, action.commandAfterDownload))
            is TerminalAction.FastbootLogicalInfo -> listOf(FastbootExecutionStep.Inspect(action.partition))
            is TerminalAction.FastbootFetch -> listOf(FastbootExecutionStep.Fetch(action.partition, action.outputFile, action.slot))
            else -> error("Unexpected ADB action in Fastboot parser")
        }
        val active = if (parsedOptions.setActiveRequested) {
            parsedOptions.setActive ?: parsedOptions.slot
        } else null
        val plan = FastbootHostSyntax.compose(
            steps,
            parsedOptions.wipe,
            parsedOptions.filesystemOptions,
            active,
            parsedOptions.force,
            parsedOptions.setActiveRequested
        )
        if (parsedOptions.sparseLimit != null && plan.none {
                it is FastbootExecutionStep.Flash || it is FastbootExecutionStep.Format ||
                    it is FastbootExecutionStep.Wipe || it is FastbootExecutionStep.WipeSuper
            }) {
            viewModel.log("❌ -S applies to flash/format/wipe images, not boot/download/raw commands")
            return null
        }
        return FastbootTerminalRequest(TerminalAction.FastbootPlan(plan, parsedOptions.sparseLimit ?: 0), parsedOptions.serial)
    }

    private fun parseFastbootAction(parsedOptions: FastbootTerminalOptions): TerminalAction? {
        // Forward only command tokens: host selectors must never reach OEM/raw commands.
        val clean = parsedOptions.wireCommand
        val tokens = parsedOptions.tokens
        if (tokens.isEmpty()) return null
        val op = tokens[0].lowercase(Locale.US)

        if (warnIfBatchOrShellSyntax(op, clean)) return null

        // Never discard a second host command or a misspelled argument after consuming -w.
        val arity = when (op) {
            "flash", "create-logical-partition", "resize-logical-partition" -> 3..3
            "boot", "erase", "is-logical", "logical-info", "delete-logical-partition", "gsi" -> 2..2
            "fetch" -> 2..3
            "getvar", "reboot", "snapshot-update", "set_active", "set-active", "wipe-super" -> 1..2
            "status", "devices", "reports", "open-reports", "report-folder", "reports-folder" -> 1..1
            "update-super" -> 2..4
            else -> null
        }
        if (arity != null && tokens.size !in arity) {
            return invalidTerminalFormat("fastboot $op: unexpected/missing arguments; use one host command with optional -w / --set-active, or raw for a wire command")
        }
        if (op == "format" || op.startsWith("format:")) {
            if (tokens.size != 2) return invalidTerminalFormat("fastboot [--slot=SLOT] [--fs-options=OPTIONS] format[:FS_TYPE[:HEX_SIZE]] PARTITION")
            return TerminalAction.FastbootPlan(listOf(FastbootHostSyntax.format(op, tokens[1], parsedOptions.slot, parsedOptions.filesystemOptions)))
        }
        return when (op) {
            "raw" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot raw WIRE_COMMAND")
                TerminalAction.RawFastboot(clean.substringAfter(' ').trimStart())
            }
            "status", "devices" -> TerminalAction.LocalStatus
            "reports", "open-reports", "report-folder", "reports-folder" -> TerminalAction.OpenReportsFolder

            "flash" -> {
                if (tokens.size < 3) return invalidTerminalFormat("fastboot [--slot=<a|b|all|other>] flash <partition> <file.img>")
                val partition = tokens[1]
                val file = resolveTerminalFile(tokens[2]) ?: return null
                TerminalAction.FastbootFlash(partition, file, parsedOptions.slot)
            }

            "boot" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot boot <file.img>")
                val file = resolveTerminalFile(tokens[1]) ?: return null
                TerminalAction.FastbootDownloadAndRun(file, "boot")
            }

            "getvar" -> {
                val variable = tokens.drop(1).joinToString(" ").ifBlank { "all" }
                TerminalAction.RawFastboot("getvar:$variable")
            }

            "is-logical", "logical-info" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot $op <partition>")
                TerminalAction.FastbootLogicalInfo(tokens[1])
            }

            "create-logical-partition" -> {
                if (tokens.size < 3) return invalidTerminalFormat("fastboot create-logical-partition <partition> <size>")
                val partition = tokens[1]
                val size = parseFastbootSizeArgument(tokens[2]) ?: return null
                val wire = "create-logical-partition:$partition:$size"
                TerminalAction.RawFastboot(wire)
            }

            "delete-logical-partition" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot delete-logical-partition <partition>")
                val partition = tokens[1]
                val wire = "delete-logical-partition:$partition"
                TerminalAction.RawFastboot(wire)
            }

            "resize-logical-partition" -> {
                if (tokens.size < 3) return invalidTerminalFormat("fastboot resize-logical-partition <partition> <size>")
                val partition = tokens[1]
                val size = parseFastbootSizeArgument(tokens[2]) ?: return null
                val wire = "resize-logical-partition:$partition:$size"
                TerminalAction.RawFastboot(wire)
            }

            "update-super" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot update-super <super.img> [wipe] [superPartition]")
                val file = resolveTerminalFile(tokens[1]) ?: return null
                val wipe = tokens.drop(2).any { it.equals("wipe", ignoreCase = true) || it.equals("--wipe", ignoreCase = true) }
                val superNames = tokens.drop(2).filter { !it.equals("wipe", ignoreCase = true) && !it.equals("--wipe", ignoreCase = true) }
                if (superNames.size > 1) return invalidTerminalFormat("fastboot update-super FILE [wipe] [superPartition]")
                val explicitSuper = superNames.singleOrNull()
                val superName = explicitSuper ?: viewModel.currentFastbootDiagnostics()?.superPartitionName ?: "super"
                val wire = "update-super:$superName" + if (wipe) ":wipe" else ""
                TerminalAction.FastbootDownloadAndRun(file, wire)
            }

            "gsi" -> {
                val sub = tokens.getOrNull(1)?.lowercase(Locale.US)
                when (sub) {
                    "status" -> TerminalAction.RawFastboot("gsi:status")
                    "wipe", "disable" -> TerminalAction.RawFastboot("gsi:$sub")
                    else -> invalidTerminalFormat("fastboot gsi <wipe|disable|status>")
                }
            }

            "wipe-super" -> {
                if (tokens.size !in 1..2) return invalidTerminalFormat("fastboot [--slot=SLOT] wipe-super [super_empty.img]")
                val file = resolveTerminalFile(tokens.getOrNull(1) ?: "super_empty.img") ?: return null
                TerminalAction.FastbootPlan(listOf(FastbootExecutionStep.WipeSuper(file, parsedOptions.slot)))
            }

            "snapshot-update" -> {
                val action = tokens.getOrNull(1)?.lowercase(Locale.US)
                when (action) {
                    null -> TerminalAction.RawFastboot("snapshot-update")
                    "cancel" -> TerminalAction.RawFastboot("snapshot-update:cancel")
                    "merge" -> TerminalAction.RawFastboot("snapshot-update:merge")
                    else -> invalidTerminalFormat("fastboot snapshot-update [cancel|merge]")
                }
            }

            "fetch" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot [--slot=<a|b|other>] fetch <partition> [out.img]")
                if (parsedOptions.slot == "all") {
                    viewModel.log("⚠️ fastboot fetch --slot=all is not used: one output file must not mix both slots. Specify --slot=a or --slot=b.")
                    return null
                }
                val partition = tokens[1]
                val defaultName = parsedOptions.slot?.let { "$partition-$it-fetch.img" } ?: "$partition-fetch.img"
                val output = resolveTerminalOutputFile(tokens.getOrNull(2).orEmpty(), defaultName) ?: return null
                TerminalAction.FastbootFetch(partition, output, parsedOptions.slot)
            }

            "erase" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot [--slot=<a|b|all|other>] erase <partition>")
                TerminalAction.FastbootPartitionCommand("erase", tokens[1], parsedOptions.slot)
            }

            "set_active", "set-active" -> {
                val slot = tokens.getOrNull(1)?.let { normalizeFastbootSlot(it) }
                    ?: return invalidTerminalFormat("fastboot set_active <SLOT>")
                TerminalAction.FastbootPlan(listOf(FastbootExecutionStep.SetActive(slot)))
            }

            "reboot" -> {
                val target = tokens.getOrNull(1)?.lowercase(Locale.US)
                val command = when (target) {
                    null, "system" -> "reboot"
                    "bootloader" -> "reboot-bootloader"
                    "recovery" -> "reboot-recovery"
                    "fastboot" -> "reboot-fastboot"
                    else -> return invalidTerminalFormat("fastboot reboot [bootloader|recovery|fastboot]")
                }
                TerminalAction.RawFastboot(command)
            }

            "flash:raw", "stage", "get_staged", "help" -> {
                viewModel.log(
                    "⚠️ fastboot $op is a desktop host workflow and is not emulated by NekoFlash terminal. " +
                        "Use supported flash/boot/fetch commands or explicit raw only for a real wire command."
                )
                null
            }

            "flashing" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot flashing <unlock|lock|unlock_critical|lock_critical|get_unlock_ability>")
                TerminalAction.RawFastboot(clean)
            }

            "oem" -> TerminalAction.RawFastboot(clean)

            "update", "flashall" -> {
                viewModel.log("⚠️ fastboot $op requires desktop-fastboot batch logic and is not emulated here. Use separate flash commands or ADB Sideload.")
                null
            }

            else -> TerminalAction.RawFastboot(clean)
        }
    }

    private fun parseAdbCommand(cmd: String): TerminalAction? {
        val clean = cmd.trim()
        if (clean.isBlank()) return null
        if (!TerminalInput.balanced(clean)) {
            viewModel.log("❌ Unclosed quote or trailing escape")
            return null
        }
        val tokens = tokenizeCommandLine(clean)
        if (tokens.isEmpty()) return null
        val op = tokens[0].lowercase(Locale.US)

        if (op.startsWith("-")) {
            viewModel.log("❌ Unsupported ADB option $op. Select the device in the connection panel.")
            return null
        }
        if (warnIfBatchOrShellSyntax(op, clean, isAdbTab = true)) return null

        return when (op) {
            "status", "devices", "get-state" -> TerminalAction.LocalStatus
            "reports", "open-reports", "report-folder", "reports-folder" -> TerminalAction.OpenReportsFolder

            "shell" -> {
                val shellCommand = clean.substringAfterWord("shell").trim()
                adbShellAction(shellCommand)
            }

            "exec" -> {
                val execCommand = clean.substringAfterWord("exec").trim()
                if (execCommand.isBlank()) {
                    invalidTerminalFormat("adb exec <command>")
                } else {
                    TerminalAction.AdbService("exec:$execCommand")
                }
            }

            "reboot" -> {
                val target = tokens.getOrNull(1)
                TerminalAction.AdbService(AdbServiceCompletionPolicy.normalizeRebootService(target))
            }

            "root", "unroot", "remount", "disable-verity", "enable-verity", "usb" ->
                TerminalAction.AdbService("$op:")

            "tcpip" -> {
                val port = tokens.getOrNull(1) ?: "5555"
                TerminalAction.AdbService("tcpip:$port")
            }

            "raw", "service" -> {
                val service = clean.substringAfterWord(op).trim()
                if (service.isBlank()) {
                    invalidTerminalFormat("adb $op <service>, for example adb raw shell:getprop")
                } else {
                    TerminalAction.AdbService(service)
                }
            }

            "logcat" -> adbShellAction(clean)
            "getprop", "setprop", "pm", "am", "cmd", "settings", "wm", "input", "svc", "dumpsys", "cat", "ls", "cd", "pwd", "id", "su", "sh" ->
                adbShellAction(clean)

            "push" -> {
                if (tokens.size < 3) {
                    invalidTerminalFormat("adb push <local-path>... <remote-path>")
                } else {
                    val sources = tokens.subList(1, tokens.lastIndex)
                    val localPaths = sources.map {
                        resolveTerminalLocalPath(it, requireReadable = sources.size == 1) ?: return null
                    }
                    val remoteArg = tokens.last()
                    val localFile = localPaths.singleOrNull()?.takeIf { it.isFile }
                    val remotePath = if (localFile != null && remoteArg.endsWith("/")) remoteArg + localFile.name else remoteArg
                    TerminalAction.AdbPush(localPaths, remotePath)
                }
            }

            "pull" -> {
                when (tokens.size) {
                    1 -> invalidTerminalFormat("adb pull <remote-path> [local-path]")
                    2, 3 -> {
                        val remotePath = tokens[1]
                        val defaultName = remotePath.substringAfterLast('/').ifBlank { "adb-pull.bin" }
                        val localFile = resolveTerminalOutputFile(tokens.getOrNull(2).orEmpty(), defaultName) ?: return null
                        TerminalAction.AdbPull(listOf(remotePath), localFile)
                    }
                    else -> {
                        val directory = resolveTerminalLocalPath(tokens.last(), requireReadable = false) ?: return null
                        TerminalAction.AdbPull(tokens.subList(1, tokens.lastIndex), directory)
                    }
                }
            }

            "install" -> {
                if (tokens.size < 2) {
                    invalidTerminalFormat("adb install [-r] [-d] [-g] <local.apk|local.apks|local.xapk>")
                } else {
                    val packageToken = tokens.last()
                    val packageFile = resolveTerminalFile(packageToken) ?: return null
                    val lowerName = packageFile.name.lowercase(Locale.US)
                    if (!(lowerName.endsWith(".apk") || lowerName.endsWith(".apks") || lowerName.endsWith(".xapk"))) {
                        viewModel.log("⚠️ File does not look like APK/APKS/XAPK: ${packageFile.name}")
                    }
                    val options = tokens.drop(1).dropLast(1)
                    TerminalAction.AdbInstall(packageFile, options)
                }
            }

            "install-multiple" -> parseAdbInstallMultiple(tokens)

            "sync" -> {
                viewModel.log("ℹ️ adb sync is not implemented. Use adb push or adb pull to transfer files and folders.")
                null
            }

            "sideload" -> {
                viewModel.log("ℹ️ For sideload, use the ADB Sideload button: it sends the ZIP via sideload-host with progress.")
                null
            }

            else -> adbShellAction(clean)
        }
    }

    /**
     * A shell command, with an unquoted `> file` / `>> file` saved on this phone. The file is
     * resolved exactly like an `adb pull` destination: relative to /sdcard/Download/NekoFlash.
     */
    private fun adbShellAction(command: String): TerminalAction? {
        return when (val parsed = AdbShellRedirectPolicy.parse(command)) {
            AdbShellRedirectPolicy.Parsed.None -> TerminalAction.AdbShell(command)
            is AdbShellRedirectPolicy.Parsed.Invalid -> {
                viewModel.log("❌ ${parsed.reason}")
                null
            }
            is AdbShellRedirectPolicy.Parsed.Redirect -> {
                val file = resolveTerminalOutputFile(
                    parsed.target, AdbShellRedirectPolicy.defaultFileName(parsed.command)
                ) ?: return null
                TerminalAction.AdbShell(parsed.command, AdbProtocol.ShellRedirect(file, parsed.append))
            }
        }
    }

    private fun parseAdbInstallMultiple(tokens: List<String>): TerminalAction? {
        if (tokens.size < 3) return invalidTerminalFormat("adb install-multiple [-r] [-d] [-g] <base.apk> <split1.apk> [split2.apk...]")

        val options = mutableListOf<String>()
        val files = mutableListOf<File>()
        tokens.drop(1).forEach { token ->
            if (token.lowercase(Locale.US).endsWith(".apk")) {
                val file = resolveTerminalFile(token) ?: return null
                files.add(file)
            } else {
                options.add(token)
            }
        }

        if (files.size < 2) {
            viewModel.log("❌ install-multiple requires at least 2 APKs: base.apk and one or more split/config APKs")
            viewModel.log("💡 Example: adb install-multiple -r base.apk split_config.arm64_v8a.apk split_config.xxhdpi.apk")
            return null
        }

        val hasBaseLikeFile = files.any { it.name.equals("base.apk", ignoreCase = true) || it.name.startsWith("base-", ignoreCase = true) }
        if (!hasBaseLikeFile) {
            viewModel.log("⚠️ base.apk was not found among the files. If the base APK is missing, split APK installation usually fails.")
        }

        return TerminalAction.AdbInstallMultiple(files, options)
    }


    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun String.toColorInt(): Int = when (uppercase(Locale.ROOT)) {
        "#F3F6FA", "#D7DEE8" -> getColor(R.color.text_primary)
        "#E9782B" -> getColor(R.color.accent)
        "#AEB8C5", "#AAB6C5" -> getColor(R.color.text_secondary)
        "#F2B766" -> getColor(R.color.log_warning)
        "#121A24" -> getColor(R.color.bg_card)
        "#69C779" -> getColor(R.color.log_success)
        "#324052" -> getColor(R.color.stroke)
        "#080D13" -> getColor(R.color.on_accent)
        "#E06C75" -> getColor(R.color.log_error)
        "#182330" -> getColor(R.color.bg_elevated)
        "#758397" -> getColor(R.color.log_system)
        "#E98B49" -> getColor(R.color.accent_soft)
        "#6FB7D8" -> getColor(R.color.log_transport)
        else -> android.graphics.Color.parseColor(this)
    }

    /**
     * Распознаёт строки, скопированные целиком из .bat/.sh flash-скрипта, а не
     * реальные fastboot/adb-команды. Такие строки нельзя слать на устройство
     * как есть — это управляющий синтаксис ПК-оболочки (echo, метки, циклы,
     * условия, комментарии), у которого просто нет аналога в wire-протоколе.
     * Вместо непонятного отказа устройства показываем понятную подсказку.
     */
    private fun warnIfBatchOrShellSyntax(op: String, clean: String, isAdbTab: Boolean = false): Boolean {
        val isBatchOrShell = op == "@echo" || op == "echo" ||
            op.startsWith(":") || // метка батника, for example :label
            op == "rem" || clean.startsWith("::") || clean.startsWith("#") ||
            op == "pause" || op == "cls" || op == "goto" ||
            op == "if" || op == "for" || op == "exit" || op == "set" ||
            op == "printf" || op == "read" ||
            // "cd" — легитимный шорткат в ADB-вкладке (adb shell cd), но в
            // fastboot-вкладке такой команды нет вообще — там это точно батник.
            (op == "cd" && !isAdbTab)
        if (!isBatchOrShell) return false
        viewModel.log(getString(R.string.terminal_batch_syntax_hint, clean))
        return true
    }

    private fun parseFastbootSizeArgument(raw: String): Long? {
        val token = raw.trim().lowercase(Locale.US)
        if (token.isBlank()) {
            viewModel.log("❌ Size is not specified")
            return null
        }
        val multiplier = when {
            token.endsWith("k") || token.endsWith("kb") -> 1024L
            token.endsWith("m") || token.endsWith("mb") -> 1024L * 1024L
            token.endsWith("g") || token.endsWith("gb") -> 1024L * 1024L * 1024L
            else -> 1L
        }
        val numberPart = token.removeSuffix("kb").removeSuffix("mb").removeSuffix("gb").removeSuffix("k").removeSuffix("m").removeSuffix("g")
        val value = try {
            if (numberPart.startsWith("0x")) numberPart.removePrefix("0x").toLong(16) else numberPart.toLong()
        } catch (_: NumberFormatException) {
            viewModel.log("❌ Invalid size: $raw. Use bytes, 512M, 2G or 0x...")
            return null
        }
        val bytes = try {
            Math.multiplyExact(value, multiplier)
        } catch (_: ArithmeticException) {
            viewModel.log("❌ Size is too large: $raw")
            return null
        }
        if (bytes <= 0L) {
            viewModel.log("❌ Size must be greater than zero")
            return null
        }
        return bytes
    }

    private fun resolveTerminalLocalPath(pathText: String, requireReadable: Boolean = true): File? {
        val rawPath = pathText.trim().trim('"', '\'')
        if (rawPath.isBlank()) {
            viewModel.log("❌ Local path is not specified")
            return null
        }

        val file = when {
            // Любой абсолютный путь (/sdcard/..., /storage/..., и т.п.) — берём как есть.
            rawPath.startsWith("/") -> File(rawPath)
            else -> {
                if (!ensureWorkspaceReady()) return null
                File(workspacePath, rawPath)
            }
        }

        return if (!requireReadable || (file.exists() && file.canRead())) {
            file
        } else {
            viewModel.log("❌ Local path was not found or is unavailable: ${file.absolutePath}")
            viewModel.log("💡 For a relative path, put the file/folder in /sdcard/Download/$folderName or import a file with the Import button.")
            null
        }
    }

    private fun resolveTerminalFile(pathText: String): File? {
        val file = resolveTerminalLocalPath(pathText) ?: return null
        return if (file.isFile) {
            file
        } else {
            viewModel.log("❌ Expected a file, but a directory was specified: ${file.absolutePath}")
            null
        }
    }

    private fun resolveTerminalOutputFile(pathText: String, defaultName: String): File? {
        if (!ensureWorkspaceReady()) return null
        val rawPath = pathText.trim().trim('"', '\'')

        val candidate = if (rawPath.isBlank()) {
            File(workspacePath, defaultName)
        } else {
            val base = if (rawPath.startsWith("/")) File(rawPath) else File(workspacePath, rawPath)
            when {
                rawPath.endsWith("/") -> File(base, defaultName)
                base.exists() && base.isDirectory -> File(base, defaultName)
                else -> base
            }
        }

        val parent = candidate.parentFile
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            viewModel.log("❌ Could not create folder for the file: ${parent.absolutePath}")
            return null
        }
        return candidate
    }

    private fun tokenizeCommandLine(input: String): List<String> {
        val tokens = mutableListOf<String>()
        val current = StringBuilder()
        var quote: Char? = null
        var escaping = false

        input.forEach { ch ->
            when {
                escaping -> {
                    current.append(ch)
                    escaping = false
                }
                ch == '\\' -> escaping = true
                quote != null -> {
                    if (ch == quote) quote = null else current.append(ch)
                }
                ch == '\'' || ch == '"' -> quote = ch
                ch.isWhitespace() -> {
                    if (current.isNotEmpty()) {
                        tokens += current.toString()
                        current.clear()
                    }
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) tokens += current.toString()
        return tokens
    }

    private fun String.substringAfterWord(word: String): String {
        if (!startsWith(word, ignoreCase = true)) return this
        return drop(word.length)
    }

    private fun addToHistory(command: String) {
        if (command.length <= 2048 && commandHistory.lastOrNull() != command) {
            commandHistory.add(command)
            if (commandHistory.size > 50) commandHistory.removeAt(0)
        }
        historyIndex = commandHistory.size
    }

    private fun navigateHistory(direction: Int) {
        if (commandHistory.isEmpty()) return
        historyIndex = (historyIndex + direction).coerceIn(0, commandHistory.size)
        etCommand.setText(if (historyIndex == commandHistory.size) "" else commandHistory[historyIndex])
        etCommand.setSelection(etCommand.text?.length ?: 0)
    }

    // ─── РАЗРЕШЕНИЯ И ФАЙЛЫ ──────────────────────────────────────────────────

    private fun registerDirectSideloadLauncher() {
        sideloadZipLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            val uri = result.data?.data ?: run {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev12_sideload_no_uri))
                return@registerForActivityResult
            }
            val display = WorkspaceImportNaming.sanitizeImportedFileName(
                queryDisplayName(uri) ?: getString(R.string.rev12_sideload_unnamed)
            )
            // Extension is advisory only: professional ADB Sideload accepts arbitrary
            // user-selected package names; Recovery decides whether bytes are valid.
            if (!display.endsWith(".zip", ignoreCase = true)) {
                viewModel.log(getString(R.string.layout_sideload_zip_required))
            }
            val size = queryFileSize(uri)
            if (size != null && size <= 0L) {
                Toast.makeText(this, R.string.layout_sideload_empty_zip, Toast.LENGTH_LONG).show()
                return@registerForActivityResult
            }
            val persistentGrant = runCatching {
                contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.onFailure { error ->
                viewModel.logFileOnly(
                    "SAF selected ZIP has only temporary permission: ${error.javaClass.simpleName}"
                )
            }.isSuccess
            val source = FirmwareSource.SafDocument(uri, display, size)
            selectedSideloadSource = source
            // Persist only if the SAF permission actually survives app restarts.
            // Never restore a stale URI and accidentally choose a different ZIP.
            val prefs = getSharedPreferences(SIDELOAD_SELECTION_PREFS, Context.MODE_PRIVATE)
            prefs.edit {
                clear()
                if (persistentGrant) {
                    putString(SIDELOAD_SELECTED_URI, uri.toString())
                    putString(SIDELOAD_SELECTED_NAME, display)
                    size?.let { putLong(SIDELOAD_SELECTED_SIZE, it) }
                }
            }
            updateSideloadSelectionUi()
            viewModel.log(getString(R.string.rev12_sideload_source_selected, display))
            // Deliberately NO viewModel.runSideload(...) here.
        }
    }

    private fun restoreSideloadSelection(savedInstanceState: Bundle?): FirmwareSource.SafDocument? {
        val prefs = getSharedPreferences(SIDELOAD_SELECTION_PREFS, Context.MODE_PRIVATE)
        val savedUri = savedInstanceState?.getString(STATE_SIDELOAD_URI)
            ?: prefs.getString(SIDELOAD_SELECTED_URI, null) ?: return null
        val uri = runCatching { savedUri.toUri() }.getOrNull() ?: return null
        val hasPersistentGrant = contentResolver.persistedUriPermissions.any {
            it.uri == uri && it.isReadPermission
        }
        val sameActivityRecreation = savedInstanceState?.containsKey(STATE_SIDELOAD_URI) == true
        if (!hasPersistentGrant && !sameActivityRecreation) {
            prefs.edit { clear() }
            return null
        }
        val display = (savedInstanceState?.getString(STATE_SIDELOAD_NAME)
            ?: prefs.getString(SIDELOAD_SELECTED_NAME, null))
            ?.takeIf { it.isNotBlank() } ?: return null
        val size = when {
            savedInstanceState?.containsKey(STATE_SIDELOAD_SIZE) == true ->
                savedInstanceState.getLong(STATE_SIDELOAD_SIZE)
            prefs.contains(SIDELOAD_SELECTED_SIZE) -> prefs.getLong(SIDELOAD_SELECTED_SIZE, 0L)
            else -> null
        }
        return FirmwareSource.SafDocument(uri, display, size)
    }

    // Clear only the app's stored choice. Never delete the original SAF ZIP or
    // revoke its document permission: other screens may still reference this URI.
    private fun clearSideloadSelection() {
        if (selectedSideloadSource == null || viewModel.operationActive.value == true) return
        selectedSideloadSource = null
        getSharedPreferences(SIDELOAD_SELECTION_PREFS, Context.MODE_PRIVATE).edit { clear() }
        updateSideloadSelectionUi()
        viewModel.log(getString(R.string.layout_sideload_selection_cleared))
    }

    private fun updateSideloadSelectionUi() {
        val source = selectedSideloadSource
        val detail = if (source == null) {
            getString(R.string.layout_sideload_no_file)
        } else {
            val formattedSize = source.sizeHint?.takeIf { it > 0L }?.let(::formatFileSize)
            if (formattedSize == null) {
                // Keep the original name-only label for SAF providers without a size.
                getString(R.string.layout_sideload_selected_file, source.displayName)
            } else {
                getString(R.string.layout_sideload_selected_details, source.displayName, formattedSize)
            }
        }
        findViewById<TextView>(R.id.tvSideloadSelectedZip).text = detail
        findViewById<Button>(R.id.btnClearSideloadSelection).apply {
            visibility = if (source == null) View.GONE else View.VISIBLE
            isEnabled = source != null && viewModel.operationActive.value != true
        }
        val canStart = source != null && viewModel.operationActive.value != true &&
            viewModel.connectionState.value == DeviceViewModel.ConnectionState.ADB &&
            viewModel.adbPeerMode.value == AdbProtocol.PeerMode.SIDELOAD
        findViewById<Button>(R.id.btnStartAdbSideload).isEnabled = canStart
    }

    private fun startSelectedSideloadWithConfirmation() {
        val source = selectedSideloadSource ?: return
        if (viewModel.operationActive.value == true ||
            viewModel.connectionState.value != DeviceViewModel.ConnectionState.ADB ||
            viewModel.adbPeerMode.value != AdbProtocol.PeerMode.SIDELOAD) {
            viewModel.log(getString(R.string.rev12_sideload_mode_inactive,
                viewModel.adbPeerMode.value?.name ?: "UNKNOWN"))
            updateSideloadSelectionUi()
            return
        }
        val size = source.sizeHint?.takeIf { it > 0L }?.let(::formatFileSize)
            ?: getString(R.string.layout_sideload_size_unknown)
        ConnectionUi(this).dialog()
            .setMessage(getString(R.string.layout_sideload_confirm_message, source.displayName, size))
            .setNegativeButton(R.string.cancel_upper, null)
            .setPositiveButton(R.string.layout_sideload_start) { _, _ ->
                // Re-check identity and state after the dialog, never reuse a replaced choice.
                if (selectedSideloadSource != source ||
                    viewModel.operationActive.value == true ||
                    viewModel.adbPeerMode.value != AdbProtocol.PeerMode.SIDELOAD ||
                    viewModel.connectionState.value != DeviceViewModel.ConnectionState.ADB) {
                    updateSideloadSelectionUi()
                    return@setPositiveButton
                }
                autoShowGuiOperation = true
                viewModel.runSideload(source)
            }
            .showPanel(getString(R.string.layout_sideload_confirm_title), R.drawable.ic_nav_sideload)
    }

    private fun startDirectSideloadFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/zip", "application/x-zip-compressed",
                "application/octet-stream", "*/*"
            ))
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            sideloadZipLauncher.launch(intent)
        } catch (error: Exception) {
            viewModel.log(
                DiagnosticLogPolicy.Level.ERROR,
                getString(R.string.rev11_picker_open_failed, error.message ?: error.javaClass.simpleName)
            )
        }
    }

    private fun imageSourceFromResult(data: Intent?): FirmwareSource.SafDocument? {
        val uri = data?.data ?: run {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev13_picker_no_document))
            return null
        }
        retainImageReadPermission(uri)
        val name = WorkspaceImportNaming.sanitizeImportedFileName(queryDisplayName(uri) ?: getString(R.string.rev13_unnamed_image))
        return FirmwareSource.SafDocument(uri, name, queryFileSize(uri))
    }

    private fun retainImageReadPermission(uri: Uri) {
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            .onFailure {
                viewModel.log(getString(R.string.rev24_source_transient))
                viewModel.logFileOnly("Image document permission: ${it.javaClass.simpleName}")
            }
    }

    private fun registerQuickImageLauncher() {
        quickImageLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) imageSourceFromResult(result.data)?.let {
                viewModel.selectQuickFlashSource(it)
                viewModel.log(getString(R.string.rev13_image_selected, it.displayName))
            }
        }
    }

    private fun registerMassImageLauncher() {
        massImageLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val partition = pendingMassPartition
            pendingMassPartition = null
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult
            if (partition == null || !PARTITION_NAME_PATTERN.matches(partition)) {
                viewModel.log(getString(R.string.rev24_picker_target_missing))
                return@registerForActivityResult
            }
            imageSourceFromResult(result.data)?.let { viewModel.addFlashQueueSource(partition, it) }
        }
    }

    private fun registerMassBatchImageLauncher() {
        supportFragmentManager.setFragmentResultListener(MassFlashImageMappingDialog.RESULT_KEY, this) { _, result ->
            viewModel.addFlashQueueSources(MassFlashImageMappingDialog.readResult(result))
        }
        val multipleDocuments = object : ActivityResultContracts.OpenMultipleDocuments() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        massBatchImageLauncher = registerForActivityResult(multipleDocuments) { uris ->
            if (uris.isEmpty()) return@registerForActivityResult
            uris.forEach(::retainImageReadPermission)
            MassFlashImageMappingDialog.create(uris, FLASH_PRESET_PARTITIONS)
                .show(supportFragmentManager, MassFlashImageMappingDialog.RESULT_KEY)
        }
    }

    private fun startMassBatchImagePicker() {
        runCatching { massBatchImageLauncher.launch(arrayOf("*/*")) }.onFailure {
            viewModel.log(getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun imageDocumentIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    private fun startQuickImageDocumentPicker() {
        runCatching { quickImageLauncher.launch(imageDocumentIntent()) }.onFailure {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun startMassImageDocumentPicker(partition: String) {
        pendingMassPartition = partition
        runCatching { massImageLauncher.launch(imageDocumentIntent()) }.onFailure {
            pendingMassPartition = null
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun chooseImageSource(document: () -> Unit, workspace: () -> Unit, multipleDocuments: (() -> Unit)? = null) {
        AppPanel(this, R.string.rev13_image_source_title, R.drawable.ic_device_folder).apply {
            row(getString(R.string.rev13_image_source_android), R.drawable.ic_device_file,
                getString(R.string.panel_source_one), click = document)
            row(getString(R.string.rev13_image_source_workspace), R.drawable.ic_device_folder,
                getString(R.string.panel_source_workspace), click = workspace)
            if (multipleDocuments != null) {
                row(getString(R.string.mass_flash_pick_multiple), R.drawable.ic_panel_layers,
                    getString(R.string.panel_source_many), click = multipleDocuments)
            }
        }.show()
    }

    private fun chooseQuickImageSource() = chooseImageSource(::startQuickImageDocumentPicker, workspace = {
        showFileSelector { viewModel.selectQuickFlashSource(FirmwareSource.WorkspaceFile(it)) }
    })

    private fun registerImportLauncher() {
        importFileLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) {
                viewModel.log("File import cancelled")
                return@registerForActivityResult
            }
            val uri = result.data?.data
            if (uri == null) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: system file picker did not return a URI")
                return@registerForActivityResult
            }
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION,
                )
            }.onFailure { error ->
                // Some document providers grant only transient access. The copy
                // below is still valid for this activity result.
                viewModel.logFileOnly(
                    "Persistable import permission unavailable: ${error.javaClass.simpleName}",
                )
            }
            importFirmwareFile(uri)
        }
    }

    private fun registerMiLoginLauncher() {
        miLoginLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { activityResult ->
            if (activityResult.resultCode != Activity.RESULT_OK) {
                val reason = activityResult.data?.getStringExtra(MiLoginActivity.EXTRA_LOGIN_ERROR)?.trim().orEmpty()
                if (reason.isBlank()) {
                    miAuthExchangeState = MiAuthExchangeState.IDLE
                    viewModel.log("Mi Account sign-in cancelled by user")
                } else {
                    miAuthExchangeState = MiAuthExchangeState.ERROR
                    viewModel.log("❌ Mi Account sign-in did not complete: $reason")
                }
                buildUnlockPage()
                return@registerForActivityResult
            }
            val passToken = activityResult.data?.getStringExtra(MiLoginActivity.EXTRA_PASS_TOKEN)
            val deviceId = activityResult.data?.getStringExtra(MiLoginActivity.EXTRA_DEVICE_ID)
            val userId = activityResult.data?.getStringExtra(MiLoginActivity.EXTRA_USER_ID)
            if (passToken.isNullOrEmpty() || deviceId.isNullOrEmpty() || userId.isNullOrEmpty()) {
                miAuthExchangeState = MiAuthExchangeState.ERROR
                viewModel.log("❌ Mi Account sign-in: authorization data was not received")
                buildUnlockPage()
                return@registerForActivityResult
            }
            viewModel.log("🔑 Signed in. Getting unlockApi session...")
            miAuthExchangeJob?.cancel()
            miAuthExchangeState = MiAuthExchangeState.LOADING
            // Network unlockApi exchange is asynchronous; show its state immediately.
            buildUnlockPage()
            miAuthExchangeJob = lifecycleScope.launch {
                val exchangeResult = withContext(Dispatchers.IO) {
                    runCatching { MiAccountClient.exchangeToken(passToken, userId, deviceId) }
                }
                exchangeResult.onSuccess { auth ->
                    if (isFinishing || isDestroyed) return@onSuccess
                    miAuth = auth
                    miAuthExchangeState = MiAuthExchangeState.SUCCESS
                    viewModel.log("✅ Mi Account authorized. Region: ${auth.region}, dataCenterZone: ${auth.dataCenterZone} (${auth.zoneSource})")
                    viewModel.log("🔐 unlockApi cookies: ${auth.serviceCookieNames.joinToString(", ")}")
                    buildUnlockPage()
                }.onFailure { error ->
                    if (isFinishing || isDestroyed) return@onFailure
                    miAuthExchangeState = MiAuthExchangeState.ERROR
                    viewModel.log("❌ Token retrieval error: ${error.message ?: error.javaClass.simpleName}")
                    viewModel.log("💡 If you use a VPN, disable it and try again.")
                    buildUnlockPage()
                }
            }
        }
    }

    private fun startMiLogin() {
        viewModel.log("🔑 Opened the official Xiaomi sign-in page for unlockApi")
        miLoginLauncher.launch(Intent(this, MiLoginActivity::class.java))
    }

    private fun startImportFilePicker() {
        if (!ensureWorkspaceReady()) return

        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf("application/octet-stream", "application/zip", "application/x-zip-compressed", "application/vnd.android.package-archive", "text/plain", "*/*")
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }

        try {
            importFileLauncher.launch(intent)
        } catch (e: Exception) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_picker_open_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private var adbDeviceFilesDialog: AdbDeviceFilesDialog? = null
    private var adbWifiDialog: androidx.appcompat.app.AlertDialog? = null
    private var adbWifiDraft = AdbWifiDialog.Draft()

    private fun openAdbWifiDialog(restoring: Boolean = false) {
        if (adbWifiDialog?.isShowing == true) return
        if (!restoring) adbWifiDraft = adbWifiDraft.copy(manual = false, manualPair = false)
        adbWifiDialog = AdbWifiDialog(this, viewModel, lifecycleScope, adbWifiDraft,
            openFiles = { openAdbDeviceFiles() },
            updateDraft = { adbWifiDraft = it }
        ).show()
    }

    @SuppressLint("SdCardPath") // The path belongs to the connected ADB device.
    private fun openAdbDeviceFiles(
        protocol: AdbProtocol? = viewModel.adbProtocol,
        directory: String? = null,
        position: Bundle? = null
    ) {
        if (protocol?.isConnected != true || protocol.peerMode == AdbProtocol.PeerMode.SIDELOAD) {
            Toast.makeText(this, R.string.connection_file_mode, Toast.LENGTH_SHORT).show()
            return
        }
        val initialDirectory = directory
            ?: viewModel.lastAdbFilesLocation?.takeIf { it.protocol === protocol }?.directory
            ?: if (protocol.peerMode == AdbProtocol.PeerMode.DEVICE) "/sdcard/Download" else "/sdcard"
        adbDeviceFilesDialog?.dismiss()
        adbDeviceFilesDialog = AdbDeviceFilesDialog(
            activity = this,
            initialDirectory = initialDirectory,
            list = { viewModel.listAdbDeviceFiles(protocol, it) },
            pull = { pullAdbDeviceFile(protocol, it) },
            send = { chooseAdbPushDocuments(protocol, it) },
            onDirectoryChanged = { viewModel.lastAdbFilesLocation = DeviceViewModel.AdbPushLocation(protocol, it) }
        ).also { it.show(position) }
    }

    private fun registerAdbPushDocumentLauncher() {
        val documents = object : ActivityResultContracts.OpenMultipleDocuments() {
            override fun createIntent(context: Context, input: Array<String>): Intent =
                super.createIntent(context, input)
                    .addCategory(Intent.CATEGORY_OPENABLE)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        adbPushDocumentLauncher = registerForActivityResult(documents) { uris ->
            val location = viewModel.pendingAdbPushLocation
            viewModel.pendingAdbPushLocation = null
            if (location == null || !isAdbFilesProtocolCurrent(location.protocol)) {
                if (uris.isNotEmpty()) showAdbFilesConnectionChanged()
                return@registerForActivityResult
            }
            if (uris.isEmpty()) {
                if (adbDeviceFilesDialog?.isShowing != true) openAdbDeviceFiles(location.protocol, location.directory)
            } else if (viewModel.runAdbPushDocuments(uris, location)) {
                adbDeviceFilesDialog?.dismiss()
            }
        }
    }

    private fun chooseAdbPushDocuments(protocol: AdbProtocol, directory: String) {
        if (!isAdbFilesProtocolCurrent(protocol)) {
            showAdbFilesConnectionChanged()
            return
        }
        viewModel.pendingAdbPushLocation = DeviceViewModel.AdbPushLocation(protocol, directory)
        runCatching { adbPushDocumentLauncher.launch(arrayOf("*/*")) }.onFailure {
            viewModel.pendingAdbPushLocation = null
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun isAdbFilesProtocolCurrent(protocol: AdbProtocol): Boolean =
        viewModel.adbProtocol === protocol && protocol.isConnected

    private fun showAdbFilesConnectionChanged() {
        Toast.makeText(this, R.string.adb_device_files_connection_changed, Toast.LENGTH_SHORT).show()
    }

    private fun pullAdbDeviceFile(protocol: AdbProtocol, path: String): Boolean {
        if (!isAdbFilesProtocolCurrent(protocol)) {
            showAdbFilesConnectionChanged()
            return false
        }
        val filename = path.trimEnd('/').substringAfterLast('/').ifEmpty { "adb-pull" }
        val destination = resolveTerminalOutputFile("", filename) ?: return false
        return viewModel.runAdbPull(path, destination, protocol)
    }

    private fun ensureWorkspaceReady(): Boolean {
        if (::workspacePath.isInitialized && workspacePath.exists()) return true
        viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_workspace_permission_needed))
        showPermissionsDialog()
        return false
    }

    private fun importFirmwareFile(uri: Uri) {
        if (!ensureWorkspaceReady()) return
        if (!viewModel.importWorkspaceFile(uri, workspacePath)) Toast.makeText(this, R.string.rev26_import_busy, Toast.LENGTH_LONG).show()
    }

    private var importDialog: androidx.appcompat.app.AlertDialog? = null
    private var importMessage: TextView? = null
    private var importProgress: ProgressBar? = null

    private fun renderWorkspaceImport(state: WorkspaceImportController.State?) {
        if (state == null) { importDialog?.dismiss(); importDialog = null; return }
        if (importDialog == null) {
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(24), dp(12), dp(24), dp(8))
            }
            importMessage = TextView(this).apply { textSize = 14f; setTextColor(getColor(R.color.text_primary)) }
            importProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
            content.addView(importMessage)
            content.addView(importProgress, LinearLayout.LayoutParams(-1, dp(12)).apply { topMargin = dp(20) })
            importDialog = ConnectionUi(this).dialog().setView(ScrollView(this).apply { addView(content) }).setCancelable(false)
                .setNegativeButton(R.string.cancel_upper, null).setPositiveButton(R.string.close_upper, null)
                .createPanel(getString(R.string.layout_sideload_import), R.drawable.ic_nf_import, canClose = false).also { dialog ->
                    dialog.show()
                    dialog.getButton(android.content.DialogInterface.BUTTON_NEGATIVE).setOnClickListener { viewModel.workspaceImport.cancel() }
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener { viewModel.workspaceImport.dismissResult() }
                }
        }
        val detail = when (state.phase) {
            WorkspaceImportController.Phase.COPYING -> if (state.expected != null) {
                getString(R.string.rev26_import_progress_known, formatFileSize(state.copied), formatFileSize(state.expected))
            } else getString(R.string.rev26_import_progress_unknown, formatFileSize(state.copied))
            WorkspaceImportController.Phase.CANCELLING -> getString(R.string.rev26_import_cancelling)
            WorkspaceImportController.Phase.COMPLETED -> getString(R.string.rev11_import_finished, state.target.orEmpty(), formatFileSize(state.copied))
            WorkspaceImportController.Phase.CANCELLED -> getString(R.string.rev26_import_cancelled)
            WorkspaceImportController.Phase.FAILED -> if (state.required != null && state.available != null) {
                getString(R.string.rev26_import_space, formatFileSize(state.required), formatFileSize(state.available))
            } else getString(R.string.rev11_import_failed, state.error.orEmpty())
        }
        importMessage?.text = listOf(state.name, detail).filter { it.isNotBlank() }.joinToString("\n\n")
        importProgress?.apply {
            visibility = if (state.finished) View.GONE else View.VISIBLE
            isIndeterminate = state.expected == null || state.expected == 0L || state.phase == WorkspaceImportController.Phase.CANCELLING
            if (!isIndeterminate) progress = (state.copied.toDouble() * 100 / state.expected!!).toInt().coerceIn(0, 100)
        }
        importDialog?.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.apply {
            visibility = if (state.finished) View.GONE else View.VISIBLE
            isEnabled = state.phase == WorkspaceImportController.Phase.COPYING
        }
        importDialog?.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.visibility = if (state.finished) View.VISIBLE else View.GONE
    }

    private fun queryFileSize(uri: Uri): Long? = runCatching {
        val cursor = contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
            ?: return@runCatching null
        try {
            if (cursor.moveToFirst() && !cursor.isNull(0)) {
                cursor.getLong(0).takeIf { it >= 0L }
            } else {
                null
            }
        } finally {
            cursor.close()
        }
    }.getOrNull()

    private fun queryDisplayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')

    private fun formatFileSize(bytes: Long): String {
        val mb = bytes.toDouble() / 1024.0 / 1024.0
        return "%.2f MB".format(Locale.US, mb)
    }

    private fun checkPermissions() {
        // Welcome/first launch must not force the system settings screen.
        // File operations ask for access at point of use.
        if (PermissionGate.hasStorage(this)) {
            if (!::workspacePath.isInitialized) initWorkspace()
        } else if (::viewModel.isInitialized) {
            // Diagnostics must not depend on MANAGE_EXTERNAL_STORAGE. This private
            // directory survives ordinary app restarts and can be exported through SAF.
            viewModel.configureLogDirectory(File(getExternalFilesDir(null) ?: filesDir, "NekoFlash"))
            viewModel.log("ℹ️ Public workspace is optional; diagnostics use app-private storage.")
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            100 -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    initWorkspace()
                } else {
                    viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: No storage read permission")
                }
            }
            101 -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    viewModel.log("Notification permission granted")
                } else {
                    viewModel.log("⚠️ Notifications are disabled. ForegroundService will still start, but Android may hide the notification.")
                }
            }
        }
    }

    private fun visibleOperationCenterPosition(): Int? =
        if (operationCenterDialog?.isShowing == true) operationCenterScroll.readingPosition() else null

    override fun onPause() {
        pausedOperationCenterPosition = visibleOperationCenterPosition()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        pausedOperationCenterPosition = null
        if (!OnboardingGate.canEnterMain()) {
            redirectToWelcome(intent)
            return
        }
        enableOverlayProtection()
        viewModel.refreshQuickFlashSource()
        viewModel.refreshLocalTerminalHome()
        updateOtgStatus()
        if (PermissionGate.hasStorage(this)) {
            if (!::workspacePath.isInitialized) initWorkspace()
        } else {
            // Permission may be revoked while the activity is backgrounded.
            viewModel.configureLogDirectory(File(getExternalFilesDir(null) ?: filesDir, "NekoFlash"))
        }
    }

    private fun initWorkspace() {
        // Рабочая папка теперь в системной папке «Загрузки»: /sdcard/Download/NekoFlash
        val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        workspacePath = File(downloadsDir, folderName)
        if (!workspacePath.exists() && !workspacePath.mkdirs()) {
            viewModel.configureLogDirectory(File(getExternalFilesDir(null) ?: filesDir, "NekoFlash"))
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_workspace_create_failed, workspaceDisplayPath()))
            return
        }
        viewModel.log(getString(R.string.rev11_workspace_location, workspaceDisplayPath()))
        viewModel.configureLogDirectory(workspacePath)
        updateDeviceOverview()
    }

    /** Человекочитаемый путь рабочей папки для логов и диалогов. */
    @Suppress("SdCardPath")
    private fun workspaceDisplayPath(): String = "/sdcard/Download/$folderName"

    private fun showFileSelector(onFileSelected: (File) -> Unit) {
        if (!::workspacePath.isInitialized || !workspacePath.exists()) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_workspace_select_unavailable))
            showPermissionsDialog()
            return
        }
        val files = workspacePath
            .listFiles()
            ?.filter { it.isFile && it.canRead() && it.length() > 0L && !it.name.startsWith(".nekoflash-") }
            ?.sortedByDescending { it.lastModified() }
            ?.toTypedArray()

        if (files.isNullOrEmpty()) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_workspace_no_files, folderName))
            return
        }
        runOnUiThread {
            ConnectionUi(this).dialog()
                .setItems(files.map { it.name }.toTypedArray()) { _, which ->
                    onFileSelected(files[which])
                }
                .showPanel(getString(R.string.dialog_file_choose_title), R.drawable.ic_device_folder)
        }
    }


    /**
     * Единое меню перезагрузки (BottomSheet). Собирает все варианты reboot
     * в одну панель вместо разбросанных кнопок. Вызывает существующую логику —
     * скрытые кнопки btnReboot* остаются обработчиками той же команды.
     */
    /**
     * A one-time operator review for destructive GUI actions. This never
     * intercepts expert terminal commands, changes protocol semantics,
     * truncates output, or sanitizes the diagnostic journal.
     */
    private fun reviewProfessionalOperation(
        action: ProfessionalOperationReviewPolicy.Action,
        targets: String,
        onConfirmed: () -> Unit,
    ) {
        val label = when (action) {
            ProfessionalOperationReviewPolicy.Action.ERASE -> getString(R.string.pro_review_erase)
            ProfessionalOperationReviewPolicy.Action.FORMAT -> getString(R.string.pro_review_format)
            ProfessionalOperationReviewPolicy.Action.QUICK_FLASH -> getString(R.string.pro_review_flash)
            ProfessionalOperationReviewPolicy.Action.MASS_FLASH -> getString(R.string.pro_review_queue)
        }
        ConnectionUi(this).dialog()
            .setMessage(getString(R.string.pro_review_message, targets))
            .setNegativeButton(R.string.cancel_upper, null)
            .setPositiveButton(R.string.pro_review_execute) { _, _ -> onConfirmed() }
            .showPanel(getString(R.string.pro_review_title, label), R.drawable.ic_panel_warning)
    }

    private fun showRebootMenu() {
        if (viewModel.fastbootProtocol?.isConnected != true) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: No Fastboot connection for reboot")
            return
        }
        val items = listOf(
            R.string.layout_reboot_system to "reboot",
            R.string.layout_reboot_bootloader to "reboot-bootloader",
            R.string.layout_reboot_recovery to "reboot-recovery",
            R.string.layout_reboot_fastbootd to "reboot-fastboot"
        )
        AppPanel(this, R.string.layout_reboot_menu, R.drawable.ic_panel_reboot).apply {
            items.forEach { (label, cmd) ->
                val icon = when (label) {
                    R.string.layout_reboot_system -> R.drawable.ic_nav_home
                    R.string.layout_reboot_bootloader -> R.drawable.ic_nav_settings
                    R.string.layout_reboot_recovery -> R.drawable.ic_panel_reboot
                    else -> R.drawable.ic_nav_flash
                }
                row(getString(label), icon) { viewModel.runFastbootCommand(cmd) }
            }
        }.show()
    }

    private fun activeDiagnosticLogsDirectory(): File =
        viewModel.currentLogFile()?.parentFile
            ?: File(getExternalFilesDir(null) ?: filesDir, "NekoFlash/logs")

    private fun diagnosticEvidenceDirectories(): List<File> = (
        DiagnosticEvidenceArchive.directories(
            listOfNotNull(
                activeDiagnosticLogsDirectory().parentFile,
                File(getExternalFilesDir(null) ?: filesDir, "NekoFlash"),
                File(filesDir, "NekoFlash"),
                if (::workspacePath.isInitialized) workspacePath else null
            )
        ) + File(filesDir, "diagnostics") // Preserve app-private crash evidence.
    ).distinctBy { it.absolutePath }

    @androidx.annotation.VisibleForTesting
    internal fun requestDiagnosticArchive() {
        AppPanel(this, R.string.logs_export_zip, R.drawable.ic_panel_archive).apply {
            text(getString(R.string.panel_transfer))
            info(getString(R.string.panel_export_warning), getString(R.string.logs_export_raw_warning), R.color.log_warning)
            disclosure(R.string.logs_zip_preview, getString(R.string.logs_preview_loading)) { detail ->
                lifecycleScope.launch {
                    val snapshot = withContext(Dispatchers.IO) {
                        runCatching { DiagnosticEvidenceArchive.preview(diagnosticEvidenceDirectories()) }.getOrNull()
                    }
                    if (!detail.isAttachedToWindow) return@launch
                    detail.text = buildString {
                        if (snapshot != null) {
                            append(getString(R.string.logs_preview_summary, snapshot.count, HumanReadable.bytes(snapshot.bytes)))
                            for (name in snapshot.names) append("\n").append(name)
                            val more = snapshot.count - snapshot.names.size
                            if (more > 0) append("\n").append(getString(R.string.logs_preview_more, more))
                        }
                        if (snapshot == null || snapshot.incomplete) {
                            if (isNotEmpty()) append("\n")
                            append(getString(R.string.logs_preview_incomplete))
                        }
                    }
                }
            }
            primary(R.string.logs_export_continue, R.drawable.ic_device_folder) {
                val filename = "NekoFlash-diagnostics-${System.currentTimeMillis()}.zip"
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/zip"
                    putExtra(Intent.EXTRA_TITLE, filename)
                }
                diagnosticZipLauncher.launch(intent)
            }
        }.show()
    }

    private fun exportDiagnosticArchive(uri: Uri) {
        lifecycleScope.launch {
            try {
                // Include the latest operation counters and an explicit export
                // boundary in the evidence before enumerating diagnostic files.
                viewModel.flushDiagnostics("manual-zip-export")
                val exported = withContext(Dispatchers.IO) {
                    val directories = diagnosticEvidenceDirectories()
                    val output = contentResolver.openOutputStream(uri, "w")
                        ?: error("Android did not open the selected ZIP destination")
                    DiagnosticEvidenceArchive.writeDetailed(output, directories)
                }
                if (exported.snapshotConsistent) {
                    viewModel.log("Diagnostic ZIP snapshot exported: ${exported.fileCount} files, SHA-256 manifest included")
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.logs_export_done, exported.fileCount),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    val detail = exported.warnings.joinToString("; ")
                    viewModel.log(DiagnosticLogPolicy.Level.WARNING, "⚠️ Diagnostic ZIP has unverified evidence: $detail")
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.logs_export_incomplete, exported.fileCount, exported.warnings.size),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (error: Exception) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: diagnostic ZIP export failed: ${error.message}")
                Toast.makeText(this@MainActivity, getString(R.string.logs_export_failed, error.message ?: error.javaClass.simpleName), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showReportsMenu() {
        AppPanel(this, R.string.reports_sheet_title, R.drawable.ic_panel_list).apply {
            row(getString(R.string.reports_copy_short_summary), R.drawable.ic_terminal_copy) { copyDiagnosticSummary() }
            row(getString(R.string.logs_export_zip), R.drawable.ic_panel_archive) { requestDiagnosticArchive() }
            row(getString(R.string.reports_open_folder), R.drawable.ic_device_folder) { openReportsFolder() }
            row(getString(R.string.reports_log_actions), R.drawable.ic_panel_activity) { showLogsMenu() }
        }.show()
    }

    private fun showLogsMenu() {
        val compact = viewModel.currentLogFile()
        val trace = viewModel.currentTraceLogFiles().lastOrNull()
        val summaryFile = viewModel.currentSessionSummaryFile()
        val snapshot = viewModel.currentDiagnosticSessionSummary()
        val logsDir = activeDiagnosticLogsDirectory()
        val entries = LogMenuPolicy.entries(logsDir.listFiles())
        val activeNames = activeLogFileNames(summaryFile)
        val oldCount = if (::workspacePath.isInitialized) {
            entries.count { LogMenuPolicy.canDelete(it, activeNames) }
        } else 0

        AppPanel(this, R.string.logs_sheet_title, R.drawable.ic_panel_activity).apply {
            info(getString(R.string.logs_overview_operations, snapshot.operationsSucceeded,
                snapshot.operationsStarted, snapshot.warningCount, snapshot.errorCount),
                getString(R.string.logs_overview_files, entries.size, oldCount))
            row(getString(R.string.logs_current_summary), R.drawable.ic_panel_info) { showCurrentSessionSummaryDialog() }
            row(getString(R.string.logs_export_zip), R.drawable.ic_panel_archive) { requestDiagnosticArchive() }
            section(R.string.panel_log_list)
            if (compact?.isFile == true) {
                row(getString(R.string.logs_current_compact), R.drawable.ic_device_file) {
                    showLogFileActions(LogMenuPolicy.Entry(compact, LogMenuPolicy.Kind.COMPACT))
                }
            }
            if (trace?.isFile == true) {
                row(getString(R.string.logs_current_trace), R.drawable.ic_panel_activity) {
                    showLogFileActions(LogMenuPolicy.Entry(trace, LogMenuPolicy.Kind.TRACE))
                }
            }
            if (summaryFile?.isFile == true) {
                row(getString(R.string.logs_current_json), R.drawable.ic_panel_list) {
                    showLogFileActions(LogMenuPolicy.Entry(summaryFile, LogMenuPolicy.Kind.SESSION_SUMMARY))
                }
            }
            row(getString(R.string.logs_history_count, getString(R.string.logs_history), entries.size),
                R.drawable.ic_panel_layers) { showLogHistoryDialog() }
            row(getString(R.string.logs_open_folder), R.drawable.ic_device_folder) { openLogsFolder() }
            section(R.string.panel_log_tools)
            row(getString(R.string.rev26_terminal_copy), R.drawable.ic_terminal_copy) { copyTerminalOutput() }
            row(getString(R.string.logs_clear_console), R.drawable.ic_panel_terminal,
                detail = getString(R.string.logs_clear_console_detail), destructive = true) {
                viewModel.clearTerminal()
            }
            if (oldCount > 0) {
                row(getString(R.string.logs_history_count, getString(R.string.logs_delete_old), oldCount),
                    R.drawable.ic_panel_trash, destructive = true) { confirmDeleteOldLogs() }
            }
            text(getString(R.string.logs_overview_build, viewModel.currentBuildId()))
        }.show()
    }

    private fun changeTerminalTextSize(delta: Float) {
        val size = (consoleLogAdapter.textSizeSp + delta).coerceIn(TERMINAL_TEXT_SIZE_MIN, TERMINAL_TEXT_SIZE_MAX)
        consoleLogAdapter.textSizeSp = size
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putFloat(PREF_TERMINAL_TEXT_SIZE_SP, size)
        }
        updateTerminalTextSizeLabel()
    }

    private fun updateTerminalTextSizeLabel() {
        val size = consoleLogAdapter.textSizeSp
        findViewById<TextView>(R.id.tvTerminalTextSize).text = getString(R.string.terminal_text_size_value, size.toInt())
        fun zoomButton(id: Int, available: Boolean) {
            findViewById<View>(id).apply {
                isEnabled = available
                alpha = if (available) 1f else 0.4f
            }
        }
        zoomButton(R.id.btnTerminalZoomOut, size > TERMINAL_TEXT_SIZE_MIN)
        zoomButton(R.id.btnTerminalZoomIn, size < TERMINAL_TEXT_SIZE_MAX)
    }

    private fun copyTerminalOutput() {
        copyTerminalOutput(TerminalTranscript.plainText(viewModel.terminalSnapshot()))
    }

    private fun copyTerminalOutput(output: String) {
        if (output.isBlank()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val result = try {
            clipboard.setPrimaryClip(ClipData.newPlainText("NekoFlash terminal", output))
            R.string.rev26_terminal_copied
        } catch (_: RuntimeException) {
            // Android can reject a large Binder transaction. Never silently truncate a command.
            R.string.terminal_clipboard_error
        }
        Toast.makeText(this, result, Toast.LENGTH_LONG).show()
    }

    private fun showSelectableTerminalTranscript() {
        val output = TerminalTranscript.plainText(viewModel.terminalSnapshot())
        if (output.isBlank() || isFinishing || isDestroyed) return

        val transcriptView = TextView(this).apply {
            text = output
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, consoleLogAdapter.textSizeSp)
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(getColor(R.color.text_primary))
            setTextIsSelectable(true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }
        transcriptView.breakStrategy = android.text.Layout.BREAK_STRATEGY_SIMPLE
        transcriptView.hyphenationFrequency = android.text.Layout.HYPHENATION_FREQUENCY_NONE
        val content = android.widget.FrameLayout(this).apply {
            setBackgroundResource(R.drawable.bg_panel_inset)
        }
        fun wrap(enabled: Boolean) {
            (transcriptView.parent as? ViewGroup)?.removeView(transcriptView)
            content.removeAllViews()
            if (enabled) {
                content.addView(transcriptView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            } else {
                content.addView(android.widget.HorizontalScrollView(this).apply {
                    isFillViewport = true
                    addView(transcriptView, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                }, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
        val wrapping = androidx.appcompat.widget.SwitchCompat(this).apply {
            setText(R.string.terminal_wrap)
            setTextColor(getColor(R.color.text_primary))
            minHeight = dp(48)
            isChecked = true
            setOnCheckedChangeListener { _, checked -> wrap(checked) }
        }
        wrap(true)
        AppPanel(this, R.string.terminal_transcript_title, R.drawable.ic_panel_terminal).apply {
            text(getString(R.string.terminal_transcript_select_hint))
            setView(wrapping)
            setView(content)
            primary(R.string.terminal_copy_short, R.drawable.ic_terminal_copy) { copyTerminalOutput(output) }
        }.show()
    }

    @androidx.annotation.VisibleForTesting
    internal fun showCurrentSessionSummaryDialog() {
        val snapshot = viewModel.currentDiagnosticSessionSummary()
        val none = getString(R.string.logs_none)
        val summaryText = buildString {
            appendLine(getString(R.string.logs_summary_build, snapshot.buildId))
            appendLine(getString(R.string.logs_summary_session, snapshot.sessionId))
            appendLine(
                getString(
                    R.string.logs_summary_transport_session,
                    snapshot.activeTransportSessionId ?: none
                )
            )
            appendLine()
            appendLine(
                getString(
                    R.string.logs_summary_messages,
                    snapshot.infoCount,
                    snapshot.successCount,
                    snapshot.warningCount,
                    snapshot.errorCount
                )
            )
            appendLine(
                getString(
                    R.string.logs_summary_operations,
                    snapshot.operationsStarted,
                    snapshot.operationsSucceeded,
                    snapshot.operationsFailed,
                    snapshot.operationsCancelled,
                    snapshot.operationsVerificationPending
                )
            )
            appendLine(getString(R.string.logs_summary_last_operation, snapshot.lastOperation ?: none))
            appendLine(getString(R.string.logs_summary_last_outcome, snapshot.lastOperationOutcome ?: none))
            appendLine(getString(R.string.logs_summary_connection, snapshot.lastConnectionMode ?: none))
            snapshot.lastWarning?.let { appendLine(getString(R.string.logs_summary_last_warning, it)) }
            snapshot.lastError?.let { appendLine(getString(R.string.logs_summary_last_error, it)) }
        }.trim()
        AppPanel(this, R.string.logs_current_summary, R.drawable.ic_panel_activity).apply {
            info(getString(R.string.panel_operation), getString(R.string.panel_session_stats,
                snapshot.operationsSucceeded, snapshot.operationsStarted, snapshot.operationsFailed,
                snapshot.operationsCancelled, snapshot.operationsVerificationPending))
            info(getString(R.string.panel_messages), getString(R.string.panel_message_stats,
                snapshot.infoCount, snapshot.successCount, snapshot.warningCount, snapshot.errorCount))
            text(listOf(
                getString(R.string.logs_summary_connection, snapshot.lastConnectionMode ?: none),
                getString(R.string.logs_summary_last_operation, snapshot.lastOperation ?: none),
                getString(R.string.logs_summary_last_outcome, snapshot.lastOperationOutcome ?: none)
            ).joinToString("\n"))
            snapshot.lastError?.let { info(getString(R.string.panel_error), it, R.color.log_error) }
            snapshot.lastWarning?.let { info(getString(R.string.panel_warning), it, R.color.log_warning) }
            disclosure(R.string.panel_session_ids, listOf(
                getString(R.string.logs_summary_build, snapshot.buildId),
                getString(R.string.logs_summary_session, snapshot.sessionId),
                getString(R.string.logs_summary_transport_session, snapshot.activeTransportSessionId ?: none)
            ).joinToString("\n\n"))
            viewModel.currentSessionSummaryFile()?.let { file ->
                row(getString(R.string.logs_current_json), R.drawable.ic_device_file) {
                    showLogFileActions(LogMenuPolicy.Entry(file, LogMenuPolicy.Kind.SESSION_SUMMARY))
                }
            }
            primary(R.string.copy_upper, R.drawable.ic_terminal_copy) {
                copyTextToClipboard(getString(R.string.logs_clipboard_session_label), summaryText,
                    getString(R.string.logs_session_summary_copied))
            }
        }.show()
    }

    private fun showLogHistoryDialog() {
        val logsDir = activeDiagnosticLogsDirectory()
        val entries = LogMenuPolicy.entries(logsDir.listFiles())
        if (entries.isEmpty()) {
            Toast.makeText(this, getString(R.string.logs_no_files), Toast.LENGTH_SHORT).show()
            return
        }
        val formatter = java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT)
        AppPanel(this, R.string.logs_history, R.drawable.ic_panel_layers).apply {
            entries.forEach { entry ->
                val metadata = listOf(logKindLabel(entry.kind), formatLogFileSize(entry.file.length()),
                    formatter.format(java.util.Date(entry.file.lastModified()))).joinToString(" · ")
                row(entry.file.name, R.drawable.ic_device_file, metadata) { showLogFileActions(entry) }
            }
        }.show()
    }

    private fun showLogFileActions(entry: LogMenuPolicy.Entry) {
        if (!entry.file.isFile) {
            Toast.makeText(this, getString(R.string.logs_no_files), Toast.LENGTH_SHORT).show()
            return
        }
        val activeNames = activeLogFileNames(viewModel.currentSessionSummaryFile())
        val canDelete = LogMenuPolicy.canDelete(entry, activeNames)
        AppPanel(this, R.string.panel_log_tools, R.drawable.ic_device_file).apply {
            text(getString(R.string.logs_entry_summary, logKindLabel(entry.kind),
                entry.file.name, formatLogFileSize(entry.file.length())))
            row(getString(R.string.logs_preview), R.drawable.ic_panel_list) { showLogPreview(entry.file) }
            row(getString(R.string.logs_share_sanitized), R.drawable.ic_panel_share) { shareLogFile(entry.file) }
            row(getString(R.string.logs_copy_path), R.drawable.ic_terminal_copy) {
                copyTextToClipboard(getString(R.string.logs_clipboard_log_label), entry.file.absolutePath,
                    getString(R.string.logs_path_copied))
            }
            if (canDelete) {
                row(getString(R.string.logs_delete_file), R.drawable.ic_panel_trash, destructive = true) {
                    confirmDeleteLogFile(entry)
                }
            } else {
                text(getString(R.string.logs_active_protected))
            }
        }.show()
    }

    private fun showLogPreview(file: File) {
        lifecycleScope.launch {
            val body = withContext(Dispatchers.IO) {
                runCatching { readLogTail(file) }.getOrElse {
                    getString(R.string.logs_read_error, it.message ?: it.javaClass.simpleName)
                }
            }
            val textView = TextView(this@MainActivity).apply {
                text = getString(
                    R.string.logs_preview_content,
                    body,
                    getString(R.string.logs_preview_tail_note)
                )
                setTextColor("#D7DEE8".toColorInt())
                textSize = 11f
                typeface = android.graphics.Typeface.MONOSPACE
                setTextIsSelectable(true)
                setPadding(dp(18), dp(14), dp(18), dp(14))
            }
            AppPanel(this@MainActivity, R.string.logs_preview, R.drawable.ic_device_file).apply {
                text(file.name)
                setView(textView)
                primary(R.string.logs_share_sanitized, R.drawable.ic_panel_share) { shareLogFile(file) }
            }.show()
        }
    }

    private fun readLogTail(file: File, maxBytes: Int = 128 * 1024): String {
        val length = file.length().coerceAtLeast(0L)
        val start = (length - maxBytes).coerceAtLeast(0L)
        val size = (length - start).coerceAtMost(maxBytes.toLong()).toInt()
        val bytes = ByteArray(size)
        java.io.RandomAccessFile(file, "r").use { input ->
            input.seek(start)
            if (size > 0) input.readFully(bytes)
        }
        return (if (start > 0L) "…\n" else "") + bytes.toString(Charsets.UTF_8)
    }

    @Suppress("SdCardPath")
    private fun openLogsFolder() {
        if (!ensureWorkspaceReady()) return
        val logsDir = File(workspacePath, "logs")
        if (!logsDir.exists() && !logsDir.mkdirs()) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: could not create folder logs: ${logsDir.absolutePath}")
            return
        }
        val documentId = "primary:Download/$folderName/logs"
        val treeUri = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", documentId)
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, treeUri)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }
        try {
            viewModel.log(getString(R.string.logs_folder_opened, "/sdcard/Download/$folderName/logs"))
            startActivity(intent)
        } catch (e: Exception) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: could not open DocumentsUI for logs: ${e.message ?: e.javaClass.simpleName}")
            copyTextToClipboard(getString(R.string.logs_clipboard_folder_label), logsDir.absolutePath, getString(R.string.logs_path_copied))
        }
    }

    private fun activeLogFileNames(summaryFile: File?): Set<String> = buildSet {
        viewModel.currentLogFiles().forEach { add(it.name) }
        viewModel.currentTraceLogFiles().forEach { add(it.name) }
        summaryFile?.let { add(it.name) }
    }

    private fun confirmDeleteOldLogs() {
        ConnectionUi(this).dialog()
            .setMessage(getString(R.string.logs_delete_old_message))
            .setPositiveButton(getString(R.string.delete_upper)) { _, _ -> deleteOldLogs() }
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .showPanel(getString(R.string.logs_delete_old_title), R.drawable.ic_panel_trash)
    }

    private fun deleteOldLogs() {
        if (!ensureWorkspaceReady()) return
        val summaryFile = viewModel.currentSessionSummaryFile()
        val activeNames = activeLogFileNames(summaryFile)
        val entries = LogMenuPolicy.entries(File(workspacePath, "logs").listFiles())
        lifecycleScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                entries.count { entry ->
                    LogMenuPolicy.canDelete(entry, activeNames) && runCatching { entry.file.delete() }.getOrDefault(false)
                }
            }
            viewModel.log(getString(R.string.logs_deleted_count, deleted))
            Toast.makeText(this@MainActivity, getString(R.string.logs_deleted_count, deleted), Toast.LENGTH_SHORT).show()
        }
    }

    private fun confirmDeleteLogFile(entry: LogMenuPolicy.Entry) {
        val activeNames = activeLogFileNames(viewModel.currentSessionSummaryFile())
        if (!LogMenuPolicy.canDelete(entry, activeNames)) {
            Toast.makeText(this, getString(R.string.logs_active_protected), Toast.LENGTH_SHORT).show()
            return
        }
        ConnectionUi(this).dialog()
            .setMessage(entry.file.name)
            .setPositiveButton(getString(R.string.delete_upper)) { _, _ ->
                val deleted = runCatching { entry.file.delete() }.getOrDefault(false)
                viewModel.log(if (deleted) "Old log deleted: ${entry.file.name}" else "⚠️ Could not delete log: ${entry.file.name}")
            }
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .showPanel(getString(R.string.logs_delete_file), R.drawable.ic_panel_trash)
    }

    private fun logKindLabel(kind: LogMenuPolicy.Kind): String = getString(
        when (kind) {
            LogMenuPolicy.Kind.COMPACT -> R.string.logs_kind_compact
            LogMenuPolicy.Kind.TRACE -> R.string.logs_kind_trace
            LogMenuPolicy.Kind.SESSION_SUMMARY -> R.string.logs_kind_summary
        }
    )

    private fun formatLogFileSize(bytes: Long): String = when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.2f MiB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.1f KiB", bytes / 1024.0)
        else -> "$bytes B"
    }

    /**
     * Action-first Mi Unlock page: account state, Fastboot precondition and unlock action.
     */
    private fun runMiUnlockFromUi(auth: MiAccountClient.AuthResult) {
        autoShowGuiOperation = true
        val screenRef = WeakReference(this)
        viewModel.runMiUnlock(
            auth = auth,
            onAuthExpired = {
                val screen = screenRef.get()
                if (screen == null || screen.isFinishing || screen.isDestroyed) return@runMiUnlock
                screen.miAuth = null
                screen.miAuthExchangeState = MiAuthExchangeState.IDLE
                android.webkit.CookieManager.getInstance().removeAllCookies(null)
                screen.buildUnlockPage()
                Toast.makeText(screen, screen.getString(R.string.mi_unlock_session_expired), Toast.LENGTH_LONG).show()
            }
        )
    }

    private fun miUnlockRejectionHint(code: Int): Int = when (code) {
        20031 -> R.string.mi_unlock_hint_not_bound
        20033 -> R.string.mi_unlock_hint_not_authorized
        20036 -> R.string.mi_unlock_hint_wait
        20045 -> R.string.mi_unlock_hint_region
        30002 -> R.string.mi_unlock_hint_community
        else -> R.string.mi_unlock_hint_other
    }

    private fun isBootloaderUnlocked(): Boolean =
        viewModel.fastbootDiagnostics.value?.unlocked?.trim()?.equals("yes", ignoreCase = true) == true

    private fun isFastbootConnected(): Boolean =
        viewModel.connectionState.value == DeviceViewModel.ConnectionState.FASTBOOT

    private fun unlockStatusSummary(): String {
        val diagnostics = viewModel.fastbootDiagnostics.value
        val unknown = getString(R.string.device_bool_unknown)
        return getString(
            R.string.mi_unlock_status_summary,
            diagnostics?.product?.takeIf { it.isNotBlank() } ?: unknown,
            diagnostics?.currentSlot?.takeIf { it.isNotBlank() } ?: unknown,
            diagnostics?.unlocked?.takeIf { it.isNotBlank() }?.let(::formatDeviceBoolean) ?: unknown,
            diagnostics?.secure?.takeIf { it.isNotBlank() }?.let(::formatDeviceBoolean) ?: unknown,
        )
    }

    private fun buildUnlockPage() {
        val container = findViewById<android.widget.LinearLayout>(R.id.unlockContainer)
        container.removeAllViews()

        fun title(text: String, color: String = "#E9782B") = android.widget.TextView(this).apply {
            this.text = text
            setTextColor(color.toColorInt())
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(16), dp(6), dp(8))
            letterSpacing = 0f
        }
        fun card(): android.widget.LinearLayout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor("#121A24".toColorInt())
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), "#324052".toColorInt())
            }
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        fun body(text: String, color: String = "#AEB8C5") = android.widget.TextView(this).apply {
            this.text = text
            setTextColor(color.toColorInt())
            textSize = 14f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(dp(2), dp(2), dp(2), dp(6))
        }

        val fastbootReady = isFastbootConnected()
        val unlocked = fastbootReady && isBootloaderUnlocked()
        val lockState = viewModel.fastbootDiagnostics.value?.unlocked?.trim()?.lowercase(Locale.US)
        val lockStateVerified = fastbootReady && (lockState == "yes" || lockState == "no")
        val operationActive = viewModel.operationActive.value == true

        container.addView(title(getString(R.string.mi_unlock_page_title), "#E9782B"))

        container.addView(card().apply {
            addView(body(getString(R.string.mi_unlock_page_subtitle), "#F3F6FA"))
            addView(body(getString(R.string.mi_unlock_data_warning), "#F2B766"))
        })

        container.addView(title(getString(R.string.mi_unlock_account_section)))
        val auth = miAuth
        if (auth == null) {
            container.addView(card().apply {
                val exchanging = miAuthExchangeState == MiAuthExchangeState.LOADING
                val statusMessage = when (miAuthExchangeState) {
                    MiAuthExchangeState.LOADING -> R.string.mi_unlock_exchange_loading
                    MiAuthExchangeState.ERROR -> R.string.mi_unlock_exchange_failed
                    MiAuthExchangeState.IDLE, MiAuthExchangeState.SUCCESS -> R.string.mi_unlock_sign_in_hint
                }
                addView(body(getString(statusMessage), if (exchanging) "#F2B766" else "#F3F6FA"))
                if (exchanging) {
                    addView(ProgressBar(this@MainActivity).apply {
                        isIndeterminate = true
                        contentDescription = getString(R.string.mi_unlock_exchange_loading)
                    })
                } else {
                    addView(MaterialButton(this@MainActivity).apply {
                        minHeight = dp(48)
                        cornerRadius = dp(12)
                        setPadding(dp(16), dp(8), dp(16), dp(8))
                        text = getString(R.string.mi_unlock_sign_in_button)
                        setIconResource(R.drawable.ic_nav_unlock)
                        iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
                        iconTint = ColorStateList.valueOf(getColor(R.color.on_accent))
                        isAllCaps = false
                        letterSpacing = 0f
                        stateListAnimator = null
                        elevation = 0f
                        setTextColor(getColorStateList(R.color.nf_primary_action_text))
                        backgroundTintList = androidx.appcompat.content.res.AppCompatResources.getColorStateList(context, R.color.nf_primary_action_background)
                        setOnClickListener { startMiLogin() }
                    })
                }
            })
            container.addView(title(getString(R.string.mi_unlock_bootloader_section)))
            container.addView(card().apply {
                addView(body(
                    if (fastbootReady) unlockStatusSummary()
                    else getString(R.string.mi_unlock_status_unverified),
                    "#AEB8C5"
                ))
                addView(body(getString(R.string.mi_unlock_data_warning_short), "#F2B766"))
            })
        } else {
            container.addView(card().apply {
                addView(body(getString(R.string.mi_unlock_signed_in, auth.userId), "#69C779"))
                val advanced = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                }
                advanced.addView(body(getString(R.string.mi_unlock_region_zone, auth.region, auth.dataCenterZone, auth.zoneSource), "#AEB8C5"))
                advanced.addView(MaterialButton(this@MainActivity).apply {
                    minHeight = dp(48)
                    cornerRadius = dp(12)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    text = getString(R.string.mi_unlock_change_zone_button)
                    isAllCaps = false
                    letterSpacing = 0f
                    stateListAnimator = null
                    elevation = 0f
                    setTextColor("#F3F6FA".toColorInt())
                    backgroundTintList = androidx.appcompat.content.res.AppCompatResources.getColorStateList(context, R.color.nf_action_tile_background)
                    setOnClickListener {
                        val zoneItems = MiAccountClient.dataCenterZones().toTypedArray()
                        val checked = zoneItems.indexOf(auth.dataCenterZone).coerceAtLeast(0)
                        ConnectionUi(this@MainActivity).dialog()
                            .setSingleChoiceItems(zoneItems, checked) { dialog, which ->
                                val updated = MiAccountClient.withDataCenterZone(auth, zoneItems[which]).copy(zoneSource = "manual")
                                miAuth = updated
                                viewModel.log("🌍 dataCenterZone changed manually: ${updated.dataCenterZone}")
                                dialog.dismiss()
                                buildUnlockPage()
                            }
                            .showPanel(getString(R.string.mi_unlock_zone_title), R.drawable.ic_panel_language)
                    }
                })
                addView(MaterialButton(this@MainActivity).apply {
                    minHeight = dp(48)
                    cornerRadius = dp(12)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    text = getString(R.string.mi_unlock_advanced_options)
                    isAllCaps = false
                    letterSpacing = 0f
                    stateListAnimator = null
                    elevation = 0f
                    setTextColor("#F3F6FA".toColorInt())
                    backgroundTintList = androidx.appcompat.content.res.AppCompatResources.getColorStateList(context, R.color.nf_action_tile_background)
                    setOnClickListener {
                        advanced.isVisible = !advanced.isVisible
                    }
                })
                addView(advanced)
                addView(MaterialButton(this@MainActivity).apply {
                    minHeight = dp(48)
                    cornerRadius = dp(12)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    text = getString(R.string.mi_unlock_sign_out_switch)
                    isAllCaps = false
                    letterSpacing = 0f
                    stateListAnimator = null
                    elevation = 0f
                    setTextColor("#F3F6FA".toColorInt())
                    backgroundTintList = androidx.appcompat.content.res.AppCompatResources.getColorStateList(context, R.color.nf_action_tile_background)
                    setOnClickListener {
                        ConnectionUi(this@MainActivity).dialog()
                            .setMessage(getString(R.string.mi_unlock_sign_out_message, auth.userId, auth.region))
                            .setNegativeButton(getString(R.string.cancel_upper), null)
                            .setPositiveButton(getString(R.string.mi_unlock_sign_out)) { _, _ ->
                                miAuth = null
                                miAuthExchangeState = MiAuthExchangeState.IDLE
                                android.webkit.CookieManager.getInstance().removeAllCookies(null)
                                buildUnlockPage()
                            }
                            .showPanel(getString(R.string.mi_unlock_sign_out_title), R.drawable.ic_nav_unlock)
                    }
                })
            })

            val rejection = viewModel.miUnlockRejection.value
            if (!unlocked && fastbootReady && rejection != null && rejection.transportSessionId != null &&
                rejection.transportSessionId == viewModel.transportSessionId.value &&
                rejection.accountId == auth.userId && rejection.zone == auth.dataCenterZone
            ) {
                container.addView(title(getString(R.string.mi_unlock_server_response), "#F2B766"))
                container.addView(card().apply {
                    addView(body(getString(R.string.mi_unlock_server_result, rejection.product, rejection.code), "#F2B766"))
                    rejection.waitHours?.let {
                        addView(body(getString(R.string.mi_unlock_server_wait_hours, it), "#F3F6FA"))
                    }
                    rejection.serverText?.let { addView(body(it)) }
                    addView(body(getString(miUnlockRejectionHint(rejection.code)), "#F3F6FA"))
                })
            }

            container.addView(title(getString(R.string.mi_unlock_bootloader_section), if (unlocked) "#69C779" else "#E9782B"))
            container.addView(card().apply {
                if (unlocked) {
                    addView(body(getString(R.string.mi_unlock_bootloader_unlocked), "#69C779"))
                    addView(body(unlockStatusSummary(), "#AEB8C5"))
                    addView(body(getString(R.string.mi_unlock_repeat_not_needed), "#F3F6FA"))
                } else {
                    addView(body(getString(R.string.mi_unlock_fastboot_requirement), "#F3F6FA"))
                    addView(body(unlockStatusSummary(), if (fastbootReady) "#AEB8C5" else "#F2B766"))
                    addView(body(getString(R.string.mi_unlock_data_warning_short), "#F2B766"))
                    addView(MaterialButton(this@MainActivity).apply {
                        minHeight = dp(48)
                        cornerRadius = dp(12)
                        setPadding(dp(16), dp(8), dp(16), dp(8))
                        val canRunUnlock = fastbootReady && lockStateVerified && !operationActive
                        text = when {
                            operationActive -> getString(R.string.mi_unlock_operation_running)
                            !fastbootReady -> getString(R.string.mi_unlock_connect_fastboot)
                            !lockStateVerified -> getString(R.string.mi_unlock_status_unverified)
                            else -> getString(R.string.mi_unlock_action)
                        }
                        isAllCaps = false
                        letterSpacing = 0f
                        stateListAnimator = null
                        elevation = 0f
                        isEnabled = canRunUnlock
                        alpha = 1.0f
                        backgroundTintList = androidx.appcompat.content.res.AppCompatResources.getColorStateList(context, R.color.nf_primary_action_background)
                        setTextColor(androidx.appcompat.content.res.AppCompatResources.getColorStateList(context, R.color.nf_primary_action_text))
                        setOnClickListener {
                            if (canRunUnlock) runMiUnlockFromUi(auth)
                        }
                    })
                }
            })
        }
    }

    private fun buildSettingsPage() {
        val container = findViewById<android.widget.LinearLayout>(R.id.settingsContainer)
        container.removeAllViews()

        fun sectionTitle(text: String) = android.widget.TextView(this).apply {
            this.text = text
            setTextColor(getColor(R.color.accent))
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(18), dp(6), dp(8))
            letterSpacing = 0f
        }
        fun card(): android.widget.LinearLayout = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(getColor(R.color.bg_card))
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), getColor(R.color.stroke))
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        fun row(text: String, leadingIcon: Int, sub: String? = null, onClick: () -> Unit) = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            minimumHeight = dp(56)
            contentDescription = listOfNotNull(text, sub).joinToString(". ")
            val ripple = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            if (ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
            setPadding(dp(14), dp(14), dp(12), dp(14))
            addView(android.widget.TextView(this@MainActivity).apply {
                this.text = text
                setTextColor(getColor(R.color.text_primary))
                textSize = 16f
                setCompoundDrawablesRelativeWithIntrinsicBounds(leadingIcon, 0, R.drawable.ic_arrow_right, 0)
                compoundDrawableTintList = ColorStateList.valueOf(getColor(R.color.text_muted))
                compoundDrawablePadding = dp(8)
            })
            if (sub != null) addView(android.widget.TextView(this@MainActivity).apply {
                this.text = sub
                setTextColor(getColor(R.color.text_secondary))
                textSize = 13f
                setPaddingRelative(dp(30), dp(4), 0, 0)
            })
            setOnClickListener { onClick() }
        }

        fun linkRow(iconRes: Int, text: String, sub: String, onClick: () -> Unit) =
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                minimumHeight = dp(72)
                contentDescription = "$text. $sub"
                val ripple = android.util.TypedValue()
                theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
                if (ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
                setPadding(dp(14), dp(14), dp(12), dp(14))

                addView(android.widget.ImageView(this@MainActivity).apply {
                    setImageResource(iconRes)
                    scaleType = android.widget.ImageView.ScaleType.CENTER_INSIDE
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    layoutParams = android.widget.LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                        marginEnd = dp(16)
                    }
                })

                addView(android.widget.LinearLayout(this@MainActivity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(android.widget.TextView(this@MainActivity).apply {
                        this.text = text
                        setTextColor(getColor(R.color.text_primary))
                        textSize = 16f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                    })
                    addView(android.widget.TextView(this@MainActivity).apply {
                        this.text = sub
                        setTextColor(getColor(R.color.text_secondary))
                        textSize = 13f
                        typeface = android.graphics.Typeface.DEFAULT_BOLD
                    })
                })

                setOnClickListener { onClick() }
            }

        container.addView(sectionTitle(getString(R.string.settings_theme)))
        val themeSwitch = layoutInflater.inflate(R.layout.settings_theme_switch, container, false)
            as MaterialButtonToggleGroup
        themeSwitch.check(when (AppTheme.selectedMode(this)) {
            AppTheme.MODE_DARK -> R.id.themeDark
            AppTheme.MODE_WHITE -> R.id.themeLight
            else -> R.id.themeSystem
        })
        themeSwitch.addOnButtonCheckedListener { _, id, checked ->
            if (checked) {
                val mode = when (id) {
                    R.id.themeDark -> AppTheme.MODE_DARK
                    R.id.themeLight -> AppTheme.MODE_WHITE
                    else -> AppTheme.MODE_FOLLOW_SYSTEM
                }
                if (AppTheme.selectedMode(this) != mode) AppTheme.setMode(this, mode)
            }
        }
        container.addView(themeSwitch)

        // ── Система ──
        container.addView(sectionTitle(getString(R.string.settings_section_system)))
        val sysCard = card()
        sysCard.addView(row(getString(R.string.settings_open_language), R.drawable.ic_panel_language) { showLanguageDialog() })
        sysCard.addView(row(getString(R.string.settings_open_permissions), R.drawable.ic_panel_shield) { showPermissionsDialog() })
        sysCard.addView(row(getString(R.string.settings_open_battery), R.drawable.ic_panel_battery) { showBatteryOptimizationDialog() })
        container.addView(sysCard)

        // ── Сервис ──
        container.addView(sectionTitle(getString(R.string.settings_section_service)))
        val svcCard = card()
        svcCard.addView(row(getString(R.string.layout_reports_menu), R.drawable.ic_panel_list) { showReportsMenu() })
        svcCard.addView(row(getString(R.string.settings_import_workspace), R.drawable.ic_device_folder,
            getString(R.string.settings_import_workspace_sub)) { startImportFilePicker() })
        svcCard.addView(row(getString(R.string.settings_clear_workspace), R.drawable.ic_panel_trash,
            getString(R.string.settings_clear_workspace_sub)) { confirmClearWorkspace() })
        svcCard.addView(row(getString(R.string.settings_about), R.drawable.ic_panel_info,
            getString(R.string.settings_about_sub, appVersionName())) { showAboutDialog() })
        container.addView(svcCard)

        // ── Ссылки ──
        container.addView(sectionTitle(getString(R.string.settings_section_links)))
        val linksCard = card()
        linksCard.addView(linkRow(
            R.drawable.ic_brand_github,
            getString(R.string.settings_github),
            getString(R.string.settings_github_sub)
        ) { openExternalLink(GITHUB_URL) })
        linksCard.addView(linkRow(
            R.drawable.ic_brand_telegram,
            getString(R.string.settings_telegram),
            getString(R.string.settings_telegram_sub)
        ) { openExternalLink(TELEGRAM_URL) })
        container.addView(linksCard)
    }

    private fun openExternalLink(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, url.toUri()).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        runCatching { startActivity(intent) }
            .onFailure {
                val message = getString(R.string.settings_link_open_error, url)
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, message)
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
    }

    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: "—"
    } catch (e: Exception) { "—" }

    private fun confirmClearWorkspace() {
        if (!ensureWorkspaceReady()) return
        ConnectionUi(this).dialog()
            .setMessage(getString(R.string.settings_clear_workspace_confirm, workspacePath.absolutePath))
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .setPositiveButton(getString(R.string.settings_clear_workspace_do)) { _, _ ->
                var count = 0
                val cleared = viewModel.runWorkspaceMaintenanceIfIdle {
                    try {
                        workspacePath.listFiles()?.forEach {
                            if (it.isFile && !it.name.startsWith(".nekoflash-") && it.delete()) count++
                        }
                    } catch (error: Exception) {
                        android.util.Log.w("NekoFlash", "Unable to enumerate or delete workspace files", error)
                        viewModel.log("⚠️ Workspace folder was partially cleared: ${error.javaClass.simpleName}")
                    }
                }
                if (cleared) {
                    viewModel.log(resources.getQuantityString(R.plurals.settings_clear_workspace_done, count, count))
                } else {
                    Toast.makeText(this, R.string.rev18_workspace_busy, Toast.LENGTH_LONG).show()
                }
            }
            .showPanel(getString(R.string.settings_clear_workspace), R.drawable.ic_panel_trash)
    }

    private fun showAboutDialog() {
        AppPanel(this, R.string.settings_about, R.drawable.ic_panel_info).apply {
            info(getString(R.string.settings_about_sub, appVersionName()), getString(R.string.settings_about_body))
            info(getString(R.string.panel_risk), getString(R.string.panel_about_warning), R.color.log_warning)
            disclosure(R.string.panel_licenses, getString(R.string.panel_attribution))
        }.show()
    }

    private data class QuickFlashSlotTargetInfo(
        val hasSlots: Boolean?,
        val slotCount: Int
    )

    private fun setupFastbootWorkflowUi() {
        // REV7 binds only proven legacy operations. Old compatibility views remain
        // hidden for existing handlers; neither USB transport nor slot topology
        // is guessed by the GUI.
        val pages = listOf(
            findViewById<View>(R.id.fastbootQuickSection),
            findViewById<View>(R.id.fastbootMassSection)
        )
        val controls = listOf(
            findViewById<View>(R.id.btnFastbootSectionQuick),
            findViewById<View>(R.id.btnFastbootSectionMass)
        )
        // Temporarily hide Tools, retaining its existing controls and handlers.
        // Old saved selection 2 must fall back to Quick, never a blank page.
        findViewById<View>(R.id.btnFastbootSectionTools).visibility = View.GONE
        findViewById<View>(R.id.fastbootToolsSection).visibility = View.GONE
        fun selectSection(index: Int) {
            selectedFastbootSection = index.takeIf { it in pages.indices } ?: 0
            pages.forEachIndexed { n, page -> page.visibility = if (n == selectedFastbootSection) View.VISIBLE else View.GONE }
            controls.forEachIndexed { n, view ->
                val button = view as MaterialButton
                val selected = n == selectedFastbootSection
                button.isSelected = selected
                button.backgroundTintList = ColorStateList.valueOf(getColor(if (selected) R.color.accent else R.color.bg_card))
                button.setTextColor(getColor(if (selected) R.color.on_accent else R.color.text_primary))
                button.strokeWidth = dp(1)
                button.strokeColor = ColorStateList.valueOf(getColor(if (selected) R.color.accent else R.color.stroke))
            }
        }
        controls.forEachIndexed { index, button -> button.setOnClickListener { selectSection(index) } }
        selectSection(selectedFastbootSection)

        val namedPartitions = FLASH_PRESET_PARTITIONS
        val labels = namedPartitions + getString(R.string.flash_rev7_partition_manual)

        fun partitionSelector(spinnerId: Int, manualId: Int, root: View = window.decorView, onChanged: () -> Unit = {}): () -> String? {
            val spinner = root.findViewById<Spinner>(spinnerId)
            val manual = root.findViewById<EditText>(manualId)
            spinner.adapter = ArrayAdapter(this, R.layout.item_fastboot_selection, labels).apply {
                setDropDownViewResource(R.layout.item_fastboot_dropdown)
            }
            spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    manual.visibility = if (position == namedPartitions.size) View.VISIBLE else View.GONE
                    onChanged()
                }
            }
            manual.doAfterTextChanged { onChanged() }
            return {
                val chosen = if (spinner.selectedItemPosition == namedPartitions.size) {
                    manual.text.toString().trim()
                } else {
                    namedPartitions.getOrNull(spinner.selectedItemPosition).orEmpty()
                }
                chosen.takeIf { PARTITION_NAME_PATTERN.matches(it) } ?: run {
                    Toast.makeText(this, getString(R.string.flash_rev7_invalid_target), Toast.LENGTH_SHORT).show()
                    null
                }
            }
        }

        var onQuickPartitionChanged: () -> Unit = {}
        val getQuickPartition = partitionSelector(R.id.spinQuickPartition, R.id.edQuickManualPartition) { onQuickPartitionChanged() }
        massQueueUi = MassFlashQueueUi(
            this, viewModel::moveFlashQueueDraftItem, viewModel::removeFlashQueueDraftItem,
            viewModel::setFlashQueueSlot
        )
        val getMassPartition = partitionSelector(R.id.spinMassPartition, R.id.edMassManualPartition, massQueueUi.header)
        massQueueUi.restoreFormState(restoredMassQueueState)
        restoredMassQueueState = null
        val slotSpinner = findViewById<Spinner>(R.id.spinQuickSlot)
        val slotChoices = listOf(
            null to R.string.flash_rev7_slot_current,
            "a" to R.string.flash_rev7_slot_a,
            "b" to R.string.flash_rev7_slot_b,
            "all" to R.string.flash_rev7_slot_all
        )
        val slotNames = slotChoices.map { (_, label) -> getString(label) }
        slotSpinner.adapter = ArrayAdapter(this, R.layout.item_fastboot_selection, slotNames).apply {
            setDropDownViewResource(R.layout.item_fastboot_dropdown)
        }
        val targetLabel = findViewById<TextView>(R.id.tvQuickTarget)
        fun updateTargetLabel() {
            val selected = findViewById<Spinner>(R.id.spinQuickPartition).selectedItemPosition
            val partition = if (selected == namedPartitions.size) {
                findViewById<EditText>(R.id.edQuickManualPartition).text.toString().trim()
            } else namedPartitions.getOrNull(selected).orEmpty()
            if (!PARTITION_NAME_PATTERN.matches(partition)) {
                targetLabel.setText(R.string.flash_rev7_target_unselected)
                return
            }
            if (FlashOperationDraftPolicy.isExplicitSlotTarget(partition)) {
                targetLabel.text = partition
            } else {
                val slot = slotNames[slotSpinner.selectedItemPosition.coerceIn(slotNames.indices)]
                targetLabel.text = getString(R.string.flash_rev7_target_display, partition, slot)
            }
        }
        onQuickPartitionChanged = { updateTargetLabel() }
        updateTargetLabel()
        slotSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                updateTargetLabel()
            }
        }
        findViewById<View>(R.id.btnQuickSelectImage).setOnClickListener {
            chooseQuickImageSource()
        }
        viewModel.quickFlashSource.observe(this) { state ->
            findViewById<TextView>(R.id.tvQuickSelectedImage).text = when {
                state.checking -> getString(R.string.rev24_source_checking, state.selection?.displayName.orEmpty())
                state.error != null -> state.error
                state.selection != null -> getString(R.string.flash_rev7_file_chosen, state.selection.displayName)
                else -> getString(R.string.flash_rev7_no_image)
            }
            findViewById<View>(R.id.btnQuickExecute).isEnabled = state.ready
        }
        findViewById<View>(R.id.btnQuickExecute).setOnClickListener {
            val partition = getQuickPartition() ?: return@setOnClickListener
            val selection = viewModel.currentQuickFlashSelection() ?: run {
                Toast.makeText(this, R.string.flash_rev7_no_file_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val explicitTarget = FlashOperationDraftPolicy.isExplicitSlotTarget(partition)
            val (slot, slotLabel) = slotChoices.getOrElse(slotSpinner.selectedItemPosition) { slotChoices.first() }
            val chosenSlot = slot.takeUnless { explicitTarget }
            val startQuickFlash = {
                // Re-check the source after the modal review; the executor
                // retains its own independent source/size validation.
                if (viewModel.currentQuickFlashSelection() != selection) {
                    Toast.makeText(this, R.string.pro_review_source_changed, Toast.LENGTH_SHORT).show()
                } else {
                    autoShowGuiOperation = true
                    viewModel.runFlash(partition, selection.source(), chosenSlot, expectedSizeBytes = selection.expectedSizeBytes)
                }
            }
            if (ProfessionalOperationReviewPolicy.requiresReview(
                    ProfessionalOperationReviewPolicy.Action.QUICK_FLASH, listOf(partition), chosenSlot
                )
            ) {
                val displayedSlot = when {
                    explicitTarget -> null
                    chosenSlot == null -> getString(R.string.pro_review_slot_default)
                    else -> getString(slotLabel)
                }
                val summary = ProfessionalOperationReviewPolicy.displayTarget(partition, displayedSlot) +
                    "\n" + selection.displayName + " (" + selection.expectedSizeBytes + " bytes)"
                reviewProfessionalOperation(
                    ProfessionalOperationReviewPolicy.Action.QUICK_FLASH, summary, startQuickFlash
                )
            } else {
                startQuickFlash()
            }
        }
        findViewById<View>(R.id.btnQuickReboot).setOnClickListener { showRebootMenu() }

        val queueExecute = massQueueUi.execute
        var massFlashReviewJob: Job? = null
        fun renderQueue(draft: FlashOperationDraft) = massQueueUi.render(
            draft, viewModel.queueSourceState.value ?: QueueSourceState()
        )
        renderQueue(viewModel.currentFlashOperationDraft())
        viewModel.flashOperationDraft.observe(this) { renderQueue(it) }
        viewModel.queueSourceState.observe(this) { renderQueue(viewModel.currentFlashOperationDraft()) }
        massQueueUi.header.findViewById<View>(R.id.btnMassSelectImage).setOnClickListener {
            chooseImageSource(
                document = { getMassPartition()?.let(::startMassImageDocumentPicker) },
                workspace = {
                    getMassPartition()?.let { partition ->
                        showFileSelector { file -> viewModel.addFlashQueueFile(partition, file) }
                    }
                },
                multipleDocuments = ::startMassBatchImagePicker
            )
        }
        massQueueUi.preview.setOnClickListener {
            showMassFlashQueuePreview(viewModel.currentFlashOperationDraft())
        }
        queueExecute.setOnClickListener {
            val draft = viewModel.currentFlashOperationDraft()
            if (draft.items.isNotEmpty()) {
                val runQueue = {
                    val current = viewModel.currentFlashOperationDraft()
                    if (current != draft) {
                        Toast.makeText(this, R.string.pro_review_source_changed, Toast.LENGTH_SHORT).show()
                    } else {
                        autoShowGuiOperation = true
                        viewModel.executeFlashQueueDraft()
                    }
                }
                val partitions = draft.items.map { it.partition }
                if (ProfessionalOperationReviewPolicy.requiresReview(
                        ProfessionalOperationReviewPolicy.Action.MASS_FLASH, partitions
                    )
                ) {
                    if (massFlashReviewJob?.isActive == true) return@setOnClickListener
                    massFlashReviewJob = lifecycleScope.launch {
                        if (draft.slot != null && viewModel.fastbootProtocol?.isConnected == true) {
                            Toast.makeText(this@MainActivity, R.string.mass_flash_preview_loading, Toast.LENGTH_SHORT).show()
                        }
                        val plan = viewModel.previewFlashQueueDraft(draft)
                        if (viewModel.currentFlashOperationDraft() != draft) {
                            Toast.makeText(this@MainActivity, R.string.pro_review_source_changed, Toast.LENGTH_SHORT).show()
                            return@launch
                        }
                        val shown = massQueueUi.planRows(plan).take(12).joinToString("\n")
                        val remaining = plan.size - 12
                        val more = if (remaining > 0) {
                            "\n" + resources.getQuantityString(R.plurals.pro_review_additional_targets, remaining, remaining)
                        } else ""
                        reviewProfessionalOperation(
                            ProfessionalOperationReviewPolicy.Action.MASS_FLASH,
                            resources.getQuantityString(R.plurals.pro_review_queue_count, plan.size, plan.size) +
                                "\n" + massQueueUi.slotLabel(draft.slot) + "\n" + shown + more,
                            runQueue,
                        )
                    }
                } else {
                    runQueue()
                }
            }
        }

        val toolBlocks = listOf(
            findViewById<View>(R.id.toolBlockInfo),
            findViewById<View>(R.id.toolBlockPartitions),
            findViewById<View>(R.id.toolBlockSlots),
            findViewById<View>(R.id.toolBlockDynamic)
        )
        listOf(R.id.btnShowInfo, R.id.btnShowPartitions, R.id.btnShowSlots, R.id.btnShowDynamic)
            .forEachIndexed { index, id ->
                findViewById<View>(id).setOnClickListener {
                    toolBlocks.forEachIndexed { i, block ->
                        block.visibility = if (index == i) View.VISIBLE else View.GONE
                    }
                }
            }
        fun toolPartition(id: Int): String? {
            val value = findViewById<EditText>(id).text.toString().trim()
            return value.takeIf { PARTITION_NAME_PATTERN.matches(it) } ?: run {
                Toast.makeText(this, R.string.flash_rev7_invalid_target, Toast.LENGTH_SHORT).show()
                null
            }
        }
        findViewById<View>(R.id.btnToolGetvar).setOnClickListener {
            val key = findViewById<EditText>(R.id.edGetvarKey).text.toString().trim()
            if (key.matches(Regex("[A-Za-z0-9._-]{1,64}"))) {
                viewModel.runFastbootCommand("getvar:$key", heavy = false)
            }
        }
        findViewById<View>(R.id.btnToolInventory).setOnClickListener {
            viewModel.refreshFastbootDiagnostics()
        }
        findViewById<View>(R.id.btnToolErase).setOnClickListener {
            toolPartition(R.id.edToolPartition)?.let { partition ->
                reviewProfessionalOperation(
                    ProfessionalOperationReviewPolicy.Action.ERASE,
                    partition,
                ) {
                    autoShowGuiOperation = true
                    viewModel.runFastbootPartitionCommand("erase", partition)
                }
            }
        }
        findViewById<View>(R.id.btnToolFormat).setOnClickListener {
            toolPartition(R.id.edToolPartition)?.let { partition ->
                reviewProfessionalOperation(
                    ProfessionalOperationReviewPolicy.Action.FORMAT,
                    partition,
                ) {
                    autoShowGuiOperation = true
                    viewModel.runFastbootTerminalPlan(listOf(FastbootExecutionStep.Format(partition)))
                }
            }
        }
        findViewById<View>(R.id.btnToolBoot).setOnClickListener {
            showFileSelector { file ->
                autoShowGuiOperation = true
                viewModel.runFastbootDownloadAndRun(file, "boot")
            }
        }
        findViewById<View>(R.id.btnToolSetSlotA).setOnClickListener {
            autoShowGuiOperation = true
            viewModel.setActiveSlotAndVerify("a")
        }
        findViewById<View>(R.id.btnToolSetSlotB).setOnClickListener {
            autoShowGuiOperation = true
            viewModel.setActiveSlotAndVerify("b")
        }
        findViewById<View>(R.id.btnToolInspectLogical).setOnClickListener {
            toolPartition(R.id.edToolLogicalPartition)?.let { viewModel.inspectFastbootLogicalPartition(it) }
        }
    }

    private fun showMassFlashQueuePreview(draft: FlashOperationDraft) {
        if (draft.isEmpty) return
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        adapter.add(getString(R.string.mass_flash_preview_loading))
        val dialog = ConnectionUi(this).dialog()
            .setAdapter(adapter, null)
            .showPanel(getString(R.string.mass_flash_preview_title), R.drawable.ic_panel_list)
        massFlashPreviewDialog = dialog
        val loadJob = lifecycleScope.launch {
            val plan = viewModel.previewFlashQueueDraft(draft)
            val rows = if (viewModel.currentFlashOperationDraft() == draft) {
                listOf(massQueueUi.slotLabel(draft.slot)) + massQueueUi.planRows(plan)
            } else listOf(getString(R.string.pro_review_source_changed))
            adapter.setNotifyOnChange(false)
            adapter.clear()
            adapter.addAll(rows)
            adapter.notifyDataSetChanged()
        }
        dialog.setOnDismissListener {
            loadJob.cancel()
            if (massFlashPreviewDialog === dialog) massFlashPreviewDialog = null
        }
    }

    private fun startDirectFlash(partition: String) {
        chooseQuickFlashSlotTarget(partition) { slot ->
            showFileSelector { file ->
                autoShowGuiOperation = true
                viewModel.runFlash(partition, file, slot)
            }
        }
    }

    private fun chooseQuickFlashSlotTarget(partition: String, onSlotChosen: (String?) -> Unit) {
        val normalized = partition.trim().lowercase(Locale.US)
        if (normalized.isBlank() || FlashOperationDraftPolicy.isExplicitSlotTarget(normalized)) {
            onSlotChosen(null)
            return
        }

        val proto = viewModel.fastbootProtocol
        if (proto?.isConnected != true) {
            // Keep the existing offline flow: allow file selection, then runFlash will
            // report the real Fastboot connection error.
            onSlotChosen(null)
            return
        }

        val snapshotInfo = quickFlashSlotInfoFromSnapshot(normalized)
        when (snapshotInfo.hasSlots) {
            true -> showQuickFlashSlotDialog(normalized, snapshotInfo.slotCount, onSlotChosen)
            false -> onSlotChosen(null)
            null -> probeQuickFlashSlotTarget(normalized, snapshotInfo, onSlotChosen)
        }
    }

    private fun quickFlashBaseName(partition: String): String =
        FastbootPartitionInventory.baseName(partition.substringBefore(':').trim().lowercase(Locale.US))

    private fun quickFlashSlotInfoFromSnapshot(partition: String): QuickFlashSlotTargetInfo {
        val base = quickFlashBaseName(partition)
        val inventory = viewModel.currentFastbootPartitionInventory()
        val diagnostics = viewModel.currentFastbootDiagnostics()
        val slotCount = diagnostics?.slotCount?.trim()?.toIntOrNull()
            ?: inventory?.variables?.get("slot-count")?.trim()?.toIntOrNull()
            ?: 0

        if (inventory?.topology == FastbootPartitionInventory.SlotTopology.LEGACY_A_ONLY) {
            return QuickFlashSlotTargetInfo(hasSlots = false, slotCount = slotCount)
        }

        val familyHasSlot = inventory?.slotFamilies
            ?.entries
            ?.firstOrNull { it.key.equals(base, ignoreCase = true) }
            ?.value
        val entryHasSlot = inventory?.entries
            ?.firstOrNull {
                it.name.equals(base, ignoreCase = true) ||
                    it.baseName.equals(base, ignoreCase = true)
            }
            ?.hasSlot
        val hasSlots = familyHasSlot ?: entryHasSlot
        return QuickFlashSlotTargetInfo(
            hasSlots = hasSlots,
            slotCount = slotCount
        )
    }

    private fun probeQuickFlashSlotTarget(
        partition: String,
        snapshotInfo: QuickFlashSlotTargetInfo,
        onSlotChosen: (String?) -> Unit
    ) {
        val base = quickFlashBaseName(partition)
        lifecycleScope.launch(Dispatchers.IO) {
            val proto = viewModel.fastbootProtocol
            val probedHasSlots = proto
                ?.takeIf { it.isConnected }
                ?.let {
                    runCatching {
                        it.getVar("has-slot:$base")?.trim()?.equals("yes", ignoreCase = true)
                    }.getOrNull()
                }
            val slotCount = if (probedHasSlots == true && proto.isConnected) {
                runCatching { proto.getVar("slot-count")?.trim()?.toIntOrNull() }.getOrNull()
                    ?.takeIf { it > 0 } ?: snapshotInfo.slotCount
            } else snapshotInfo.slotCount

            withContext(Dispatchers.Main) {
                if (probedHasSlots == true) {
                    showQuickFlashSlotDialog(partition, slotCount, onSlotChosen)
                } else {
                    onSlotChosen(null)
                }
            }
        }
    }

    private fun showQuickFlashSlotDialog(
        partition: String,
        slotCount: Int,
        onSlotChosen: (String?) -> Unit
    ) {
        val allLabel = if (slotCount > 1) {
            val lastSlot = ('a'.code + slotCount - 1).toChar()
            getString(R.string.quick_flash_all_slots_range, lastSlot.toString())
        } else {
            getString(R.string.quick_flash_all_slots)
        }
        // Do not mix AlertDialog.setMessage() with setItems() here: on some
        // Android/Material theme combinations the message view can consume the
        // dialog content area and leave the slot choices invisible. Keep the
        // explanatory text and the two target choices in one explicit custom view.
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(4))
        }
        content.addView(TextView(this).apply {
            text = getString(R.string.quick_flash_slot_dialog_message)
            setTextColor("#AEB8C5".toColorInt())
            textSize = 16f
            setPadding(0, dp(4), 0, dp(16))
        })
        val activeSlotButton = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            setText(R.string.quick_flash_active_slot_target)
            isAllCaps = false
            minHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val allSlotsButton = MaterialButton(
            this,
            null,
            com.google.android.material.R.attr.materialButtonOutlinedStyle
        ).apply {
            text = allLabel
            isAllCaps = false
            minHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        val buttonParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            bottomMargin = dp(8)
        }
        content.addView(activeSlotButton, buttonParams)
        content.addView(allSlotsButton, LinearLayout.LayoutParams(buttonParams))

        val dialog = ConnectionUi(this).dialog()
            .setView(content)
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .createPanel(getString(R.string.quick_flash_slot_dialog_title, partition), R.drawable.ic_panel_layers)

        activeSlotButton.setOnClickListener {
            dialog.dismiss()
            onSlotChosen(null)
        }
        allSlotsButton.setOnClickListener {
            dialog.dismiss()
            onSlotChosen("all")
        }
        dialog.show()
    }

    private fun showManualQuickFlashTargetDialog() {
        val input = EditText(this).apply {
            minHeight = dp(48)
            setPaddingRelative(dp(16), dp(8), dp(16), dp(8))
            hint = getString(R.string.quick_flash_manual_hint)
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
        }
        ConnectionUi(this).dialog()
            .setView(input)
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .setPositiveButton(getString(R.string.continue_upper)) { _, _ ->
                val partition = input.text?.toString()?.trim().orEmpty()
                if (!PARTITION_NAME_PATTERN.matches(partition)) {
                    viewModel.log("❌ Invalid Fastboot partition name: $partition")
                    return@setPositiveButton
                }
                startDirectFlash(partition)
            }
            .showPanel(getString(R.string.quick_flash_manual_title), R.drawable.ic_panel_terminal)
    }

    private fun refreshDeviceDataFromUi() {
        viewModel.refreshFastbootDiagnostics()
        deviceOverviewHandler.removeCallbacks(shortDeviceOverviewRefresh)
        deviceOverviewHandler.removeCallbacks(finalDeviceOverviewRefresh)
        deviceOverviewHandler.postDelayed(shortDeviceOverviewRefresh, 800L)
        deviceOverviewHandler.postDelayed(finalDeviceOverviewRefresh, 2500L)
    }



    private fun isOpenReportsCommand(rawLower: String): Boolean {
        return rawLower == "reports" ||
            rawLower == "open reports" ||
            rawLower == "open-reports" ||
            rawLower == "reports open" ||
            rawLower == "report folder" ||
            rawLower == "reports folder" ||
            rawLower == "adb reports" ||
            rawLower == "fastboot reports"
    }

    private fun copyDiagnosticSummary() {
        val inventory = viewModel.currentFastbootPartitionInventory()
        val fastboot = viewModel.currentFastbootDiagnostics()
        val adb = viewModel.currentAdbDiagnostics()
        val state = viewModel.connectionState.value ?: DeviceViewModel.ConnectionState.NONE
        val text = buildString {
            appendLine("NekoFlash: ${viewModel.currentBuildId()}")
            appendLine("Session ID: ${viewModel.currentTransportSessionId() ?: "none"}")
            appendLine("Mode: $state")
            appendLine("Connection: ${viewModel.currentConnectionInfo() ?: "none"}")
            appendLine("Fastboot session: ${fastboot?.sessionState ?: "none"}")
            appendLine("Fastboot broken reason: ${fastboot?.brokenReasonCode ?: "none"}")
            appendLine("ADB peer: ${adb?.peerMode ?: "none"}")
            appendLine("ADB dispatcher: running=${adb?.dispatcherRunning ?: false}, queue=${adb?.queuedPackets ?: 0}, packets=${adb?.packetsRead ?: 0}, failures=${adb?.readerFailures ?: 0}")
            appendLine("Topology: ${inventory?.topology ?: "unknown"}")
            appendLine("Inventory: ${inventory?.entries?.size ?: 0} partitions, warnings=${inventory?.warnings?.size ?: 0}")
        }.trim()
        copyTextToClipboard(
            getString(R.string.diagnostic_summary_clipboard_label),
            text,
            getString(R.string.reports_short_summary_copied)
        )
    }


    private fun openReportsFolder() {
        if (!ensureWorkspaceReady()) return
        val reportsDir = File(workspacePath, "reports")
        if (!reportsDir.exists() && !reportsDir.mkdirs()) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: could not create folder reports: ${reportsDir.absolutePath}")
            return
        }

        val documentId = "primary:Download/$folderName/reports"
        val treeUri = DocumentsContract.buildTreeDocumentUri("com.android.externalstorage.documents", documentId)
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            putExtra(DocumentsContract.EXTRA_INITIAL_URI, treeUri)
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
            )
        }

        try {
            viewModel.log(
                getString(R.string.reports_folder_opening, "${workspaceDisplayPath()}/reports")
            )
            startActivity(intent)
        } catch (e: Exception) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: could not open DocumentsUI for reports: ${e.message ?: e.javaClass.simpleName}")
            copyTextToClipboard(
                getString(R.string.reports_clipboard_label),
                reportsDir.absolutePath,
                getString(R.string.reports_path_copied)
            )
        }
    }

    private fun shareGenericFile(file: File, mimeType: String, subject: String): Boolean {
        return try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_SUBJECT, subject)
                putExtra(Intent.EXTRA_TEXT, getString(R.string.share_file_text, file.name))
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newUri(contentResolver, file.name, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.share_file_chooser)))
            true
        } catch (e: Exception) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: could not send file: ${e.message ?: e.javaClass.simpleName}")
            false
        }
    }

    private fun shareLogFile(file: File) {
        lifecycleScope.launch {
            val sanitized = try {
                withContext(Dispatchers.IO) {
                    SanitizedLogShare.create(
                        source = file,
                        outputDir = File(cacheDir, "shared-logs"),
                        scope = ReportSanitizer.Scope(
                            workspace = if (::workspacePath.isInitialized) workspacePath
                                else File(getExternalFilesDir(null) ?: filesDir, "NekoFlash"),
                            logFile = file,
                            packageName = packageName
                        )
                    )
                }
            } catch (e: Exception) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, "ERROR: could not prepare a sanitized log copy: ${e.message ?: e.javaClass.simpleName}")
                return@launch
            }

            viewModel.log(getString(R.string.logs_sanitized_share_created))
            if (
                shareGenericFile(
                    sanitized,
                    "text/plain",
                    getString(R.string.logs_sanitized_share_subject)
                )
            ) {
                // ACTION_SEND does not report when the receiving app has finished reading.
                // Keep the cache file briefly, then remove it; stale files are also
                // cleaned on every subsequent share.
                Handler(Looper.getMainLooper()).postDelayed(
                    { sanitized.delete() },
                    15L * 60L * 1000L
                )
            } else {
                sanitized.delete()
            }
        }
    }

    private fun copyTextToClipboard(label: String, text: String, logMessage: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
        viewModel.log(logMessage)
    }


    private fun enableOverlayProtection() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                window.setHideOverlayWindows(true)
                if (!overlayProtectionLogged) {
                    viewModel.log(getString(R.string.overlay_protection_enabled))
                    overlayProtectionLogged = true
                }
            } catch (e: Exception) {
                if (!overlayProtectionLogged) {
                    viewModel.log(getString(R.string.overlay_protection_error, e.message ?: e.javaClass.simpleName))
                    overlayProtectionLogged = true
                }
            }
        } else if (!overlayProtectionLogged) {
            viewModel.log(getString(R.string.overlay_protection_unsupported))
            overlayProtectionLogged = true
        }
    }

    private fun showPermissionsDialog() {
        val notifications = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            getString(R.string.permission_status_not_required)
        } else if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            getString(R.string.permission_status_granted)
        } else {
            getString(R.string.permission_status_not_granted)
        }

        val storage = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (Environment.isExternalStorageManager()) getString(R.string.permission_status_granted) else getString(R.string.permission_status_not_granted)
        } else {
            if (checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) getString(R.string.permission_status_granted) else getString(R.string.permission_status_not_granted)
        }

        val powerManager = getSystemService(PowerManager::class.java)
        val battery = if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            getString(R.string.permission_status_granted)
        } else {
            getString(R.string.permission_status_optional)
        }

        val overlay = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            getString(R.string.permission_status_enabled)
        } else {
            getString(R.string.permission_status_not_supported)
        }

        val needsStorage = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()
        AppPanel(this, R.string.dialog_permissions_title, R.drawable.ic_panel_shield).apply {
            info(getString(R.string.panel_storage), storage)
            info(getString(R.string.panel_notifications), notifications)
            info(getString(R.string.panel_power), battery)
            info(getString(R.string.panel_overlay), overlay)
            disclosure(R.string.panel_access_detail, getString(R.string.permissions_dialog_message))
            primary(if (needsStorage) R.string.panel_storage_settings else R.string.open_app_settings_upper,
                R.drawable.ic_nav_settings) {
                // An explicit file operation may need MANAGE_EXTERNAL_STORAGE.
                // Prefer the exact Android special-access page, then fall back.
                val requests = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    !Environment.isExternalStorageManager()
                ) {
                    listOf(
                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = "package:$packageName".toUri()
                        },
                        Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = "package:$packageName".toUri()
                        }
                    )
                } else {
                    listOf(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = "package:$packageName".toUri()
                    })
                }
                val launched = requests.any { request ->
                    runCatching { startActivity(request) }.isSuccess
                }
                if (!launched) viewModel.log(getString(
                    R.string.app_settings_open_error, "Android settings unavailable"
                ))
            }
        }.show()
    }

    private fun logBatteryOptimizationState() {
        val powerManager = getSystemService(PowerManager::class.java)
        if (!powerManager.isIgnoringBatteryOptimizations(packageName)) {
            viewModel.log(DiagnosticLogPolicy.Level.WARNING, getString(R.string.battery_long_operation_hint))
        }
    }

    private fun showBatteryOptimizationDialog() {
        val powerManager = getSystemService(PowerManager::class.java)
        if (powerManager.isIgnoringBatteryOptimizations(packageName)) {
            viewModel.log(getString(R.string.battery_optimization_already_disabled))
            return
        }

        AppPanel(this, R.string.dialog_battery_title, R.drawable.ic_panel_battery).apply {
            text(getString(R.string.battery_optimization_message))
            primary(R.string.panel_battery_button, R.drawable.ic_nav_settings) { requestDisableBatteryOptimization() }
        }.show()
    }

    @android.annotation.SuppressLint("BatteryLife")
    private fun requestDisableBatteryOptimization() {
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = "package:$packageName".toUri()
            })
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Exception) {
                viewModel.log(getString(R.string.battery_optimization_open_error, e.message ?: e.javaClass.simpleName))
            }
        }
    }


    private fun applySavedLanguage() {
        val tag = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(PREF_LANGUAGE_TAG, "") ?: ""
        AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(tag))
    }

    private fun showLanguageDialog() {
        val options = arrayOf(
            getString(R.string.language_system),
            getString(R.string.language_russian),
            getString(R.string.language_english)
        )
        val tags = arrayOf("", "ru", "en")
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val currentTag = prefs.getString(PREF_LANGUAGE_TAG, "") ?: ""
        val checked = tags.indexOf(currentTag).takeIf { it >= 0 } ?: 0

        ConnectionUi(this).dialog()
            .setSingleChoiceItems(options, checked) { dialog, which ->
                val selectedTag = tags[which]
                prefs.edit { putString(PREF_LANGUAGE_TAG, selectedTag) }
                AppCompatDelegate.setApplicationLocales(LocaleListCompat.forLanguageTags(selectedTag))
                dialog.dismiss()
                viewModel.log(getString(R.string.language_changed))
                recreate()
            }
            .showPanel(getString(R.string.language_dialog_title), R.drawable.ic_panel_language)
    }

    // ─── UI ──────────────────────────────────────────────────────────────────


    private fun adbBannerProperty(banner: String, property: String): String? {
        val marker = "$property="
        val after = banner.substringAfter(marker, "")
        return after.substringBefore(';').trim().takeIf { it.isNotEmpty() }
    }

    private fun formatDeviceBoolean(value: String): String = when (value.trim().lowercase(Locale.US)) {
        "yes", "true", "1" -> getString(R.string.device_bool_yes)
        "no", "false", "0" -> getString(R.string.device_bool_no)
        "", "unknown" -> getString(R.string.device_bool_unknown)
        else -> value
    }

    @Suppress("SdCardPath")
    private fun updateDeviceOverview() {
        val activeAdb = viewModel.adbProtocol?.takeIf { it.isConnected }
        val fastbootConnected = viewModel.fastbootProtocol?.isConnected == true
        val connected = activeAdb != null || fastbootConnected
        val diagnostics = if (fastbootConnected) viewModel.currentFastbootDiagnostics() else null
        val inventory = if (fastbootConnected) viewModel.currentFastbootPartitionInventory() else null
        val connectionInfo = if (connected) viewModel.currentConnectionInfo() else null
        val modeText = connectionStatusPresentation().first.removePrefix("● ")
        val adbBanner = activeAdb?.currentDiagnostics()?.remoteBanner
        val card = findViewById<View>(R.id.cardHomeDeviceInfo)
        ViewCompat.replaceAccessibilityAction(card, AccessibilityNodeInfoCompat.AccessibilityActionCompat.ACTION_CLICK,
            getString(if (homeDetailsExpanded) R.string.home_hide_details else R.string.home_advanced_information), null)
        findViewById<View>(R.id.homeDetailsArrow).rotation = if (homeDetailsExpanded) 180f else 0f
        findViewById<View>(R.id.homeAdvancedInfo).isVisible = homeDetailsExpanded
        val fastbootProduct = diagnostics?.product ?: inventory?.product
        val usbProductName = if (connected && activeAdb?.isWireless != true) {
            extractConnectionField(connectionInfo, "Device")?.takeUnless { it.startsWith("/dev/") }
        } else null
        val product = fastbootProduct ?: adbBanner?.let { adbBannerProperty(it, "ro.product.model") } ?: usbProductName
        val slot = when (inventory?.topology) {
            FastbootPartitionInventory.SlotTopology.LEGACY_A_ONLY -> getString(R.string.device_topology_legacy)
            FastbootPartitionInventory.SlotTopology.A_B ->
                diagnostics?.currentSlot ?: getString(R.string.device_slot_current_unknown)
            FastbootPartitionInventory.SlotTopology.UNKNOWN, null -> diagnostics?.currentSlot ?: "—"
        }
        val unlocked = diagnostics?.unlocked?.let(::formatDeviceBoolean) ?: "—"
        val maxDownload = diagnostics?.maxDownloadSizeRaw?.let { raw ->
            val bytes = diagnostics.maxDownloadSizeBytes
            if (bytes != null && bytes > 0L) "$raw / ${formatFileSize(bytes)}" else raw
        } ?: "—"

        val serialno = diagnostics?.serialno?.let { getString(R.string.device_extra_serial, it) } ?: ""
        val slotExtra = buildString {
            if (inventory?.topology != FastbootPartitionInventory.SlotTopology.LEGACY_A_ONLY) {
                diagnostics?.slotCount?.let { append(getString(R.string.device_extra_slot_count, it)) }
                diagnostics?.slotSuffix?.let { append(getString(R.string.device_extra_slot_suffix, it)) }
            }
        }
        val slotDisplay = if (slotExtra.isNotBlank()) "$slot$slotExtra" else slot
        val vbl = diagnostics?.versionBootloader?.let {
            getString(R.string.device_extra_bootloader_version, it)
        } ?: ""

        val actualCodename = adbBanner?.let { adbBannerProperty(it, "ro.product.device") }
            ?: fastbootProduct
        val actualAndroid = if (
            activeAdb?.peerMode == AdbProtocol.PeerMode.DEVICE &&
            viewModel.connectionState.value == DeviceViewModel.ConnectionState.ADB
        ) {
            viewModel.adbAndroidRelease.value
                ?: adbBanner?.let { adbBannerProperty(it, "ro.build.version.release") }
        } else null
        findViewById<TextView>(R.id.tvHomeCodename).text = actualCodename?.let {
            getString(R.string.home_codename_value, it)
        } ?: getString(R.string.home_codename_unknown)
        findViewById<TextView>(R.id.tvDeviceAndroidValue).text = actualAndroid?.let {
            getString(R.string.home_android_value, it)
        } ?: getString(R.string.home_android_unknown)
        val idle = (viewModel.connectionState.value ?: DeviceViewModel.ConnectionState.NONE) == DeviceViewModel.ConnectionState.NONE
        findViewById<TextView>(R.id.tvDeviceModeValue).text = if (!connected && idle) {
            getString(R.string.home_connect_hint)
        } else {
            getString(R.string.device_mode_value, modeText)
        }
        findViewById<TextView>(R.id.tvDeviceProductValue).text = product ?: getString(R.string.layout_model_empty)
        findViewById<TextView>(R.id.tvDeviceSlotValue).text =
            getString(R.string.device_slot_value, slotDisplay)
        findViewById<TextView>(R.id.tvDeviceUnlockedValue).text =
            getString(R.string.device_bootloader_value, unlocked + vbl)
        val maxFetch = diagnostics?.maxFetchSizeRaw?.let { raw ->
            val bytes = diagnostics.maxFetchSizeBytes
            if (bytes != null && bytes > 0L) "$raw / ${formatFileSize(bytes)}" else raw
        }
        val superPart = diagnostics?.superPartitionName?.let {
            getString(R.string.device_extra_super, it)
        } ?: ""
        val inventoryPart = inventory?.let { snapshot ->
            val normal = snapshot.entries.count { it.risk == FastbootPartitionInventory.RiskTier.NORMAL }
            val advanced = snapshot.entries.count { it.risk == FastbootPartitionInventory.RiskTier.ADVANCED }
            val critical = snapshot.entries.count { it.risk == FastbootPartitionInventory.RiskTier.CRITICAL }
            val logical = snapshot.entries.count { it.storage == FastbootPartitionInventory.StorageKind.LOGICAL }
            val physical = snapshot.entries.count { it.storage == FastbootPartitionInventory.StorageKind.PHYSICAL }
            val incomplete = snapshot.entries.count { it.missingFields.isNotEmpty() }
            getString(
                R.string.device_inventory_summary,
                snapshot.entries.size,
                normal,
                advanced,
                critical,
                physical,
                logical,
                incomplete
            )
        } ?: ""
        findViewById<TextView>(R.id.tvDeviceMaxDownloadValue).text = getString(
            R.string.device_max_download_value,
            maxDownload,
            maxFetch?.let { getString(R.string.device_extra_fetch, it) } ?: "",
            superPart,
            inventoryPart
        )
        val session = (if (connected) viewModel.currentTransportSessionId() else null) ?: "—"
        val transportInfo = connectionInfo
            ?.split(" | ")
            ?.drop(1)
            ?.joinToString(" • ")
            ?.ifBlank { null }
            ?: "—"
        findViewById<TextView>(R.id.tvDeviceWorkspaceValue).apply {
            isVisible = connected
            setText(if (activeAdb?.isWireless == true) R.string.home_link_wifi else R.string.home_link_usb)
        }
        findViewById<TextView>(R.id.tvDeviceTransportDetails).text = getString(
            R.string.device_transport_value,
            transportInfo + serialno,
            session
        )
    }



    private fun extractConnectionField(info: String?, field: String): String? {
        if (info.isNullOrBlank()) return null
        val marker = "$field:"
        val start = info.indexOf(marker)
        if (start < 0) return null
        val after = info.substring(start + marker.length).trim()
        return after.substringBefore("|").trim().ifBlank { null }
    }

    private fun restoreWindowState(savedInstanceState: Bundle?) {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val target = sanitizeWindow(
            savedInstanceState?.getString(STATE_SELECTED_WINDOW)
                ?: prefs.getString(PREF_LAST_WINDOW, "home")
        )
        restoringWindowState = true
        try {
            switchTab(target)
        } finally {
            restoringWindowState = false
        }
        if (target == "unlock") buildUnlockPage()
    }

    private fun sanitizeWindow(value: String?): String = when (value) {
        "home", "fastboot", "adb", "unlock", "settings" -> value
        else -> "home"
    }

    private fun openConsole(requestCommandFocus: Boolean) {
        consoleDockController.open(requestCommandFocus = requestCommandFocus)
    }

    private fun initializeOperationCenterDialog() {
        // Reuse the existing progress views and listeners without leaving a
        // permanent operation card on Home. This is a contextual GUI-only sheet.
        val parent = cardOperationCenter.parent as? ViewGroup ?: return
        parent.removeView(cardOperationCenter)
        operationCenterDialog = BottomSheetDialog(this).apply {
            setContentView(cardOperationCenter)
            // The card owns the rounded surface. A second elevated Material sheet
            // under it leaves square corners and a grey overlay in dark mode.
            (cardOperationCenter.parent as? View)?.apply {
                background = null
                elevation = 0f
            }
            behavior.skipCollapsed = true
            behavior.isDraggable = false
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
            setOnShowListener {
                operationCenterScroll.restoreReadingPosition(operationCenterRestoredPosition)
                operationCenterRestoredPosition = 0
            }
        }
    }

    private fun openOperationCenter() {
        if (isFinishing || isDestroyed) return
        if (viewModel.operationActive.value != true && operationProgressForUi(viewModel.operationProgress.value) == null) return
        operationCenterDialog?.let { if (!it.isShowing) it.show() }
    }

    private fun requestOperationCancelFromUi() {
        if (viewModel.operationActive.value != true || operationCancelRequested) return
        operationCancelRequested = true
        operationCenterScroll.restoreReadingPosition(0)
        updateOperationCenter(viewModel.logSnapshot())
        renderOperationProgressUi(viewModel.operationProgress.value)
        viewModel.cancelActiveOperation()
    }

    private fun restoreFinishedOperationUiIfNeeded() {
        if (!hideRestoredTerminalResultOnColdLaunch) return
        val progress = viewModel.operationProgress.value
        if (!OperationResultRestorePolicy.hideOldFinishedResult(
                coldLaunch = hideRestoredTerminalResultOnColdLaunch,
                activeOperation = viewModel.operationActive.value == true,
                finishedResult = progress?.finished == true
            )
        ) return

        // Hide the old on-screen result only. DeviceViewModel retains the exact
        // persisted VERIFY_PENDING/SUCCESS/FAILURE and unmodified diagnostic logs.
        operationStoredProgressHidden = true
        operationHiddenProgressFingerprint = operationProgressFingerprint(progress)
        operationStripDismissedSignature = operationProgressSignature(progress)
        hideRestoredTerminalResultOnColdLaunch = false
    }

    private fun operationProgressForUi(
        rawProgress: DeviceViewModel.OperationProgress?
    ): DeviceViewModel.OperationProgress? =
        if (operationStoredProgressHidden) null else rawProgress

    private fun switchTab(tab: String) {
        when (tab) {
            "reports" -> {
                showReportsMenu()
                return
            }
        }

        val target = sanitizeWindow(tab)
        tabController.switchTab(target)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putString(PREF_LAST_WINDOW, tabController.selectedWindow)
        }

        // The unified Console is a persistent Bottom Sheet, never a separate page.
        findViewById<View>(R.id.consolePanel).visibility = View.VISIBLE
    }


    /**
     * Обновляет OTG-индикатор. Прямого API «OTG вкл/выкл» в Android нет, поэтому
     * статус выводится косвенно: поддержка USB Host (железо) + наличие устройств
     * в deviceList. Если OTG отключён в системе, deviceList пуст даже при кабеле —
     * пользователь видит подсказку включить OTG.
     */
    private fun showUsbPanel() {
        // Read the live Android USB inventory; never infer actual Fastbootd/ADB
        // mode from vendor IDs or select an arbitrary target on reconnect.
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density + 0.5f).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        val controls = ConnectionUi(this)
        root.addView(controls.header(R.string.shell_usb_details_title, R.drawable.ic_connection_usb) {
            dialog.dismiss()
        })
        val filesButton = controls.action(R.string.adb_device_files, true, R.drawable.ic_device_folder) {
            dialog.dismiss()
            openAdbDeviceFiles()
        }
        root.addView(filesButton)
        val filesHint = controls.label(R.string.connection_file_mode)
        root.addView(filesHint)
        root.addView(controls.action(R.string.adb_wifi_title, icon = R.drawable.ic_wifi) {
            dialog.dismiss()
            openAdbWifiDialog()
        })
        fun updateFileAction() {
            val available = viewModel.adbProtocol?.let {
                it.isConnected && it.peerMode != AdbProtocol.PeerMode.SIDELOAD
            } == true
            filesButton.isEnabled = available
            filesHint.isVisible = !available
        }
        updateFileAction()
        viewModel.connectionState.observe(dialog) { updateFileAction() }
        viewModel.adbPeerMode.observe(dialog) { updateFileAction() }
        val details = TextView(this).apply {
            textSize = 14f
            setTextColor(getColor(R.color.text_secondary))
            setPadding(0, dp(12), 0, dp(12))
            text = buildString {
                append(getString(R.string.shell_usb_mode, connectionStatusPresentation().first))
                append('\n')
                append(getString(R.string.shell_usb_otg, tvOtgStatus?.text?.toString().orEmpty()))
                append('\n')
                val devices = try { usbManager.deviceList.values.toList() } catch (_: SecurityException) { emptyList() }
                val candidates = UsbDeviceInspector.findAllCandidates(devices, includeGenericFastboot = true)
                append(getString(R.string.shell_usb_devices_count, devices.size))
                append("\n")
                append(UsbScanDiagnostics.explain(usbScanEvidence(devices, candidates)))
                devices.forEachIndexed { index, device ->
                    val entryNumber: Int = index + 1
                    append("\n\n")
                    append(getString(R.string.shell_usb_device_entry, entryNumber, device.vendorId, device.productId))
                    append("\n")
                    append(getString(R.string.shell_usb_permission,
                        if (runCatching { usbManager.hasPermission(device) }.getOrDefault(false))
                            getString(R.string.shell_usb_yes) else getString(R.string.shell_usb_no)))
                    append("\n")
                    append(getString(R.string.shell_usb_interfaces, device.interfaceCount))
                    for (i in 0 until device.interfaceCount) {
                        val iface = device.getInterface(i)
                        append("\n  interface[$i] class=${iface.interfaceClass}/${iface.interfaceSubclass}/${iface.interfaceProtocol} endpoints=${iface.endpointCount}")
                    }
                    val deviceCandidates = candidates.filter { it.device.deviceId == device.deviceId }
                    if (deviceCandidates.isEmpty()) {
                        append("\n  ADB/Fastboot bulk interface: not exposed")
                    } else {
                        deviceCandidates.forEach { candidate ->
                            append("\n  ${candidate.mode.label} ${candidate.matchKind.label}: ")
                            append(candidate.displaySubtitle())
                        }
                    }
                }
            }
        }
        details.visibility = View.GONE
        root.addView(controls.action(R.string.shell_usb_refresh) {
            dialog.dismiss()
            updateOtgStatus()
            scanForDevices()
        })
        root.addView(controls.action(R.string.connection_usb_details, icon = R.drawable.ic_expand_more) {
            details.isVisible = !details.isVisible
        })
        root.addView(details)
        root.addView(controls.action(R.string.shell_usb_diagnostics, icon = R.drawable.ic_nf_reports) {
            dialog.dismiss()
            showLogsMenu()
        })
        dialog.setContentView(ScrollView(this).apply { addView(root) })
        dialog.show()
    }

    private fun updateOtgStatus() {
        val tv = tvOtgStatus ?: return
        if (viewModel.connectionState.value == DeviceViewModel.ConnectionState.ERROR &&
            viewModel.currentTransportSessionId()?.startsWith("wifi-adb-") == true) {
            tv.setText(if (viewModel.adbProtocol?.isWireless == true) R.string.adb_wifi_lost_short
                else R.string.adb_wifi_failed_short)
            tv.setTextColor(getColor(R.color.log_warning))
            return
        }
        if (viewModel.adbProtocol?.let { it.isWireless && it.isConnected } == true) {
            tv.setText(R.string.home_link_wifi)
            tv.setTextColor(getColor(R.color.text_secondary))
            return
        }
        if (!packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_USB_HOST)) {
            tv.text = getString(R.string.shell_usb_compact_unsupported)
            tv.setTextColor(getColor(R.color.log_error))
            return
        }
        val hasDevices = try { usbManager.deviceList.isNotEmpty() } catch (_: Exception) { false }
        if (hasDevices) {
            tv.text = getString(R.string.shell_usb_compact_active)
            tv.setTextColor(getColor(R.color.log_success))
        } else {
            tv.text = getString(R.string.shell_usb_compact_idle)
            tv.setTextColor(getColor(R.color.text_secondary))
        }
    }

    private fun connectionStatusPresentation(): Pair<String, Int> {
        val transport = when (viewModel.connectionState.value ?: DeviceViewModel.ConnectionState.NONE) {
            DeviceViewModel.ConnectionState.NONE -> ConnectionModeUiPolicy.Transport.NONE
            DeviceViewModel.ConnectionState.CONNECTING -> ConnectionModeUiPolicy.Transport.CONNECTING
            DeviceViewModel.ConnectionState.FASTBOOT -> ConnectionModeUiPolicy.Transport.FASTBOOT
            DeviceViewModel.ConnectionState.ADB -> ConnectionModeUiPolicy.Transport.ADB
            DeviceViewModel.ConnectionState.ERROR -> ConnectionModeUiPolicy.Transport.ERROR
        }
        val adbMode = when (viewModel.adbPeerMode.value) {
            AdbProtocol.PeerMode.DEVICE -> ConnectionModeUiPolicy.AdbMode.SYSTEM
            AdbProtocol.PeerMode.RECOVERY -> ConnectionModeUiPolicy.AdbMode.RECOVERY
            AdbProtocol.PeerMode.SIDELOAD -> ConnectionModeUiPolicy.AdbMode.SIDELOAD
            AdbProtocol.PeerMode.UNKNOWN -> ConnectionModeUiPolicy.AdbMode.UNKNOWN
            null -> null
        }
        val fastbootd = viewModel.fastbootDiagnostics.value?.isUserspace?.let { raw ->
            when {
                raw.equals("yes", ignoreCase = true) -> true
                raw.equals("no", ignoreCase = true) -> false
                else -> null
            }
        }

        return when (ConnectionModeUiPolicy.resolve(transport, adbMode, fastbootd)) {
            ConnectionModeUiPolicy.DisplayMode.NO_DEVICE -> getString(R.string.status_no_device) to R.color.text_muted
            ConnectionModeUiPolicy.DisplayMode.CONNECTING -> getString(R.string.status_connecting) to R.color.log_warning
            ConnectionModeUiPolicy.DisplayMode.FASTBOOT_BOOTLOADER -> getString(R.string.status_fastboot) to R.color.accent
            ConnectionModeUiPolicy.DisplayMode.FASTBOOTD -> getString(R.string.status_fastbootd) to R.color.log_command
            ConnectionModeUiPolicy.DisplayMode.FASTBOOT_UNKNOWN -> getString(R.string.status_fastboot_unknown) to R.color.text_secondary
            ConnectionModeUiPolicy.DisplayMode.ADB_SYSTEM -> getString(R.string.status_adb_system) to R.color.log_success
            ConnectionModeUiPolicy.DisplayMode.ADB_RECOVERY -> getString(R.string.status_adb_recovery) to R.color.log_transport
            ConnectionModeUiPolicy.DisplayMode.ADB_SIDELOAD -> getString(R.string.status_adb_sideload) to R.color.log_warning
            ConnectionModeUiPolicy.DisplayMode.ADB_UNKNOWN -> getString(R.string.status_adb_unknown) to R.color.text_secondary
            ConnectionModeUiPolicy.DisplayMode.ERROR -> getString(R.string.status_error) to R.color.log_error
        }
    }

    private fun refreshConnectionStatusLabel() {
        if (!::tvStatus.isInitialized) return
        val (text, color) = connectionStatusPresentation()
        tvStatus.text = text
        tvStatus.setTextColor(getColor(color))
    }

    private fun renderOperationProgressUi(rawProgress: DeviceViewModel.OperationProgress?) {
        restoreFinishedOperationUiIfNeeded()
        // Operation progress is rendered in-place. It never opens Console or
        // overlays the active workflow page.
        if (::operationCenterProgressBar.isInitialized && ::tvOperationCenterProgress.isInitialized) {
            val active = viewModel.operationActive.value == true
            val progress = operationProgressForUi(rawProgress)
            val operationRunning = active || progress?.finished == false
            val effectiveProgress = progress?.takeUnless { operationRunning && it.finished }
            val showDetails = operationRunning || progress != null
            val percent = if (!operationRunning || operationCancelRequested) {
                null
            } else {
                effectiveProgress?.percent?.takeIf { it >= 0 }?.coerceIn(0, 100)
            }

            operationCenterDetails.visibility = if (showDetails) View.VISIBLE else View.GONE
            operationCenterProgressBar.visibility = if (operationRunning) View.VISIBLE else View.GONE
            operationCenterProgressBar.isIndeterminate = operationRunning && percent == null
            if (percent != null) {
                operationCenterProgressBar.progress = percent
            } else if (!operationRunning && progress?.finished == true && progress.success) {
                operationCenterProgressBar.isIndeterminate = false
                operationCenterProgressBar.progress = 100
            } else if (!operationRunning) {
                operationCenterProgressBar.isIndeterminate = false
                operationCenterProgressBar.progress = 0
            }

            tvOperationCenterPercent.text = percent?.let {
                getString(R.string.layout_operation_progress_percent, it)
            }.orEmpty()
            tvOperationCenterPercent.visibility = if (percent != null) View.VISIBLE else View.GONE

            val detail = if (operationCancelRequested && operationRunning) {
                ""
            } else {
                effectiveProgress?.detail?.trim().orEmpty()
            }
            tvOperationCenterProgress.text = detail
            tvOperationCenterProgress.visibility = if (detail.isNotBlank()) View.VISIBLE else View.GONE
        }
        updateOperationCenter(viewModel.logSnapshot())
        if (autoShowGuiOperation && viewModel.operationActive.value == true &&
            rawProgress?.finished == false && !operationStoredProgressHidden
        ) {
            autoShowGuiOperation = false
            openOperationCenter()
        }
        if (rawProgress != null && selectedWindow == "unlock") buildUnlockPage()
    }

    private fun renderOperationSteps(steps: List<DeviceViewModel.OperationStep>) {
        if (!::tvOperationStepQueue.isInitialized) return

        val active = viewModel.operationActive.value == true
        if (active && steps.any {
                it.status == DeviceViewModel.OperationStepStatus.RUNNING ||
                    it.status == DeviceViewModel.OperationStepStatus.FAILED
            }
        ) {
            operationStepsVisibleForCurrentRun = true
        }

        val displaySteps = if (operationStepsVisibleForCurrentRun) steps else emptyList()
        if (displaySteps.isEmpty()) {
            tvOperationStepQueue.text = ""
            tvOperationStepQueue.visibility = View.GONE
            btnOperationFullSteps.visibility = View.GONE
            updateOperationCenter(viewModel.logSnapshot())
            return
        }

        val runningIndex = displaySteps.indexOfFirst { it.status == DeviceViewModel.OperationStepStatus.RUNNING }
        val failedIndex = displaySteps.indexOfFirst { it.status == DeviceViewModel.OperationStepStatus.FAILED }
        val anchorIndex = when {
            runningIndex >= 0 -> runningIndex
            failedIndex >= 0 -> failedIndex
            else -> displaySteps.indexOfLast { it.status != DeviceViewModel.OperationStepStatus.PENDING }
                .takeIf { it >= 0 } ?: 0
        }
        val from = (anchorIndex - 2).coerceAtLeast(0)
        val to = (from + 5).coerceAtMost(displaySteps.size)
        val adjustedFrom = (to - 5).coerceAtLeast(0)
        val visibleSteps = displaySteps.subList(adjustedFrom, to)
        val hiddenCount = displaySteps.size - visibleSteps.size

        val body = buildString {
            visibleSteps.forEach { step ->
                appendLine(formatOperationStep(step))
            }
            if (hiddenCount > 0) {
                append(resources.getQuantityString(R.plurals.layout_operation_steps_more, hiddenCount, hiddenCount))
            }
        }.trimEnd()

        tvOperationStepQueue.text = body
        tvOperationStepQueue.visibility = View.VISIBLE
        btnOperationFullSteps.visibility = if (hiddenCount > 0) View.VISIBLE else View.GONE
        val hasFailed = displaySteps.any { it.status == DeviceViewModel.OperationStepStatus.FAILED }
        val hasRunning = displaySteps.any { it.status == DeviceViewModel.OperationStepStatus.RUNNING }
        val allOk = displaySteps.isNotEmpty() && displaySteps.all {
            it.status == DeviceViewModel.OperationStepStatus.OK ||
                it.status == DeviceViewModel.OperationStepStatus.SKIPPED
        }
        val colorRes = when {
            hasFailed -> R.color.log_error
            hasRunning -> R.color.log_warning
            allOk -> R.color.log_success
            else -> R.color.text_secondary
        }
        tvOperationStepQueue.setTextColor(getColor(colorRes))
        updateOperationCenter(viewModel.logSnapshot())
    }

    private fun formatOperationStep(step: DeviceViewModel.OperationStep): String {
        val icon = when (step.status) {
            DeviceViewModel.OperationStepStatus.PENDING -> "·"
            DeviceViewModel.OperationStepStatus.RUNNING -> "▶"
            DeviceViewModel.OperationStepStatus.OK -> "✓"
            DeviceViewModel.OperationStepStatus.FAILED -> "✕"
            DeviceViewModel.OperationStepStatus.SKIPPED -> "↷"
            DeviceViewModel.OperationStepStatus.INFO -> "i"
        }
        val detail = step.subtitle?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
        return "$icon ${step.index}/${step.total} ${step.title}$detail"
    }

    private fun renderTerminalOperationStatus(
        active: Boolean = viewModel.operationActive.value == true,
        progress: DeviceViewModel.OperationProgress? = operationProgressForUi(viewModel.operationProgress.value)
    ) {
        terminalShowsLocalCommand = !active && viewModel.localTerminalRunning.value == true
        val localProgress = viewModel.localTerminalCopyProgress.value
        findViewById<View>(R.id.terminalOperationStatus).visibility =
            if (active || terminalShowsLocalCommand) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tvTerminalOperation).text = when {
            terminalShowsLocalCommand && localProgress != null -> getString(
                R.string.local_terminal_copy_progress,
                HumanReadable.bytes(localProgress.copiedBytes),
                HumanReadable.bytes(localProgress.totalBytes)
            )
            terminalShowsLocalCommand -> getString(R.string.local_terminal_running)
            operationCancelRequested -> getString(R.string.layout_operation_cancelling_action)
            else -> progress?.detail?.takeIf { it.isNotBlank() } ?: getString(R.string.layout_operation_center_running)
        }
        findViewById<View>(R.id.btnTerminalStop).apply {
            isEnabled = (active && !operationCancelRequested) || terminalShowsLocalCommand
            alpha = if (isEnabled) 1f else 0.42f
        }
        updateTerminalInputHint()
    }

    private fun updateOperationCenter(lines: List<String>) {
        if (!::tvOperationCenterStatus.isInitialized || !::tvOperationCenterLastEvent.isInitialized) return
        restoreFinishedOperationUiIfNeeded()

        val active = viewModel.operationActive.value == true
        val progress = operationProgressForUi(viewModel.operationProgress.value)
        val operationRunning = active || progress?.finished == false
        val effectiveProgress = progress?.takeUnless { operationRunning && it.finished }
        val steps = if (operationStepsVisibleForCurrentRun) {
            viewModel.operationSteps.value.orEmpty()
        } else {
            emptyList()
        }
        if (!operationStepsVisibleForCurrentRun) {
            tvOperationStepQueue.text = ""
            tvOperationStepQueue.visibility = View.GONE
            btnOperationFullSteps.visibility = View.GONE
        }
        val focusStep = steps.firstOrNull { it.status == DeviceViewModel.OperationStepStatus.RUNNING }
            ?: steps.firstOrNull { it.status == DeviceViewModel.OperationStepStatus.FAILED }
            ?: steps.lastOrNull { it.status != DeviceViewModel.OperationStepStatus.PENDING }

        val recent = lines.asReversed().firstOrNull { line ->
            val trimmed = line.trim()
            trimmed.isNotBlank() &&
                !trimmed.startsWith("💡") &&
                !trimmed.contains("System terminal ready", ignoreCase = true) &&
                !trimmed.contains("Full terminal", ignoreCase = true)
        }
        val recentText = recent?.let { if (it.length > 260) it.take(257) + "…" else it }
        val recentIsError = recentText != null && (
            recentText.contains("❌") || recentText.contains("ERROR", ignoreCase = true) ||
                recentText.contains("FAILED", ignoreCase = true)
            )
        val recentIsWarning = recentText != null && (
            recentText.contains("⚠") || recentText.contains("WARN", ignoreCase = true)
            )

        val (statusRes, colorRes) = when {
            operationRunning && operationCancelRequested ->
                R.string.layout_operation_center_cancelling to R.color.log_warning
            operationRunning -> R.string.layout_operation_center_running to R.color.accent_soft
            progress?.finished == true && progress.outcome == DeviceViewModel.OperationOutcomeKind.SUCCESS ->
                R.string.layout_operation_center_completed to R.color.log_success
            progress?.finished == true && progress.outcome == DeviceViewModel.OperationOutcomeKind.FAILED ->
                R.string.layout_operation_center_failed to R.color.log_error
            progress?.finished == true && progress.outcome == DeviceViewModel.OperationOutcomeKind.CANCELLED ->
                R.string.layout_operation_center_cancelled to R.color.text_secondary
            progress?.finished == true && progress.outcome == DeviceViewModel.OperationOutcomeKind.VERIFY_PENDING ->
                R.string.layout_operation_center_verify_pending to R.color.log_warning
            progress?.finished == true && progress.outcome == DeviceViewModel.OperationOutcomeKind.INTERRUPTED ->
                R.string.rev20_operation_interrupted to R.color.log_warning
            else -> R.string.layout_operation_center_idle to R.color.text_secondary
        }

        val statusText = getString(statusRes)
        if (tvOperationCenterStatus.text != statusText || tvOperationCenterStatus.compoundDrawablesRelative[0] == null) {
            tvOperationCenterStatus.text = statusText
            val icon = when (colorRes) {
                R.color.log_success -> R.drawable.ic_status_check_green
                R.color.log_error, R.color.log_warning -> R.drawable.ic_panel_warning
                R.color.accent_soft -> R.drawable.ic_panel_activity
                else -> R.drawable.ic_panel_info
            }
            tvOperationCenterStatus.setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(
                tvOperationCenterStatus,
                if (colorRes == R.color.log_success) null else ColorStateList.valueOf(getColor(colorRes))
            )
            tvOperationCenterStatus.setTextColor(getColor(colorRes))
        }
        cardOperationCenter.strokeColor = getColor(R.color.stroke)
        val hintRes = when {
            operationRunning && operationCancelRequested -> R.string.layout_operation_center_cancelling_detail
            operationRunning -> R.string.operation_hint_running
            progress?.outcome == DeviceViewModel.OperationOutcomeKind.SUCCESS -> R.string.operation_hint_success
            progress?.outcome == DeviceViewModel.OperationOutcomeKind.VERIFY_PENDING -> R.string.operation_hint_pending
            progress?.outcome == DeviceViewModel.OperationOutcomeKind.CANCELLED -> R.string.operation_hint_cancelled
            progress?.outcome == DeviceViewModel.OperationOutcomeKind.FAILED -> R.string.operation_hint_failed
            progress?.outcome == DeviceViewModel.OperationOutcomeKind.INTERRUPTED -> R.string.operation_hint_interrupted
            else -> R.string.layout_operation_center_subtitle
        }
        cardOperationCenter.findViewById<TextView>(R.id.tvOperationCenterHint).text = getString(hintRes)
        val progressTint = ColorStateList.valueOf(getColor(colorRes))
        operationCenterProgressBar.progressTintList = progressTint
        operationCenterProgressBar.indeterminateTintList = progressTint

        val showDetails = operationRunning || progress != null
        operationCenterDetails.visibility = if (showDetails) View.VISIBLE else View.GONE
        tvOperationCenterCurrentLabel.text = getString(
            if (!operationRunning && progress?.finished == true) {
                R.string.layout_operation_center_result_label
            } else {
                R.string.layout_operation_center_current_label
            }
        )

        val headline = if (operationRunning && operationCancelRequested) {
            getString(R.string.layout_operation_center_cancelling_task)
        } else if (operationRunning) {
            focusStep?.title?.trim()?.takeIf { it.isNotBlank() }
                ?: effectiveProgress?.title?.trim()?.takeIf { it.isNotBlank() }
        } else {
            progress?.title?.trim()?.takeIf { it.isNotBlank() }
        }
            ?: if (operationRunning) getString(R.string.layout_operation_center_working) else progress?.title.orEmpty()
        tvOperationCenterHeadline.text = headline

        val stepSummary = focusStep?.let {
            getString(R.string.layout_operation_step_summary, it.index, it.total)
        }
        tvOperationCenterStepSummary.text = stepSummary.orEmpty()
        tvOperationCenterStepSummary.visibility = if (stepSummary != null) View.VISIBLE else View.GONE

        val showLastEvent = (recentIsError || recentIsWarning) && when {
            operationRunning -> true
            progress?.finished == true -> progress.outcome == DeviceViewModel.OperationOutcomeKind.FAILED ||
                progress.outcome == DeviceViewModel.OperationOutcomeKind.VERIFY_PENDING ||
                progress.outcome == DeviceViewModel.OperationOutcomeKind.INTERRUPTED
            else -> false
        }
        tvOperationCenterLastEvent.text = recentText?.let {
            getString(R.string.layout_operation_center_last_event, it)
        } ?: getString(R.string.layout_operation_center_last_event_empty)
        tvOperationCenterLastEvent.visibility = if (showLastEvent) View.VISIBLE else View.GONE

        renderTerminalOperationStatus(active, effectiveProgress)
        val canRequestCancel = active && !operationCancelRequested
        val cancelButton = cardOperationCenter.findViewById<Button>(R.id.btnOperationCenterCancel)
        cancelButton.isEnabled = canRequestCancel
        cancelButton.text = getString(
            if (operationCancelRequested) R.string.layout_operation_cancelling_action
            else R.string.layout_operation_cancel
        )
        cancelButton.visibility = if (active) View.VISIBLE else View.GONE

        val globalCancelButton = findViewById<Button>(R.id.btnCancel)
        globalCancelButton.isEnabled = canRequestCancel
        globalCancelButton.visibility = if (active) View.VISIBLE else View.GONE
        globalCancelButton.alpha = if (canRequestCancel) 1f else 0.42f
        globalCancelButton.contentDescription = getString(
            if (operationCancelRequested) R.string.layout_operation_cancelling_action
            else R.string.layout_operation_cancel
        )

        renderOperationStrip(
            running = operationRunning,
            progress = progress,
            focusStep = focusStep,
            statusText = statusText,
            colorRes = colorRes,
            stepSummary = stepSummary,
        )
    }

    private fun renderOperationStrip(
        running: Boolean,
        progress: DeviceViewModel.OperationProgress?,
        focusStep: DeviceViewModel.OperationStep?,
        statusText: String,
        colorRes: Int,
        stepSummary: String?,
    ) {
        if (!::cardOperationStrip.isInitialized) return

        val finished = !running && progress?.finished == true
        if (!running && !finished) {
            cancelScheduledOperationStripHide()
            cardOperationStrip.visibility = View.GONE
            return
        }

        val signature = operationProgressSignature(progress)
        if (finished && signature != null && operationStripDismissedSignature == signature) {
            cardOperationStrip.visibility = View.GONE
            return
        }

        if (running) {
            operationStripDismissedSignature = null
            cancelScheduledOperationStripHide()
        } else if (finished && signature != null) {
            val autoHide = OperationResultRestorePolicy.shouldAutoDismissStrip(
                progress.outcome?.name
            )
            if (autoHide && operationStripScheduledSignature != signature) {
                cancelScheduledOperationStripHide(resetDeadline = false)
                val holdMs = if (progress.outcome == DeviceViewModel.OperationOutcomeKind.VERIFY_PENDING) {
                    OPERATION_STRIP_VERIFY_PENDING_HOLD_MS
                } else {
                    OPERATION_STRIP_SUCCESS_HOLD_MS
                }
                val now = SystemClock.elapsedRealtime()
                if (operationStripDeadlineSignature != signature || operationStripDeadlineMs == 0L) {
                    operationStripDeadlineSignature = signature
                    operationStripDeadlineMs = now + holdMs
                }
                val remainingMs = (operationStripDeadlineMs - now).coerceAtLeast(0L)
                if (remainingMs == 0L) {
                    operationStripDismissedSignature = signature
                    cancelScheduledOperationStripHide()
                    cardOperationStrip.visibility = View.GONE
                    return
                }
                operationStripScheduledSignature = signature
                val hideRunnable = Runnable {
                    if (viewModel.operationActive.value != true &&
                        operationProgressSignature(viewModel.operationProgress.value) == signature
                    ) {
                        operationStripDismissedSignature = signature
                        cardOperationStrip.visibility = View.GONE
                    }
                    operationStripScheduledSignature = null
                    operationStripHideRunnable = null
                    operationStripDeadlineSignature = null
                    operationStripDeadlineMs = 0L
                }
                operationStripHideRunnable = hideRunnable
                operationStripHandler.postDelayed(hideRunnable, remainingMs)
            } else if (!autoHide) {
                cancelScheduledOperationStripHide()
            }
        }

        val effectiveProgress = progress?.takeUnless { running && it.finished }
        val headline = if (running && operationCancelRequested) {
            getString(R.string.layout_operation_center_cancelling_task)
        } else if (running) {
            focusStep?.title?.trim()?.takeIf { it.isNotBlank() }
                ?: effectiveProgress?.title?.trim()?.takeIf { it.isNotBlank() }
        } else {
            progress?.title?.trim()?.takeIf { it.isNotBlank() }
        }
            ?: getString(R.string.layout_operation_center_working)
        // Transfer percentage is not a verdict. Finished results show the
        // backend outcome alone, especially VERIFY_PENDING and FAILED at 100%.
        val percent = if (!running || operationCancelRequested) {
            null
        } else {
            effectiveProgress?.percent?.takeIf { it >= 0 }?.coerceIn(0, 100)
        }
        val metaText = if (running && stepSummary != null && !operationCancelRequested) {
            getString(R.string.layout_operation_strip_step_status, stepSummary, statusText)
        } else {
            statusText
        }

        tvOperationStripTitle.text = headline
        val fileReceipt = progress?.takeIf {
            finished && it.success && (it.title == getString(R.string.adb_device_files_send_title) ||
                it.title == getString(R.string.adb_device_files_download_title))
        }?.detail
        tvOperationStripMeta.maxLines = if (fileReceipt == null) 1 else 2
        tvOperationStripMeta.text = fileReceipt ?: metaText
        tvOperationStripPercent.text = percent?.let {
            getString(R.string.layout_operation_progress_percent, it)
        }.orEmpty()
        tvOperationStripPercent.visibility = if (percent != null) View.VISIBLE else View.GONE
        btnOperationStripDismiss.visibility = if (finished) View.VISIBLE else View.GONE
        operationStripProgressBar.visibility = if (running) View.VISIBLE else View.GONE

        operationStripProgressBar.isIndeterminate = running && percent == null
        if (percent != null) {
            operationStripProgressBar.progress = percent
        } else if (!running) {
            operationStripProgressBar.isIndeterminate = false
            operationStripProgressBar.progress = 0
        }

        val stateColor = getColor(colorRes)
        val stateTint = ColorStateList.valueOf(stateColor)
        cardOperationStrip.strokeColor = getColor(R.color.stroke)
        tvOperationStripMeta.setTextColor(stateColor)
        operationStripProgressBar.progressTintList = stateTint
        operationStripProgressBar.indeterminateTintList = stateTint
        cardOperationStrip.contentDescription = listOfNotNull(
            statusText,
            headline,
            stepSummary,
            percent?.let { getString(R.string.layout_operation_progress_percent, it) }
        ).distinct().joinToString(". ")
        cardOperationStrip.visibility = View.VISIBLE
    }

    private fun operationProgressFingerprint(progress: DeviceViewModel.OperationProgress?): String? {
        progress ?: return null
        return buildString {
            append(progress.title)
            append('|')
            append(progress.percent)
            append('|')
            append(progress.finished)
            append('|')
            append(progress.success)
            append('|')
            append(progress.outcome?.name ?: "none")
            append('|')
            append(progress.detail.hashCode())
        }
    }

    private fun operationProgressSignature(progress: DeviceViewModel.OperationProgress?): String? {
        if (progress?.finished != true) return null
        return operationProgressFingerprint(progress)
    }

    private fun cancelScheduledOperationStripHide(resetDeadline: Boolean = true) {
        operationStripHideRunnable?.let(operationStripHandler::removeCallbacks)
        operationStripHideRunnable = null
        operationStripScheduledSignature = null
        if (resetDeadline) {
            operationStripDeadlineSignature = null
            operationStripDeadlineMs = 0L
        }
    }

    // Console snapshots are coalesced for a short window so bursty USB output
    // produces one RecyclerView update instead of one layout pass per line.
    private var compactLogRenderState = CompactLogRenderPolicy.State()
    private val consoleRenderHandler = Handler(Looper.getMainLooper())
    private var pendingConsoleSnapshot: List<String>? = null
    private var consoleRenderScheduled: Boolean = false
    private val flushConsoleRenderRunnable = Runnable { flushConsoleRender() }

    private fun renderLog(lines: List<String>) {
        // DeviceViewModel already owns a bounded, immutable transcript snapshot.
        // Do not copy/format 3,000 lines or touch RecyclerView while the dock is
        // closed. Keep just the newest snapshot and update its compact preview.
        pendingConsoleSnapshot = lines
        consoleDockController.updatePeek(lines.lastOrNull().orEmpty())
        if (!consoleDockController.isExpanded) {
            if (consoleRenderScheduled) {
                consoleRenderHandler.removeCallbacks(flushConsoleRenderRunnable)
                consoleRenderScheduled = false
            }
            return
        }

        if (!consoleRenderScheduled) {
            consoleRenderScheduled = true
            consoleRenderHandler.postDelayed(
                flushConsoleRenderRunnable,
                CompactLogRenderPolicy.RENDER_DEBOUNCE_MS,
            )
        }
    }

    private fun flushConsoleRender(pinToBottom: Boolean = false, pinToTop: Boolean = false) {
        if (consoleRenderScheduled) {
            consoleRenderHandler.removeCallbacks(flushConsoleRenderRunnable)
            consoleRenderScheduled = false
        }
        // Preserve a pending snapshot until the panel becomes visible again.
        if (!consoleDockController.isExpanded || !::viewModel.isInitialized) return

        // A user can reopen the panel before ViewModel's 75 ms publication;
        // query its live transcript in that case, never display stale output.
        val followAfterCommand = !pinToTop && followConsoleAfterCommand
        val lines = CompactLogRenderPolicy.boundedSnapshot(
            if (pinToBottom || pinToTop || followAfterCommand) viewModel.terminalSnapshot()
            else pendingConsoleSnapshot ?: return
        )
        pendingConsoleSnapshot = null
        if (followAfterCommand) followConsoleAfterCommand = false

        val decision = CompactLogRenderPolicy.decide(lines, compactLogRenderState)
        compactLogRenderState = decision.nextState

        val layoutManager = rvConsoleOutput.layoutManager as? LinearLayoutManager
        val keepPinnedToBottom = !pinToTop && ConsoleAutoFollowPolicy.followOutput(
            explicitlyRequested = pinToBottom || followAfterCommand,
            currentlyAtBottom = consoleFollowTail || !rvConsoleOutput.canScrollVertically(1),
            selectingText = hasSelectedConsoleText(),
        )
        consoleFollowTail = keepPinnedToBottom
        val firstVisiblePosition = layoutManager?.findFirstVisibleItemPosition() ?: -1
        val firstVisibleOffset = if (firstVisiblePosition >= 0) {
            layoutManager?.findViewByPosition(firstVisiblePosition)?.top ?: 0
        } else {
            0
        }

        if (decision.reset) {
            consoleLogAdapter.replaceAll(lines)
        } else {
            consoleLogAdapter.removeFirst(decision.removeCount)
            consoleLogAdapter.append(lines.drop(decision.startIndex))
        }

        when {
            pinToTop -> if (!isFinishing && !isDestroyed && consoleDockController.isExpanded) {
                layoutManager?.scrollToPositionWithOffset(0, 0)
            }
            keepPinnedToBottom -> scrollConsoleToBottom()
            decision.removeCount > 0 && firstVisiblePosition >= 0 -> {
                layoutManager?.scrollToPositionWithOffset(
                    (firstVisiblePosition - decision.removeCount).coerceAtLeast(0),
                    firstVisibleOffset,
                )
            }
        }
    }

    private fun hasSelectedConsoleText(): Boolean {
        // The output adapter uses a TextView as each visible row. A selection
        // can be active while a new log line arrives and the list is at bottom.
        // Do not yank the action toolbar or the selected line out of view.
        return (0 until rvConsoleOutput.childCount).any { index ->
            val line = rvConsoleOutput.getChildAt(index) as? TextView
            line != null && line.isTextSelectable &&
                line.selectionStart >= 0 && line.selectionEnd >= 0 &&
                line.selectionStart != line.selectionEnd
        }
    }

    private fun scrollConsoleToBottom() {
        rvConsoleOutput.post {
            val lastPosition = consoleLogAdapter.itemCount - 1
            if (lastPosition >= 0 && consoleFollowTail && !isFinishing && !isDestroyed &&
                consoleDockController.isExpanded && !hasSelectedConsoleText()
            ) {
                rvConsoleOutput.scrollToPosition(lastPosition)
            }
        }
    }

    // ─── Авто-снижение яркости во время записи ───────────────────────────────
    private var savedBrightness: Float = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var brightnessReduced: Boolean = false

    private fun applyReducedBrightness() {
        if (brightnessReduced) return
        runCatching {
            val attributes = window.attributes
            savedBrightness = attributes.screenBrightness
            attributes.screenBrightness = 0.15f // Экран остаётся читаемым без лишнего нагрева.
            window.attributes = attributes
            brightnessReduced = true
        }.onFailure { error ->
            android.util.Log.w("NekoFlash", "Unable to reduce screen brightness", error)
        }
    }

    private fun restoreBrightness() {
        if (!brightnessReduced) return
        runCatching {
            val attributes = window.attributes
            attributes.screenBrightness = savedBrightness
            window.attributes = attributes
        }.onFailure { error ->
            android.util.Log.w("NekoFlash", "Unable to restore screen brightness", error)
        }
        brightnessReduced = false
        savedBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    }

    override fun onStop() {
        if (viewModelReady) viewModel.flushDiagnostics("ACTIVITY_BACKGROUND_FLUSH", terminal = false)
        endWelcomeSessionIfTaskClosing()
        super.onStop()
    }

    private fun endWelcomeSessionIfTaskClosing() {
        // Do not reset on rotation/recreation or normal backgrounding. A cold
        // process start resets the in-memory gate automatically; this branch
        // covers an explicitly finished/removed task while the process survives.
        if (isFinishing && !isChangingConfigurations) {
            OnboardingGate.endSession()
        }
    }

    override fun onDestroy() {
        massFlashPreviewDialog?.dismiss()
        massFlashPreviewDialog = null
        adbWifiDialog?.dismiss()
        adbWifiDialog = null
        adbDeviceFilesDialog?.dismiss()
        adbDeviceFilesDialog = null
        operationCenterDialog?.dismiss()
        operationCenterDialog = null
        operationStepsDialog?.dismiss()
        operationStepsDialog = null
        importDialog?.dismiss()
        importDialog = null
        localOverwriteDialog?.dismiss()
        localOverwriteDialog = null
        localDeleteDialog?.dismiss()
        localDeleteDialog = null
        localScriptConfirmationDialog?.dismiss()
        localScriptConfirmationDialog = null
        if (!isChangingConfigurations && viewModelReady) {
            viewModel.workspaceImport.cancel()
            viewModel.cancelLocalTerminalCommand()
        }
        if (!isChangingConfigurations && viewModelReady) {
            viewModel.flushDiagnostics("ACTIVITY_DESTROY", terminal = false)
        }
        // Android may destroy a removed/background task without leaving
        // isFinishing=true. Any non-configuration destruction ends the entry
        // session; a surviving process must therefore show Welcome next time.
        if (!isChangingConfigurations) {
            OnboardingGate.endSession()
        }

        if (viewModelReady) DeviceSessionStore.detachUi()
        miAuthExchangeJob?.cancel()
        miAuthExchangeJob = null
        usbPermissionTimeouts.values.forEach(usbPermissionHandler::removeCallbacks)
        usbPermissionTimeouts.clear()
        modeSwitchHandler.removeCallbacksAndMessages(null)
        deviceOverviewHandler.removeCallbacksAndMessages(null)
        cancelScheduledOperationStripHide()
        operationStripHandler.removeCallbacksAndMessages(null)
        consoleRenderHandler.removeCallbacks(flushConsoleRenderRunnable)
        consoleRenderScheduled = false
        pendingConsoleSnapshot = null
        runCatching { unregisterReceiver(usbReceiver) }
            .onFailure { error ->
                if (error !is IllegalArgumentException) {
                    android.util.Log.w("NekoFlash", "USB receiver cleanup failed", error)
                }
            }
        super.onDestroy()
    }

    private val PARTITION_NAME_PATTERN = Regex("^[A-Za-z0-9._:-]+$")
    private val FLASH_PRESET_PARTITIONS = listOf(
        "boot", "init_boot", "recovery", "vendor_boot", "dtbo",
        "vbmeta", "system", "vendor", "product", "super"
    )

    companion object {
        private const val GITHUB_URL = "https://github.com/Ncorror/NekoFlash-2.0"
        private const val TELEGRAM_URL = "https://t.me/+NR_FiUmvXlViOTUy"
        private const val USB_PERMISSION_TIMEOUT_MS = 30_000L
        private const val EXTRA_USB_INTENT_CONSUMED = "nekoflash_usb_intent_consumed"
        private const val STARTUP_USB_SCAN_DELAY_MS = 350L
        private const val OPERATION_STRIP_SUCCESS_HOLD_MS = 9_000L
        private const val OPERATION_STRIP_VERIFY_PENDING_HOLD_MS = 20_000L
        private const val MODE_SWITCH_SCAN_INTERVAL_MS = 750L
        private const val MODE_SWITCH_SCAN_ATTEMPTS = 16
        private const val PREFS_NAME = "settings"
        private const val PREF_TERMINAL_TEXT_SIZE_SP = "terminal_text_size_sp"
        private const val TERMINAL_TEXT_SIZE_DEFAULT = 10f
        private const val TERMINAL_TEXT_SIZE_MIN = 9f
        private const val TERMINAL_TEXT_SIZE_MAX = 20f
        private const val PREF_LANGUAGE_TAG = "language_tag"
        private const val PREF_LAST_WINDOW = "last_window"
        private const val SIDELOAD_SELECTION_PREFS = "sideload_selected_document"
        private const val SIDELOAD_SELECTED_URI = "uri"
        private const val SIDELOAD_SELECTED_NAME = "name"
        private const val SIDELOAD_SELECTED_SIZE = "size"
        private const val STATE_SIDELOAD_URI = "sideload_source_uri"
        private const val STATE_SIDELOAD_NAME = "sideload_source_name"
        private const val STATE_SIDELOAD_SIZE = "sideload_source_size"
        private const val STATE_HOME_DETAILS_EXPANDED = "home_details_expanded"
        private const val STATE_ADB_WIFI_DRAFT = "adb_wifi_draft"
        private const val STATE_ADB_FILES_OPEN = "adb_files_open"
        private const val STATE_ADB_FILES_POSITION = "adb_files_position"
        private const val STATE_ADB_WIFI_OPEN = "adb_wifi_open"
        private const val STATE_SELECTED_WINDOW = "state_selected_window"
        private const val STATE_OPERATION_SESSION_ID = "state_operation_session_id"
        private const val STATE_OPERATION_STEPS_VISIBLE = "state_operation_steps_visible"
        private const val STATE_OPERATION_CENTER_OPEN = "state_operation_center_open"
        private const val STATE_OPERATION_CENTER_SCROLL = "state_operation_center_scroll"
        private const val STATE_OPERATION_STRIP_DEADLINE_SIGNATURE = "state_operation_strip_deadline_signature"
        private const val STATE_OPERATION_STRIP_DEADLINE_MS = "state_operation_strip_deadline_ms"
        private const val STATE_HIDE_STORED_OPERATION_PROGRESS = "state_hide_stored_operation_progress"
        private const val STATE_HIDDEN_OPERATION_PROGRESS_FINGERPRINT =
            "state_hidden_operation_progress_fingerprint"
        private const val STATE_OPERATION_CANCEL_REQUESTED = "state_operation_cancel_requested"
        private const val STATE_OPERATION_STRIP_DISMISSED_SIGNATURE =
            "state_operation_strip_dismissed_signature"
    }
}
