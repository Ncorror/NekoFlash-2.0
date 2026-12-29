package ru.forum.adbfastboottool

enum class OperationStepStatus { PENDING, RUNNING, OK, FAILED, INTERRUPTED, SKIPPED, INFO }

data class OperationStep(
    val index: Int,
    val total: Int,
    val title: String,
    val subtitle: String? = null,
    val status: OperationStepStatus = OperationStepStatus.PENDING,
    val confirmedParts: Int = 0,
    val totalParts: Long = 0
)

/** Only unstarted work can be skipped. Never discard an already received flash acknowledgement. */
internal fun OperationStep.finalizeQueueStep(skipped: () -> String, interrupted: (Int, Long) -> String): OperationStep =
    when (status) {
        OperationStepStatus.PENDING -> copy(status = OperationStepStatus.SKIPPED, subtitle = skipped())
        OperationStepStatus.RUNNING -> copy(status = OperationStepStatus.INTERRUPTED,
            subtitle = interrupted(confirmedParts, totalParts))
        else -> this
    }
