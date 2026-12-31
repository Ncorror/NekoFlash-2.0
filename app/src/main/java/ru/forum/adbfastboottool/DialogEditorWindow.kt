package ru.forum.adbfastboottool

import android.view.WindowManager
import androidx.appcompat.app.AlertDialog

/** Call after show(), when AppCompat has finished configuring the actual dialog window.
 * Keep resize independent of focus policy: merely opening a chooser must not steal focus or
 * pop up the keyboard, but a tap in a real editor should always be able to bring it up. */
internal fun AlertDialog.enableEditorIme() {
    window?.let { win ->
        val flags = WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        if (win.attributes.flags and flags != 0) win.clearFlags(flags)
        val mode = win.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST.inv()
        win.setSoftInputMode(mode or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
}
