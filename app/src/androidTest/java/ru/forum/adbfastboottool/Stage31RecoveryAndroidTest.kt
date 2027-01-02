package ru.forum.adbfastboottool

import android.app.Application
import android.net.Uri
import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.io.FilterInputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.forum.adbfastboottool.engine.operation.*

/**
 * Normal suite exercises a real unknown-length SAF pipe and an independently known digest.
 * Optional CI-only modes are paired by tests/stage31_process_death.sh: an external host observes
 * the live target PID and force-stops it at the barrier. No test-mode hooks in the production APK.
 * All evidence files are private synthetic fixtures; controlled writes never obtain a transport.
 */
@RunWith(AndroidJUnit4::class)
class Stage31RecoveryAndroidTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private val provider get() = Uri.parse("content://${instrumentation.context.packageName}.images/onebyte")

    @Test fun safPipeAndCrashRecovery() {
        val args = InstrumentationRegistry.getArguments()
        val phase = args.getString("stage31Phase")
        if (phase == null) {
            val root = Files.createTempDirectory(context.cacheDir.toPath(), "qa-stage31").toFile()
            try {
                seed(root, "regular")
                verify(root, "regular")
            } finally { root.deleteRecursively() }
            return
        }
        check(context.packageName == "ru.forum.adbfastboottool.dev.engine") { "Preview only" }
        val run = requireNotNull(args.getString("stage31Run")).also { require(it.matches(Regex("[0-9a-f]{32}"))) }
        val point = requireNotNull(args.getString("stage31Case")).also { require(it == "stream" || it == "receipt") }
        val root = File(context.filesDir, "qa-stage31-$run-$point")
        when (phase) {
            "seed" -> {
                check(root.mkdir()) { "Stale or inaccessible test namespace" }
                seedApp(root, point)
                seed(root, point)
                error("Seed phase returned instead of being killed")
            }
            "verify" -> {
                val killedPid = File(root, "ready").readText().toInt()
                assertNotEquals("Not a new Android process", killedPid, Process.myPid())
                verifyApp(root, point)
                verify(root, point)
                check(root.deleteRecursively()) { "Fixture cleanup failed" }
            }
            else -> error("Unknown instrumentation phase")
        }
    }

    /** The real VM and process owner use the real Android ContentResolver and production
     * journal path, but rooted in this run's private fixture. Do not clear the app or replace
     * the journal that belongs to the ordinary instrumentation suite. */
    private fun appVm(root: File): DeviceViewModel {
        val privateFiles = File(root, "preview-files").also { check(it.isDirectory || it.mkdir()) }
        val real = context.applicationContext
        val fixture = object : Application() {
            init { attachBaseContext(real) }
            override fun getFilesDir(): File = privateFiles
        }
        lateinit var vm: DeviceViewModel
        instrumentation.runOnMainSync { vm = DeviceSessionStore.get(fixture) }
        return vm
    }

    private fun seedApp(root: File, point: String) {
        val vm = appVm(root)
        val resolver = context.contentResolver
        val completed = fun(): LocalHashController.State.Finished {
            await { vm.localFileHashState.value is LocalHashController.State.Finished }
            val result = vm.localFileHashState.value as LocalHashController.State.Finished
            assertEquals(LocalFileHashResult.Comparison.MATCH, result.result?.comparison)
            return result
        }
        resolver.call(provider, "reset", null, null)
        resolver.call(provider, "release", null, null)
        instrumentation.runOnMainSync { assertTrue(vm.startLocalFileHash(provider, NUL_DIGEST)) }
        File(root, "previous-id").writeText(completed().id)
        resolver.call(provider, "reset", null, null)
        if (point == "receipt") resolver.call(provider, "release", null, null)
        val uri = if (point == "stream") provider.buildUpon().path("hash-held").build() else provider
        instrumentation.runOnMainSync { assertTrue(vm.startLocalFileHash(uri, NUL_DIGEST)) }
        val id = if (point == "receipt") completed().id else {
            await { (vm.localFileHashState.value as? LocalHashController.State.Running)?.progress?.bytes == 1L }
            (vm.localFileHashState.value as LocalHashController.State.Running).id
        }
        File(root, "current-id").writeText(id)
    }

    private fun verifyApp(root: File, point: String) {
        // Cold VM: actual recovery surfaces persisted receipts, but no source or job resurrects.
        val vm = appVm(root)
        val previous = File(root, "previous-id").readText()
        val current = File(root, "current-id").readText()
        assertNotEquals(previous, current)
        repeat(2) {
            assertEquals(LocalHashController.State.Idle, vm.localFileHashState.value)
            val history = requireNotNull(runBlocking { vm.readOperationHistory() })
            assertEquals(OperationJournalStatus.CLEAN, history.status)
            val older = history.history.single { it.key.operationId == previous }
            assertEquals(OperationResult.VERIFIED, older.outcome)
            assertEquals(NUL_DIGEST, older.hashReceipt?.sha256)
            val latest = requireNotNull(history.snapshot)
            assertEquals(current, latest.key.operationId)
            if (point == "stream") {
                assertEquals(OperationResult.UNKNOWN, latest.outcome)
                assertNull(latest.hashReceipt)
            } else {
                assertEquals(OperationResult.VERIFIED, latest.outcome)
                assertEquals(1L, latest.hashReceipt?.bytes)
                assertEquals(NUL_DIGEST, latest.hashReceipt?.sha256)
            }
        }
    }

    private fun await(ready: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000L
        while (!ready()) {
            check(System.nanoTime() < deadline) { "Production hash controller did not reach phase" }
            Thread.sleep(20)
        }
    }

    private fun seed(root: File, point: String) {
        val journal = RetainedOperationEventJournal(File(root, "hash.events"))
        val ledger = OperationLedger(journal)
        val prior = AttemptKey("prior", "prior-read", "usb-old", 1)
        check(ledger.begin(prior) && ledger.record(prior, 0, OperationFact.ITEM_STARTED))
        check(ledger.record(prior, 0, OperationFact.READ_COMPLETE))

        if (point == "stream") {
            val simulated = OperationLedger(RetainedOperationEventJournal(File(root, "controlled.events")))
            val k = AttemptKey("sim-queue", "sim-first", "virtual-old", 11)
            check(simulated.begin(k, OperationKind.CONTROLLED_WRITE, 2))
            for (fact in listOf(OperationFact.ITEM_STARTED, OperationFact.DISPATCH_INTENT,
                OperationFact.COMMAND_SENT, OperationFact.ACKNOWLEDGED, OperationFact.VERIFIED)) {
                check(simulated.record(k, 0, fact))
            }
            check(simulated.record(k, 1, OperationFact.DISPATCH_INTENT))
            for (fault in listOf("torn", "changed", "lost")) {
                val path = File(root, "$fault.events")
                val original = OperationLedger(RetainedOperationEventJournal(path))
                check(original.begin(prior) && original.record(prior, 0, OperationFact.ITEM_STARTED))
                check(original.record(prior, 0, OperationFact.READ_COMPLETE))
                // Only synthetic fixture files, never the default app journal or a user document.
                when (fault) {
                    "lost" -> check(path.delete())
                    "torn" -> RandomAccessFile(path, "rw").use { f ->
                        f.seek(f.length()); f.write(byteArrayOf(0, 0, 1)); f.fd.sync()
                    }
                    "changed" -> RandomAccessFile(path, "rw").use { f ->
                        val at = f.length() - 1
                        f.seek(at); val last = f.readUnsignedByte()
                        f.seek(at); f.writeByte(last xor 1); f.fd.sync()
                    }
                }
            }
        }

        // Test provider generates a nonseekable pipe giving a single NUL; OpenableColumns.SIZE
        // is unknown. Release its own latch before the read; the crash gate below belongs to us.
        val resolver = context.contentResolver
        if (point != "stream") {
            resolver.call(provider, "reset", null, null)
            resolver.call(provider, "release", null, null)
        } // stream: the VM's separate hash-held pipe is still blocked at its real read.
        val source = SafLocalHashSource(resolver, provider)
        val actual = LocalFileHashOperation(ledger).run("local-hash", "session-old", NUL_DIGEST, {
            val opened = source.open()
            assertNull("Nonseekable stream must not be presented as a fixed-size file", opened.declaredBytes)
            if (point != "stream") opened else {
                OpenLocalHashFile(object : FilterInputStream(opened.stream) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val count = super.read(b, off, len)
                        if (count > 0) holdForHost(root) // real SafLocalHashSource fed actual bytes
                        return count
                    }
                    override fun close() = opened.close()
                }, opened.declaredBytes)
            }
        }, {})
        assertEquals(1L, actual.bytes)
        assertEquals(NUL_DIGEST, actual.sha256)
        assertEquals(LocalFileHashResult.Comparison.MATCH, actual.comparison)
        if (point == "receipt") holdForHost(root) // durable receipt; no UI/checkpoint publication
    }

    private fun holdForHost(root: File): Nothing {
        val temp = File(root, "ready.tmp").apply { writeText(Process.myPid().toString()) }
        Files.move(temp.toPath(), File(root, "ready").toPath(), StandardCopyOption.ATOMIC_MOVE)
        CountDownLatch(1).await(150, TimeUnit.SECONDS)
        error("External force-stop did not occur")
    }

    private fun verify(root: File, point: String) {
        val path = File(root, "hash.events")
        val bytes = path.readBytes()
        // Two independent observers open after death; recovery remains observational.
        repeat(2) {
            val s = OperationLedger.recover(RetainedOperationEventJournal(path))
            assertEquals(OperationJournalStatus.CLEAN, s.status)
            val snapshot = requireNotNull(s.snapshot)
            assertEquals("local-hash", snapshot.key.operationId)
            assertEquals(OperationKind.FILE_HASH, snapshot.kind)
            assertEquals("session-old", snapshot.key.sessionId)
            assertEquals(OperationResult.READ_COMPLETE, s.history.single { it.key.operationId == "prior" }.outcome)
            if (point == "stream") {
                assertEquals(OperationResult.UNKNOWN, snapshot.outcome)
                assertNull(snapshot.hashReceipt)
            } else {
                assertEquals(OperationResult.VERIFIED, snapshot.outcome)
                val receipt = requireNotNull(snapshot.hashReceipt)
                assertEquals(NUL_DIGEST, receipt.sha256)
                assertEquals(1L, receipt.bytes)
            }
        }
        assertArrayEquals("Recovery must not append or replay", bytes, path.readBytes())
        if (point == "stream") {
            val simulated = File(root, "controlled.events")
            val store = RetainedOperationEventJournal(simulated)
            val before = simulated.readBytes()
            val state = requireNotNull(OperationLedger.recover(store).snapshot)
            assertEquals(OperationResult.VERIFIED, state.items[0].outcome)
            assertEquals(OperationResult.UNKNOWN, state.items[1].outcome)
            assertEquals(OperationResult.UNKNOWN, state.outcome)
            val newKey = AttemptKey(state.key.operationId, "different-attempt", "new-session", 12L)
            assertFalse("A new session is not permission to repeat a dispatch", OperationLedger(store)
                .begin(newKey, OperationKind.CONTROLLED_WRITE, 2))
            assertArrayEquals(before, simulated.readBytes())
            for (fault in listOf("torn", "changed", "lost")) {
                val path = File(root, "$fault.events")
                val original = if (path.exists()) path.readBytes() else null
                val adapter = RetainedOperationEventJournal(path)
                val recovery = OperationLedger.recover(adapter)
                assertEquals(if (fault == "lost") OperationJournalStatus.UNAVAILABLE else OperationJournalStatus.CORRUPT,
                    recovery.status)
                assertNull("Damaged history must never turn a prefix into a current success", recovery.snapshot)
                assertThrows(OperationJournalException::class.java) {
                    OperationLedger(adapter).beginRead(AttemptKey("new", "new", "replacement", 2L))
                }
                if (original == null) assertFalse(path.exists()) else assertArrayEquals(original, path.readBytes())
            }
        }
    }

    companion object {
        private const val NUL_DIGEST = "6e340b9cffb37a989ca544e6bb780a2c78901d3fb33738768511a30617afa01d"
    }
}
