package ru.forum.adbfastboottool

import android.app.Dialog
import android.content.DialogInterface
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.net.toUri
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Mapping is never execution. Both picker cardinalities and editing an existing row use this form. */
internal class MassFlashImageMappingDialog : DialogFragment() {
    private val editors = mutableListOf<EditText>()
    private var namesReady = false
    private var restored: List<String>? = null
    private var signal: CancellationSignal? = null
    private var choices: androidx.appcompat.app.AlertDialog? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val ctx = requireContext()
        val args = requireArguments()
        val uris = args.getStringArrayList(URIS).orEmpty()
        val presets = (args.getStringArrayList(PRESETS) ?: args.getStringArrayList(TARGETS)).orEmpty()
        val old = editing(args)
        val unnamed = getString(R.string.rev13_unnamed_image)
        restored = savedInstanceState?.getStringArrayList(TARGETS)
        fun dp(n: Int) = (n * resources.displayMetrics.density + 0.5f).toInt()
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(4))
            isFocusableInTouchMode = true
        }
        val labels = mutableListOf<TextView>()
        val count = if (old != null) 1 else uris.size
        // AlertDialog checks canTextInput(customView) during installContent. Editors added
        // only after an asynchronous provider query arrive too late: ALT_FOCUSABLE_IM is set.
        repeat(count) { index ->
            val editor = EditText(ctx).apply {
                id = View.generateViewId()
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                setSingleLine(true)
                imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                setHint(R.string.flash_rev7_manual_hint)
                minimumHeight = dp(48)
                setBackgroundResource(R.drawable.bg_sideload_file)
                setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
                setTextColor(ctx.getColor(R.color.text_primary))
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                setText(restored?.getOrNull(index) ?: old?.partition)
                // No input/automatic suggestion race while names are being read.
                isEnabled = old != null
                // API 26 can finish a tap on a dynamically-enabled editor before
                // reopening its input connection. Request the IME after this
                // actual user click, never on creation or on metadata completion.
                setOnClickListener { view ->
                    view.requestFocus()
                    view.post {
                        if (isEnabled && isAttachedToWindow && hasWindowFocus() && hasFocus()) {
                            val ime = ctx.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                                as android.view.inputmethod.InputMethodManager
                            ime.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                        }
                    }
                }
            }
            editors += editor
            val label = TextView(ctx).apply {
                text = old?.displayName ?: getString(R.string.mass_flash_loading_images)
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                labelFor = editor.id
                setPadding(0, dp(8), 0, dp(2))
            }
            labels += label
            content.addView(label)
            content.addView(LinearLayout(ctx).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(editor, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                addView(ImageButton(ctx).apply {
                    setImageResource(R.drawable.ic_expand_more)
                    imageTintList = android.content.res.ColorStateList.valueOf(ctx.getColor(R.color.accent))
                    contentDescription = getString(R.string.stage5_mass_targets)
                    tooltipText = contentDescription
                    setBackgroundResource(R.drawable.bg_sideload_file)
                    isEnabled = presets.isNotEmpty()
                    setOnClickListener {
                        if (!editor.isEnabled) return@setOnClickListener
                        choices?.dismiss()
                        choices = ConnectionUi(ctx).dialog().setItems(presets.toTypedArray()) { _, pos ->
                            editor.setText(presets[pos]); editor.setSelection(editor.length())
                        }.showPanel(getString(R.string.stage5_mass_targets), R.drawable.ic_panel_layers)
                    }
                }, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginStart = dp(4) })
            })
        }
        val scroll = ScrollView(ctx).apply { addView(content); isFillViewport = false }
        val dialog = ConnectionUi(ctx).dialog().setView(scroll)
            .setNegativeButton(R.string.cancel_upper, null)
            .setPositiveButton(if (old == null) R.string.mass_flash_add_to_queue else R.string.image_done, null)
            .createPanel(getString(R.string.mass_flash_assign_partitions), R.drawable.ic_panel_layers)
        dialog.setOnShowListener {
            dialog.window?.apply {
                clearFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN)
            }
            val add = dialog.getButton(DialogInterface.BUTTON_POSITIVE)
            add.isEnabled = false
            val cancellation = CancellationSignal().also { signal = it }
            val resolver = ctx.contentResolver
            lifecycleScope.launch {
                val metadata = if (old != null) listOf(old.displayName to true) else try {
                    withContext(Dispatchers.IO) {
                        uris.map { raw ->
                            val uri = raw.toUri()
                            val name = queryDocumentInfo(resolver, uri, cancellation).name ?: unnamed
                            cancellation.throwIfCanceled()
                            val grant = runCatching {
                                resolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }.isSuccess
                            WorkspaceImportNaming.sourceDisplayName(name) to grant
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    if (cancellation.isCanceled || signal !== cancellation || this@MassFlashImageMappingDialog.dialog !== dialog)
                        return@launch
                    // No partial mapping on an unexpected provider failure. Cancel remains available.
                    android.util.Log.w("MassFlash", "Mapping metadata unavailable", error)
                    content.removeAllViews()
                    content.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                    android.view.LayoutInflater.from(ctx).inflate(R.layout.selection_heading, content, true)
                    val detail = TextView(ctx)
                    content.addView(detail)
                    detail.selectionFeedback(getString(R.string.stage5_mass_read_error), R.string.selection_queue)
                    return@launch
                }
                val names = metadata.map { it.first }
                if (this@MassFlashImageMappingDialog.dialog !== dialog || signal !== cancellation) return@launch
                names.forEachIndexed { index, name ->
                    labels[index].text = name
                    labels[index].tooltipText = name
                    val editor = editors[index]
                    if (restored?.getOrNull(index) == null && old == null)
                        editor.setText(suggest(name, presets))
                    editor.isEnabled = true
                }
                namesReady = true
                add.isEnabled = names.isNotEmpty()
                add.setOnClickListener {
                    val targets = editors.map { FlashOperationDraftPolicy.normalizePartition(it.text.toString()) }
                    val seen = mutableSetOf<String>()
                    val invalid = targets.indexOfFirst { it == null || !seen.add(it) }
                    if (invalid >= 0) {
                        editors[invalid].apply {
                            error = getString(if (targets[invalid] == null) R.string.flash_rev7_invalid_target else R.string.stage5_mass_duplicate)
                            requestFocus()
                        }
                        return@setOnClickListener
                    }
                    val exact = targets.filterNotNull()
                    val collisions = (activity as? MainActivity)?.massMappingDraft()?.items.orEmpty()
                        .filter { it.partition in exact && it != old }
                    fun submit() {
                        parentFragmentManager.setFragmentResult(RESULT_KEY, Bundle(args).apply {
                            putStringArrayList(NAMES, ArrayList(names))
                            putBoolean(TRANSIENT, metadata.any { !it.second })
                            putStringArrayList(TARGETS, ArrayList(exact))
                            putStringArrayList(REPLACES, FlashOperationDraftCodec.encode(FlashOperationDraft(collisions)))
                        })
                        dismiss()
                    }
                    if (collisions.isEmpty()) submit() else {
                        // Cancel/back/rotation retains all inputs. Never persist or replay replacement consent.
                        val rows = collisions.joinToString("\n") { existing ->
                            getString(R.string.stage5_mass_replace_row, existing.partition,
                                existing.displayName, names[exact.indexOf(existing.partition)])
                        }
                        choices?.dismiss()
                        choices = ConnectionUi(ctx).dialog().setMessage(rows)
                            .setNegativeButton(R.string.cancel_upper, null)
                            .setPositiveButton(R.string.local_terminal_replace) { _, _ -> submit() }
                            .showPanel(getString(R.string.stage5_mass_replace_title), R.drawable.ic_panel_layers)
                    }
                }
            }
        }
        return dialog
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val values = if (namesReady) editors.map { it.text.toString() } else restored
        if (values != null) outState.putStringArrayList(TARGETS, ArrayList(values))
    }

    override fun onDestroyView() {
        choices?.dismiss()
        choices = null
        val old = signal
        signal = null
        if (old != null) Dispatchers.IO.dispatch(kotlin.coroutines.EmptyCoroutineContext, Runnable {
            runCatching { old.cancel() }
        })
        editors.clear()
        namesReady = false
        super.onDestroyView()
    }

    companion object {
        const val RESULT_KEY = "mass_flash_image_mapping"
        private const val URIS = "image_uris"
        private const val NAMES = "image_names"
        private const val TARGETS = "image_partitions"
        private const val PRESETS = "preset_choices"
        private const val OLD = "edited_entry"
        private const val REPLACES = "replaced_entries"
        private const val TRANSIENT = "transient_grant"
        private const val EPOCH = "form_epoch"

        fun create(uris: List<Uri>, presets: List<String>, epoch: Long = 0L) = MassFlashImageMappingDialog().apply {
            arguments = Bundle().apply {
                putStringArrayList(URIS, ArrayList(uris.map(Uri::toString)))
                putStringArrayList(PRESETS, ArrayList(presets))
                putLong(EPOCH, epoch)
            }
        }

        fun edit(item: FlashQueueDraftItem, presets: List<String>, epoch: Long) =
            create(emptyList(), presets, epoch).apply {
                requireArguments().putStringArrayList(OLD, FlashOperationDraftCodec.encode(FlashOperationDraft(listOf(item))))
            }

        fun epoch(result: Bundle) = result.getLong(EPOCH)
        fun editing(result: Bundle) = result.getStringArrayList(OLD)?.let { FlashOperationDraftCodec.decode(it).items.singleOrNull() }
        fun reviewedReplacements(result: Bundle) = FlashOperationDraftCodec.decode(result.getStringArrayList(REPLACES)).items
        fun hasTransientGrant(result: Bundle) = result.getBoolean(TRANSIENT)
        fun targets(result: Bundle) = result.getStringArrayList(TARGETS).orEmpty()
        fun readResult(result: Bundle): List<Pair<String, FirmwareSource>> {
            val uris = result.getStringArrayList(URIS).orEmpty()
            val names = result.getStringArrayList(NAMES).orEmpty()
            return uris.zip(names).zip(targets(result)) { (uri, name), partition ->
                partition to FirmwareSource.SafDocument(uri.toUri(), name)
            }
        }

        internal fun suggest(filename: String, presets: List<String>): String {
            val exact = filename.substringBeforeLast('.')
            val base = exact.substringBeforeLast('_', exact)
            val slotted = exact.substringAfterLast('_', "") in setOf("a", "b", "ab")
            return exact.takeIf { it in presets || (slotted && base in presets) }.orEmpty()
        }
    }
}
