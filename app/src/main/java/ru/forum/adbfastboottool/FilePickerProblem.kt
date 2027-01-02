package ru.forum.adbfastboottool

/** UI-only rejection; the symbolic name is saved for the same form owner, never a document grant. */
internal enum class FilePickerProblem(val label: Int) {
    NO_DOCUMENT(R.string.selection_no_document),
    UNREADABLE(R.string.saf_image_read_failed),
    PICKER_UNAVAILABLE(R.string.selection_picker_unavailable);

    companion object {
        fun restore(name: String?): FilePickerProblem? = entries.firstOrNull { it.name == name }
    }
}

/** Retains RESULT_OK vs cancellation even if a provider returns no document. */
internal data class DocumentPickerResult(val accepted: Boolean, val documents: List<android.net.Uri>, val malformed: Boolean)

internal class DocumentPickerContract(private val multiple: Boolean) :
    androidx.activity.result.contract.ActivityResultContract<Array<String>, DocumentPickerResult>() {
    override fun createIntent(context: android.content.Context, input: Array<String>): android.content.Intent =
        (if (multiple) androidx.activity.result.contract.ActivityResultContracts.OpenMultipleDocuments().createIntent(context, input)
        else androidx.activity.result.contract.ActivityResultContracts.OpenDocument().createIntent(context, input))
            .addCategory(android.content.Intent.CATEGORY_OPENABLE)
            .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or android.content.Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)

    override fun parseResult(resultCode: Int, intent: android.content.Intent?): DocumentPickerResult {
        if (resultCode != android.app.Activity.RESULT_OK) return DocumentPickerResult(false, emptyList(), false)
        val documents = mutableListOf<android.net.Uri>()
        intent?.data?.let(documents::add)
        var malformed = false
        if (multiple) intent?.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) {
                val uri = clip.getItemAt(i).uri
                if (uri == null) malformed = true else documents.add(uri)
            }
        }
        malformed = malformed || documents.isEmpty() || documents.any { it.scheme != android.content.ContentResolver.SCHEME_CONTENT }
        return DocumentPickerResult(true, if (malformed) emptyList() else documents.distinct(), malformed)
    }
}
