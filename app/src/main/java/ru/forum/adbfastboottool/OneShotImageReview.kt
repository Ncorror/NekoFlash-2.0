package ru.forum.adbfastboottool

import android.net.Uri
import androidx.lifecycle.ViewModel

/** Activity-scoped (not persisted): rotation may finish a picker, but a new task or process
 * cannot inherit a device identity or an instruction to boot/flash. Every result needs review. */
internal class OneShotImageReview : ViewModel() {
    class Request(val session: FastbootProtocol, val partition: String?, val slot: String?)
    var pending: Request? = null
    var reading: Uri? = null

    fun reset() {
        pending = null
        reading = null
    }
}
