package ru.forum.adbfastboottool

import android.app.Activity
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.provider.OpenableColumns
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage2QaUiBehaviorTest {
    @get:Rule val tmp = TemporaryFolder()

    class Provider : ContentProvider() {
        val lookup = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val cleanup = CountDownLatch(1)
        val queries = CopyOnWriteArrayList<Pair<String, Boolean>>()
        @Volatile var block = false
        @Volatile var content: File? = null

        override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor {
            require(mode == "r")
            return android.os.ParcelFileDescriptor.open(requireNotNull(content), android.os.ParcelFileDescriptor.MODE_READ_ONLY)
        }

        override fun onCreate() = true
        override fun getType(uri: Uri): String = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?): Int = 0
        override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
        override fun query(uri: Uri, columns: Array<out String>?, s: String?, a: Array<out String>?, sort: String?): Cursor =
            metadata(uri, columns, null)
        override fun query(uri: Uri, columns: Array<out String>?, s: String?, a: Array<out String>?,
                           sort: String?, signal: CancellationSignal?): Cursor = metadata(uri, columns, signal)
        private fun metadata(uri: Uri, columns: Array<out String>?, signal: CancellationSignal?): Cursor {
            queries += uri.toString() to (Looper.myLooper() == Looper.getMainLooper())
            lookup.countDown()
            if (block) {
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
                while (cleanup.count != 0L && System.nanoTime() < end && signal?.isCanceled != true) {
                    Thread.sleep(5)
                }
                if (signal?.isCanceled == true) { stopped.countDown(); signal.throwIfCanceled() }
            }
            val names = columns?.toList() ?: listOf(OpenableColumns.SIZE, OpenableColumns.DISPLAY_NAME)
            return MatrixCursor(names.toTypedArray()).also { c ->
                c.addRow(names.map { if (it == OpenableColumns.DISPLAY_NAME) content?.name ?: "qa.img" else content?.length() ?: 4096L })
            }
        }
    }

    private fun withScreen(run: (MainActivity, Provider, String) -> Unit) {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        OnboardingGate.complete()
        val app: Application = RuntimeEnvironment.getApplication()
        val auth = "qa.neko.stage2.test"
        val provider = Provider().also { it.attachInfo(app, ProviderInfo().apply { authority = auth }) }
        ShadowContentResolver.registerProviderInternal(auth, provider)
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        try { run(screen.get(), provider, auth) } finally {
            provider.cleanup.countDown()
            screen.pause().stop().destroy()
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }

    @Test fun resultOfQuickImagePickerNeverQueriesProviderOnMain() = withScreen { act, provider, auth ->
        assertTrue(act.findViewById<android.view.View>(R.id.btnQuickSelectImage).performClick())
        val request = requireNotNull(shadowOf(act).nextStartedActivityForResult)
        assertEquals(Intent.ACTION_OPEN_DOCUMENT, request.intent.action)
        assertTrue(request.intent.hasCategory(Intent.CATEGORY_OPENABLE))
        val uri = Uri.parse("content://" + auth + "/quick")
        assertTrue(act.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
            Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("result callback never read metadata", provider.lookup.await(5, TimeUnit.SECONDS))
        assertTrue("main-thread provider query: " + provider.queries,
            provider.queries.none { it.second })
    }

    @Test fun clearQuickCancelsUnsettledSafMetadataAndKeepsExecuteUnavailable() = withScreen { act, provider, auth ->
        val vm = DeviceSessionStore.get(act.application)
        provider.block = true
        act.findViewById<android.view.View>(R.id.btnQuickSelectImage).performClick()
        val request = requireNotNull(shadowOf(act).nextStartedActivityForResult)
        assertTrue(act.activityResultRegistry.dispatchResult(request.requestCode, Activity.RESULT_OK,
            Intent().setData(Uri.parse("content://$auth/stalled-quick"))))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(provider.lookup.await(5, TimeUnit.SECONDS))
        val clear = act.findViewById<android.view.View>(R.id.btnQuickClearImage)
        assertEquals(android.view.View.VISIBLE, clear.visibility)
        assertTrue(clear.performClick())
        assertTrue(provider.stopped.await(2, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(vm.currentQuickFlashSelection())
        assertEquals(android.view.View.GONE, clear.visibility)
        assertFalse(act.findViewById<android.view.View>(R.id.btnQuickExecute).isEnabled)
    }

    @Test fun manualPartitionDialogKeepsEditableInvalidValueAndDoesNotBlockIme() = withScreen { act, _, _ ->
        val hostFields = listOf(R.id.edQuickManualPartition, R.id.edGetvarKey, R.id.edToolPartition, R.id.edToolLogicalPartition)
        hostFields.forEach { id ->
            val editor = act.findViewById<android.widget.EditText>(id)
            assertTrue(editor.onCheckIsTextEditor())
            assertTrue(editor.imeOptions and android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI != 0)
        }
        assertTrue(act.findViewById<android.view.View>(R.id.btnFlashManual).performClick())
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val window = requireNotNull(dialog.window)
        val flags = android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM
        assertEquals(0, window.attributes.flags and flags)
        assertEquals(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
            window.attributes.softInputMode and android.view.WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST)
        val frame = dialog.findViewById<android.view.ViewGroup>(androidx.appcompat.R.id.custom)!!
        val scroll = frame.getChildAt(0) as android.widget.ScrollView
        val editor = scroll.getChildAt(0) as android.widget.EditText
        assertTrue(editor.onCheckIsTextEditor())
        editor.setText("vendor/boot")
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        assertTrue("invalid value must remain editable", dialog.isShowing)
        assertNotNull(editor.error)
        assertEquals("vendor/boot", editor.text.toString())
        dialog.dismiss()
    }

    @Test fun cancellingPreviewCancelsProviderMetadataRequest() = withScreen { act, provider, auth ->
        val panel = ReflectionHelpers.getField<SparsePanel>(act, "sparsePanel")
        provider.block = true
        panel.select(Uri.parse("content://" + auth + "/stalled"))
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("provider was not entered", provider.lookup.await(5, TimeUnit.SECONDS))
        panel.close()
        assertTrue("provider query still pending after preview cancellation", provider.stopped.await(2, TimeUnit.SECONDS))
    }

    @Test fun quotedRemoteLoopIsOneCommandNotAnExecutableNameAndRemoteRedirectStaysRemote() =
        withScreen { act, _, _ ->
            val parse = MainActivity::class.java.getDeclaredMethod("parseAdbCommand", String::class.java).apply { isAccessible = true }
            val program = "for i in 1 2; do echo 'a b' > /dev/null; done"
            val action = requireNotNull(parse.invoke(act, "shell \"" + program + "\""))
            assertEquals("AdbShell", action.javaClass.simpleName)
            assertEquals(program, ReflectionHelpers.getField<String>(action, "command"))
            assertNull(ReflectionHelpers.getField<Any?>(action, "redirect"))
        }

    @Test fun delayedDisconnectCannotDisposeReplacementTransport() = kotlinx.coroutines.runBlocking {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        val vm = DeviceSessionStore.get(app)
        val mutex = ReflectionHelpers.getField<kotlinx.coroutines.sync.Mutex>(vm, "transportTransitionMutex")
        val sequence = ReflectionHelpers.getField<java.util.concurrent.atomic.AtomicLong>(vm, "connectionGeneration")
        val replacement = AdbProtocol(AdbKeyStore(tmp.newFolder()) {}, "127.0.0.1", 1, {}, rawShellLogsDir = tmp.newFolder())
        mutex.lock()
        val requested: kotlinx.coroutines.Job
        try {
            vm.disconnectCurrent() // stale action is queued while the transition lock is taken.
            requested = ReflectionHelpers.getField(vm, "connectionJob")
            sequence.incrementAndGet() // newer connection has already committed.
            ReflectionHelpers.setField(vm, "adbProtocol", replacement)
        } finally { mutex.unlock() }
        try {
            kotlinx.coroutines.withTimeout(5_000) { requested.join() }
            assertSame("stale worker cleared new generation", replacement, vm.adbProtocol)
        } finally {
            ReflectionHelpers.setField(vm, "adbProtocol", null)
            DeviceSessionStore.viewModelStore.clear()
        }
    }

    @Test fun separateProcessesStartingInSameLogDirectoryKeepSeparateSummariesAndPrologues() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        val dir = tmp.newFolder()
        val a = DeviceViewModel(app)
        val b = DeviceViewModel(app)
        a.configureLogDirectory(dir); b.configureLogDirectory(dir)
        a.log("sentinel-first"); b.log("sentinel-second")
        a.flushDiagnostics("FIRST"); b.flushDiagnostics("SECOND")
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val logs = File(dir, "logs")
        fun complete() = logs.listFiles().orEmpty().filter { it.name.startsWith("session-summary-") }
            .count { it.length() > 0 } >= 2 && logs.listFiles().orEmpty().filter { it.name.startsWith("log-") }
            .count { it.readText().contains("sentinel-") } >= 2
        while (!complete() && System.nanoTime() < end) { Thread.sleep(10) }
        val summaries = logs.listFiles().orEmpty().filter { it.name.startsWith("session-summary-") }.map { it.readText() }
        for (vm in listOf(a,b)) assertEquals(1, summaries.count { vm.currentDiagnosticSessionSummary().sessionId in it })
        val compact = logs.listFiles().orEmpty().filter { it.name.startsWith("log-") }.map { it.readText() }
        assertTrue(compact.any { "# NekoFlash" in it && "sentinel-first" in it && "sentinel-second" !in it })
        assertTrue(compact.any { "# NekoFlash" in it && "sentinel-second" in it && "sentinel-first" !in it })
    }
}
