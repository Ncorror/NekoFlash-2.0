package ru.forum.adbfastboottool

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContentResolver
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

    private var renderFlashActions: () -> Unit = {}
    private val documentLoads by lazy { DocumentSelectionReader(lifecycleScope, applicationContext.contentResolver) }

    private var selectedFastbootSection = 0

    private enum class MiAuthExchangeState { IDLE, LOADING, SUCCESS, ERROR }

    private lateinit var usbManager: UsbManager
    private lateinit var rvConsoleOutput: RecyclerView
    private lateinit var consoleSelection: ConsoleSelection
    private lateinit var consoleLogAdapter: ConsoleLogAdapter
    private lateinit var etCommand: PtyInputEditText
    private lateinit var terminalControls: TerminalControls
    private lateinit var consoleDockController: ConsoleDockController
    private lateinit var tvStatus: TextView
    private var tvOtgStatus: TextView? = null
    private lateinit var cardOperationCenter: MaterialCardView
    private var operationCenterDialog: BottomSheetDialog? = null
    private var operationStepsDialog: androidx.appcompat.app.AlertDialog? = null
    private var rebootChoicesDialog: androidx.appcompat.app.AlertDialog? = null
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
    private var quickSlotIndex = 0
    private var selectedSideloadSource: FirmwareSource? = null
    private var sideloadPickerOpen = false
    private var discardOutstandingSideloadResult = false
    private var sideloadReselectRequired = false
    private val oneShotReview by lazy { androidx.lifecycle.ViewModelProvider(this)[OneShotImageReview::class.java] }
    private lateinit var oneShotImageLauncher: ActivityResultLauncher<Intent>
    private var quickPickerOutstanding = false
    private var discardQuickPickerResult = false
    private var rejectedZipName: String? = null
    private var quickReadProblem: FilePickerProblem? = null
    private var massPickerProblem: FilePickerProblem? = null
    private var sideloadPickerProblem: FilePickerProblem? = null
    private var sideloadProblem: SideloadPackage.Problem? = null
    // Also retained while the original task is revalidating its choice after rotation.
    private var pendingSideloadReview: SideloadPackage.Choice? = null
    private lateinit var quickImageLauncher: ActivityResultLauncher<Intent>
    private lateinit var massImageLauncher: ActivityResultLauncher<Intent>
    private lateinit var massBatchImageLauncher: ActivityResultLauncher<Array<String>>
    private lateinit var adbPushDocumentLauncher: ActivityResultLauncher<Array<String>>
    private var massPicker = MassPickerGate.restore(null)
    private var massMappingEnqueued = false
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
    private var gatedFormState: Bundle? = null
    // An explicit key does not renumber any document launcher restored from #1042.
    private val returnFromWelcome = activityResultRegistry.register("stage5.return-from-welcome", this,
        ActivityResultContracts.StartActivityForResult()) { result ->
        if (gatedFormState != null) {
            if (result.resultCode == Activity.RESULT_OK && OnboardingGate.canEnterMain()) recreate()
            else finish()
        }
    }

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
    private var flashConfirmationDialog: androidx.appcompat.app.AlertDialog? = null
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
        // AndroidX has restored the *current* pending Activity results. Independently
        // carry the original screen/field hierarchy through the required Welcome gate.
        val suspended = savedInstanceState?.getBundle(STATE_GATED_FORM)
        if (suspended != null) {
            savedInstanceState.remove(STATE_GATED_FORM)
            savedInstanceState.putAll(suspended)
        }
        quickSlotIndex = savedInstanceState?.getInt("quick_slot") ?: 0
        selectedFastbootSection = savedInstanceState?.getInt("fastboot_section", 0) ?: 0
        massPicker = MassPickerGate.restore(savedInstanceState)
        restoredMassQueueState = savedInstanceState?.getBundle("mass_queue_ui")
        adbWifiDraft = AdbWifiDialog.Draft.fromBundle(savedInstanceState?.getBundle(STATE_ADB_WIFI_DRAFT))

        // Never trust exported Intent extras as an onboarding bypass. This
        // check also covers ACTION_USB_DEVICE_ATTACHED, activity recreation,
        // and a storage permission revoked after onboarding.
        if (!OnboardingGate.canEnterMain()) {
            if (savedInstanceState?.getString(STATE_FORM_OWNER) != null) {
                gatedFormState = Bundle(savedInstanceState)
                // A suspended copy may already have Welcome open for its registered request.
                if (suspended != null) redirectingToWelcome = true
            }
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
        consoleLogAdapter = ConsoleLogAdapter(
            terminalTextSizeSp, TerminalWelcomeMessage.build(application).singleOrNull()
        )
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
        updateTerminalTextSize()
        findViewById<View>(R.id.btnTerminalSettings).setOnClickListener { showTerminalSettings() }
        consoleSelection = ConsoleSelection(rvConsoleOutput, consoleLogAdapter,
            copy = { copyTerminalOutput(it) },
            session = { etCommand.displayedSession },
            paste = {
                etCommand.requestFocus()
                etCommand.onTextContextMenuItem(android.R.id.pasteAsPlainText)
            },
            resume = { flushConsoleRender() },
        )
        findViewById<InlineConsoleLayout>(R.id.inlineConsole).apply {
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportAdbShellWindow() }
            zoom = ::changeTerminalTextSize
            selection = consoleSelection
            hasSelection = { hasSelectedConsoleText() || etCommand.hasSelection() }
            setOnClickListener {
                consoleFollowTail = true
                scrollConsoleToBottom()
                consoleDockController.focusInput()
            }
        }
        findViewById<View>(R.id.btnConsoleClose).setOnClickListener {
            consoleSelection.finish()
            consoleDockController.collapse()
        }
        findViewById<View>(R.id.btnTerminalStop).setOnClickListener {
            // Only the external operation owns this button. A PTY exits via its own input.
            if (viewModel.interactiveIdentity() == null && viewModel.terminalRun == null &&
                !viewModel.isTerminalOperation && viewModel.operationActive.value == true
            ) requestOperationCancelFromUi()
        }
        findViewById<View>(R.id.terminalOperationStatus).setOnClickListener {
            openOperationCenter()
        }
        savedInstanceState?.getStringArrayList("rev26.terminal.history")?.let { commandHistory.addAll(it) }
        historyIndex = savedInstanceState?.getInt("rev26.terminal.historyIndex", commandHistory.size) ?: commandHistory.size
        historyDraft = savedInstanceState?.getString("terminal.historyDraft").orEmpty()
        draftAnchor = savedInstanceState?.getInt("terminal.anchor", historyDraft.length) ?: 0
        draftFocus = savedInstanceState?.getInt("terminal.focus", historyDraft.length) ?: 0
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
        viewModel = DeviceSessionStore.attachUi(application, savedInstanceState?.getString(STATE_FORM_OWNER),
            savedInstanceState?.getBoolean(STATE_FORM_HAS_QUICK) == true,
            savedInstanceState?.getBoolean(STATE_FORM_HAS_MASS) == true)
        viewModelReady = true
        if (savedInstanceState?.getString(STATE_FORM_OWNER)?.let { it != viewModel.formOwner } == true) {
            massPicker = MassPickerGate.restore(null)
            (supportFragmentManager.findFragmentByTag(MassFlashImageMappingDialog.RESULT_KEY) as? MassFlashImageMappingDialog)
                ?.dismissAllowingStateLoss()
        }
        if (savedInstanceState == null) restoreTerminalDraft()
        findViewById<TextView>(R.id.btnTerminalSessions).apply {
            updateSessionNumber()
            setOnClickListener { showTerminalSessions() }
            setOnLongClickListener {
                val tabs = viewModel.terminalTabs()
                if (tabs.size == 1) showTerminalSessions()
                else switchTerminal(tabs[(tabs.indexOfFirst { it.id == viewModel.terminalId } + 1) % tabs.size].id)
                true
            }
        }
        terminalControls = TerminalControls(this, viewModel, etCommand, commandHistory, ::navigateHistory, ::showUsbPanel)
        etCommand.sessionIdentity = { viewModel.interactiveIdentity() }
        consoleDockController.showExtraKeys(getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(TerminalSettings.KEYS, false))
        viewModel.terminalSession.observe(this) {
            reportAdbShellWindow()
            renderTerminalOperationStatus()
            if (consoleDockController.isExpanded) flushConsoleRender(pinToBottom = consoleFollowTail)
        }
        updateOtgStatus()
        operationSessionId = viewModel.currentDiagnosticSessionSummary().sessionId
        val sameFormOwner = savedInstanceState?.getString(STATE_FORM_OWNER) == viewModel.formOwner
        if (sameFormOwner) {
            quickReadProblem = FilePickerProblem.restore(savedInstanceState?.getString("selection.quickProblem"))
            massPickerProblem = FilePickerProblem.restore(savedInstanceState?.getString("selection.massProblem"))
            sideloadPickerProblem = FilePickerProblem.restore(savedInstanceState?.getString("selection.sideloadProblem"))
        }
        sideloadReselectRequired = sameFormOwner && savedInstanceState?.getBoolean(STATE_SIDELOAD_RESELECT) == true
        sideloadPickerOpen = sameFormOwner && savedInstanceState?.getBoolean(STATE_SIDELOAD_PICKER_OPEN) == true
        discardOutstandingSideloadResult = sideloadPickerOpen && savedInstanceState?.getBoolean(STATE_SIDELOAD_DISCARD_PICKER) == true
        restoreSideloadSelection(if (sameFormOwner) savedInstanceState else null)
        viewModel.installedSideloadChoice.observe(this) { used ->
            if ((selectedSideloadSource as? FirmwareSource.SafDocument)?.sideloadChoice?.id == used ||
                pendingSideloadReview?.id == used) discardSideloadSelection()
        }
        // Android can restore a Bundle from a dead process. Its dismissal,
        // cancel and progress state belong exclusively to the old session.
        val sameOperationSession = operationSessionId != null &&
            savedInstanceState?.getString(STATE_OPERATION_SESSION_ID) == operationSessionId
        hideRestoredTerminalResultOnColdLaunch = !sameOperationSession
        if (sameOperationSession) {
            operationStoredProgressHidden = savedInstanceState?.getBoolean(STATE_HIDE_STORED_OPERATION_PROGRESS) == true
            operationHiddenProgressFingerprint = savedInstanceState?.getString(STATE_HIDDEN_OPERATION_PROGRESS_FINGERPRINT)
            operationCancelRequested = savedInstanceState?.getBoolean(STATE_OPERATION_CANCEL_REQUESTED) == true
            operationStripDismissedSignature = savedInstanceState?.getString(STATE_OPERATION_STRIP_DISMISSED_SIGNATURE)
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
            renderTerminalInput()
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

        viewModel.connectionInfo.observe(this) { refreshConnectionStatusLabel(); updateDeviceOverview() }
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
            refreshConnectionStatusLabel()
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
                // Starting an operation leaves the terminal open or closed as requested.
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
            if (selectedWindow == "unlock") buildUnlockPage()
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
        sparsePanel = SparsePanel(this, savedInstanceState?.takeIf {
            it.getString(STATE_FORM_OWNER) == null || sameFormOwner
        }, {
            if (PermissionGate.hasStorage(this)) ensureWorkspaceReady() else {
                showPermissionsDialog()
                false
            }
        }, { viewModel.log(it) }) { uri, folder, name, task ->
            viewModel.importWorkspaceFile(uri, folder, sparse = true, outputName = name, image = task)
        }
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
        // Fixed registry key: new pickers must not renumber any #1042 request.
        registerOneShotImagePicker()
        localHashPanel = LocalHashPanel(this, viewModel, savedInstanceState)
        quickPickerOutstanding = sameFormOwner && savedInstanceState?.getBoolean("quick_picker_open") == true
        discardQuickPickerResult = quickPickerOutstanding && savedInstanceState?.getBoolean("quick_picker_discard") == true
        homeDetailsExpanded = savedInstanceState?.getBoolean(STATE_HOME_DETAILS_EXPANDED) == true
        unlockOptionsExpanded = savedInstanceState?.getBoolean(STATE_UNLOCK_OPTIONS) == true
        setupButtons()
        setupFastbootWorkflowUi()
        oneShotReview.reading?.let { uri -> oneShotReview.pending?.let { readOneShotImage(it, uri) } }
        if (savedInstanceState?.getString(STATE_FORM_OWNER) == viewModel.formOwner)
            restorePendingFirmwareMetadata(savedInstanceState?.getBundle("flash_picker_metadata"))
        initializeOperationCenterDialog()
        if (sameOperationSession && savedInstanceState?.getBoolean(STATE_OPERATION_CENTER_OPEN) == true) {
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
                viewModel.log(getString(R.string.notice_usb_after_welcome))
            }
            scheduleStartupUsbDiscovery()
        }
    }

    private fun redirectToWelcome(sourceIntent: Intent?) {
        if (redirectingToWelcome || isFinishing || isDestroyed) return
        redirectingToWelcome = true
        val launchedFromUsbAttach = sourceIntent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED
        if (gatedFormState != null) {
            // Keep the original Android Activity record: an outstanding SAF result
            // still belongs to it. Do not initialize a device/session before consent.
            returnFromWelcome.launch(Intent(this, WelcomeActivity::class.java))
            return
        }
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
        if (!viewModelReady) return
        val attachHandled = handleAutoUsbIntent(intent)
        if (!attachHandled && scanAfterWelcome) {
            intent.removeExtra(WelcomeActivity.EXTRA_STARTUP_SCAN_AFTER_WELCOME)
            viewModel.log(getString(R.string.notice_usb_after_welcome))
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
        gatedFormState?.let { original ->
            // No views or user selections exist in the gate holder. Its updated launcher
            // registry (including SAF results received meanwhile) is saved by AndroidX.
            outState.putBundle(STATE_GATED_FORM, original)
            super.onSaveInstanceState(outState)
            return
        }
        if (viewModelReady) {
            outState.putString(STATE_FORM_OWNER, viewModel.formOwner)
            outState.putBoolean(STATE_FORM_HAS_QUICK, viewModel.hasQuickFlashSelection())
            outState.putBoolean(STATE_FORM_HAS_MASS, !viewModel.currentFlashOperationDraft().isEmpty || viewModel.currentFlashOperationDraft().slot != null)
        }
        outState.putInt("fastboot_section", selectedFastbootSection)
        if (::sparsePanel.isInitialized) sparsePanel.save(outState)
        if (::localHashPanel.isInitialized) localHashPanel.save(outState)
        massPicker.save(outState)
        if (::massQueueUi.isInitialized) outState.putBundle("flash_picker_metadata", Bundle().apply {
            documentLoads.snapshotPending().forEach { (key, uri) -> putString(key, uri.toString()) }
        })
        if (::massQueueUi.isInitialized) outState.putBundle("mass_queue_ui", massQueueUi.saveFormState())
        outState.putBundle(STATE_ADB_WIFI_DRAFT, adbWifiDraft.toBundle())
        outState.putBoolean(STATE_ADB_FILES_OPEN, adbDeviceFilesDialog?.isShowing == true)
        adbDeviceFilesDialog?.takeIf { it.isShowing }?.let { files ->
            outState.putBundle(STATE_ADB_FILES_POSITION, files.savePosition().apply {
                putString("session", viewModel.currentTransportSessionId())
            })
        }
        outState.putBoolean(STATE_ADB_WIFI_OPEN, adbWifiDialog?.isShowing == true)
        outState.putBoolean(STATE_SIDELOAD_PICKER_OPEN, sideloadPickerOpen)
        outState.putBoolean(STATE_SIDELOAD_DISCARD_PICKER, discardOutstandingSideloadResult)
        outState.putBoolean(STATE_SIDELOAD_RESELECT, sideloadReselectRequired)
        outState.putBoolean("quick_picker_open", quickPickerOutstanding)
        outState.putBoolean("quick_picker_discard", discardQuickPickerResult)
        outState.putInt("quick_slot", quickSlotIndex)
        outState.putString("selection.quickProblem", quickReadProblem?.name)
        outState.putString("selection.massProblem", massPickerProblem?.name)
        outState.putString("selection.sideloadProblem", sideloadPickerProblem?.name)
        (selectedSideloadSource as? FirmwareSource.SafDocument)?.let { source ->
            outState.putString(STATE_SIDELOAD_URI, source.uri.toString())
        }
        ((selectedSideloadSource as? FirmwareSource.SafDocument)?.sideloadChoice ?: pendingSideloadReview)?.let {
            outState.putString(STATE_SIDELOAD_CHOICE, it.id)
            outState.putString(STATE_SIDELOAD_HASH, it.review.directoryHash)
            outState.putLong(STATE_SIDELOAD_SIZE, it.review.bytes)
        }
        sideloadProblem?.let {
            outState.putString(STATE_SIDELOAD_ERROR, it.name)
            outState.putString("sideload.rejectedName", rejectedZipName)
        }
        outState.putBoolean(STATE_HOME_DETAILS_EXPANDED, homeDetailsExpanded)
        outState.putBoolean(STATE_UNLOCK_OPTIONS, unlockOptionsExpanded)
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
        if (historyIndex < commandHistory.size) {
            outState.putString("terminal.historyDraft", historyDraft)
            outState.putInt("terminal.anchor", draftAnchor)
            outState.putInt("terminal.focus", draftFocus)
        }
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
        findViewById<View>(R.id.btnOperationHistory).setOnClickListener {
            operationCenterDialog?.dismiss()
            localHashPanel.showHistory()
        }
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
            startDirectSideloadFilePicker()
        }
        findViewById<Button>(R.id.btnStartAdbSideload).setOnClickListener {
            startSelectedSideloadWithConfirmation()
        }
        findViewById<View>(R.id.btnClearSideloadSelection).setOnClickListener {
            clearSideloadSelection()
        }
        updateSideloadSelectionUi()
        // Wireless ADB and remote files are Home shortcuts; workspace Import is in Settings.

        findViewById<Button>(R.id.btnCancel).setOnClickListener {
            requestOperationCancelFromUi()
        }

        etCommand.submitLine = { handleCommandInput() }
        etCommand.setOnEditorActionListener { _, actionId, _ ->
            when (actionId) {
                EditorInfo.IME_ACTION_SEND, EditorInfo.IME_ACTION_DONE -> etCommand.enter()
                else -> false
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
                    consoleSelection.finish() -> Unit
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
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_usb_access_denied))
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
        if (isCurrent) {
            val previousSignature = viewModel.currentUsbLogicalSignature()
                ?: UsbDeviceInspector.selectPrimaryCandidate(device, allowGenericFastboot = true)?.logicalSignature
            val previousVendorId = viewModel.currentUsbVendorId() ?: device.vendorId
            if (!viewModel.disconnectIfCurrentUsbDevice(device)) return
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

        val candidate = UsbDeviceInspector.selectPrimaryCandidate(device)
        if (candidate == null) {
            val generic = UsbDeviceInspector.selectPrimaryCandidate(device, allowGenericFastboot = true)?.needsManualProbe == true
            viewModel.log(getString(if (generic) R.string.usb_manual_probe_hint else R.string.rev11_usb_unsupported_interface))
            viewModel.logFileOnly(UsbDeviceInspector.summarizeDevice(device))
            // Unrelated vendor accessories must not cancel an in-progress mode-switch watch.
            return true
        }
        cancelStartupUsbDiscovery()
        stopModeSwitchWatch()
        requestUsbAccess(candidate, automatic = true)
        updateOtgStatus()
        return true
    }

    private fun requestUsbAccess(
        candidate: UsbDeviceInspector.Candidate,
        automatic: Boolean
    ) {
        if (automatic && candidate.needsManualProbe) return
        val device = candidate.device
        pendingUsbCandidates[device.deviceId] = PendingUsbConnect(candidate, automatic)
        viewModel.log(getString(
            R.string.notice_usb_access, device.productName ?: device.deviceName,
            device.vendorId, device.productId, if (candidate.needsManualProbe) getString(R.string.usb_generic_fastboot_title) else candidate.mode.label,
            candidate.interfaceIndex, candidate.matchKind.label
        ))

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
        // A permission broadcast without its pending confirmation (e.g. after recreation)
        // is not consent to probe an arbitrary vendor interface. Prompt again on manual Scan.
        val candidate = if (pending != null) UsbDeviceInspector.rebindCandidate(device, pending.candidate)
            else UsbDeviceInspector.selectPrimaryCandidate(device)

        if (candidate == null) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_usb_unrecognized))
            viewModel.logFileOnly(UsbDeviceInspector.summarizeDevice(device))
            return
        }
        connectCandidate(candidate, pending?.automatic ?: true)
    }

    private fun connectCandidate(
        candidate: UsbDeviceInspector.Candidate,
        automatic: Boolean
    ) {
        if (candidate.needsManualProbe) viewModel.log(getString(R.string.usb_generic_probe_started))
        else viewModel.log(getString(R.string.shell_usb_mode, candidate.mode.label))
        if (candidate.matchKind != UsbDeviceInspector.MatchKind.CANONICAL) {
            viewModel.log(getString(
                R.string.notice_usb_interface, candidate.matchKind.label, candidate.interfaceClass,
                candidate.interfaceSubclass, candidate.interfaceProtocol, candidate.interfaceIndex
            ))
        }
        viewModel.connectDevice(usbManager, candidate, automatic = automatic)
    }

    private fun scheduleUsbPermissionTimeout(device: UsbDevice) {
        cancelUsbPermissionTimeout(device.deviceId)
        val timeout = Runnable {
            usbPermissionTimeouts.remove(device.deviceId)
            pendingUsbCandidates.remove(device.deviceId)
            if (!usbManager.hasPermission(device)) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_usb_wait_permission))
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
        val startupModeLabel: String = candidate.mode.label
        viewModel.log(getString(R.string.notice_usb_startup, startupModeLabel, candidate.interfaceIndex))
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
            fastbootCandidateCount = candidates.count { it.mode == UsbDeviceInspector.Mode.FASTBOOT && !it.needsManualProbe },
            permittedAdbDeviceCount = permittedAdb
        )
    }

    private fun scanForDevices() {
        cancelStartupUsbDiscovery()
        stopModeSwitchWatch()
        val devices = try {
            usbManager.deviceList.values.toList()
        } catch (error: SecurityException) {
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_usb_scan_denied, error.message ?: error.javaClass.simpleName))
            return
        }
        val candidates = UsbDeviceInspector.findAllCandidates(
            devices,
            includeGenericFastboot = true
        )
        viewModel.log(UsbScanDiagnostics.explain(usbScanEvidence(devices, candidates)))
        when {
            candidates.isEmpty() -> {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_usb_no_compatible))
                logUsbInventoryForTroubleshooting(devices)
            }
            candidates.size == 1 -> {
                val candidate = candidates.first()
                viewModel.log(getString(R.string.notice_usb_found, candidate.displayTitle(getString(R.string.usb_generic_fastboot_title)), candidate.displaySubtitle()))
                connectManualCandidate(candidate)
            }
            else -> showUsbDeviceChooser(candidates)
        }
    }

    private fun showUsbDeviceChooser(candidates: List<UsbDeviceInspector.Candidate>) {
        val items = candidates.mapIndexed { index, candidate ->
            candidate.displayTitle(getString(R.string.usb_generic_fastboot_title), index + 1) + "\n" + candidate.displaySubtitle()
        }.toTypedArray()
        ConnectionUi(this).dialog()
            .setItems(items) { _, which ->
                val selected = candidates[which]
                viewModel.log(getString(R.string.notice_usb_selected, selected.displayTitle(getString(R.string.usb_generic_fastboot_title)), selected.displaySubtitle()))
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
                viewModel.log(getString(R.string.notice_usb_generic_fastboot))
                requestUsbAccess(candidate, automatic = false)
            }
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .showPanel(getString(R.string.usb_generic_fastboot_title), R.drawable.ic_connection_usb)
    }

    private fun logUsbInventoryForTroubleshooting(devices: Collection<UsbDevice>) {
        if (devices.isEmpty()) {
            viewModel.log(getString(R.string.notice_usb_none_visible))
            return
        }
        devices.forEach { device ->
            viewModel.log(getString(
                R.string.notice_usb_non_adb, device.productName ?: device.deviceName,
                device.vendorId, device.productId, device.interfaceCount
            ))
            viewModel.logFileOnly(UsbDeviceInspector.summarizeDevice(device))
        }
    }

    // ─── КОМАНДЫ ─────────────────────────────────────────────────────────────

    private fun handleCommandInput() =
        viewModel.withTerminalCommand(TerminalInput.target(etCommand.text.toString())) {
            handleTerminalCommandInput()
        }

    private fun acceptTerminalLine(raw: String) {
        // Consume a line only after admission. Nothing schedules the rest of the draft.
        val rest = TerminalInput.afterFirstCommand(etCommand.text.toString())
        etCommand.setText(rest)
        etCommand.setSelection(rest.indexOf('\n').let { if (it < 0) rest.length else it })
        addToHistory(raw)
        historyDraft = ""
    }

    private fun handleTerminalCommandInput() {
        val raw = TerminalInput.firstCommand(etCommand.text.toString())
        if (raw.isEmpty()) return
        if (raw.equals("adb", true) || raw.equals("fastboot", true)) {
            viewModel.appendLocalTerminalOutput(getString(R.string.terminal_bare, raw))
            return
        }
        if (viewModel.terminalRun != null ||
            (viewModel.operationActive.value == true && !viewModel.otherTerminalOwnsTransport)) {
            // A draft is never queued. A second Enter after completion is required.
            terminalControls.busy()
            return
        }
        followConsoleAfterCommand = true
        consoleFollowTail = true
        // Terminal commands never inherit a pending GUI Operation Center
        // request (for example after a rejected GUI action with no USB).
        autoShowGuiOperation = false

        val rawLower = raw.lowercase(Locale.US)
        if (isOpenReportsCommand(rawLower)) {
            acceptTerminalLine(raw)
            viewModel.log("> $raw")
            openReportsFolder()
            return
        }

        val route = TerminalCommandRoutingPolicy.resolve(
            raw = raw,
            currentContext = currentTab,
            interactiveAdbShellActive = viewModel.isInteractiveAdbShellActive(),
        )
        if (route !is TerminalCommandRoutingPolicy.Route.Local &&
            route !is TerminalCommandRoutingPolicy.Route.FastbootShell) {
            if (viewModel.otherTerminalOwnsTransport) {
                terminalControls.busy()
                return
            }
            if (route != TerminalCommandRoutingPolicy.Route.RefreshInventory) acceptTerminalLine(raw)
        }
        when (route) {
            TerminalCommandRoutingPolicy.Route.CachedInventory -> showCachedInventory()
            TerminalCommandRoutingPolicy.Route.RefreshInventory -> {
                viewModel.log("> $raw")
                if (viewModel.refreshFastbootDiagnostics()) acceptTerminalLine(raw)
            }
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
            type == "adb" && lowerCmd.startsWith("shell ") -> AdbShellCommandText.remote(cleanCmd.substringAfterWord("shell").trimStart())
            type == "adb" -> cleanCmd
            else -> cleanRaw
        }

        if (shellLine.isBlank()) {
            viewModel.log(getString(R.string.notice_shell_already_open))
            return
        }

        viewModel.sendInteractiveAdbShellInput(shellLine)
    }

    private fun runLocalTerminal(raw: String, command: String) {
        if (command == "clear") {
            acceptTerminalLine(raw)
            viewModel.clearTerminal()
            return
        }
        val quickOutput = viewModel.localShell.quickOutput(
            command,
            resources.getStringArray(R.array.local_terminal_help).asList(),
        )
        if (quickOutput != null) {
            acceptTerminalLine(raw)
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
            DeviceViewModel.LocalTerminalAdmission.STARTED -> acceptTerminalLine(raw)
            DeviceViewModel.LocalTerminalAdmission.LOCAL_BUSY -> viewModel.logLocalTerminal(
                getString(R.string.local_terminal_wait_local, "Ctrl+C")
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

    private fun renderTerminalInput() {
        if (::terminalControls.isInitialized) terminalControls.render()
    }

    private fun showCachedInventory() {
        viewModel.log("> :inventory")
        val (snapshot, notice) = viewModel.inventoryView()
        if (snapshot == null) {
            val message = notice ?: R.string.terminal_inventory_not_read
            viewModel.appendLocalTerminalOutput(getString(message))
            return
        }
        notice?.let { viewModel.appendLocalTerminalOutput(getString(it)) }
        viewModel.appendLocalTerminalOutput(getString(R.string.terminal_inventory_cached,
            snapshot.finalStatus, snapshot.warnings.size))
        viewModel.appendLocalTerminalOutput(inventorySummary(snapshot).trim().removePrefix("|").trimStart())
        // Show only concrete entries from this snapshot, not slot-family guesses or preset targets.
        val rows = snapshot.entries.take(12)
        rows.forEach { entry ->
            val safeName = entry.name.filterNot(Char::isISOControl).let {
                if (it.length <= 96) it else it.take(95) + "…"
            }
            viewModel.appendLocalTerminalOutput("$safeName · ${entry.sizeBytes?.let(::formatFileSize) ?: "—"}")
        }
        if (snapshot.entries.size > rows.size) {
            viewModel.appendLocalTerminalOutput(getString(R.string.terminal_inventory_more, snapshot.entries.size - rows.size))
        }
    }

    private fun inventorySummary(snapshot: FastbootPartitionInventory.Snapshot): String {
        val normal = snapshot.entries.count { it.risk == FastbootPartitionInventory.RiskTier.NORMAL }
        val advanced = snapshot.entries.count { it.risk == FastbootPartitionInventory.RiskTier.ADVANCED }
        val critical = snapshot.entries.count { it.risk == FastbootPartitionInventory.RiskTier.CRITICAL }
        val logical = snapshot.entries.count { it.storage == FastbootPartitionInventory.StorageKind.LOGICAL }
        val physical = snapshot.entries.count { it.storage == FastbootPartitionInventory.StorageKind.PHYSICAL }
        val incomplete = snapshot.entries.count { it.missingFields.isNotEmpty() }
        return getString(
            R.string.device_inventory_summary,
            snapshot.entries.size,
            normal,
            advanced,
            critical,
            physical,
            logical,
            incomplete
        )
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
                        getString(R.string.notice_adb_offline)
                    )
                } else {
                    viewModel.runAdbService(action.service)
                }
            }
            is TerminalAction.AdbShell -> {
                if (viewModel.adbProtocol?.isConnected != true) {
                    viewModel.log(
                        DiagnosticLogPolicy.Level.ERROR,
                        getString(R.string.notice_adb_offline)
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
        viewModel.log(getString(R.string.notice_format, format))
        return null
    }

    private data class FastbootTerminalRequest(val action: TerminalAction, val serial: String?)

    private val fastbootOptions = FastbootOptionParser { message, argument ->
        viewModel.log(if (argument == null) getString(message) else getString(message, argument))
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

        val parsedOptions = fastbootOptions.parse(rawTokens) ?: return null
        if (parsedOptions.tokens.isEmpty() && !parsedOptions.wipe && parsedOptions.setActive == null) {
            viewModel.log(getString(R.string.notice_fastboot_incomplete))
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
                viewModel.log(getString(R.string.notice_local_flags))
                return null
            }
            return FastbootTerminalRequest(action, parsedOptions.serial)
        }
        val steps = when (action) {
            is TerminalAction.FastbootPlan -> action.steps
            is TerminalAction.RawFastboot -> {
                val op = action.command.substringBefore(' ').substringBefore(':')
                if (!op.matches(Regex("^-{0,2}[A-Za-z0-9][A-Za-z0-9._-]*$"))) {
                    viewModel.log(getString(R.string.notice_fastboot_invalid, op)); return null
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
            viewModel.log(getString(R.string.notice_sparse_option))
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
                    viewModel.log(getString(R.string.notice_fetch_single))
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
                val slot = tokens.getOrNull(1)?.let { fastbootOptions.normalizeFastbootSlot(it) }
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
                    getString(R.string.notice_desktop_action, op)
                )
                null
            }

            "flashing" -> {
                if (tokens.size < 2) return invalidTerminalFormat("fastboot flashing <unlock|lock|unlock_critical|lock_critical|get_unlock_ability>")
                TerminalAction.RawFastboot(clean)
            }

            "oem" -> TerminalAction.RawFastboot(clean)

            "update", "flashall" -> {
                viewModel.log(getString(R.string.notice_desktop_batch, op))
                null
            }

            else -> TerminalAction.RawFastboot(clean)
        }
    }

    private fun parseAdbCommand(cmd: String): TerminalAction? {
        val clean = cmd.trim()
        if (clean.isBlank()) return null
        if (!TerminalInput.balanced(clean)) {
            viewModel.log(getString(R.string.notice_quoting))
            return null
        }
        val tokens = tokenizeCommandLine(clean)
        if (tokens.isEmpty()) return null
        val op = tokens[0].lowercase(Locale.US)

        if (op.startsWith("-")) {
            viewModel.log(getString(R.string.notice_adb_option, op))
            return null
        }
        if (warnIfBatchOrShellSyntax(op, clean, isAdbTab = true)) return null

        return when (op) {
            "status", "devices", "get-state" -> TerminalAction.LocalStatus
            "reports", "open-reports", "report-folder", "reports-folder" -> TerminalAction.OpenReportsFolder

            "shell" -> {
                val shellCommand = clean.substringAfterWord("shell").trim()
                adbShellAction(shellCommand, explicitShell = true)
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
                        viewModel.log(getString(R.string.notice_package_type, packageFile.name))
                    }
                    val options = tokens.drop(1).dropLast(1)
                    TerminalAction.AdbInstall(packageFile, options)
                }
            }

            "install-multiple" -> parseAdbInstallMultiple(tokens)

            "sync" -> {
                viewModel.log(getString(R.string.notice_sync_hint))
                null
            }

            "sideload" -> {
                viewModel.log(getString(R.string.notice_sideload_hint))
                null
            }

            else -> adbShellAction(clean)
        }
    }

    /**
     * A shell command, with an unquoted `> file` / `>> file` saved on this phone. The file is
     * resolved exactly like an `adb pull` destination: relative to /sdcard/Download/NekoFlash.
     */
    private fun adbShellAction(command: String, explicitShell: Boolean = false): TerminalAction? {
        fun deviceText(raw: String) = if (explicitShell) AdbShellCommandText.remote(raw) else raw
        return when (val parsed = AdbShellRedirectPolicy.parse(command)) {
            AdbShellRedirectPolicy.Parsed.None -> TerminalAction.AdbShell(deviceText(command))
            is AdbShellRedirectPolicy.Parsed.Invalid -> {
                viewModel.log("❌ ${parsed.reason}")
                null
            }
            is AdbShellRedirectPolicy.Parsed.Redirect -> {
                val remote = deviceText(parsed.command)
                val file = resolveTerminalOutputFile(
                    parsed.target, AdbShellRedirectPolicy.defaultFileName(remote)
                ) ?: return null
                TerminalAction.AdbShell(remote, AdbProtocol.ShellRedirect(file, parsed.append))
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
            viewModel.log(getString(R.string.notice_splits_missing))
            viewModel.log(getString(R.string.notice_splits_example))
            return null
        }

        val hasBaseLikeFile = files.any { it.name.equals("base.apk", ignoreCase = true) || it.name.startsWith("base-", ignoreCase = true) }
        if (!hasBaseLikeFile) {
            viewModel.log(getString(R.string.notice_base_missing))
        }

        return TerminalAction.AdbInstallMultiple(files, options)
    }


    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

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
            viewModel.log(getString(R.string.notice_size_empty))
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
            viewModel.log(getString(R.string.notice_size_invalid, raw))
            return null
        }
        val bytes = try {
            Math.multiplyExact(value, multiplier)
        } catch (_: ArithmeticException) {
            viewModel.log(getString(R.string.notice_size_overflow, raw))
            return null
        }
        if (bytes <= 0L) {
            viewModel.log(getString(R.string.notice_size_zero))
            return null
        }
        return bytes
    }

    private fun resolveTerminalLocalPath(pathText: String, requireReadable: Boolean = true): File? {
        val rawPath = pathText.trim().trim('"', '\'')
        if (rawPath.isBlank()) {
            viewModel.log(getString(R.string.notice_path_empty))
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
            viewModel.log(getString(R.string.notice_path_missing, file.absolutePath))
            viewModel.log(getString(R.string.notice_relative_path, folderName))
            null
        }
    }

    private fun resolveTerminalFile(pathText: String): File? {
        val file = resolveTerminalLocalPath(pathText) ?: return null
        return if (file.isFile) {
            file
        } else {
            viewModel.log(getString(R.string.notice_file_expected, file.absolutePath))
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
            viewModel.log(getString(R.string.notice_folder_failed, parent.absolutePath))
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

    private fun updateSessionNumber() {
        findViewById<TextView>(R.id.btnTerminalSessions).apply {
            text = String.format(resources.configuration.locales[0], "[%d]", viewModel.terminalId)
            contentDescription = getString(R.string.terminal_session_number, viewModel.terminalId)
        }
    }

    private fun rememberTerminalDraft() {
        val draft = viewModel.terminalDraft
        draft.history.clear()
        draft.history.addAll(commandHistory)
        draft.index = historyIndex
        draft.held = historyDraft
        draft.anchor = draftAnchor
        draft.focus = draftFocus
        // Raw PTY echo is drawn separately and never appears in this Editable.
        draft.input = etCommand.text.toString()
        draft.start = etCommand.selectionStart
        draft.end = etCommand.selectionEnd
        val layout = rvConsoleOutput.layoutManager as? LinearLayoutManager ?: return
        draft.scrollRow = if (consoleFollowTail) -1 else layout.findFirstVisibleItemPosition()
        draft.scrollOffset = layout.findViewByPosition(draft.scrollRow)?.let { it.top - rvConsoleOutput.paddingTop } ?: 0
    }

    private fun restoreTerminalDraft() {
        val draft = viewModel.terminalDraft
        commandHistory.clear()
        commandHistory.addAll(draft.history)
        historyIndex = draft.index.coerceIn(0, commandHistory.size)
        historyDraft = draft.held
        draftAnchor = draft.anchor
        draftFocus = draft.focus
        etCommand.setText(draft.input)
        etCommand.setSelection(draft.start.coerceIn(0, draft.input.length), draft.end.coerceIn(0, draft.input.length))
    }

    internal fun switchTerminal(id: Int?, closeCurrent: Boolean = false) {
        if (id == viewModel.terminalId) return
        consoleSelection.finish()
        rememberTerminalDraft()
        if (!viewModel.selectTerminal(id, closeCurrent)) return
        terminalControls.switching()
        etCommand.switchEditor()
        followConsoleAfterCommand = false
        pendingConsoleSnapshot = null
        rvConsoleOutput.stopScroll()
        val draft = viewModel.terminalDraft
        consoleFollowTail = draft.scrollRow < 0
        restoreTerminalDraft()
        updateSessionNumber()
        viewModel.publishSelectedTerminal()
        flushConsoleRender(pinToBottom = draft.scrollRow < 0, pinToTop = draft.scrollRow >= 0)
        if (draft.scrollRow >= 0) {
            (rvConsoleOutput.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(
                draft.scrollRow.coerceAtMost((consoleLogAdapter.itemCount - 1).coerceAtLeast(0)), draft.scrollOffset)
        }
        renderTerminalOperationStatus()
    }

    internal fun showTerminalSessions(): androidx.appcompat.app.AlertDialog {
        val tabs = viewModel.terminalTabs()
        val current = viewModel.terminalId
        return AppPanel(this, R.string.terminal_sessions, R.drawable.ic_panel_layers).apply {
            tabs.forEach { tab ->
                val title = getString(R.string.terminal_session_number, tab.id)
                val detail = listOfNotNull(tab.running, tab.path).joinToString(" · ")
                row(if (tab.id == current) "✓ $title" else title, R.drawable.ic_panel_terminal, detail) {
                    switchTerminal(tab.id)
                }
            }
            if (tabs.size > 1 && viewModel.terminalRun == null) {
                val index = tabs.indexOfFirst { it.id == current }
                val next = tabs[if (index == 0) 1 else index - 1]
                row(getString(R.string.terminal_close_session, current), R.drawable.ic_close, destructive = true) {
                    if (current == viewModel.terminalId) switchTerminal(next.id, closeCurrent = true)
                }
            }
            primary(R.string.terminal_new_session, R.drawable.ic_panel_terminal) { switchTerminal(null) }
        }.show()
    }

    private fun addToHistory(command: String) {
        if (command.length <= 2048 && commandHistory.lastOrNull() != command) {
            commandHistory.add(command)
            if (commandHistory.size > 50) commandHistory.removeAt(0)
        }
        historyIndex = commandHistory.size
    }

    private var historyDraft = ""
    private var draftAnchor = 0
    private var draftFocus = 0

    private fun navigateHistory(direction: Int) {
        if (commandHistory.isEmpty()) return
        if (historyIndex == commandHistory.size) {
            if (direction > 0) return
            historyDraft = etCommand.text.toString()
            draftAnchor = etCommand.selectionStart
            draftFocus = etCommand.selectionEnd
        }
        historyIndex = (historyIndex + direction).coerceIn(0, commandHistory.size)
        etCommand.setText(if (historyIndex == commandHistory.size) historyDraft else commandHistory[historyIndex])
        val length = etCommand.text?.length ?: 0
        if (historyIndex == commandHistory.size) {
            etCommand.setSelection(draftAnchor.coerceIn(0, length), draftFocus.coerceIn(0, length))
        } else etCommand.setSelection(length)
    }

    // ─── РАЗРЕШЕНИЯ И ФАЙЛЫ ──────────────────────────────────────────────────

    private fun registerDirectSideloadLauncher() {
        sideloadZipLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            finishSideloadPicker(result.resultCode, result.data?.data)
        }
    }

    private fun finishSideloadPicker(resultCode: Int, uri: Uri?) {
        if (!sideloadPickerOpen) return
        val ignore = discardOutstandingSideloadResult
        sideloadPickerOpen = false
        discardOutstandingSideloadResult = false
        updateSideloadSelectionUi()
        if (ignore || resultCode != Activity.RESULT_OK) return // cancellation keeps prior choice
        sideloadPickerProblem = null
        if (uri?.scheme != android.content.ContentResolver.SCHEME_CONTENT) {
            discardSideloadSelection()
            sideloadProblem = SideloadPackage.Problem.UNREADABLE
            updateSideloadSelectionUi()
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev12_sideload_no_uri))
        } else readSideloadChoice(uri)
    }

    private fun readSideloadChoice(uri: Uri) {
        readSideloadChoice(uri, null)
    }

    private fun readSideloadChoice(uri: Uri, restoring: SideloadPackage.Choice?) {
        selectedSideloadSource = null
        rejectedZipName = null
        sideloadPickerProblem = null
        sideloadProblem = null
        sideloadReselectRequired = false
        pendingSideloadReview = restoring
        var reviewedName: String? = null
        documentLoads.readChecked("sideload", uri, { info, _, signal ->
            val display = WorkspaceImportNaming.sourceDisplayName(
                info.name ?: getString(R.string.rev12_sideload_unnamed))
            reviewedName = display
            val source = FirmwareSource.SafDocument(uri, display, info.bytes)
            try {
                SideloadPackage.checkName(display)
                if (info.bytes == 0L) throw SideloadPackage.Invalid(SideloadPackage.Problem.EMPTY)
                val review = source.open(contentResolver, signal).use { fd ->
                    SideloadPackage.inspect(display, info.bytes, fd, signal::throwIfCanceled)
                }
                if (restoring != null && review != restoring.review)
                    throw SideloadPackage.Invalid(SideloadPackage.Problem.CHANGED)
                val choice = restoring ?: SideloadPackage.Choice(java.util.UUID.randomUUID().toString(), review)
                source.copy(sizeHint = review.bytes, sideloadChoice = choice) to null
            } catch (e: SideloadPackage.Invalid) {
                null to e.problem
            } catch (e: Exception) {
                signal.throwIfCanceled()
                if (e is kotlinx.coroutines.CancellationException) throw e
                viewModel.logFileOnly("Sideload input could not be opened/read: ${e.javaClass.simpleName}")
                null to SideloadPackage.Problem.UNREADABLE
            }
        }, failed = { failure ->
            pendingSideloadReview = null
            sideloadProblem = SideloadPackage.Problem.UNREADABLE
            viewModel.logFileOnly("Sideload provider metadata failed: ${failure.javaClass.simpleName}")
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(SideloadPackage.Problem.UNREADABLE.label))
            updateSideloadSelectionUi()
        }) { (source, problem) ->
            pendingSideloadReview = null
            if (source != null && source.sideloadChoice?.id == viewModel.installedSideloadChoice.value) {
                discardSideloadSelection()
                return@readChecked
            }
            selectedSideloadSource = source
            rejectedZipName = reviewedName.takeIf { problem != null }
            sideloadProblem = problem
            if (source != null) viewModel.log(getString(R.string.rev12_sideload_source_selected, source.displayName))
            else if (problem != null) viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(problem.label))
            updateSideloadSelectionUi()
        }
        updateSideloadSelectionUi()
    }

    private fun restoreSideloadSelection(savedInstanceState: Bundle?) {
        // Migrate only the pre-Stage-5 UI preference. The attempt-bound recovery journal
        // is separate, and the original document/grant can belong to other operations.
        if (savedInstanceState == null) {
            lifecycleScope.launch(Dispatchers.IO) {
                getSharedPreferences(SIDELOAD_SELECTION_PREFS, Context.MODE_PRIVATE).edit { clear() }
            }
            return
        }
        rejectedZipName = savedInstanceState.getString("sideload.rejectedName")
        sideloadProblem = savedInstanceState.getString(STATE_SIDELOAD_ERROR)?.let { tag ->
            SideloadPackage.Problem.entries.find { it.name == tag }
        }
        val uri = savedInstanceState.getString(STATE_SIDELOAD_URI)?.toUri()
        val id = savedInstanceState.getString(STATE_SIDELOAD_CHOICE)
        val hash = savedInstanceState.getString(STATE_SIDELOAD_HASH)
        val size = savedInstanceState.getLong(STATE_SIDELOAD_SIZE)
        if (id != null && hash != null && size > 0) {
            pendingSideloadReview = SideloadPackage.Choice(id, SideloadPackage.Review(size, hash))
            if (uri?.scheme == "content") readSideloadChoice(uri, pendingSideloadReview)
        } else if (uri != null || savedInstanceState.containsKey("sideload_workspace_name")) {
            // Old Bundles did not carry a validated receipt; never auto-admit them.
            sideloadReselectRequired = true
        }
    }

    private fun clearSideloadSelection() {
        if (viewModel.operationActive.value == true) return
        discardSideloadSelection()
        viewModel.log(getString(R.string.layout_sideload_selection_cleared))
    }

    private fun discardSideloadSelection() {
        // Android may already own the chooser. Keep its slot reserved up to delivery,
        // so an older result cannot be mistaken for a second launch after clear.
        if (sideloadPickerOpen) discardOutstandingSideloadResult = true
        documentLoads.cancel("sideload")
        selectedSideloadSource = null
        pendingSideloadReview = null
        sideloadReselectRequired = false
        rejectedZipName = null
        sideloadPickerProblem = null
        sideloadProblem = null
        updateSideloadSelectionUi()
    }

    private fun updateSideloadSelectionUi() {
        val source = selectedSideloadSource
        val checking = documentLoads.loading("sideload")
        val picker = findViewById<com.google.android.material.button.MaterialButton>(R.id.btnAdbSideload)
        bindFirmwarePicker(picker, source?.displayName, R.string.layout_choose_zip_sideload)
        picker.isEnabled = !sideloadPickerOpen
        val detail = when {
            checking -> getString(R.string.document_reading_metadata)
            sideloadProblem != null -> getString(requireNotNull(sideloadProblem).label)
            source == null -> getString(if (sideloadReselectRequired) R.string.sideload_reselect else R.string.layout_sideload_no_file)
            else -> {
                val size = source.sizeHint?.takeIf { it > 0 }?.let { imageSize(it) }
                    ?: getString(R.string.layout_sideload_size_unknown)
                if (source.displayName.endsWith(".zip", true))
                    getString(R.string.layout_sideload_selected_details, "ZIP", size) else size
            }
        }
        val invalid = !checking && (sideloadReselectRequired || sideloadProblem != null)
        val pickerIssue = !checking && sideloadPickerProblem != null
        val feedback = listOfNotNull(detail, sideloadPickerProblem?.takeIf { pickerIssue }?.let { getString(it.label) })
            .distinct().joinToString("\n")
        findViewById<TextView>(R.id.tvSideloadSelectedZip).selectionFeedback(
            feedback, if (invalid) R.string.selection_problem else if (pickerIssue) R.string.selection_picker_problem else null,
            picker, rejectedZipName, severity = when {
                invalid -> SelectionFeedbackSeverity.ERROR
                pickerIssue && source != null -> SelectionFeedbackSeverity.WARNING
                pickerIssue -> SelectionFeedbackSeverity.ERROR
                checking -> SelectionFeedbackSeverity.CHECKING
                else -> SelectionFeedbackSeverity.INFO
            }
        )
        findViewById<View>(R.id.btnClearSideloadSelection).apply {
            isVisible = source != null || checking || (sideloadPickerOpen && !discardOutstandingSideloadResult) ||
                sideloadPickerProblem != null || sideloadReselectRequired || sideloadProblem != null
            isEnabled = isVisible && viewModel.operationActive.value != true
        }
        val canStart = !sideloadPickerOpen && !checking && (source as? FirmwareSource.SafDocument)?.sideloadChoice != null && viewModel.operationActive.value != true &&
            viewModel.adbProtocol?.let { it.isConnected && it.peerMode == AdbProtocol.PeerMode.SIDELOAD } == true &&
            viewModel.connectionState.value == DeviceViewModel.ConnectionState.ADB &&
            viewModel.adbPeerMode.value == AdbProtocol.PeerMode.SIDELOAD
        findViewById<Button>(R.id.btnStartAdbSideload).isEnabled = canStart
        findViewById<TextView>(R.id.tvSideloadReadiness).apply {
            isVisible = source != null && !checking
            setTextColor(getColor(if (canStart) R.color.log_success else R.color.text_secondary))
            if (source != null) setText(when {
                canStart -> R.string.sideload_ready
                viewModel.operationActive.value == true -> R.string.operation_wait_until_finished
                else -> R.string.sideload_waiting_for_recovery
            })
        }
    }

    private fun startSelectedSideloadWithConfirmation() {
        if (sideloadPickerOpen || documentLoads.loading("sideload")) return
        val source = selectedSideloadSource as? FirmwareSource.SafDocument ?: return
        if (source.sideloadChoice == null) return
        val protocol = viewModel.adbProtocol
        if (protocol?.isConnected != true || protocol.peerMode != AdbProtocol.PeerMode.SIDELOAD ||
            viewModel.operationActive.value == true ||
            viewModel.connectionState.value != DeviceViewModel.ConnectionState.ADB ||
            viewModel.adbPeerMode.value != AdbProtocol.PeerMode.SIDELOAD) {
            viewModel.log(getString(R.string.rev12_sideload_mode_inactive,
                viewModel.adbPeerMode.value?.name ?: "UNKNOWN"))
            updateSideloadSelectionUi()
            return
        }
        val size = source.sizeHint?.takeIf { it > 0L }?.let(::formatFileSize)
            ?: getString(R.string.layout_sideload_size_unknown)
        flashConfirmationDialog?.dismiss()
        val dialog = ConnectionUi(this).dialog()
            .setMessage(getString(R.string.layout_sideload_confirm_message, source.displayName, size))
            .setNegativeButton(R.string.cancel_upper, null)
            .setPositiveButton(R.string.layout_sideload_start) { _, _ ->
                // Re-check identity and state after the dialog, never reuse a replaced choice.
                if (sideloadPickerOpen || documentLoads.loading("sideload") || selectedSideloadSource != source ||
                    viewModel.adbProtocol !== protocol || !protocol.isConnected || protocol.peerMode != AdbProtocol.PeerMode.SIDELOAD ||
                    viewModel.operationActive.value == true ||
                    viewModel.adbPeerMode.value != AdbProtocol.PeerMode.SIDELOAD ||
                    viewModel.connectionState.value != DeviceViewModel.ConnectionState.ADB) {
                    Toast.makeText(this, R.string.flash_review_changed, Toast.LENGTH_SHORT).show()
                    updateSideloadSelectionUi()
                    return@setPositiveButton
                }
                autoShowGuiOperation = true
                viewModel.runSideload(source, protocol)
            }
            .showPanel(getString(R.string.layout_sideload_confirm_title), R.drawable.ic_nav_sideload)
        flashConfirmationDialog = dialog
        dialog.setOnDismissListener { if (flashConfirmationDialog === dialog) flashConfirmationDialog = null }
    }

    private fun startDirectSideloadFilePicker() {
        if (sideloadPickerOpen) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/zip", "application/x-zip-compressed",
                "application/octet-stream"
            ))
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        try {
            sideloadPickerOpen = true
            discardOutstandingSideloadResult = false
            updateSideloadSelectionUi()
            sideloadZipLauncher.launch(intent)
        } catch (error: Exception) {
            sideloadPickerOpen = false
            sideloadPickerProblem = FilePickerProblem.PICKER_UNAVAILABLE
            updateSideloadSelectionUi()
            viewModel.log(
                DiagnosticLogPolicy.Level.ERROR,
                getString(R.string.rev11_picker_open_failed, error.message ?: error.javaClass.simpleName)
            )
        }
    }

    private fun readImageSelection(key: String, data: Intent?, ready: (FirmwareSource.SafDocument) -> Unit) {
        documentLoads.cancel(key)
        viewModel.clearQuickFlashSource()
        quickReadProblem = null
        val uri = data?.data?.takeIf { it.scheme == ContentResolver.SCHEME_CONTENT } ?: run {
            quickReadProblem = FilePickerProblem.NO_DOCUMENT
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev13_picker_no_document))
            renderFlashActions()
            return
        }
        documentLoads.read(key, uri, failed = {
            quickReadProblem = FilePickerProblem.UNREADABLE
            renderFlashActions()
        }) { metadata, grant ->
            if (!grant) viewModel.log(getString(R.string.rev24_source_transient))
            val name = WorkspaceImportNaming.sourceDisplayName(metadata.name ?: getString(R.string.rev13_unnamed_image))
            ready(FirmwareSource.SafDocument(uri, name, metadata.bytes))
            renderFlashActions()
        }
        renderFlashActions()
    }

    private fun publishQuickChoice(source: FirmwareSource.SafDocument) {
        viewModel.selectQuickFlashSource(source)
        viewModel.log(getString(R.string.rev13_image_selected, source.displayName))
    }

    /** Rotation can cancel the old Activity while a document provider is still answering.
     * Re-run only the selected URI's metadata read, never an operation or confirmation. */
    private fun restorePendingFirmwareMetadata(saved: Bundle?) {
        saved ?: return
        saved.keySet().forEach { key ->
            val uri = saved.getString(key)?.toUri()?.takeIf { it.scheme == "content" } ?: return@forEach
            val data = Intent().setData(uri)
            when {
                key == "quick" -> readImageSelection(key, data, ::publishQuickChoice)
                key == "sideload" -> readSideloadChoice(uri, pendingSideloadReview)
                // Old (1042) metadata entries are not consent to silently queue a source.
                // New forms restore the mapping DialogFragment, never a pending write.
            }
        }
    }

    private fun registerQuickImageLauncher() {
        quickImageLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val accept = quickPickerOutstanding && !discardQuickPickerResult
            quickPickerOutstanding = false
            discardQuickPickerResult = false
            if (accept && result.resultCode == Activity.RESULT_OK) readImageSelection("quick", result.data) { publishQuickChoice(it) }
            renderFlashActions()
        }
    }

    private fun registerMassImageLauncher() {
        massImageLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val uris = if (result.resultCode == Activity.RESULT_OK) listOfNotNull(result.data?.data) else emptyList()
            if (result.resultCode == Activity.RESULT_OK && uris.isEmpty())
                onMassPickerResult(uris, batch = false, missingDocument = true)
            else onMassPickerResult(uris, batch = false)
        }
    }

    private fun registerMassBatchImageLauncher() {
        supportFragmentManager.setFragmentResultListener(MassFlashImageMappingDialog.RESULT_KEY, this) { _, result ->
            if (MassFlashImageMappingDialog.epoch(result) != massPicker.generation || viewModel.operationActive.value == true)
                return@setFragmentResultListener
            val old = MassFlashImageMappingDialog.editing(result)
            val mapped = MassFlashImageMappingDialog.readResult(result)
            val targets = MassFlashImageMappingDialog.targets(result)
            val before = viewModel.currentFlashOperationDraft()
            val collisions = before.items.filter { it.partition in targets && it != old }
            if (targets.isEmpty() || targets.distinct().size != targets.size ||
                collisions != MassFlashImageMappingDialog.reviewedReplacements(result) ||
                viewModel.queueSourceState.value?.pending.orEmpty().isNotEmpty() || (old != null && old !in before.items)) {
                Toast.makeText(this, R.string.pro_review_source_changed, Toast.LENGTH_SHORT).show()
                return@setFragmentResultListener
            }
            if (old != null) {
                val destination = targets.singleOrNull() ?: return@setFragmentResultListener
                viewModel.retargetFlashQueueItem(old, destination, allowReplace = collisions.isNotEmpty())
            } else if (mapped.size == targets.size) {
                if (MassFlashImageMappingDialog.hasTransientGrant(result)) viewModel.log(getString(R.string.rev24_source_transient))
                viewModel.addFlashQueueSources(mapped)
            }
        }
        massBatchImageLauncher = registerForActivityResult(DocumentPickerContract(multiple = true)) { result ->
            val uris = result.documents
            if (result.malformed) onMassPickerResult(uris, batch = true, missingDocument = true)
            else onMassPickerResult(uris, batch = true)
        }
    }

    internal fun massMappingDraft() = viewModel.currentFlashOperationDraft()

    private fun massPartitionChoices() =
        (FLASH_PRESET_PARTITIONS + viewModel.currentFastbootPartitionInventory()?.entries.orEmpty().map { it.name }).distinct()

    private fun canOpenMassForm(): Boolean = !isFinishing && !isDestroyed &&
        !supportFragmentManager.isStateSaved && !massMappingEnqueued &&
        supportFragmentManager.findFragmentByTag(MassFlashImageMappingDialog.RESULT_KEY) == null

    private fun showMassMapping(form: MassFlashImageMappingDialog) {
        if (!canOpenMassForm()) return
        massMappingEnqueued = true
        form.show(supportFragmentManager.beginTransaction().runOnCommit { massMappingEnqueued = false },
            MassFlashImageMappingDialog.RESULT_KEY)
    }

    private fun syncMassPickerControls() {
        if (::massQueueUi.isInitialized) {
            massQueueUi.setPickerOutstanding(massPicker.outstanding)
            renderFlashActions()
        }
    }

    private fun admitMassPicker(batch: Boolean): Boolean {
        if (!canOpenMassForm() || viewModel.operationActive.value == true ||
            viewModel.queueSourceState.value?.pending.orEmpty().isNotEmpty() || !massPicker.issue(batch)) return false
        syncMassPickerControls()
        return true
    }

    private fun onMassPickerResult(uris: List<Uri>, batch: Boolean, missingDocument: Boolean = false) {
        val epoch = massPicker.drain(batch)
        if (epoch == null || viewModel.operationActive.value == true) {
            syncMassPickerControls()
            return
        }
        if (missingDocument || uris.any { it.scheme != ContentResolver.SCHEME_CONTENT }) {
            // Refuse the whole malformed selection rather than silently accepting a subset.
            massPickerProblem = FilePickerProblem.NO_DOCUMENT
        } else if (uris.isNotEmpty()) {
            massPickerProblem = null
            showMassMapping(MassFlashImageMappingDialog.create(uris.distinct(), massPartitionChoices(), epoch))
        }
        syncMassPickerControls()
    }

    private fun startMassBatchImagePicker() {
        if (!admitMassPicker(batch = true)) return
        runCatching { massBatchImageLauncher.launch(arrayOf("*/*")) }.onFailure {
            massPicker.drain(batch = true)
            massPickerProblem = FilePickerProblem.PICKER_UNAVAILABLE
            syncMassPickerControls()
            viewModel.log(getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun imageDocumentIntent() = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
    }

    private fun startQuickImageDocumentPicker() {
        if (quickPickerOutstanding) return
        quickPickerOutstanding = true
        discardQuickPickerResult = false
        renderFlashActions()
        runCatching { quickImageLauncher.launch(imageDocumentIntent()) }.onFailure {
            quickPickerOutstanding = false
            quickReadProblem = FilePickerProblem.PICKER_UNAVAILABLE
            renderFlashActions()
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private fun startMassImageDocumentPicker() {
        if (!admitMassPicker(batch = false)) return
        runCatching { massImageLauncher.launch(imageDocumentIntent()) }.onFailure {
            massPicker.drain(batch = false)
            massPickerProblem = FilePickerProblem.PICKER_UNAVAILABLE
            syncMassPickerControls()
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
        }
    }

    private lateinit var localHashPanel: LocalHashPanel
    internal lateinit var sparsePanel: SparsePanel
        private set

    private fun registerImportLauncher() {
        importFileLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode != Activity.RESULT_OK) {
                viewModel.log(getString(R.string.notice_import_cancelled))
                return@registerForActivityResult
            }
            val uri = result.data?.data
            if (uri == null) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_no_uri))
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
                    viewModel.log(getString(R.string.notice_mi_cancelled))
                } else {
                    miAuthExchangeState = MiAuthExchangeState.ERROR
                    viewModel.log(getString(R.string.notice_mi_failed, reason))
                }
                buildUnlockPage()
                return@registerForActivityResult
            }
            val passToken = activityResult.data?.getStringExtra(MiLoginActivity.EXTRA_PASS_TOKEN)
            val deviceId = activityResult.data?.getStringExtra(MiLoginActivity.EXTRA_DEVICE_ID)
            val userId = activityResult.data?.getStringExtra(MiLoginActivity.EXTRA_USER_ID)
            if (passToken.isNullOrEmpty() || deviceId.isNullOrEmpty() || userId.isNullOrEmpty()) {
                miAuthExchangeState = MiAuthExchangeState.ERROR
                viewModel.log(getString(R.string.notice_mi_missing))
                buildUnlockPage()
                return@registerForActivityResult
            }
            viewModel.log(getString(R.string.notice_mi_auth))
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
                    viewModel.log(getString(R.string.notice_mi_token, error.message ?: error.javaClass.simpleName))
                    viewModel.log(getString(R.string.notice_mi_vpn))
                    buildUnlockPage()
                }
            }
        }
    }

    private fun startMiLogin() {
        viewModel.log(getString(R.string.notice_mi_start))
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

    private fun openImageResult(target: String, directory: Boolean) {
        val result = File(target)
        val folder = if (directory) result else result.parentFile ?: return
        val root = Environment.getExternalStorageDirectory()
        val relative = folder.relativeToOrNull(root)?.invariantSeparatorsPath
        if (relative != null && !relative.startsWith("..")) {
            val uri = DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:$relative")
            val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR)
            try {
                startActivity(view)
                return
            } catch (_: android.content.ActivityNotFoundException) {
                // Some file managers do not expose a directory viewer.
            } catch (_: SecurityException) {
                // The user can still paste the path into a file manager.
            }
        }
        val message = if (putSensitiveClip(getString(R.string.sparse_folder), folder.path))
            R.string.image_folder_copy else R.string.notice_clipboard_failed
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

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
                .createPanel(getString(if (!state.sparse) R.string.layout_sideload_import else if (state.tool.extract) state.tool.label else R.string.sparse_title),
                    R.drawable.ic_nf_import, canClose = false).also { dialog ->
                    dialog.show()
                    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
                        viewModel.workspaceImport.dismissResult()
                        // The result may have stayed open while Android updated the volume or
                        // other files changed; show a fresh reading when returning to Tools.
                        if (state.sparse) sparsePanel.refreshSpace()
                    }
                }
        }
        val detail = if (state.sparse) sparseResult(state) else when (state.phase) {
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
        if (state.sparse && state.finished) sparsePanel.refreshSpace(state.finalSpace)
        importMessage?.text = if (state.phase == WorkspaceImportController.Phase.COMPLETED) detail
            else listOf(state.name, detail).filter { it.isNotBlank() }.joinToString("\n\n")
        importProgress?.apply {
            visibility = if (state.finished) View.GONE else View.VISIBLE
            isIndeterminate = state.expected == null || state.expected == 0L || state.phase == WorkspaceImportController.Phase.CANCELLING
            if (!isIndeterminate) progress = (state.copied.toDouble() * 100 / state.expected!!).toInt().coerceIn(0, 100)
        }
        importDialog?.getButton(android.content.DialogInterface.BUTTON_NEGATIVE)?.apply {
            val target = state.target?.takeIf { state.sparse && state.phase == WorkspaceImportController.Phase.COMPLETED }
            visibility = if (!state.finished || target != null) View.VISIBLE else View.GONE
            isEnabled = target != null || state.phase == WorkspaceImportController.Phase.COPYING
            if (target != null) {
                setText(R.string.image_open_folder)
                setOnClickListener { openImageResult(target, state.targetDirectory) }
            } else {
                setText(R.string.cancel_upper)
                setOnClickListener { viewModel.workspaceImport.cancel() }
            }
        }
        importDialog?.getButton(android.content.DialogInterface.BUTTON_POSITIVE)?.visibility = if (state.finished) View.VISIBLE else View.GONE
    }

    private fun formatFileSize(bytes: Long): String = imageSize(bytes)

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
        // Android can deliver a pre-death legacy permission result to the gate
        // holder. The authorized screen will read the actual grants on resume.
        if (!viewModelReady) return
        when (requestCode) {
            100 -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    initWorkspace()
                } else {
                    viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_no_storage))
                }
            }
            101 -> {
                if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                    viewModel.log(getString(R.string.notice_notification_granted))
                } else {
                    viewModel.log(getString(R.string.notice_notifications_off))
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
        if (!viewModelReady) return // Waiting for the gate result/recreation.
        enableOverlayProtection()
        viewModel.refreshQuickFlashSource()
        viewModel.retryFailedDraftSave()
        viewModel.refreshLocalTerminalHome()
        if (selectedFastbootSection == 2) sparsePanel.refreshSpace()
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
        if (selectedFastbootSection == 2) sparsePanel.refreshSpace()
        updateDeviceOverview()
    }

    /** Человекочитаемый путь рабочей папки для логов и диалогов. */
    @Suppress("SdCardPath")
    private fun workspaceDisplayPath(): String = "/sdcard/Download/$folderName"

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
        flashConfirmationDialog?.dismiss()
        val dialog = ConnectionUi(this).dialog()
            .setMessage(getString(R.string.pro_review_message, targets))
            .setNegativeButton(R.string.cancel_upper, null)
            .setPositiveButton(R.string.pro_review_execute) { _, _ -> onConfirmed() }
            .showPanel(getString(R.string.pro_review_title, label), R.drawable.ic_panel_warning)
        flashConfirmationDialog = dialog
        dialog.setOnDismissListener { if (flashConfirmationDialog === dialog) flashConfirmationDialog = null }
    }

    private fun showRebootMenu() {
        if (isFinishing || isDestroyed || rebootChoicesDialog?.isShowing == true) return
        val session = viewModel.fastbootProtocol
        fun reasonUnavailable(): Int? = when {
            session != null && viewModel.fastbootProtocol !== session && viewModel.fastbootProtocol != null ->
                R.string.fastboot_reboot_target_changed
            session == null || !session.isConnected || session !== viewModel.fastbootProtocol ||
                viewModel.connectionState.value != DeviceViewModel.ConnectionState.FASTBOOT -> R.string.notice_no_reboot
            viewModel.operationActive.value == true -> R.string.notice_usb_busy
            session.isSessionBroken -> R.string.notice_fastboot_unready
            else -> null
        }
        fun ready() = reasonUnavailable()?.let { message ->
            viewModel.log(DiagnosticLogPolicy.Level.WARNING, getString(message))
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
            false
        } ?: true
        if (!ready() || session == null) return
        val dialog = showFastbootRebootChoices(this) { command ->
            // The picker may outlive a physical attachment. Never redirect a stale choice to its replacement.
            if (!isFinishing && !isDestroyed && ready()) viewModel.runFastbootCommand(command, expectedProtocol = session)
        }
        rebootChoicesDialog = dialog
        dialog.setOnDismissListener { if (rebootChoicesDialog === dialog) rebootChoicesDialog = null }
    }

    private fun activeDiagnosticLogsDirectory(): File =
        viewModel.currentDiagnosticDirectory()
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
                viewModel.awaitDiagnosticWrites()
                val exported = withContext(Dispatchers.IO) {
                    val directories = diagnosticEvidenceDirectories()
                    val output = contentResolver.openOutputStream(uri, "w")
                        ?: error("Android did not open the selected ZIP destination")
                    DiagnosticEvidenceArchive.writeDetailed(output, directories)
                }
                if (exported.snapshotConsistent) {
                    viewModel.log(getString(R.string.notice_zip_exported, exported.fileCount))
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.logs_export_done, exported.fileCount),
                        Toast.LENGTH_LONG
                    ).show()
                } else {
                    val detail = exported.warnings.joinToString("; ")
                    viewModel.log(DiagnosticLogPolicy.Level.WARNING, getString(R.string.notice_zip_warn, detail))
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.logs_export_incomplete, exported.fileCount, exported.warnings.size),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } catch (error: Exception) {
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_zip_failed, error.message ?: error.javaClass.simpleName))
                Toast.makeText(this@MainActivity, getString(R.string.logs_export_failed, error.message ?: error.javaClass.simpleName), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showReportsMenu() {
        AppPanel(this, R.string.reports_sheet_title, R.drawable.ic_panel_list, compact = true).apply {
            row(getString(R.string.reports_copy_short_summary), R.drawable.ic_terminal_copy) { copyDiagnosticSummary() }
            row(getString(R.string.logs_export_zip), R.drawable.ic_panel_archive) { requestDiagnosticArchive() }
            row(getString(R.string.reports_open_folder), R.drawable.ic_device_folder) { openReportsFolder() }
            row(getString(R.string.logs_sheet_title), R.drawable.ic_panel_activity) { showLogsMenu() }
        }.show()
    }

    internal fun showLogsMenu(): androidx.appcompat.app.AlertDialog {
        val compactLog = viewModel.currentLogFile()
        val count = LogMenuPolicy.entries(activeDiagnosticLogsDirectory().listFiles()).size
        val errors = viewModel.currentDiagnosticSessionSummary().errorCount
        return AppPanel(this, R.string.logs_sheet_title, R.drawable.ic_panel_activity, compact = true).apply {
            text(getString(R.string.logs_overview_files, count, errors))
            if (compactLog?.isFile == true) {
                row(getString(R.string.logs_current_compact), R.drawable.ic_device_file) {
                    showLogFileActions(LogMenuPolicy.Entry(compactLog, LogMenuPolicy.Kind.COMPACT))
                }
            }
            row(getString(R.string.logs_history), R.drawable.ic_panel_layers) { showLogHistoryDialog() }
            row(getString(R.string.logs_more), R.drawable.ic_terminal_settings) { showLogDetails() }
            primary(R.string.logs_export_zip, R.drawable.ic_panel_archive) { requestDiagnosticArchive() }
        }.show()
    }

    internal fun showLogDetails(): androidx.appcompat.app.AlertDialog {
        val trace = viewModel.currentTraceLogFiles().lastOrNull()
        val summaryFile = viewModel.currentSessionSummaryFile()
        val activeNames = activeLogFileNames(summaryFile)
        val oldCount = if (::workspacePath.isInitialized) {
            LogMenuPolicy.entries(activeDiagnosticLogsDirectory().listFiles()).count {
                LogMenuPolicy.canDelete(it, activeNames)
            }
        } else 0
        return AppPanel(this, R.string.logs_more, R.drawable.ic_panel_activity, compact = true).apply {
            row(getString(R.string.logs_current_summary), R.drawable.ic_panel_info) { showCurrentSessionSummaryDialog() }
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
            row(getString(R.string.logs_open_folder), R.drawable.ic_device_folder) { openLogsFolder() }
            if (oldCount > 0) {
                row(getString(R.string.logs_history_count, getString(R.string.logs_delete_old), oldCount),
                    R.drawable.ic_panel_trash, destructive = true) { confirmDeleteOldLogs() }
            }
            text(getString(R.string.logs_overview_build, viewModel.currentBuildId()))
        }.show()
    }

    private fun changeTerminalTextSize(delta: Float) {
        val size = (consoleLogAdapter.textSizeSp + delta).coerceIn(TERMINAL_TEXT_SIZE_MIN, TERMINAL_TEXT_SIZE_MAX)
        if (size == consoleLogAdapter.textSizeSp) return
        consoleLogAdapter.textSizeSp = size
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
            putFloat(PREF_TERMINAL_TEXT_SIZE_SP, size)
        }
        updateTerminalTextSize()
    }

    private fun reportAdbShellWindow() {
        if (!viewModelReady || !consoleDockController.isExpanded) return
        val protocol = viewModel.adbProtocol ?: return
        val owner = protocol.interactiveIdentity ?: return
        if (owner !== viewModel.interactiveIdentity()) return
        val frame = findViewById<View>(R.id.inlineConsole)
        val width = frame.width - rvConsoleOutput.paddingLeft - rvConsoleOutput.paddingRight
        val height = frame.height - rvConsoleOutput.paddingTop - rvConsoleOutput.paddingBottom
        val cell = etCommand.paint.measureText("M")
        val line = etCommand.lineHeight
        if (cell <= 0f || line <= 0 || width < cell || height < line) return
        protocol.resizeInteractiveShell(owner, height / line, (width / cell).toInt(), width, height)
    }

    private fun updateTerminalTextSize() {
        val size = consoleLogAdapter.textSizeSp
        etCommand.textSize = size
        reportAdbShellWindow()
        findViewById<TextView>(R.id.terminalPrompt).textSize = size
    }

    internal fun showTerminalSettings() = TerminalSettings(
        this, getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
        current = { consoleLogAdapter.textSizeSp },
        zoom = ::changeTerminalTextSize,
        defaultSize = TERMINAL_TEXT_SIZE_DEFAULT,
        range = TERMINAL_TEXT_SIZE_MIN..TERMINAL_TEXT_SIZE_MAX,
        showKeys = consoleDockController::showExtraKeys,
        copy = { copyTerminalOutput() },
        select = { showSelectableTerminalTranscript() },
        clear = { viewModel.clearTerminal() },
        logs = { showLogsMenu() }
    ).show()

    private fun copyTerminalOutput() {
        copyTerminalOutput(TerminalTranscript.plainText(viewModel.terminalSnapshot()))
    }

    private fun copyTerminalOutput(output: String) {
        if (output.isEmpty()) return
        val result = if (putSensitiveClip("NekoFlash terminal", output)) {
            R.string.rev26_terminal_copied
        } else {
            R.string.terminal_clipboard_error
        }
        Toast.makeText(this, result, Toast.LENGTH_LONG).show()
    }

    internal fun showSelectableTerminalTranscript() {
        val output = TerminalTranscript.plainText(viewModel.terminalSnapshot())
        if (output.isBlank() || isFinishing || isDestroyed) return

        val transcriptView = object : androidx.appcompat.widget.AppCompatTextView(this@MainActivity) {
            override fun onTextContextMenuItem(id: Int): Boolean {
                if (id != android.R.id.copy || !hasSelection()) return super.onTextContextMenuItem(id)
                val from = minOf(selectionStart, selectionEnd)
                val to = maxOf(selectionStart, selectionEnd)
                if (from >= 0 && to <= output.length) copyTerminalOutput(output.substring(from, to))
                return true
            }
        }.apply {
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
        val lastOutcome = operationOutcomeLabel(snapshot.lastOperationOutcome)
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
            appendLine(getString(R.string.logs_summary_last_outcome, lastOutcome))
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
                getString(R.string.logs_summary_last_outcome, lastOutcome)
            ).joinToString("\n"))
            snapshot.lastError?.let { info(getString(R.string.panel_error), it, R.color.log_error) }
            snapshot.lastWarning?.let { info(getString(R.string.panel_warning), it, R.color.log_warning) }
            disclosure(R.string.panel_session_ids, listOf(
                getString(R.string.logs_summary_build, snapshot.buildId),
                getString(R.string.logs_summary_session, snapshot.sessionId),
                getString(R.string.logs_summary_transport_session, snapshot.activeTransportSessionId ?: none)
            ).joinToString("\n\n"))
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
        AppPanel(this, R.string.logs_history, R.drawable.ic_panel_layers, compact = true).apply {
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
        AppPanel(this, R.string.panel_log_tools, R.drawable.ic_device_file, compact = true).apply {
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
                setTextColor(getColor(R.color.text_primary))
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
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_log_create, logsDir.absolutePath))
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
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_log_open, e.message ?: e.javaClass.simpleName))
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
                viewModel.log(getString(if (deleted) R.string.notice_log_deleted else R.string.notice_log_delete, entry.file.name))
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

    private var unlockOptionsExpanded = false

    private fun buildUnlockPage() {
        val container = findViewById<android.widget.LinearLayout>(R.id.unlockContainer)
        container.removeAllViews()

        val ui = ConnectionUi(this)
        fun title(label: Int, icon: Int, color: Int = R.color.accent) = TextView(this).apply {
            setText(label)
            setTextColor(getColor(if (label == R.string.mi_unlock_page_title) R.color.text_primary else color))
            textSize = if (label == R.string.mi_unlock_page_title) 20f else 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setPaddingRelative(dp(4), dp(14), dp(4), dp(8))
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, 0, 0)
            compoundDrawableTintList = ColorStateList.valueOf(getColor(color))
            compoundDrawablePadding = dp(8)
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
        }
        fun card() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_connection_dialog)
            setPaddingRelative(dp(14), dp(12), dp(14), dp(12))
        }
        fun body(value: String, color: Int = R.color.text_secondary) = TextView(this).apply {
            text = value
            setTextColor(getColor(color))
            textSize = 14f
            setLineSpacing(dp(2).toFloat(), 1f)
            setPaddingRelative(dp(2), dp(2), dp(2), dp(6))
        }

        val fastbootReady = isFastbootConnected()
        val unlocked = fastbootReady && isBootloaderUnlocked()
        val lockState = viewModel.fastbootDiagnostics.value?.unlocked?.trim()?.lowercase(Locale.US)
        val lockStateVerified = fastbootReady && (lockState == "yes" || lockState == "no")
        val operationActive = viewModel.operationActive.value == true

        container.addView(title(R.string.mi_unlock_page_title, R.drawable.ic_nav_unlock, R.color.accent))

        val auth = miAuth
        container.addView(card().apply {
            if (auth == null) addView(body(getString(R.string.mi_unlock_page_subtitle), R.color.text_primary))
            addView(body(getString(R.string.mi_unlock_data_warning), R.color.log_warning).apply {
                setBackgroundResource(R.drawable.bg_panel_inset)
                setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
                setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_panel_warning, 0, 0, 0)
                compoundDrawableTintList = textColors
                compoundDrawablePadding = dp(10)
            })
        })

        container.addView(title(R.string.mi_unlock_account_section, R.drawable.ic_panel_shield))
        if (auth == null) {
            unlockOptionsExpanded = false
            container.addView(card().apply {
                val exchanging = miAuthExchangeState == MiAuthExchangeState.LOADING
                val statusMessage = when (miAuthExchangeState) {
                    MiAuthExchangeState.LOADING -> R.string.mi_unlock_exchange_loading
                    MiAuthExchangeState.ERROR -> R.string.mi_unlock_exchange_failed
                    MiAuthExchangeState.IDLE, MiAuthExchangeState.SUCCESS -> R.string.mi_unlock_sign_in_hint
                }
                addView(body(getString(statusMessage), if (exchanging) R.color.log_warning else R.color.text_primary))
                if (exchanging) {
                    addView(ProgressBar(this@MainActivity).apply {
                        isIndeterminate = true
                        contentDescription = getString(R.string.mi_unlock_exchange_loading)
                    })
                } else {
                    addView(ui.action(R.string.mi_unlock_sign_in_button, true, R.drawable.ic_nav_unlock) {
                        startMiLogin()
                    })
                }
            })
            container.addView(title(R.string.mi_unlock_bootloader_section, R.drawable.ic_panel_layers))
            container.addView(card().apply {
                addView(body(
                    if (fastbootReady) unlockStatusSummary()
                    else getString(R.string.mi_unlock_fastboot_requirement),
                    R.color.text_secondary
                ))
            })
        } else {
            container.addView(card().apply {
                addView(body(getString(R.string.mi_unlock_signed_in, auth.userId), R.color.log_success))
                val advanced = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                }
                advanced.addView(body(getString(R.string.mi_unlock_region_zone, auth.region, auth.dataCenterZone, auth.zoneSource), R.color.text_secondary))
                advanced.addView(ui.action(R.string.mi_unlock_change_zone_button, icon = R.drawable.ic_panel_language) {
                    val zoneItems = MiAccountClient.dataCenterZones().toTypedArray()
                    val checked = zoneItems.indexOf(auth.dataCenterZone).coerceAtLeast(0)
                    ConnectionUi(this@MainActivity).dialog()
                        .setSingleChoiceItems(zoneItems, checked) { dialog, which ->
                            val updated = MiAccountClient.withDataCenterZone(auth, zoneItems[which]).copy(zoneSource = "manual")
                            miAuth = updated
                            viewModel.log(getString(R.string.notice_mi_zone, updated.dataCenterZone))
                            dialog.dismiss()
                            buildUnlockPage()
                        }
                        .showPanel(getString(R.string.mi_unlock_zone_title), R.drawable.ic_panel_language)
                })
                val toggle = ui.action(R.string.mi_unlock_advanced_options, icon = R.drawable.ic_expand_more) {}
                fun showAdvanced(expanded: Boolean) {
                    unlockOptionsExpanded = expanded
                    advanced.isVisible = expanded
                    toggle.setIconResource(if (expanded) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
                    toggle.setText(if (expanded) R.string.mi_unlock_hide_options else R.string.mi_unlock_advanced_options)
                }
                toggle.setOnClickListener { showAdvanced(!advanced.isVisible) }
                showAdvanced(unlockOptionsExpanded)
                addView(toggle)
                addView(advanced)
                addView(ui.action(R.string.mi_unlock_sign_out_switch) {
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
                })
            })

            val rejection = viewModel.miUnlockRejection.value
            if (!unlocked && fastbootReady && rejection != null && rejection.transportSessionId != null &&
                rejection.transportSessionId == viewModel.transportSessionId.value &&
                rejection.accountId == auth.userId && rejection.zone == auth.dataCenterZone
            ) {
                container.addView(title(R.string.mi_unlock_server_response, R.drawable.ic_panel_warning, R.color.log_warning))
                container.addView(card().apply {
                    addView(body(getString(R.string.mi_unlock_server_result, rejection.product, rejection.code), R.color.log_warning))
                    rejection.waitHours?.let {
                        addView(body(getString(R.string.mi_unlock_server_wait_hours, it), R.color.text_primary))
                    }
                    rejection.serverText?.let { addView(body(it)) }
                    addView(body(getString(miUnlockRejectionHint(rejection.code)), R.color.text_primary))
                })
            }

            container.addView(title(R.string.mi_unlock_bootloader_section, R.drawable.ic_panel_layers, if (unlocked) R.color.log_success else R.color.accent))
            container.addView(card().apply {
                if (unlocked) {
                    addView(body(getString(R.string.mi_unlock_bootloader_unlocked), R.color.log_success))
                    addView(body(unlockStatusSummary(), R.color.text_secondary))
                    addView(body(getString(R.string.mi_unlock_repeat_not_needed), R.color.text_primary))
                } else {
                    if (fastbootReady) {
                        addView(body(unlockStatusSummary()))
                    } else {
                        addView(body(getString(R.string.mi_unlock_fastboot_requirement), R.color.text_primary))
                    }
                    addView(body(getString(R.string.mi_unlock_data_warning_short), R.color.log_warning))
                    val canRunUnlock = fastbootReady && lockStateVerified && !operationActive
                    val label = when {
                        operationActive -> R.string.operation_wait_until_finished
                        !fastbootReady -> R.string.mi_unlock_connect_fastboot
                        !lockStateVerified -> R.string.mi_unlock_status_unverified
                        else -> R.string.mi_unlock_action
                    }
                    addView(ui.action(label, true, R.drawable.ic_nav_unlock) {
                        if (canRunUnlock) runMiUnlockFromUi(auth)
                    }.apply {
                        isEnabled = canRunUnlock
                        backgroundTintList = getColorStateList(R.color.nf_primary_action_background)
                        setTextColor(getColorStateList(R.color.nf_primary_action_text))
                        iconTint = textColors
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
            setPadding(dp(6), dp(12), dp(6), dp(6))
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
            minimumHeight = dp(48)
            contentDescription = listOfNotNull(text, sub).joinToString(". ")
            val ripple = android.util.TypedValue()
            theme.resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)
            if (ripple.resourceId != 0) setBackgroundResource(ripple.resourceId)
            setPadding(dp(12), dp(9), dp(10), dp(9))
            addView(android.widget.TextView(this@MainActivity).apply {
                this.text = text
                setTextColor(getColor(R.color.text_primary))
                textSize = 15f
                val muted = getColor(R.color.text_muted)
                val leading = requireNotNull(androidx.core.content.ContextCompat.getDrawable(this@MainActivity, leadingIcon)).mutate().apply {
                    setBounds(0, 0, dp(22), dp(22))
                    if (leadingIcon != R.drawable.ic_brand_telegram) setTint(muted)
                }
                val arrow = requireNotNull(androidx.core.content.ContextCompat.getDrawable(this@MainActivity, R.drawable.ic_arrow_right)).mutate().apply {
                    setBounds(0, 0, intrinsicWidth, intrinsicHeight)
                    setTint(muted)
                }
                setCompoundDrawablesRelative(leading, null, arrow, null)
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
        svcCard.addView(row(getString(R.string.settings_clear_workspace), R.drawable.ic_panel_trash) { confirmClearWorkspace() })
        svcCard.addView(row(getString(R.string.settings_about), R.drawable.ic_panel_info,
            getString(R.string.settings_about_sub, appVersionName())) { showAboutDialog() })
        container.addView(svcCard)

        // ── Ссылки ──
        container.addView(sectionTitle(getString(R.string.settings_section_links)))
        val linksCard = card()
        linksCard.addView(row(getString(R.string.settings_github), R.drawable.ic_brand_github) {
            openExternalLink(GITHUB_URL)
        })
        linksCard.addView(row(getString(R.string.settings_telegram), R.drawable.ic_brand_telegram) {
            openExternalLink(TELEGRAM_URL)
        })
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
                        viewModel.log(getString(R.string.notice_part_cleaned, error.javaClass.simpleName))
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

    private fun bindFirmwarePicker(button: MaterialButton, filename: String?, placeholder: Int) {
        button.text = filename ?: getString(placeholder)
        button.contentDescription = filename?.let { getString(
            if (button.id == R.id.btnAdbSideload) R.string.layout_sideload_selected_file else R.string.flash_picker_replace, it
        ) }
        button.tooltipText = filename
    }

    private fun activeFlashSession(): FastbootProtocol? = viewModel.fastbootProtocol?.takeIf {
        it.isConnected && !it.isSessionBroken && it.currentSessionState != FastbootProtocol.SessionState.CLOSED &&
            viewModel.connectionState.value == DeviceViewModel.ConnectionState.FASTBOOT
    }

    private fun confirmedAOnly() = activeFlashSession() != null &&
        FlashFormPolicy.confirmedAOnly(viewModel.currentFastbootDiagnostics(), viewModel.currentFastbootPartitionInventory())

    private fun flashTransportReady() = activeFlashSession() != null && viewModel.operationActive.value != true

    private fun effectiveMassDraft(draft: FlashOperationDraft) =
        if (confirmedAOnly() && draft.slot != null) draft.copy(slot = null) else draft

    private fun setupFastbootWorkflowUi() {
        // REV7 binds only proven legacy operations. Old compatibility views remain
        // hidden for existing handlers; neither USB transport nor slot topology
        // is guessed by the GUI.
        val pages = listOf(
            findViewById<View>(R.id.fastbootQuickSection),
            findViewById<View>(R.id.fastbootMassSection),
            findViewById<View>(R.id.fastbootToolsSection)
        )
        val controls = listOf(
            findViewById<View>(R.id.btnFastbootSectionQuick),
            findViewById<View>(R.id.btnFastbootSectionMass),
            findViewById<View>(R.id.btnFastbootSectionTools)
        )
        fun selectSection(index: Int) {
            selectedFastbootSection = index.takeIf { it in pages.indices } ?: 0
            if (selectedFastbootSection == 2) sparsePanel.refreshSpace()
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
                chosen.takeIf { PARTITION_NAME_PATTERN.matches(it) }
            }
        }

        val getQuickPartition = partitionSelector(R.id.spinQuickPartition, R.id.edQuickManualPartition) { renderFlashActions() }
        massQueueUi = MassFlashQueueUi(
            this, viewModel::moveFlashQueueDraftItem, viewModel::removeFlashQueueDraftItem,
            viewModel::setFlashQueueSlot,
            onEdit = { item ->
                if (!massPicker.outstanding && viewModel.operationActive.value != true && viewModel.queueSourceState.value?.pending.orEmpty().isEmpty())
                    showMassMapping(MassFlashImageMappingDialog.edit(item, massPartitionChoices(), massPicker.generation))
            }
        )
        syncMassPickerControls()
        massQueueUi.restoreFormState(restoredMassQueueState)
        restoredMassQueueState = null
        val slotButton = findViewById<MaterialButton>(R.id.btnQuickSlot)
        val slotChoices = listOf(
            null to R.string.flash_rev7_slot_current,
            "a" to R.string.flash_rev7_slot_a,
            "b" to R.string.flash_rev7_slot_b,
            "all" to R.string.flash_rev7_slot_all
        )
        val slotNames = slotChoices.map { (_, label) -> getString(label) }
        if (quickSlotIndex !in slotChoices.indices) quickSlotIndex = 0
        val targetLabel = findViewById<TextView>(R.id.tvQuickTarget)
        val imageButton = findViewById<MaterialButton>(R.id.btnQuickSelectImage)
        val quickExecute = findViewById<View>(R.id.btnQuickExecute)
        val rebootButtons = listOf(R.id.btnQuickReboot, R.id.btnMassReboot, R.id.btnFlashRebootMode).map { findViewById<View>(it) }
        val queueExecute = massQueueUi.execute
        var reviewing: Job? = null
        fun canReviewQuick() = flashTransportReady() && !quickPickerOutstanding && !documentLoads.loading("quick") &&
            viewModel.currentQuickFlashSelection() != null && getQuickPartition() != null
        fun canReviewMass() = flashTransportReady() && !massPicker.outstanding && !documentLoads.loadingMass() &&
            viewModel.queueSourceState.value?.let { it.pending.isEmpty() && !it.saving && it.saveError == null } == true &&
            viewModel.currentFlashOperationDraft().items.isNotEmpty()
        fun quickSlot(partition: String) = if (confirmedAOnly() || FlashOperationDraftPolicy.isExplicitSlotTarget(partition)) null
            else slotChoices[quickSlotIndex].first
        renderFlashActions = {
            val state = viewModel.quickFlashSource.value ?: QuickFlashSourceState()
            val partition = getQuickPartition()
            val explicit = partition != null && FlashOperationDraftPolicy.isExplicitSlotTarget(partition)
            val aOnly = confirmedAOnly()
            slotButton.isVisible = !aOnly && !explicit
            slotButton.text = getString(R.string.mass_flash_slot_value, slotNames[quickSlotIndex])
            // The form already shows the partition and applicable slot. A separate block is only
            // useful for a missing target or a literal name that overrides the slot setting.
            targetLabel.isVisible = partition == null || explicit
            targetLabel.text = if (explicit) getString(R.string.quick_exact_target)
                else getString(R.string.flash_rev7_target_unselected)
            bindFirmwarePicker(imageButton, state.selection?.displayName, R.string.flash_rev7_choose_image)
            imageButton.isEnabled = !quickPickerOutstanding
            val selectedImage = findViewById<TextView>(R.id.tvQuickSelectedImage)
            val detail = when {
                documentLoads.loading("quick") -> getString(R.string.document_reading_metadata)
                state.checking -> getString(R.string.rev24_source_checking)
                state.error != null -> state.error
                state.selection != null -> listOfNotNull(state.selection.expectedSizeBytes?.let { imageSize(it) },
                    state.format?.let { format -> getString(when (format) {
                        SelectedImageFormat.ANDROID_BOOT -> R.string.flash_format_android_boot
                        SelectedImageFormat.VENDOR_BOOT -> R.string.flash_format_vendor_boot
                        SelectedImageFormat.ANDROID_SPARSE -> R.string.flash_format_sparse
                        SelectedImageFormat.RAW -> R.string.flash_format_raw
                    }) }).joinToString(" · ")
                else -> ""
            }
            val invalid = quickReadProblem != null || state.error != null
            val pickerOnly = quickReadProblem == FilePickerProblem.PICKER_UNAVAILABLE && state.error == null
            val feedback = listOfNotNull(detail.takeIf { it.isNotEmpty() }, quickReadProblem?.let { getString(it.label) })
                .distinct().joinToString("\n")
            selectedImage.selectionFeedback(feedback,
                if (pickerOnly) R.string.selection_picker_problem else if (invalid) R.string.selection_problem else null,
                imageButton, severity = when {
                    pickerOnly && state.selection != null -> SelectionFeedbackSeverity.WARNING
                    invalid -> SelectionFeedbackSeverity.ERROR
                    state.checking || documentLoads.loading("quick") -> SelectionFeedbackSeverity.CHECKING
                    else -> SelectionFeedbackSeverity.INFO
                })
            findViewById<View>(R.id.btnQuickClearImage).apply {
                isVisible = state.selection != null || state.checking || invalid || documentLoads.loading("quick") ||
                    (quickPickerOutstanding && !discardQuickPickerResult)
                isEnabled = viewModel.operationActive.value != true
            }
            quickExecute.isEnabled = canReviewQuick() && reviewing?.isActive != true
            findViewById<View>(R.id.btnToolBoot).isEnabled = flashTransportReady()
            val toolsReady = flashTransportReady() && reviewing?.isActive != true
            findViewById<View>(R.id.btnToolErase).isEnabled = toolsReady
            findViewById<View>(R.id.btnToolFormat).isEnabled = toolsReady

            rebootButtons.forEach { button ->
                button.isEnabled = flashTransportReady() && reviewing?.isActive != true
                button.alpha = if (button.isEnabled) 1f else 0.45f
            }
            val draft = effectiveMassDraft(viewModel.currentFlashOperationDraft())
            massQueueUi.render(draft, viewModel.queueSourceState.value ?: QueueSourceState(),
                showSlot = !aOnly, canExecute = canReviewMass() && reviewing?.isActive != true,
                busy = viewModel.operationActive.value == true, pickerProblem = massPickerProblem)
        }
        fun review(block: suspend () -> Unit) {
            if (reviewing?.isActive == true) return
            reviewing = lifecycleScope.launch {
                try { block() }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) {
                    viewModel.logFileOnly("Flash review failed: ${error.javaClass.simpleName}: ${error.message}")
                    Toast.makeText(this@MainActivity, R.string.flash_review_changed, Toast.LENGTH_LONG).show()
                }
            }
            renderFlashActions()
            reviewing?.invokeOnCompletion { if (!isDestroyed) runOnUiThread { renderFlashActions() } }
        }
        fun changed() = Toast.makeText(this, R.string.flash_review_changed, Toast.LENGTH_SHORT).show()
        imageButton.setOnClickListener { startQuickImageDocumentPicker() }
        findViewById<View>(R.id.btnQuickClearImage).setOnClickListener {
            if (viewModel.operationActive.value == true) return@setOnClickListener
            if (quickPickerOutstanding) discardQuickPickerResult = true
            quickReadProblem = null
            documentLoads.cancel("quick")
            viewModel.clearQuickFlashSource()
            renderFlashActions()
        }
        slotButton.setOnClickListener {
            ConnectionUi(this).dialog()
                .setSingleChoiceItems(slotNames.toTypedArray(), quickSlotIndex) { dialog, which ->
                    quickSlotIndex = which
                    renderFlashActions()
                    dialog.dismiss()
                }.showPanel(getString(R.string.flash_rev7_slot_label), R.drawable.ic_panel_layers)
        }
        quickExecute.setOnClickListener {
            val proto = activeFlashSession() ?: return@setOnClickListener
            val partition = getQuickPartition() ?: return@setOnClickListener
            val selection = viewModel.currentQuickFlashSelection() ?: run {
                Toast.makeText(this, R.string.flash_rev7_no_file_error, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val chosenSlot = quickSlot(partition)
            fun sameChoice() = canReviewQuick() && activeFlashSession() === proto &&
                viewModel.currentQuickFlashSelection() === selection && getQuickPartition() == partition &&
                quickSlot(partition) == chosenSlot
            if (!sameChoice()) return@setOnClickListener
            review {
                val reviewedSource = withContext(Dispatchers.IO) { selection.source() }
                val receipt = viewModel.previewQuickFlashTargets(proto, partition, chosenSlot)
                if (!sameChoice()) { changed(); return@review }
                if (receipt == null) {
                    Toast.makeText(this@MainActivity, R.string.flash_target_unconfirmed, Toast.LENGTH_LONG).show()
                    return@review
                }
                val summary = buildString {
                    append(receipt.targets.joinToString(", "))
                    append('\n').append(getString(R.string.flash_rev7_file_chosen, selection.displayName))
                    selection.expectedSizeBytes?.let { append('\n').append(resources.firmwareSourceSize(it)) }
                }
                reviewProfessionalOperation(ProfessionalOperationReviewPolicy.Action.QUICK_FLASH, summary) {
                    if (!sameChoice()) changed() else {
                        autoShowGuiOperation = true
                        viewModel.runFlash(partition, reviewedSource, chosenSlot, expectedSizeBytes = selection.expectedSizeBytes, reviewed = receipt, consumeSelection = selection)
                    }
                }
            }
        }
        rebootButtons.forEach { button -> button.setOnClickListener { if (flashTransportReady()) showRebootMenu() } }
        viewModel.quickFlashSource.observe(this) { renderFlashActions() }
        viewModel.operationActive.observe(this) { renderFlashActions() }
        viewModel.connectionState.observe(this) { renderFlashActions() }
        viewModel.fastbootDiagnostics.observe(this) { renderFlashActions() }
        viewModel.fastbootPartitionInventory.observe(this) { renderFlashActions() }
        viewModel.flashOperationDraft.observe(this) { renderFlashActions() }
        viewModel.queueSourceState.observe(this) { renderFlashActions() }
        renderFlashActions()
        massQueueUi.header.findViewById<View>(R.id.btnMassSelectImage).setOnClickListener {
            startMassImageDocumentPicker()
        }
        massQueueUi.header.findViewById<View>(R.id.btnMassSelectMultiple).setOnClickListener {
            startMassBatchImagePicker()
        }
        massQueueUi.clear.setOnClickListener {
            ConnectionUi(this).dialog()
                .setMessage(R.string.stage5_mass_clear_message)
                .setNegativeButton(R.string.cancel_upper, null)
                .setPositiveButton(R.string.stage5_mass_clear) { _, _ ->
                    if (viewModel.operationActive.value != true) {
                        massPicker.invalidate()
                        massPickerProblem = null
                        syncMassPickerControls()
                        documentLoads.snapshotPending().keys.filter { it.startsWith("mass:") }.forEach(documentLoads::cancel)
                        viewModel.clearFlashQueueDraft()
                    }
                }
                .showPanel(getString(R.string.stage5_mass_clear), R.drawable.ic_panel_trash)
        }
        massQueueUi.preview.setOnClickListener {
            showMassFlashQueuePreview(viewModel.currentFlashOperationDraft())
        }
        queueExecute.setOnClickListener {
            val proto = activeFlashSession() ?: return@setOnClickListener
            val original = viewModel.currentFlashOperationDraft()
            val effective = effectiveMassDraft(original)
            fun sameChoice() = canReviewMass() && activeFlashSession() === proto &&
                viewModel.currentFlashOperationDraft() == original && effectiveMassDraft(original) == effective
            if (!sameChoice()) return@setOnClickListener
            review {
                val plan = viewModel.previewFlashQueueDraft(effective)
                if (!sameChoice() || plan.isEmpty() || plan.any { it.target == null }) { changed(); return@review }
                val receipt = ReviewedFlashTargets(proto, plan.map { requireNotNull(it.target) })
                val rows = massQueueUi.planRows(plan)
                val literalScope = effective.slot == null && !confirmedAOnly() &&
                    plan.any { !FlashOperationDraftPolicy.isExplicitSlotTarget(it.source.partition) }
                val summary = buildString {
                    append(resources.getQuantityString(R.plurals.pro_review_queue_count, plan.size, plan.size))
                    if (literalScope) append('\n').append(getString(R.string.flash_as_listed_scope))
                    append('\n').append(rows.joinToString("\n"))
                }
                reviewProfessionalOperation(ProfessionalOperationReviewPolicy.Action.MASS_FLASH, summary) {
                    if (!sameChoice()) changed() else {
                        autoShowGuiOperation = true
                        viewModel.executeReviewedFlashQueue(original, effective, receipt)
                    }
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
        fun reviewTool(action: ProfessionalOperationReviewPolicy.Action) {
            val partition = toolPartition(R.id.edToolPartition) ?: return
            val proto = activeFlashSession() ?: return changed()
            fun current() = !isFinishing && !isDestroyed && flashTransportReady() &&
                activeFlashSession() === proto &&
                findViewById<EditText>(R.id.edToolPartition).text.toString().trim() == partition
            review {
                val receipt = viewModel.previewToolTargets(proto, partition)
                if (!current()) return@review changed()
                if (receipt == null) {
                    Toast.makeText(this@MainActivity, R.string.flash_target_unconfirmed, Toast.LENGTH_LONG).show()
                    return@review
                }
                reviewProfessionalOperation(action, receipt.targets.joinToString(", ")) {
                    if (!current()) changed() else review confirm@{
                        val fresh = viewModel.previewToolTargets(proto, partition)
                        if (!current() || fresh == null || !receipt.matches(proto, fresh.targets)) {
                            changed()
                            return@confirm
                        }
                        val step = when (action) {
                            ProfessionalOperationReviewPolicy.Action.ERASE -> FastbootExecutionStep.PartitionCommand("erase", partition, null)
                            ProfessionalOperationReviewPolicy.Action.FORMAT -> FastbootExecutionStep.Format(partition)
                            else -> error("Unsupported tool action")
                        }
                        autoShowGuiOperation = true
                        viewModel.runFastbootTerminalPlan(listOf(step), reviewed = receipt)
                    }
                }
            }
        }
        findViewById<View>(R.id.btnToolErase).setOnClickListener {
            reviewTool(ProfessionalOperationReviewPolicy.Action.ERASE)
        }
        findViewById<View>(R.id.btnToolFormat).setOnClickListener {
            reviewTool(ProfessionalOperationReviewPolicy.Action.FORMAT)
        }
        findViewById<View>(R.id.btnToolBoot).setOnClickListener {
            activeFlashSession()?.let { beginOneShotImagePicker(OneShotImageReview.Request(it, null, null)) }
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
            val effective = effectiveMassDraft(draft)
            val plan = viewModel.previewFlashQueueDraft(effective)
            val rows = if (viewModel.currentFlashOperationDraft() == draft && effectiveMassDraft(draft) == effective) {
                (if (confirmedAOnly()) emptyList() else listOf(massQueueUi.slotLabel(effective.slot))) + massQueueUi.planRows(plan)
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
        val session = activeFlashSession() ?: return
        if (!flashTransportReady()) return
        chooseQuickFlashSlotTarget(partition) { slot ->
            beginOneShotImagePicker(OneShotImageReview.Request(session, partition, slot))
        }
    }

    private fun beginOneShotImagePicker(request: OneShotImageReview.Request) {
        if (oneShotReview.pending != null || !flashTransportReady() || activeFlashSession() !== request.session) return
        oneShotReview.pending = request
        runCatching { oneShotImageLauncher.launch(imageDocumentIntent()) }.onFailure {
            oneShotReview.reset()
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.rev11_picker_open_failed, it.message ?: it.javaClass.simpleName))
            showToolImageError(getString(FilePickerProblem.PICKER_UNAVAILABLE.label))
        }
    }

    private fun registerOneShotImagePicker() {
        oneShotImageLauncher = activityResultRegistry.register("saf-one-shot-fastboot-image-v1", this,
            ActivityResultContracts.StartActivityForResult()) { result ->
            val request = oneShotReview.pending ?: return@register
            val uri = result.data?.data
            if (result.resultCode != Activity.RESULT_OK) {
                oneShotReview.reset()
            } else if (uri == null || uri.scheme != ContentResolver.SCHEME_CONTENT) {
                oneShotReview.reset()
                if (!isFinishing && !isDestroyed && flashTransportReady() && activeFlashSession() === request.session)
                    showToolImageError(getString(FilePickerProblem.NO_DOCUMENT.label))
            } else {
                oneShotReview.reading = uri
                readOneShotImage(request, uri)
            }
        }
    }

    private fun showToolImageError(detail: String) {
        ConnectionUi(this).dialog().setMessage(detail).setPositiveButton(android.R.string.ok, null)
            .showPanel(getString(R.string.selection_problem), R.drawable.ic_panel_warning)
    }

    private fun readOneShotImage(request: OneShotImageReview.Request, uri: Uri) {
        fun stillCurrent() = !isFinishing && !isDestroyed && flashTransportReady() && activeFlashSession() === request.session
        if (oneShotReview.pending !== request) return
        if (!stillCurrent()) {
            oneShotReview.reset()
            Toast.makeText(this, R.string.flash_review_changed, Toast.LENGTH_LONG).show()
            return
        }
        documentLoads.read("tool-image", uri, failed = { error ->
            if (oneShotReview.pending === request) {
                oneShotReview.reset()
                viewModel.logFileOnly("SAF image metadata failed: ${error.javaClass.simpleName}")
                if (stillCurrent()) showToolImageError(getString(R.string.saf_image_read_failed))
            }
        }) { metadata, _ ->
            val name = WorkspaceImportNaming.sourceDisplayName(metadata.name ?: getString(R.string.rev13_unnamed_image))
            val source = FirmwareSource.SafDocument(uri, name, metadata.bytes)
            lifecycleScope.launch {
                try {
                    if (oneShotReview.pending !== request) return@launch
                    if (!stillCurrent()) {
                        Toast.makeText(this@MainActivity, R.string.flash_review_changed, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    val checked = withContext(Dispatchers.IO) { FirmwareSelection.from(source).verify(contentResolver) }
                    val bytes = requireNotNull(checked.expectedSizeBytes)
                    val target = request.partition
                    val review = target?.let { viewModel.previewQuickFlashTargets(request.session, it, request.slot) }
                    if (target != null && review == null) {
                        Toast.makeText(this@MainActivity, R.string.flash_target_unconfirmed, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    if (oneShotReview.pending !== request || !stillCurrent()) {
                        Toast.makeText(this@MainActivity, R.string.flash_review_changed, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    fun confirmed(run: () -> Unit) {
                        if (stillCurrent()) { autoShowGuiOperation = true; run() }
                        else Toast.makeText(this@MainActivity, R.string.flash_review_changed, Toast.LENGTH_LONG).show()
                    }
                    val detail = name + "\n" + resources.firmwareSourceSize(bytes)
                    if (target != null && review != null) {
                        reviewProfessionalOperation(ProfessionalOperationReviewPolicy.Action.QUICK_FLASH,
                            review.targets.joinToString(", ") + "\n" + detail) {
                            confirmed { viewModel.runFlash(target, source, request.slot, expectedSizeBytes = bytes, reviewed = review) }
                        }
                    } else {
                        flashConfirmationDialog?.dismiss()
                        val dialog = ConnectionUi(this@MainActivity).dialog()
                            .setMessage(getString(R.string.saf_boot_review, detail))
                            .setNegativeButton(R.string.cancel_upper, null)
                            .setPositiveButton(R.string.continue_upper) { _, _ ->
                                confirmed { viewModel.runSafBoot(source, bytes, request.session) }
                            }
                            .createPanel(getString(R.string.saf_boot_title), R.drawable.ic_nav_flash)
                        flashConfirmationDialog = dialog
                        dialog.setOnDismissListener { if (flashConfirmationDialog === dialog) flashConfirmationDialog = null }
                        dialog.show()
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (error: Exception) {
                    viewModel.logFileOnly("SAF image review: ${error.javaClass.simpleName}: ${error.message}")
                    if (oneShotReview.pending === request && stillCurrent()) showToolImageError(
                        getString(R.string.rev24_source_unavailable, name,
                            error.localizedMessage ?: error.javaClass.simpleName))
                } finally {
                    // Lifecycle cancellation during rotation leaves only the pending URI/peer
                    // for the replacement Activity; never restore a confirmation or a command.
                    if (oneShotReview.pending === request && !isChangingConfigurations) oneShotReview.reset()
                }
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
            setTextColor(getColor(R.color.text_secondary))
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
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        }
        val dialog = ConnectionUi(this).dialog()
            .setView(ScrollView(this).apply { addView(input) })
            .setNegativeButton(getString(R.string.cancel_upper), null)
            .setPositiveButton(getString(R.string.continue_upper), null)
            .showPanel(getString(R.string.quick_flash_manual_title), R.drawable.ic_panel_terminal)
        dialog.enableEditorIme()
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
            val partition = input.text?.toString()?.trim().orEmpty()
            if (!PARTITION_NAME_PATTERN.matches(partition)) {
                input.error = getString(R.string.notice_partition_invalid, partition)
                input.requestFocus()
                return@setOnClickListener
            }
            dialog.dismiss()
            startDirectFlash(partition)
        }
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
        val (inventory, inventoryNotice) = viewModel.inventoryView()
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
            inventoryNotice?.let { appendLine(getString(it)) }
            val session = viewModel.currentDiagnosticSessionSummary()
            session.lastOperation?.let { title ->
                appendLine(getString(R.string.logs_summary_last_operation, title))
                appendLine(getString(R.string.logs_summary_last_outcome, operationOutcomeLabel(session.lastOperationOutcome)))
            }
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
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_report_create, reportsDir.absolutePath))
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
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_report_open, e.message ?: e.javaClass.simpleName))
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
            viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_file_send, e.message ?: e.javaClass.simpleName))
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
                viewModel.log(DiagnosticLogPolicy.Level.ERROR, getString(R.string.notice_log_sanitize, e.message ?: e.javaClass.simpleName))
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
        if (putSensitiveClip(label, text)) {
            viewModel.log(logMessage)
        } else {
            Toast.makeText(this, R.string.notice_clipboard_failed, Toast.LENGTH_LONG).show()
        }
    }

    private fun putSensitiveClip(label: String, text: String): Boolean = try {
        val clip = ClipData.newPlainText(label, text)
        // The literal also works on releases before the named API 33 constant.
        clip.description.extras = android.os.PersistableBundle().apply {
            putBoolean("android.content.extra.IS_SENSITIVE", true)
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(clip)
        true
    } catch (_: RuntimeException) {
        // Clipboard policy or Binder size can reject a request. Never silently truncate it.
        false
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
        val inventoryView = if (fastbootConnected) viewModel.inventoryView() else null
        val inventory = inventoryView?.snapshot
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
        val inventoryPart = buildString {
            inventory?.let { append(inventorySummary(it)) }
            inventoryView?.notice?.takeUnless { it == R.string.terminal_inventory_not_read }?.let {
                append(" | ").append(getString(it))
            }
        }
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

        hideRestoredTerminalResultOnColdLaunch = false
        // Show a newly detected interruption once, without replay or reopening a dialog.
        if (progress == null || !viewModel.wasRestored(progress) || viewModel.takeRestartNotice(progress)) return

        // Hide the old on-screen result only. DeviceViewModel retains the exact
        // persisted VERIFY_PENDING/SUCCESS/FAILURE and unmodified diagnostic logs.
        operationStoredProgressHidden = true
        operationHiddenProgressFingerprint = operationProgressFingerprint(progress)
        operationStripDismissedSignature = operationProgressSignature(progress)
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
        root.addView(controls.menuAction(R.string.adb_wifi_title, icon = R.drawable.ic_wifi) {
            dialog.dismiss()
            openAdbWifiDialog()
        })
        fun updateFileAction() {
            val available = viewModel.adbProtocol?.let {
                it.isConnected && it.peerMode != AdbProtocol.PeerMode.SIDELOAD
            } == true
            filesButton.isVisible = available
            filesButton.isEnabled = available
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
                            append("\n  ${candidate.descriptorMode} ${candidate.matchKind.label}: ")
                            append(candidate.displaySubtitle())
                        }
                    }
                }
            }
        }
        details.visibility = View.GONE
        root.addView(controls.menuAction(R.string.shell_usb_refresh, R.drawable.ic_connection_usb) {
            dialog.dismiss()
            updateOtgStatus()
            scanForDevices()
        })
        val toggle = controls.menuAction(R.string.connection_usb_details, R.drawable.ic_expand_more) {}
        toggle.setOnClickListener {
            details.isVisible = !details.isVisible
            toggle.setIconResource(if (details.isVisible) R.drawable.ic_expand_less else R.drawable.ic_expand_more)
            androidx.core.view.ViewCompat.setStateDescription(toggle, getString(
                if (details.isVisible) R.string.panel_expanded else R.string.panel_collapsed
            ))
        }
        androidx.core.view.ViewCompat.setStateDescription(toggle, getString(R.string.panel_collapsed))
        root.addView(toggle)
        root.addView(details)
        root.addView(controls.menuAction(R.string.shell_usb_diagnostics, icon = R.drawable.ic_nf_reports) {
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

    private fun connectionDisplayMode(): ConnectionModeUiPolicy.DisplayMode {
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

        return ConnectionModeUiPolicy.resolve(transport, adbMode, fastbootd)
    }

    private fun connectionStatusPresentation(
        mode: ConnectionModeUiPolicy.DisplayMode = connectionDisplayMode()
    ): Pair<String, Int> {
        return when (mode) {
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
        val mode = connectionDisplayMode()
        val (text, color) = connectionStatusPresentation(mode)
        tvStatus.text = text
        tvStatus.setTextColor(getColor(color))

        // Keep this independent of the draft, shell and last command.
        val link = when (viewModel.connectionState.value) {
            DeviceViewModel.ConnectionState.ADB -> {
                val route = when (viewModel.adbProtocol?.isWireless) {
                    true -> "Wi-Fi"
                    false -> "USB"
                    null -> null
                }
                val peer = when (viewModel.adbPeerMode.value) {
                    AdbProtocol.PeerMode.RECOVERY -> "Recovery"
                    AdbProtocol.PeerMode.SIDELOAD -> "Sideload"
                    else -> "ADB"
                }
                listOfNotNull("● $peer", route).joinToString(" · ")
            }
            DeviceViewModel.ConnectionState.FASTBOOT -> when {
                mode == ConnectionModeUiPolicy.DisplayMode.FASTBOOTD -> "● Fastbootd"
                mode == ConnectionModeUiPolicy.DisplayMode.FASTBOOT_BOOTLOADER -> "● Fastboot"
                else -> "● Fastboot?"
            }
            DeviceViewModel.ConnectionState.ERROR -> when (viewModel.adbProtocol?.isWireless) {
                true -> "● " + getString(R.string.adb_wifi_lost_short)
                false -> "● " + getString(R.string.terminal_usb_lost)
                null -> text
            }
            else -> text
        }
        findViewById<TextView>(R.id.terminalTarget).apply {
            this.text = link
            setTextColor(getColor(color))
        }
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
    }

    private fun renderOperationSteps(steps: List<OperationStep>) {
        if (!::tvOperationStepQueue.isInitialized) return

        val active = viewModel.operationActive.value == true
        if (active && steps.any {
                it.status == OperationStepStatus.RUNNING ||
                    it.status == OperationStepStatus.FAILED || it.status == OperationStepStatus.INTERRUPTED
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

        val runningIndex = displaySteps.indexOfFirst { it.status == OperationStepStatus.RUNNING }
        val failedIndex = displaySteps.indexOfFirst { it.status == OperationStepStatus.FAILED || it.status == OperationStepStatus.INTERRUPTED }
        val anchorIndex = when {
            runningIndex >= 0 -> runningIndex
            failedIndex >= 0 -> failedIndex
            else -> displaySteps.indexOfLast { it.status != OperationStepStatus.PENDING }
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
        val hasFailed = displaySteps.any { it.status == OperationStepStatus.FAILED || it.status == OperationStepStatus.INTERRUPTED }
        val hasRunning = displaySteps.any { it.status == OperationStepStatus.RUNNING }
        val allOk = displaySteps.isNotEmpty() && displaySteps.all { it.status == OperationStepStatus.OK }
        val colorRes = when {
            hasFailed -> R.color.log_error
            hasRunning -> R.color.log_warning
            allOk -> R.color.log_success
            else -> R.color.text_secondary
        }
        tvOperationStepQueue.setTextColor(getColor(colorRes))
        updateOperationCenter(viewModel.logSnapshot())
    }

    private fun formatOperationStep(step: OperationStep): String {
        val icon = when (step.status) {
            OperationStepStatus.PENDING -> "·"
            OperationStepStatus.RUNNING -> "▶"
            OperationStepStatus.OK -> "✓"
            OperationStepStatus.FAILED -> "✕"
            OperationStepStatus.INTERRUPTED -> "?"
            OperationStepStatus.SKIPPED -> "↷"
            OperationStepStatus.INFO -> "i"
        }
        val detail = step.subtitle?.takeIf { it.isNotBlank() }?.let { " — $it" }.orEmpty()
        return "$icon ${step.index}/${step.total} ${step.title}$detail"
    }

    private fun renderTerminalOperationStatus(
        active: Boolean = viewModel.operationActive.value == true,
        progress: DeviceViewModel.OperationProgress? = operationProgressForUi(viewModel.operationProgress.value)
    ) {
        val session = viewModel.interactiveIdentity() != null
        val external = active && !viewModel.isTerminalOperation && viewModel.terminalRun == null
        findViewById<View>(R.id.terminalOperationStatus).visibility =
            if (external && !session) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tvTerminalOperation).text = when {
            operationCancelRequested -> getString(R.string.layout_operation_cancelling_action)
            else -> progress?.detail?.takeIf { it.isNotBlank() } ?: getString(R.string.layout_operation_center_running)
        }
        findViewById<View>(R.id.btnTerminalStop).apply {
            visibility = if (external && !session) View.VISIBLE else View.GONE
            isEnabled = external && !session && !operationCancelRequested
            alpha = if (isEnabled) 1f else 0.42f
        }
        renderTerminalInput()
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
        val focusStep = steps.firstOrNull { it.status == OperationStepStatus.RUNNING }
            ?: steps.firstOrNull { it.status == OperationStepStatus.FAILED || it.status == OperationStepStatus.INTERRUPTED }
            ?: steps.lastOrNull { it.status != OperationStepStatus.PENDING }

        val recent = lines.asReversed().firstOrNull { line ->
            val trimmed = line.trim()
            trimmed.isNotBlank() &&
                !trimmed.startsWith("💡") &&
                !trimmed.contains("System terminal ready", ignoreCase = true) &&
                !trimmed.contains("Full terminal", ignoreCase = true)
        }
        val recentText = recent?.let { if (it.length > 260) it.take(257) + "…" else it }
        // The text of a successful command can itself contain ERROR or FAILED.
        val recentLevel = viewModel.operationAlertLevel(recent)
        val hasAlert = recentLevel == DiagnosticLogPolicy.Level.ERROR ||
            recentLevel == DiagnosticLogPolicy.Level.WARNING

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

        // Keep genuine independent alerts even alongside progress; exclude stale events
        // from another operation and the final error already rendered as this result.
        val showLastEvent = hasAlert && when {
            operationRunning -> true
            progress?.finished == true -> progress.outcome == DeviceViewModel.OperationOutcomeKind.FAILED ||
                progress.outcome == DeviceViewModel.OperationOutcomeKind.VERIFY_PENDING ||
                progress.outcome == DeviceViewModel.OperationOutcomeKind.INTERRUPTED
            else -> false
        }
        tvOperationCenterLastEvent.text = recentText?.let {
            getString(R.string.layout_operation_center_last_event, it)
        } ?: getString(R.string.layout_operation_center_last_event_empty)
        if (showLastEvent) {
            tvOperationCenterLastEvent.setTextColor(getColor(
                if (recentLevel == DiagnosticLogPolicy.Level.ERROR) R.color.log_error else R.color.log_warning
            ))
        }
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
        focusStep: OperationStep?,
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
        // The first line is the confirmed action, not the last transfer event. In particular,
        // “command accepted; boot not verified” must survive in the collapsed result.
        val fileReceipt = progress?.takeIf { finished && it.success }
            ?.detail?.lineSequence()?.firstOrNull { it.isNotBlank() }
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
        // closed. Keep just the newest snapshot.
        pendingConsoleSnapshot = lines
        if (!consoleDockController.isExpanded) {
            if (consoleRenderScheduled) {
                consoleRenderHandler.removeCallbacks(flushConsoleRenderRunnable)
                consoleRenderScheduled = false
            }
            return
        }

        // The ViewModel already coalesces live rows. Avoid another 75 ms delay for echo.
        if (lines is TerminalTranscript.WithPreview || etCommand.displayedSession != null) {
            flushConsoleRender()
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
        val session = viewModel.interactiveIdentity()
        val frame = if (pinToBottom || pinToTop || followAfterCommand || session !== etCommand.displayedSession) {
            viewModel.terminalSnapshot()
        } else pendingConsoleSnapshot ?: return
        val live = (frame as? TerminalTranscript.WithPreview)?.takeIf { session != null }
        val echo = live?.let { consoleLogAdapter.shellLine(this, it.echo) } ?: ""
        etCommand.display(session, echo, live?.cursorTail ?: 0)
        val snapshot = live?.completed ?: frame
        renderTerminalInput()
        // The adapter stays stable while the user moves a handle. Keep receiving live
        // PTY/session changes and apply the latest pending rows when selection ends.
        if (consoleSelection.active) {
            pendingConsoleSnapshot = frame
            return
        }
        pendingConsoleSnapshot = null
        if (followAfterCommand) followConsoleAfterCommand = false

        val decision = CompactLogRenderPolicy.decide(snapshot, compactLogRenderState)
        compactLogRenderState = decision.nextState
        val lines = decision.nextState.renderedLines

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
            consoleLogAdapter.append(lines.subList(decision.startIndex, lines.size))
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
        if (::consoleSelection.isInitialized && consoleSelection.active) return true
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
        if (::consoleSelection.isInitialized) consoleSelection.finish()
        if (viewModelReady) rememberTerminalDraft()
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
        documentLoads.close()
        renderFlashActions = {}
        flashConfirmationDialog?.dismiss()
        flashConfirmationDialog = null
        massFlashPreviewDialog?.dismiss()
        massFlashPreviewDialog = null
        adbWifiDialog?.dismiss()
        adbWifiDialog = null
        adbDeviceFilesDialog?.dismiss()
        adbDeviceFilesDialog = null
        rebootChoicesDialog?.dismiss()
        rebootChoicesDialog = null
        operationCenterDialog?.dismiss()
        operationCenterDialog = null
        operationStepsDialog?.dismiss()
        operationStepsDialog = null
        if (::sparsePanel.isInitialized) sparsePanel.close()
        if (::localHashPanel.isInitialized) localHashPanel.close()
        importDialog?.dismiss()
        importDialog = null
        localOverwriteDialog?.dismiss()
        localOverwriteDialog = null
        localDeleteDialog?.dismiss()
        localDeleteDialog = null
        localScriptConfirmationDialog?.dismiss()
        localScriptConfirmationDialog = null
        val lastUi = viewModelReady && DeviceSessionStore.detachUi()
        if (lastUi && !isChangingConfigurations) {
            viewModel.workspaceImport.cancel()
            viewModel.cancelUiOwnedTerminalJobs()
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
        private const val STATE_SIDELOAD_DISCARD_PICKER = "sideload_picker_discard_outstanding"
        private const val STATE_SIDELOAD_PICKER_OPEN = "sideload_picker_open"
        private const val STATE_SIDELOAD_URI = "sideload_source_uri"
        private const val STATE_SIDELOAD_RESELECT = "sideload_reselect"
        private const val STATE_GATED_FORM = "stage5.form.suspended-behind-welcome"
        private const val STATE_FORM_OWNER = "stage5.form.owner"
        private const val STATE_FORM_HAS_QUICK = "stage5.form.quick"
        private const val STATE_FORM_HAS_MASS = "stage5.form.mass"
        private const val STATE_SIDELOAD_CHOICE = "sideload_choice_id"
        private const val STATE_SIDELOAD_ERROR = "sideload_choice_error"
        private const val STATE_SIDELOAD_HASH = "sideload_review_hash"
        private const val STATE_SIDELOAD_SIZE = "sideload_source_size"
        private const val STATE_HOME_DETAILS_EXPANDED = "home_details_expanded"
        private const val STATE_UNLOCK_OPTIONS = "unlock_options_expanded"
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

/** The same manual reboot picker is opened from Quick and Mass. A choice only sends the command. */
internal fun showFastbootRebootChoices(context: Context, onCommand: (String) -> Unit) =
    AppPanel(context, R.string.layout_reboot_menu, R.drawable.ic_reboot_system).apply {
        fun choice(@androidx.annotation.DrawableRes icon: Int, destination: Pair<Int, String>) {
            val (label, command) = destination
            row(context.getText(label), icon, iconSizeDp = 24) { onCommand(command) }
        }
        choice(R.drawable.ic_reboot_system, R.string.layout_reboot_system to "reboot")
        choice(R.drawable.ic_reboot_bootloader, R.string.layout_reboot_bootloader to "reboot-bootloader")
        choice(R.drawable.ic_reboot_recovery, R.string.layout_reboot_recovery to "reboot-recovery")
        choice(R.drawable.ic_reboot_fastbootd, R.string.layout_reboot_fastbootd to "reboot-fastboot")
    }.show()
