package ru.forum.adbfastboottool

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Properties

internal enum class PersistedOperationPhase {
    PREPARING, RUNNING, SUCCESS, FAILED, CANCELLED, VERIFY_PENDING, INTERRUPTED
}

internal data class PersistedOperation(
    val id: String,
    val title: String,
    val detail: String,
    val startedAtMs: Long,
    val percent: Int,
    val phase: PersistedOperationPhase,
    /** Backward compatible: unmarked legacy operations retain their original semantics. */
    val inventoryPilot: Boolean = false
) {
    fun afterProcessRestart(): PersistedOperation = when (phase) {
        PersistedOperationPhase.PREPARING, PersistedOperationPhase.RUNNING ->
            copy(phase = PersistedOperationPhase.INTERRUPTED)
        else -> this
    }
}

/** Metadata only: neither this file nor a saved draft is an executable/replay queue. */
internal class OperationRecoveryStore(private val directory: File) {
    private val operationFile get() = File(directory, "last-operation.properties")
    private val draftFile get() = File(directory, "flash-draft.txt")
    private val quickSourceFile get() = File(directory, "quick-source.properties")

    @Synchronized fun readOperation(): PersistedOperation? {
        if (!operationFile.exists()) return null
        val fields = Properties().apply { operationFile.inputStream().use(::load) }
        fun field(key: String) = fields.getProperty(key) ?: throw IOException("Missing operation field: $key")
        // An optional marker alone makes accidental loss of its property indistinguishable
        // from a legacy SUCCESS. G2 uses its own schema and requires the marker.
        val inventoryPilot = when (field("schema")) {
            "1" -> {
                if (fields.containsKey("evidence")) throw IOException("Unexpected operation evidence")
                false
            }
            "2" -> {
                if (field("evidence") != "inventory.v1") throw IOException("Unknown operation evidence kind")
                true
            }
            else -> throw IOException("Unknown operation journal schema")
        }
        return try {
            PersistedOperation(field("id"), field("title"), field("detail"),
                field("startedAtMs").toLong(), field("percent").toInt(),
                PersistedOperationPhase.valueOf(field("phase")), inventoryPilot).also {
                require(it.id.isNotBlank() && it.startedAtMs > 0L && it.percent in -1..100)
            }
        } catch (error: IllegalArgumentException) {
            throw IOException("Invalid operation journal", error)
        }
    }

    @Synchronized fun writeOperation(value: PersistedOperation) {
        val fields = Properties().apply {
            setProperty("schema", if (value.inventoryPilot) "2" else "1")
            setProperty("id", value.id)
            setProperty("title", value.title)
            setProperty("detail", value.detail)
            setProperty("startedAtMs", value.startedAtMs.toString())
            setProperty("percent", value.percent.toString())
            setProperty("phase", value.phase.name)
            if (value.inventoryPilot) setProperty("evidence", "inventory.v1")
        }
        publish(operationFile) { fields.store(it, "NekoFlash operation state; never replay") }
    }

    /** The owner is the Android task's saved form token, never a path from an Intent.
     * Unscoped #1042 metadata is readable for inspection but cannot restore into a new task. */
    @Synchronized fun readDraft(owner: String? = null): FlashOperationDraft? {
        if (!draftFile.exists()) return null
        val rows = draftFile.readLines(Charsets.UTF_8)
        if (owner != null && rows.firstOrNull() != "owner|$owner") return null
        return FlashOperationDraftCodec.decode(rows)
    }

    @Synchronized fun writeDraft(draft: FlashOperationDraft, owner: String? = null) {
        val rows = FlashOperationDraftCodec.encode(draft)
        if (owner != null) rows.add(0, "owner|$owner")
        val bytes = rows.joinToString("\n").toByteArray(Charsets.UTF_8)
        publish(draftFile) { it.write(bytes) }
    }

    @Synchronized fun forgetTemporaryForms() {
        forgetQuickSource()
        forget(draftFile)
    }

    @Synchronized fun forgetQuickSource() = forget(quickSourceFile)

    private fun forget(record: File) {
        if (record.exists() && !record.delete()) throw IOException("Cannot clear form record: ${record.name}")
    }

    @Synchronized fun readQuickSource(owner: String? = null): FirmwareSelection? {
        if (!quickSourceFile.exists()) return null
        val fields = Properties().apply { quickSourceFile.inputStream().use(::load) }
        if (owner != null && fields.getProperty("owner") != owner) return null
        if (fields.getProperty("schema") != "1") throw IOException("Unknown image selection schema")
        return try {
            FirmwareSelection(requireNotNull(fields.getProperty("uri")), requireNotNull(fields.getProperty("name")),
                fields.getProperty("size")?.toLong()).also { it.source() }
        } catch (error: Exception) { throw IOException("Invalid image selection", error) }
    }

    @Synchronized fun writeQuickSource(selection: FirmwareSelection, owner: String? = null) {
        selection.source() // Reject unsupported URI schemes before replacing a valid record.
        val fields = Properties().apply {
            setProperty("schema", "1")
            if (owner != null) setProperty("owner", owner)
            setProperty("uri", selection.sourceUri)
            setProperty("name", selection.displayName)
            selection.expectedSizeBytes?.let { setProperty("size", it.toString()) }
        }
        publish(quickSourceFile) { fields.store(it, "NekoFlash selected image; never replay") }
    }

    private fun publish(target: File, write: (FileOutputStream) -> Unit) {
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("Cannot create operation state directory")
        val pending = FilePublication.temporarySibling(target)
        try {
            FileOutputStream(pending).use { output -> write(output); output.fd.sync() }
            FilePublication.replace(pending, target)
        } finally {
            if (pending.exists()) pending.delete()
        }
    }
}
