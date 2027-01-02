package ru.forum.adbfastboottool

import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import ru.forum.adbfastboottool.engine.operation.OperationJournalStatus
import ru.forum.adbfastboottool.engine.operation.OperationKind
import ru.forum.adbfastboottool.engine.operation.OperationProgressSample
import ru.forum.adbfastboottool.engine.operation.OperationResult
import ru.forum.adbfastboottool.engine.operation.OperationSnapshot
import java.util.Date

/** UI of the non-mutating document reader. The process owns the running attempt; no URI is
 * saved or re-opened after a process restart. Only the same-process picker may start a read. */
internal class LocalHashPanel(
    private val activity: MainActivity,
    private val model: DeviceViewModel,
    saved: Bundle?,
) {
    private val entry = activity.findViewById<Button>(R.id.btnLocalFileHash)
    private val result = activity.findViewById<TextView>(R.id.tvLocalFileHashResult)
    private val progress = activity.findViewById<ProgressBar>(R.id.localFileHashProgress)
    private val stop = activity.findViewById<Button>(R.id.btnCancelLocalFileHash)
    private val restoreForm = saved?.getString(SESSION) == model.localFileHashPickerSession
    private var waitingForDocument = restoreForm && saved?.getBoolean(PENDING) == true
    private var expectedForDocument = saved?.takeIf { waitingForDocument }?.getString(EXPECTED)
    private var pickerProblem: Int? = null
    private var form: AlertDialog? = null
    private var formInput: EditText? = null
    private var history: AlertDialog? = null
    private var historyRead: Job? = null

    // Named registration does not renumber any existing SAF callback key.
    private val picker = activity.activityResultRegistry.register(
        "local.file.hash.document", activity, DocumentPickerContract(multiple = false)
    ) { selection ->
        val pending = waitingForDocument
        val expected = expectedForDocument
        waitingForDocument = false
        expectedForDocument = null
        if (pending && selection.accepted) {
            val uri = selection.documents.singleOrNull()
            pickerProblem = when {
                selection.malformed || uri == null -> R.string.selection_no_document
                !model.startLocalFileHash(uri, expected) -> R.string.local_hash_busy
                else -> null
            }
        }
        render(model.localFileHashState.value)
    }

    init {
        entry.setOnClickListener { showForm() }
        stop.setOnClickListener { model.cancelLocalFileHash() }
        render(model.localFileHashState.value)
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.localFileHashState.collect(::render)
            }
        }
        if (restoreForm && !waitingForDocument && saved?.getBoolean(FORM) == true) {
            entry.post {
                if (!activity.isFinishing && !activity.isDestroyed) showForm(saved.getString(DRAFT).orEmpty())
            }
        }
    }

    fun save(state: Bundle) {
        state.putString(SESSION, model.localFileHashPickerSession)
        state.putBoolean(PENDING, waitingForDocument)
        if (waitingForDocument) state.putString(EXPECTED, expectedForDocument)
        if (form?.isShowing == true) {
            state.putBoolean(FORM, true)
            state.putString(DRAFT, formInput?.text?.toString())
        }
    }

    fun close() {
        historyRead?.cancel()
        history?.dismiss()
        form?.dismiss()
    }

    private fun showForm(draft: String = "") {
        if (waitingForDocument || form?.isShowing == true || model.localFileHashState.value is LocalHashController.State.Running) return
        val ui = ConnectionUi(activity)
        val input = EditText(activity).apply {
            id = R.id.localFileHashExpected
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            filters = arrayOf(InputFilter.LengthFilter(80))
            setSingleLine()
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            setHint(R.string.local_hash_expected)
            setText(draft)
        }
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(4))
            isFocusableInTouchMode = true
            addView(ui.label(R.string.local_hash_intro))
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            requestFocus()
        }
        val dialog = ui.dialog().setView(body)
            .setPositiveButton(R.string.local_hash_choose, null)
            .setNeutralButton(R.string.operation_history_title) { _, _ -> showHistory() }
            .createPanel(activity.getText(R.string.local_hash_title), R.drawable.ic_device_file)
        form = dialog
        formInput = input
        dialog.setOnDismissListener {
            if (form === dialog) { form = null; formInput = null }
        }
        dialog.show()
        dialog.enableEditorIme()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val expected = try {
                LocalFileHashOperation.parseExpectedSha256(input.text.toString())
            } catch (_: IllegalArgumentException) {
                input.error = activity.getString(R.string.local_hash_invalid_expected)
                input.requestFocus()
                return@setOnClickListener
            }
            waitingForDocument = true
            expectedForDocument = expected
            pickerProblem = null
            dialog.dismiss()
            runCatching { picker.launch(arrayOf("*/*")) }.onFailure {
                waitingForDocument = false
                expectedForDocument = null
                pickerProblem = R.string.selection_picker_unavailable
            }
            render(model.localFileHashState.value)
        }
    }

    private fun render(state: LocalHashController.State) {
        val running = state as? LocalHashController.State.Running
        entry.isEnabled = !waitingForDocument && running == null
        progress.visibility = if (running == null) View.GONE else View.VISIBLE
        stop.visibility = if (running == null) View.GONE else View.VISIBLE
        stop.isEnabled = running?.cancelling == false
        if (running != null) {
            val sample = running.progress
            val percent = sample?.let { progressPercent(it) }
            progress.isIndeterminate = percent == null
            if (percent != null) progress.progress = percent
        }
        val problem = pickerProblem?.let(activity::getString)
        val message = when (state) {
            LocalHashController.State.Idle -> problem
            is LocalHashController.State.Running -> if (state.cancelling)
                activity.getString(R.string.local_hash_cancelling) else progressLabel(state.progress)
            is LocalHashController.State.Finished -> {
                val receipt = state.result
                val label = when {
                    receipt != null -> receiptLabel(receipt.comparison, receipt.bytes, receipt.sha256)
                    state.failure == LocalHashController.Failure.CANCELLED -> activity.getString(R.string.local_hash_cancelled)
                    else -> activity.getString(when (state.failure) {
                        LocalHashController.Failure.OPEN -> R.string.local_hash_open_failed
                        LocalHashController.Failure.LENGTH -> R.string.local_hash_length_mismatch
                        LocalHashController.Failure.HISTORY -> R.string.local_hash_history_failed
                        LocalHashController.Failure.CAPACITY -> R.string.local_hash_history_capacity
                        LocalHashController.Failure.BUSY -> R.string.local_hash_busy
                        else -> R.string.local_hash_read_failed
                    })
                }
                listOfNotNull(label, problem).joinToString("\n")
            }
        }
        val color = when {
            running != null -> R.color.text_secondary
            problem != null -> R.color.log_warning
            state !is LocalHashController.State.Finished || state.failure == LocalHashController.Failure.CANCELLED -> R.color.text_secondary
            state.failure != null || state.result?.comparison == LocalFileHashResult.Comparison.MISMATCH -> R.color.log_error
            state.result?.comparison == LocalFileHashResult.Comparison.MATCH -> R.color.log_success
            else -> R.color.text_primary
        }
        result.setTextColor(activity.getColor(color))
        result.text = message
        result.visibility = if (message.isNullOrEmpty()) View.GONE else View.VISIBLE
    }

    private fun progressPercent(sample: OperationProgressSample): Int? =
        sample.totalBytes?.takeIf { it > 0 }?.let { (sample.bytes * 100.0 / it).toInt().coerceIn(0, 100) }

    private fun progressLabel(sample: OperationProgressSample?): String {
        if (sample == null) return activity.getString(R.string.local_hash_opening)
        val count = sample.totalBytes?.let { activity.getString(R.string.local_hash_progress_total,
            activity.imageSize(sample.bytes), activity.imageSize(it)) }
            ?: activity.getString(R.string.local_hash_progress_unknown, activity.imageSize(sample.bytes))
        val rate = sample.bytesPerSecond?.takeIf { it > 0 }?.let {
            activity.getString(R.string.terminal_transfer_rate, activity.imageSize(it.toLong()))
        }
        val eta = sample.remainingMillis?.takeIf { it > 0 }?.let {
            activity.getString(R.string.local_hash_eta, DateUtils.formatElapsedTime(1L + (it - 1L) / 1000L))
        }
        return listOfNotNull(count, rate, eta).joinToString(" · ")
    }

    private fun receiptLabel(comparison: LocalFileHashResult.Comparison, bytes: Long, sha256: String): String {
        val label = when (comparison) {
            LocalFileHashResult.Comparison.COMPUTED -> R.string.local_hash_computed
            LocalFileHashResult.Comparison.MATCH -> R.string.local_hash_match
            LocalFileHashResult.Comparison.MISMATCH -> R.string.local_hash_mismatch
        }
        return activity.getString(R.string.local_hash_finished, activity.getString(label), activity.imageSize(bytes), sha256)
    }

    fun showHistory() {
        if (activity.isFinishing || activity.isDestroyed || history?.isShowing == true) return
        val dialog = ConnectionUi(activity).dialog()
            .setMessage(R.string.operation_history_loading)
            .setPositiveButton(R.string.close_upper, null)
            .createPanel(activity.getText(R.string.operation_history_title), R.drawable.ic_nf_reports)
        history = dialog
        dialog.setOnDismissListener {
            if (history === dialog) { historyRead?.cancel(); historyRead = null; history = null }
        }
        dialog.show()
        historyRead = activity.lifecycleScope.launch {
            val recovered = model.readOperationHistory()
            if (history !== dialog || !dialog.isShowing) return@launch
            if (recovered == null) {
                dialog.setMessage(activity.getString(R.string.operation_history_busy))
                return@launch
            }
            val recent = (recovered.history + listOfNotNull(recovered.snapshot ?: recovered.confirmedPrefix)).asReversed()
            val unresolvedRows = recovered.unresolved.asReversed()
            val unresolvedIds = unresolvedRows.mapTo(HashSet()) { it.key.attemptId }
            // Keep space for recently settled receipts even with a long unresolved backlog.
            val records = (unresolvedRows.take(8) + recent.filterNot { it.key.attemptId in unresolvedIds } +
                recent + unresolvedRows).distinctBy { it.key.attemptId }.take(16)
            val heading = if (recovered.status == OperationJournalStatus.CLEAN)
                R.string.operation_history_caption else R.string.operation_history_incomplete
            val body = if (records.isNotEmpty()) records.joinToString("\n\n", transform = ::historyRow)
                else if (recovered.status == OperationJournalStatus.CLEAN) activity.getString(R.string.operation_history_empty)
                else null
            val unresolved = recovered.unresolvedCount.takeIf { it > 0 }?.let {
                activity.getString(R.string.operation_history_unresolved_count, it)
            }
            dialog.setMessage(listOfNotNull(activity.getString(heading), unresolved, body).joinToString("\n\n"))
            dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
        }
    }

    private fun historyRow(record: OperationSnapshot): String {
        val title = activity.getString(when (record.kind) {
            OperationKind.FILE_HASH -> R.string.local_hash_title
            OperationKind.INVENTORY -> R.string.notif_fastboot_diagnostics
            OperationKind.CONTROLLED_WRITE -> R.string.operation_history_model
        })
        val detected = record.hashReceipt?.let { receipt ->
            val comparison = when {
                receipt.expectedSha256 == null -> LocalFileHashResult.Comparison.COMPUTED
                receipt.expectedSha256 == receipt.sha256 -> LocalFileHashResult.Comparison.MATCH
                else -> LocalFileHashResult.Comparison.MISMATCH
            }
            receiptLabel(comparison, receipt.bytes, receipt.sha256)
        }
        val outcome = detected ?: activity.getString(when (record.outcome) {
            OperationResult.READ_COMPLETE, OperationResult.VERIFIED -> R.string.layout_operation_center_completed
            OperationResult.CANCELLED -> R.string.layout_operation_center_cancelled
            OperationResult.NOT_STARTED -> R.string.operation_history_not_started
            OperationResult.RUNNING, OperationResult.CANCEL_REQUESTED, OperationResult.UNKNOWN -> R.string.operation_history_unknown
            OperationResult.ACKNOWLEDGED -> R.string.operation_history_unverified
            OperationResult.PARTIAL -> R.string.terminal_inventory_incomplete
            OperationResult.REJECTED, OperationResult.FAILED -> R.string.layout_operation_center_failed
        })
        val time = record.lastEventAtEpochMillis?.let { epoch ->
            val value = Date(epoch)
            DateFormat.getDateFormat(activity).format(value) + " " + DateFormat.getTimeFormat(activity).format(value)
        }
        return listOfNotNull(title, time, outcome).joinToString("\n")
    }

    private companion object {
        const val SESSION = "local_hash.session"
        const val PENDING = "local_hash.picker_open"
        const val EXPECTED = "local_hash.picker_expected"
        const val FORM = "local_hash.form_open"
        const val DRAFT = "local_hash.expected_draft"
    }
}
