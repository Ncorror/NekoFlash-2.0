package ru.forum.adbfastboottool

import android.os.Bundle
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetBehavior

/**
 * Owns the persistent Console Bottom Sheet state.
 *
 * The Material behavior performs all vertical dragging. This controller only
 * coordinates stable states and header presentation, keeping manual
 * height mutation and gesture handling out of [MainActivity].
 */
internal class ConsoleDockController(
    private val activity: AppCompatActivity,
    private val onExpanded: () -> Unit = {},
) {
    private val root: View by lazy { activity.findViewById(R.id.rootCoordinator) }
    private val panel: LinearLayout by lazy { activity.findViewById(R.id.consolePanel) }
    private val handle: View by lazy { activity.findViewById(R.id.consoleResizeHandle) }
    private val header: View by lazy { activity.findViewById(R.id.consoleHeader) }
    private val body: View by lazy { activity.findViewById(R.id.consoleBody) }
    private val inputBar: LinearLayout by lazy { activity.findViewById(R.id.consoleInputBar) }
    private val tools: View by lazy { activity.findViewById(R.id.terminalTools) }
    private val status: View by lazy { activity.findViewById(R.id.terminalOperationStatus) }
    private val headerActions by lazy {
        listOf(activity.findViewById<View>(R.id.btnTerminalInfo), logsButton,
            activity.findViewById<View>(R.id.btnTerminalCopy), activity.findViewById<View>(R.id.btnConsoleClose))
    }
    private var layout = ConsoleSheetPolicy.Layout.DOCKED
    private var targetOnly = false
    private val toggle: TextView by lazy { activity.findViewById(R.id.tvConsoleToggle) }
    private val logsButton: View by lazy { activity.findViewById(R.id.btnConsoleLogs) }
    private val historyUp: View by lazy { activity.findViewById(R.id.btnHistoryUp) }
    private val historyDown: View by lazy { activity.findViewById(R.id.btnHistoryDown) }
    private val commandInput: EditText by lazy { activity.findViewById(R.id.etCommand) }

    private lateinit var behavior: BottomSheetBehavior<View>
    private var focusCommandWhenExpanded: Boolean = false
    private var imeVisible: Boolean = false
    private var bodyHeightUpdateQueued: Boolean = false
    private var bodyHeightUpdatePending: Boolean = false
    private var imeRequestGeneration: Long = 0

    /** True while the Console body is visible above its collapsed peek height. */
    var isExpanded: Boolean = false
        private set

    /** Binds the Material Bottom Sheet and header interactions. */
    fun initialize() {
        behavior = BottomSheetBehavior.from<View>(panel).apply {
            isFitToContents = false
            isHideable = false
            skipCollapsed = false
            isDraggable = false
            halfExpandedRatio = HALF_EXPANDED_RATIO
            // Leave the fixed USB panel accessible while the terminal owns the
            // entire remaining working area.
            expandedOffset = activity.resources.getDimensionPixelSize(
                R.dimen.usb_panel_height,
            )
            peekHeight = 0 // REV6: terminal is visible only after explicit open().
            saveFlags = BottomSheetBehavior.SAVE_ALL
            state = BottomSheetBehavior.STATE_COLLAPSED
            addBottomSheetCallback(
                object : BottomSheetBehavior.BottomSheetCallback() {
                    override fun onStateChanged(bottomSheet: View, newState: Int) {
                        renderState(newState)
                        scheduleVisibleBodyHeightUpdate()
                    }

                    override fun onSlide(bottomSheet: View, slideOffset: Float) {
                        applySheetMotion(slideOffset)
                        scheduleVisibleBodyHeightUpdate()
                    }
                },
            )
        }

        val toggleSheet = View.OnClickListener { toggleExpandedState() }
        header.setOnClickListener(toggleSheet)
        handle.setOnClickListener(toggleSheet)

        // Only explicit UI actions open the sheet. IME focus callbacks can
        // arrive after collapse or during Activity recreation; responding by
        // expanding again makes the Close button feel stuck.

        bindWindowInsets()
        val usbHeader = activity.findViewById<View>(R.id.usbHeader)
        usbHeader.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            scheduleVisibleBodyHeightUpdate()
        }
        panel.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (top != oldTop || bottom != oldBottom) {
                scheduleVisibleBodyHeightUpdate()
            }
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            scheduleVisibleBodyHeightUpdate()
        }

        for (row in listOf(tools, status)) {
            row.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                scheduleVisibleBodyHeightUpdate()
            }
        }
        renderState(behavior.state)
        scheduleVisibleBodyHeightUpdate()
    }

    /** Opens the unified Console and optionally focuses its embedded command input. */
    fun open(requestCommandFocus: Boolean = false) {
        focusCommandWhenExpanded = requestCommandFocus
        if (behavior.state == BottomSheetBehavior.STATE_EXPANDED) {
            // Material can restore EXPANDED without dispatching a state-change
            // callback. Reconcile the header and renderer even on a no-op open.
            renderState(BottomSheetBehavior.STATE_EXPANDED)
            scheduleVisibleBodyHeightUpdate()
        } else {
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    fun saveState(outState: Bundle) {
        outState.putBoolean(STATE_OPEN, isExpanded)
        val insets = ViewCompat.getRootWindowInsets(root)
        if (isExpanded && insets != null) {
            outState.putBoolean(STATE_IME_HIDDEN, !insets.isVisible(WindowInsetsCompat.Type.ime()))
        }
    }

    /** Called after Android restores the sheet and editor, before the window takes focus. */
    fun restoreState(savedState: Bundle?) {
        val expanded = savedState?.getBoolean(STATE_OPEN) == true
        if (expanded && savedState.getBoolean(STATE_IME_HIDDEN)) {
            // Back can dismiss the keyboard while leaving the editor focused. On
            // API 26 restoring that focus can reopen it on the next rotation.
            val window = activity.window
            val adjustMode = window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_STATE.inv()
            window.setSoftInputMode(adjustMode or WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            hideCommandIme()
        }

        val target = if (expanded) BottomSheetBehavior.STATE_EXPANDED else BottomSheetBehavior.STATE_COLLAPSED
        if (behavior.state == target) {
            renderState(target)
            scheduleVisibleBodyHeightUpdate()
        } else {
            behavior.state = target
        }
    }

    /** Expands the Console to its full-height state without opening the keyboard. */
    fun expand() {
        open(requestCommandFocus = false)
    }

    /** Hides the Console without clearing its transcript. */
    fun collapse() {
        // Drop focus even when insets report IME already hidden. This also
        // prevents a delayed IME visibility callback from re-opening the sheet.
        hideCommandIme()
        if (behavior.state != BottomSheetBehavior.STATE_COLLAPSED) {
            behavior.state = BottomSheetBehavior.STATE_COLLAPSED
        }
    }

    /**
     * Handles the Console-specific part of Back navigation.
     *
     * Priority is deliberately local and predictable: hide the IME first,
     * then close the terminal.
     * Returning false delegates the remaining Back action to [MainActivity].
     */
    fun handleBack(): Boolean {
        val rootInsets = ViewCompat.getRootWindowInsets(root)
        val imeOrCommandActive = imeVisible ||
            rootInsets?.isVisible(WindowInsetsCompat.Type.ime()) == true ||
            commandInput.hasFocus()
        val stableState = when (behavior.state) {
            BottomSheetBehavior.STATE_EXPANDED -> ConsoleSheetPolicy.StableState.EXPANDED
            BottomSheetBehavior.STATE_HALF_EXPANDED -> ConsoleSheetPolicy.StableState.HALF_EXPANDED
            BottomSheetBehavior.STATE_COLLAPSED -> ConsoleSheetPolicy.StableState.COLLAPSED
            else -> ConsoleSheetPolicy.StableState.TRANSIENT
        }

        return when {
            imeOrCommandActive -> {
                hideCommandIme()
                true
            }
            stableState != ConsoleSheetPolicy.StableState.COLLAPSED -> {
                collapse()
                true
            }
            else -> false
        }
    }

    private fun applySheetMotion(slideOffset: Float) {
        val progress = slideOffset.coerceIn(0f, 1f)
        val easedProgress = progress * progress * (3f - 2f * progress)
        body.alpha = 0.92f + easedProgress * 0.08f
        body.translationY = (1f - easedProgress) * 8f * activity.resources.displayMetrics.density
    }

    private fun toggleExpandedState() {
        when (behavior.state) {
            BottomSheetBehavior.STATE_EXPANDED,
            BottomSheetBehavior.STATE_HALF_EXPANDED -> collapse()

            else -> expand()
        }
    }

    private fun renderState(state: Int) {
        isExpanded = state != BottomSheetBehavior.STATE_COLLAPSED
        when (state) {
            BottomSheetBehavior.STATE_EXPANDED -> applySheetMotion(1f)
            BottomSheetBehavior.STATE_HALF_EXPANDED -> applySheetMotion(HALF_EXPANDED_RATIO)
            BottomSheetBehavior.STATE_COLLAPSED -> applySheetMotion(0f)
        }
        toggle.text = activity.getString(
            if (isExpanded) R.string.layout_icon_down else R.string.layout_icon_up,
        )
        logsButton.visibility = if (isExpanded && !targetOnly) View.VISIBLE else View.GONE
        historyUp.visibility = if (isExpanded) View.VISIBLE else View.GONE
        historyDown.visibility = if (isExpanded) View.VISIBLE else View.GONE
        header.contentDescription = activity.getString(
            if (isExpanded) R.string.console_collapse_action_desc else R.string.console_expand_action_desc,
        )

        if (state == BottomSheetBehavior.STATE_EXPANDED) {
            // Catch the RecyclerView up only when the user opens the terminal.
            // Offscreen bursts must not keep reformatting and notifying rows.
            onExpanded()
            focusPendingCommandInput()
        }
    }


    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density + 0.5f).toInt()

    /**
     * With a landscape keyboard the window can be shorter than the two headers.
     * Move only the non-editable header. Reparenting the editor would drop its
     * input connection, composition and selection during a resize.
     */
    private fun fitChrome(usbHeight: Int): Boolean {
        // 12 dp handle, 56 dp header, 56 dp input and 36 dp for the reply.
        val next = ConsoleSheetPolicy.layout(root.height, usbHeight, dp(160))
        val inline = next == ConsoleSheetPolicy.Layout.INLINE
        val narrow = inline && root.width < dp(560)
        val offset = if (next == ConsoleSheetPolicy.Layout.DOCKED) usbHeight else 0
        if (behavior.expandedOffset == offset && next == layout && narrow == targetOnly) return false
        if (inline != (layout == ConsoleSheetPolicy.Layout.INLINE) || narrow != targetOnly) {
            handle.visibility = if (inline) View.GONE else View.VISIBLE
            for (action in headerActions) {
                action.visibility = if (narrow || (action === logsButton && !isExpanded)) View.GONE else View.VISIBLE
            }
            (header.parent as LinearLayout).removeView(header)
            header.minimumHeight = dp(if (inline) 48 else 56)
            inputBar.minimumHeight = header.minimumHeight
            val width = when {
                !inline -> LinearLayout.LayoutParams.MATCH_PARENT
                narrow -> dp(96)
                else -> dp(300)
            }
            val params = LinearLayout.LayoutParams(width, LinearLayout.LayoutParams.WRAP_CONTENT)
            if (inline) inputBar.addView(header, 0, params) else panel.addView(header, 1, params)
            targetOnly = narrow
        }
        layout = next
        behavior.expandedOffset = offset
        panel.requestLayout()
        return true
    }

    // Coalesce changes and measure the body only after Material moves the sheet.
    private fun scheduleVisibleBodyHeightUpdate() {
        if (bodyHeightUpdateQueued) {
            bodyHeightUpdatePending = true
            return
        }
        bodyHeightUpdateQueued = true
        panel.postOnAnimation {
            bodyHeightUpdateQueued = false
            if (activity.isDestroyed || activity.isFinishing) {
                bodyHeightUpdatePending = false
                return@postOnAnimation
            }
            val repeatAfterLayout = bodyHeightUpdatePending
            bodyHeightUpdatePending = false
            updateVisibleBodyHeight()
            if (repeatAfterLayout) scheduleVisibleBodyHeightUpdate()
        }
    }

    private fun updateVisibleBodyHeight(bottomSheet: View = panel) {
        if (root.height <= 0 || root.width <= 0) return
        val usbHeight = activity.findViewById<View>(R.id.usbHeader).height
        if (usbHeight <= 0) return
        if (fitChrome(usbHeight)) {
            scheduleVisibleBodyHeightUpdate()
            return
        }
        val inline = layout == ConsoleSheetPolicy.Layout.INLINE
        if (!inline && (handle.height <= 0 || header.height <= 0)) return
        val targetHeight = ConsoleSheetPolicy.visibleBodyHeight(
            rootHeightPx = root.height,
            sheetTopPx = bottomSheet.top,
            chromeHeightPx = if (inline) 0 else handle.height + header.height,
        )
        // Preserve the live session's Stop control when the extra key row
        // is opened. Do not let the two rows overlap on short keyboards.
        if (inline && imeVisible && isExpanded && tools.isVisible && status.isVisible) {
            hideCommandIme()
        }
        val params = body.layoutParams as? LinearLayout.LayoutParams ?: return
        if (params.height == targetHeight && params.weight == 0f) return

        params.height = targetHeight
        params.weight = 0f
        body.layoutParams = params
    }

    private fun focusPendingCommandInput() {
        if (!focusCommandWhenExpanded) return
        panel.post {
            if (!focusCommandWhenExpanded || behavior.state != BottomSheetBehavior.STATE_EXPANDED || !commandInput.isShown || !commandInput.isEnabled) {
                focusCommandWhenExpanded = false
                return@post
            }
            // Request IME against the actual editable view rather than the
            // CoordinatorLayout. Some Android 14 emulator keyboards ignore the
            // first request during the sheet's expansion animation.
            commandInput.requestFocus()
            val requestGeneration = ++imeRequestGeneration
            WindowInsetsControllerCompat(activity.window, commandInput).show(
                WindowInsetsCompat.Type.ime(),
            )
            focusCommandWhenExpanded = false
            // One bounded retry, only while the user still has the terminal
            // open and the command editor focused. Never reopen after Close.
            commandInput.postDelayed({
                if (!activity.isFinishing && !activity.isDestroyed &&
                    requestGeneration == imeRequestGeneration &&
                    behavior.state == BottomSheetBehavior.STATE_EXPANDED &&
                    commandInput.isShown && commandInput.hasFocus() &&
                    ViewCompat.getRootWindowInsets(root)?.isVisible(WindowInsetsCompat.Type.ime()) != true
                ) {
                    WindowInsetsControllerCompat(activity.window, commandInput).show(
                        WindowInsetsCompat.Type.ime(),
                    )
                }
            }, 180L)
        }
    }

    /**
     * Observes IME state without consuming insets or applying a second keyboard
     * padding. MainActivity keeps `adjustResize`, so the system already resizes
     * the CoordinatorLayout and the bottom-pinned command bar stays above IME.
     */
    private fun bindWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val nextImeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (nextImeVisible != imeVisible) {
                imeVisible = nextImeVisible
                // Once a show request has produced visible IME, its retry is
                // obsolete. Otherwise a quick hide (Send/rotation/Back) can be
                // undone by the delayed callback while the editor keeps focus.
                if (nextImeVisible) imeRequestGeneration++
                behavior.isDraggable = false
                panel.requestLayout()
                scheduleVisibleBodyHeightUpdate()
            }

            // Window insets report keyboard visibility; they do not get to
            // override the user's explicit Collapse action.

            // Do not consume or duplicate IME/system-bar insets. `adjustResize`
            // remains the single owner of the available window height.
            insets
        }

        ViewCompat.requestApplyInsets(root)
    }

    private fun hideCommandIme() {
        imeRequestGeneration++
        focusCommandWhenExpanded = false
        WindowInsetsControllerCompat(activity.window, root).hide(
            WindowInsetsCompat.Type.ime(),
        )
        imeVisible = false
        behavior.isDraggable = false
        // clearFocus() alone may immediately hand focus back to the only
        // focusable EditText on Android 8 (observed in instrumented REV31 CI).
        // Give it an explicit, non-editable destination before collapsing.
        root.isFocusableInTouchMode = true
        root.requestFocus()
        commandInput.clearFocus()
    }

    private companion object {
        const val STATE_OPEN = "rev26.terminal.open"
        const val STATE_IME_HIDDEN = "terminal.ime_hidden"
        const val HALF_EXPANDED_RATIO = 0.55f
    }
}
