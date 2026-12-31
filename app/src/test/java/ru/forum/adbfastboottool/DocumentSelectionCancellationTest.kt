package ru.forum.adbfastboottool

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.Looper
import android.os.OperationCanceledException
import android.provider.OpenableColumns
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DocumentSelectionCancellationTest {
    class Provider : ContentProvider() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        override fun onCreate() = true
        override fun getType(uri: Uri): String = "application/octet-stream"
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun update(uri: Uri, values: ContentValues?, s: String?, a: Array<out String>?) = 0
        override fun delete(uri: Uri, s: String?, a: Array<out String>?) = 0
        override fun query(uri: Uri, columns: Array<out String>?, s: String?, a: Array<out String>?, sort: String?) =
            metadata(uri, columns)
        override fun query(uri: Uri, columns: Array<out String>?, s: String?, a: Array<out String>?, sort: String?,
                           signal: CancellationSignal?) = metadata(uri, columns)
        private fun metadata(uri: Uri, columns: Array<out String>?): Cursor {
            if (uri.lastPathSegment == "optional.img") throw OperationCanceledException("Provider internal refusal")
            entered.countDown()
            check(release.await(5, TimeUnit.SECONDS)) { "Test did not release provider" }
            // Deliberately ignore provider cancellation, as a third-party provider can.
            // DocumentSelectionReader must check its own signal even on normal return.
            val names = columns?.toList() ?: listOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
            return MatrixCursor(names.toTypedArray()).also { c ->
                c.addRow(names.map { if (it == OpenableColumns.DISPLAY_NAME) "stale.img" else 4096L })
            }
        }
    }

    private fun awaitMain(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (predicate()) return
            Thread.sleep(5)
        } while (System.nanoTime() < deadline)
        fail("Simulated lifecycle or provider did not settle")
    }

    private fun withReader(block: (DocumentSelectionReader, Provider, CoroutineScope, List<Throwable>, Uri) -> Unit) {
        val app = RuntimeEnvironment.getApplication()
        val fixtureAuthority = "document.selection.cancel.fixture"
        val provider = Provider().also { it.attachInfo(app, ProviderInfo().apply { authority = fixtureAuthority }) }
        ShadowContentResolver.registerProviderInternal(fixtureAuthority, provider)
        val exceptions = CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate +
            CoroutineExceptionHandler { _, error -> exceptions.add(error) })
        val reader = DocumentSelectionReader(scope, app.contentResolver)
        try {
            block(reader, provider, scope, exceptions, Uri.parse("content://$fixtureAuthority"))
        } finally {
            reader.close()
            scope.cancel()
            provider.release.countDown()
            awaitMain { scope.coroutineContext[Job]!!.isCompleted }
        }
    }

    @Test fun cancellingLifecycleWhileProviderIsBlockedDoesNotReportAnUncaughtException() =
        withReader { reader, provider, scope, exceptions, base ->
            val published = CopyOnWriteArrayList<DocumentInfo>()
            reader.read("quick", Uri.withAppendedPath(base, "stalled.img")) { info, _ -> published.add(info) }
            awaitMain { provider.entered.count == 0L }
            val pending = ReflectionHelpers.getField<Map<String, Any>>(reader, "pending")
            val request = requireNotNull(pending["quick"])
            val signal = ReflectionHelpers.getField<CancellationSignal>(request, "signal")
            val job = ReflectionHelpers.getField<Job>(request, "job")
            scope.cancel() // Activity lifecycle ending, before blocked metadata returns.
            reader.close()
            awaitMain { signal.isCanceled }
            provider.release.countDown()
            awaitMain { job.isCompleted }
            assertTrue(job.isCancelled)
            assertFalse(reader.loading("quick"))
            assertTrue(published.isEmpty())
            assertTrue("Uncaught exception during normal provider cancellation: $exceptions", exceptions.isEmpty())
        }

    @Test fun clearCancelsEvenFirstSideloadChoiceWhileTheProviderIsBlocked() =
        withReader { _, provider, _, _, base ->
            RobolectricStorageFixture.installPrimaryExternalDirectory()
            OnboardingGate.complete()
            val screen = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                val activity = screen.get()
                val choice = MainActivity::class.java.getDeclaredMethod("readSideloadChoice", Uri::class.java)
                    .apply { isAccessible = true }
                choice.invoke(activity, Uri.withAppendedPath(base, "slow.zip"))
                awaitMain { provider.entered.count == 0L }
                val reader = ReflectionHelpers.getField<Lazy<DocumentSelectionReader>>(activity, "documentLoads\$delegate").value
                val requests = ReflectionHelpers.getField<Map<String, Any>>(reader, "pending")
                val job = ReflectionHelpers.getField<Job>(requireNotNull(requests["sideload"]), "job")
                val clear = activity.findViewById<android.view.View>(R.id.btnClearSideloadSelection)
                val start = activity.findViewById<android.view.View>(R.id.btnStartAdbSideload)
                assertEquals(android.view.View.VISIBLE, clear.visibility)
                assertFalse(start.isEnabled)
                assertTrue(clear.performClick())
                assertEquals(android.view.View.GONE, clear.visibility)
                provider.release.countDown()
                awaitMain { job.isCompleted }
                assertTrue(job.isCancelled)
                // The old provider must not re-select or send a ZIP after Clear.
                assertFalse(start.isEnabled)
                assertNull(ReflectionHelpers.getField<FirmwareSource?>(activity, "selectedSideloadSource"))
            } finally { provider.release.countDown(); screen.pause().stop().destroy() }
        }

    @Test fun outstandingSideloadChooserIsDrainedAfterClearAndCancelPreservesPriorChoice() =
        withReader { _, provider, _, _, base ->
            RobolectricStorageFixture.installPrimaryExternalDirectory()
            OnboardingGate.complete()
            val screen = org.robolectric.Robolectric.buildActivity(MainActivity::class.java).setup()
            try {
                val activity = screen.get()
                val picker = activity.findViewById<android.view.View>(R.id.btnAdbSideload)
                val clear = activity.findViewById<android.view.View>(R.id.btnClearSideloadSelection)
                val shadow = shadowOf(activity)
                assertTrue(picker.performClick())
                val first = requireNotNull(shadow.nextStartedActivityForResult)
                assertEquals(Intent.ACTION_OPEN_DOCUMENT, first.intent.action)
                assertFalse(picker.isEnabled)
                assertEquals(android.view.View.VISIBLE, clear.visibility)
                assertTrue(clear.performClick())
                // A late first result must never fill a second selection. Programmatic
                // double-clicks also cannot launch another chooser during this interval.
                picker.performClick()
                assertNull(shadow.nextStartedActivityForResult)
                assertTrue(activity.activityResultRegistry.dispatchResult(first.requestCode, android.app.Activity.RESULT_OK,
                    Intent().setData(Uri.withAppendedPath(base, "late.zip"))))
                shadowOf(Looper.getMainLooper()).idle()
                assertEquals(1L, provider.entered.count)
                assertEquals(android.view.View.GONE, clear.visibility)
                assertTrue(picker.isEnabled)
                val selected = FirmwareSource.SafDocument(Uri.withAppendedPath(base, "previous.zip"), "previous.zip", 10L,
                    SideloadPackage.Choice("previous", SideloadPackage.Review(10L, "fixture")))
                ReflectionHelpers.setField(activity, "selectedSideloadSource", selected)
                assertTrue(picker.performClick())
                val next = requireNotNull(shadow.nextStartedActivityForResult)
                assertTrue(activity.activityResultRegistry.dispatchResult(next.requestCode,
                    android.app.Activity.RESULT_CANCELED, null))
                shadowOf(Looper.getMainLooper()).idle()
                assertSame(selected, ReflectionHelpers.getField<FirmwareSource?>(activity, "selectedSideloadSource"))
                assertEquals(1L, provider.entered.count)
            } finally { provider.release.countDown(); screen.pause().stop().destroy() }
        }

    @Test fun replacementReaderRestartsOnlyThePendingUriAfterHostDestruction() =
        withReader { old, provider, _, exceptions, base ->
            val uri = Uri.withAppendedPath(base, "stalled.img")
            val published = CopyOnWriteArrayList<String>()
            old.read("quick", uri) { _, _ -> published.add("stale") }
            awaitMain { provider.entered.count == 0L }
            val saved = old.snapshotPending()
            assertEquals(mapOf("quick" to uri), saved)
            old.close()
            assertTrue(old.snapshotPending().isEmpty())
            provider.release.countDown()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            try {
                val restored = DocumentSelectionReader(scope, RuntimeEnvironment.getApplication().contentResolver)
                saved.forEach { (key, requested) -> restored.read(key, requested) { _, _ -> published.add(key) } }
                awaitMain { published.isNotEmpty() }
                assertEquals(listOf("quick"), published)
                assertTrue(restored.snapshotPending().isEmpty())
                assertTrue(exceptions.isEmpty())
            } finally { scope.cancel() }
        }

    @Test fun providerMetadataRefusalWithoutRequestCancellationStillUsesUriFallback() =
        withReader { reader, _, scope, exceptions, base ->
            val published = CopyOnWriteArrayList<DocumentInfo>()
            reader.read("quick", Uri.withAppendedPath(base, "optional.img")) { info, _ -> published.add(info) }
            awaitMain { published.isNotEmpty() }
            assertEquals(listOf(DocumentInfo("optional.img", null)), published)
            assertFalse(reader.loading("quick"))
            assertTrue(scope.coroutineContext[Job]!!.isActive)
            assertTrue(exceptions.isEmpty())
        }
}
