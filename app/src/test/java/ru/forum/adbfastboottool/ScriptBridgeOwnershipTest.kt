package ru.forum.adbfastboottool

import java.io.File
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.*
import org.junit.Test

/** Only /bin/sh, loopback and a fake getvar handler. No device or platform Fastboot tool. */
class ScriptBridgeOwnershipTest {
    @Test fun cancelDoesNotReleaseServiceOrTransportWhileCallbackIgnoresInterrupt() = blockedHandler(cancel = true)

    @Test fun normalShellExitCannotConfirmAnAbandonedRequest() = blockedHandler(cancel = false)

    private fun blockedHandler(cancel: Boolean) = runBlocking {
        val home = Files.createTempDirectory("script-bridge-owner").toFile()
        val shell = LocalShell({ Long.MAX_VALUE }, home, File("/bin/sh"))
        val address = CompletableDeferred<String>()
        val entered = CountDownLatch(1)
        val stopRequested = CountDownLatch(1)
        val release = CountDownLatch(1)
        val exited = AtomicBoolean()
        val secondCommand = AtomicBoolean()
        val closedBeforeExit = AtomicBoolean()
        val shellFailure = AtomicReference<String?>()
        val registry = ServiceOperationRegistry()
        val replacement = ServiceOwnedOperation("two", "next", "test", true, {}, { _, _ -> }) {}
        lateinit var operation: ServiceOwnedOperation
        operation = ServiceOwnedOperation("one", "script", "test", true, {}, { task, _ ->
            // The same lifetime boundary that VM shutdown waits for before closing USB.
            closedBeforeExit.set(!exited.get())
            registry.remove(task.id)
        }) {
            val result = try {
                shell.execute(
                    "printf '%s %s\\n' \"\$NEKOFLASH_FASTBOOT_PORT\" \"\$NEKOFLASH_FASTBOOT_TOKEN\"; " +
                        "while [ ! -f release-shell ]; do /bin/sleep 0.02; done",
                    workspace = { home },
                    fastbootCommand = ScriptFastbootCommands(stopRequested::countDown) { args, _, lifetime ->
                        check(args == listOf("getvar", "product"))
                        entered.countDown()
                        try {
                            // A blocking Java USB-style call can ignore Thread.interrupt.
                            while (true) {
                                try {
                                    check(release.await(10, TimeUnit.SECONDS))
                                    break
                                } catch (_: InterruptedException) { /* Still using transport. */ }
                            }
                            lifetime.ensureActive()
                            secondCommand.set(true)
                            FastbootShellBridge.Result(0)
                        } finally { exited.set(true) }
                    },
                    onShellOutput = { address.complete(it) },
                    confirmOverwrite = { false },
                )
            } catch (e: IllegalStateException) {
                shellFailure.set(e.message)
                null
            }
            if (result?.exitCode == 0) operation.confirmSuccess("script complete")
        }
        try {
            assertTrue(registry.register(operation))
            assertTrue(operation.acknowledgeForeground())
            val (port, token) = withTimeout(5_000) { address.await() }.split(' ')
            Socket("127.0.0.1", port.toInt()).use { client ->
                client.soTimeout = 2_000
                client.getOutputStream().write("$token\n.\ngetvar\nproduct\n".toByteArray())
                client.shutdownOutput()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                if (cancel) operation.cancel("disconnect")
                File(home, "release-shell").createNewFile()
                assertTrue(stopRequested.await(2, TimeUnit.SECONDS))
                assertEquals(-1, client.getInputStream().read())
                assertFalse(operation.job.isCompleted)
                assertNull(withTimeoutOrNull(100) { operation.finished.await(); true })
                assertFalse(registry.register(replacement))
                assertNull(operation.confirmedSuccessMessage)
                release.countDown()
                withTimeout(5_000) { operation.finished.await() }
                assertTrue(exited.get())
                assertFalse(secondCommand.get())
                assertFalse(closedBeforeExit.get())
                assertNull(operation.confirmedSuccessMessage)
                if (!cancel) assertEquals("Shell exited with an unfinished Fastboot request", shellFailure.get())
                assertTrue(registry.register(replacement))
            }
        } finally {
            release.countDown()
            File(home, "release-shell").createNewFile()
            operation.cancel("test cleanup")
            withTimeout(5_000) { operation.finished.await() }
            replacement.cancel("test cleanup")
            home.deleteRecursively()
        }
        Unit
    }

    @Test fun cancellingOwnerWithdrawsPendingConfirmationEvenBeforeShellTeardown() = runBlocking {
        val parent = Job()
        val entered = CountDownLatch(1)
        val withdrawn = CountDownLatch(1)
        val bridge = FastbootShellBridge(parent) { _, _, lifetime ->
            runBlocking(lifetime) {
                entered.countDown()
                try { awaitCancellation() } finally { withdrawn.countDown() }
            }
        }
        try {
            Socket("127.0.0.1", bridge.port).use { client ->
                client.getOutputStream().write("${bridge.authToken}\n.\ngetvar\nproduct\n".toByteArray())
                client.shutdownOutput()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                parent.cancel()
                assertTrue(withdrawn.await(2, TimeUnit.SECONDS))
            }
        } finally {
            parent.cancel()
            bridge.closeAndAwait()
        }
    }
}
