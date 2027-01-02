package ru.forum.adbfastboottool

import android.net.Uri
import android.view.View
import android.widget.TextView
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import ru.forum.adbfastboottool.engine.operation.OperationResult
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Installed app path, including VM admission, a real non-seekable SAF descriptor, live
 * primary screen binding, recreation while blocked, exact receipt and no source re-open.
 */
@RunWith(AndroidJUnit4::class)
class LocalHashLifecycleAndroidTest {
    @Test fun activeDocumentSurvivesRecreationWithoutDuplicateOpenAndShowsExactReceipt() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val resolver = instrumentation.targetContext.contentResolver
        val uri = Uri.parse("content://${instrumentation.context.packageName}.images/hash-held")
        val digest = "6e340b9cffb37a989ca544e6bb780a2c78901d3fb33738768511a30617afa01d"
        instrumentation.runOnMainSync { OnboardingGate.complete() }
        resolver.call(uri, "reset", null, null)
        var owner: DeviceViewModel? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { screen ->
                screen.onActivity { activity ->
                    activity.findViewById<View>(R.id.tabFastboot).performClick()
                    activity.findViewById<View>(R.id.btnFastbootSectionTools).performClick()
                    val vm = DeviceSessionStore.get(activity.application).also { owner = it }
                    assertTrue(vm.startLocalFileHash(uri, digest))
                    assertFalse("Second tap must not admit another read", vm.startLocalFileHash(uri, null))
                }
                val vm = requireNotNull(owner)
                waitFor {
                    val running = vm.localFileHashState.value as? LocalHashController.State.Running
                    running?.progress?.bytes == 1L
                }
                val id = (vm.localFileHashState.value as LocalHashController.State.Running).id
                screen.recreate()
                screen.onActivity { activity ->
                    activity.findViewById<View>(R.id.tabFastboot).performClick()
                    activity.findViewById<View>(R.id.btnFastbootSectionTools).performClick()
                    val restored = DeviceSessionStore.get(activity.application)
                    assertSame(vm, restored)
                    assertEquals(id, (restored.localFileHashState.value as LocalHashController.State.Running).id)
                    assertFalse(restored.startLocalFileHash(uri, digest))
                }
                resolver.call(uri, "release", null, null)
                waitFor {
                    var visible = false
                    screen.onActivity { activity ->
                        val result = activity.findViewById<TextView>(R.id.tvLocalFileHashResult)
                        visible = result.isShown && result.text.toString().contains(digest, ignoreCase = true)
                    }
                    visible
                }
                val done = vm.localFileHashState.value as LocalHashController.State.Finished
                assertEquals(id, done.id)
                val result = requireNotNull(done.result)
                assertEquals(LocalFileHashResult.Comparison.MATCH, result.comparison)
                assertEquals(1L, result.bytes)
                assertEquals(digest, result.sha256)
                assertNull(done.failure)
                assertEquals(1, resolver.call(uri, "stats", null, null)!!.getInt("opens"))

                // Explicit second attempt (not a replay): cancel while blocked on a real pipe.
                // Some providers ignore descriptor close; release the fixture only after Stop.
                resolver.call(uri, "reset", null, null)
                screen.onActivity { assertTrue(vm.startLocalFileHash(uri, digest)) }
                waitFor { (vm.localFileHashState.value as? LocalHashController.State.Running)?.progress?.bytes == 1L }
                waitFor {
                    var offered = false
                    screen.onActivity { activity ->
                        val cancel = activity.findViewById<View>(R.id.btnCancelLocalFileHash)
                        offered = cancel.isShown && cancel.isEnabled
                    }
                    offered
                }
                screen.onActivity { activity ->
                    assertTrue(activity.findViewById<View>(R.id.btnCancelLocalFileHash).performClick())
                }
                resolver.call(uri, "release", null, null)
                waitFor { vm.localFileHashState.value is LocalHashController.State.Finished }
                val stopped = vm.localFileHashState.value as LocalHashController.State.Finished
                assertNotEquals(id, stopped.id)
                assertEquals(LocalHashController.Failure.CANCELLED, stopped.failure)
                assertNull(stopped.result)
                val history = requireNotNull(runBlocking { vm.readOperationHistory() })
                assertEquals(OperationResult.CANCELLED, history.snapshot?.outcome)
                assertEquals(OperationResult.VERIFIED, history.history.single { it.key.operationId == id }.outcome)
                assertEquals(1, resolver.call(uri, "stats", null, null)!!.getInt("opens"))
            }
        } finally {
            resolver.call(uri, "release", null, null)
            instrumentation.runOnMainSync { owner?.cancelLocalFileHash() }
        }
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!condition()) {
            check(System.nanoTime() < deadline) { "Installed hash UI did not reach expected state" }
            Thread.sleep(25)
        }
    }
}
