package ru.forum.adbfastboottool

import android.app.Application
import android.os.Build
import android.os.Looper
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [26,34])
class P1IndependentUiDestructionTest {
    @Test fun actualMainActivityDestructionDoesNotStopServiceOwnedRomScriptButStopDoes() {
        RobolectricStorageFixture.installPrimaryExternalDirectory()
        val app: Application = RuntimeEnvironment.getApplication()
        if (Build.VERSION.SDK_INT < 33) shadowOf(app).grantPermissions(
            "${app.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
        OnboardingGate.complete()
        val screen = Robolectric.buildActivity(MainActivity::class.java).setup()
        val vm = DeviceSessionStore.get(app)
        val running = CountDownLatch(1)
        val stops = AtomicInteger()
        val task = ServiceOwnedOperation("qa", "ROM script", "read-only fake", false,
            { stops.incrementAndGet() }, { _, _ -> }) { running.countDown(); awaitCancellation() }
        ReflectionHelpers.setField(vm, "activeServiceOperation", task)
        ReflectionHelpers.setField(vm, "localScriptServiceOwned", true)
        try {
            assertTrue(task.acknowledgeForeground()); assertTrue(running.await(5, TimeUnit.SECONDS))
            screen.pause().stop().destroy()
            assertFalse(task.job.isCancelled)
            assertFalse(task.finished.isCompleted)
            assertEquals(0, stops.get())
            vm.cancelActiveOperation()
            runBlocking { withTimeout(5000) { task.finished.await() } }
            assertEquals(1, stops.get())
        } finally {
            task.cancel("fixture cleanup")
            ReflectionHelpers.setField(vm, "activeServiceOperation", null)
            ReflectionHelpers.setField(vm, "localScriptServiceOwned", false)
            DeviceSessionStore.viewModelStore.clear()
            shadowOf(Looper.getMainLooper()).idle()
        }
    }
}
