package ru.forum.adbfastboottool.candidate

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import ru.forum.adbfastboottool.SafLocalHashSource

class CandidateActivity : Activity() {
    private val app get() = application as CandidateApp
    private val host get() = app.host
    private val update = { render() }
    private val status get() = findViewById<TextView>(R.id.status)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.candidate)
        findViewById<Button>(R.id.inventory).setOnClickListener { report(host.inspect()) }
        findViewById<Button>(R.id.submit).setOnClickListener {
            report(host.command(findViewById<EditText>(R.id.command).text.toString()))
        }
        findViewById<Button>(R.id.cancel).setOnClickListener { host.cancel() }
        findViewById<Button>(R.id.hash).setOnClickListener {
            val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            try { startActivityForResult(picker, 1) }
            catch (_: android.content.ActivityNotFoundException) { message(R.string.no_file) }
        }
        render()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != 1 || resultCode != RESULT_OK) return
        val uri = data?.data
        if (uri == null || uri.scheme != "content") return message(R.string.no_file)
        val source = SafLocalHashSource(app.contentResolver, uri)
        report(host.digest(source::open, source::cancel))
    }

    override fun onStart() {
        super.onStart()
        app.listeners.add(update)
        render()
    }

    override fun onStop() {
        app.listeners.remove(update)
        super.onStop()
    }

    private fun message(id: Int) = Toast.makeText(this, id, Toast.LENGTH_SHORT).show()

    private fun report(result: Admission) {
        when (result) {
            Admission.Busy -> message(R.string.busy)
            Admission.Invalid -> message(R.string.invalid)
            is Admission.Accepted -> render()
        }
    }

    private fun render() {
        val s = host.state
        val title = when (s.phase) {
            Phase.IDLE -> R.string.idle
            Phase.RESTORING -> R.string.restoring
            Phase.READING -> R.string.reading
            Phase.HISTORY -> R.string.history
            Phase.STOPPING -> R.string.stopping
            Phase.CANCELLED -> R.string.cancelled
            Phase.LOST -> R.string.lost
            Phase.FAILED -> R.string.failed
            Phase.DONE -> R.string.done
        }
        status.text = listOfNotNull(getString(title), s.id.take(8), s.detail,
            s.bytes?.let { getString(R.string.bytes, it) }).filter { it.isNotBlank() }.joinToString("\n")
        for (id in listOf(R.id.inventory, R.id.hash, R.id.submit)) findViewById<Button>(id).isEnabled = !s.busy
        findViewById<Button>(R.id.cancel).isEnabled = s.phase == Phase.READING
    }
}
