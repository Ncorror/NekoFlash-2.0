package ru.forum.adbfastboottool.candidate

import android.net.Uri
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.forum.adbfastboottool.SafLocalHashSource

@RunWith(AndroidJUnit4::class)
class CandidateTest {
    @Test fun standaloneReadRecreationAndLocalDescriptor() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext.applicationContext as CandidateApp
        assertEquals("ru.forum.adbfastboottool.dev.candidate", app.packageName)
        fun awaitIdle() {
            repeat(400) {
                if (!app.host.state.busy) {
                    instrumentation.waitForIdleSync()
                    return
                }
                Thread.sleep(25)
            }
            fail("Read did not drain")
        }
        ActivityScenario.launch(CandidateActivity::class.java).use { screen ->
            awaitIdle()
            screen.onActivity {
                it.findViewById<EditText>(R.id.command).setText(":inventory refresh")
                it.findViewById<Button>(R.id.submit).performClick()
            }
            val id = app.host.state.id
            screen.recreate()
            awaitIdle()
            assertEquals(Phase.DONE, app.host.state.phase)
            assertEquals(id, app.host.state.id)
            screen.onActivity {
                assertTrue(it.findViewById<TextView>(R.id.status).text.contains("boot_b"))
            }
            // Read a descriptor from this APK. No user grants, picker automation or external files.
            val uri = Uri.parse("android.resource://${app.packageName}/${R.raw.vector}")
            val source = SafLocalHashSource(app.contentResolver, uri)
            assertTrue(app.host.digest(source::open, source::cancel) is Admission.Accepted)
            awaitIdle()
            assertEquals(Phase.DONE, app.host.state.phase)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", app.host.state.detail)
        }
    }
}
