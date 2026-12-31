package ru.forum.adbfastboottool

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Stage2QaHostContractsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun failedSyncOnOneShellEvidenceFileDoesNotLeakItsSibling() {
        for (stream in listOf("stdout", "stderr")) {
            val r = AdbShellOutputRecord(tmp.newFolder(), "qa", "test")
            r.writeStdout(byteArrayOf(1)); r.writeStderr(byteArrayOf(2))
            fun streamNamed(name: String): FileOutputStream = r.javaClass.getDeclaredField(name).let {
                it.isAccessible = true; it.get(r) as FileOutputStream
            }
            val a = streamNamed("stdout")
            val b = streamNamed("stderr")
            try {
                streamNamed(stream).close() // cause real FileDescriptor.sync() failure
                val error = runCatching { r.finish(0, true, false) }.exceptionOrNull()
                assertTrue("lost original sync error on " + stream, error is IOException)
                runCatching { r.close() }
                assertFalse("stdout leaked after " + stream, a.fd.valid())
                assertFalse("stderr leaked after " + stream, b.fd.valid())
                assertFalse("unsynced output marked successful", r.metadataFile.readText().lineSequence().any { it == "status=SUCCESS" })
            } finally { a.close(); b.close() }
        }
    }

    @Test fun concurrentColdAdbStoresUseOnePersistedIdentity() {
        val dir = tmp.newFolder()
        val open = CountDownLatch(1)
        val ready = CountDownLatch(4)
        val threads = Executors.newFixedThreadPool(4)
        try {
            val stores = (1..4).map {
                threads.submit<ByteArray> {
                    val store = AdbKeyStore(dir) {}
                    ready.countDown()
                    check(open.await(5, TimeUnit.SECONDS))
                    store.publicKeyPayload()
                }
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS)); open.countDown()
            val actual = stores.map { it.get(20, TimeUnit.SECONDS) }
            val persisted = AdbKeyStore(dir) {}.publicKeyPayload()
            actual.forEach { assertArrayEquals(persisted, it) }
        } finally { open.countDown(); threads.shutdownNow() }
    }

    @Test fun installedBashExpandsRangesButQuotedBracesRemainLiteral() = runBlocking {
        val native = tmp.newFolder()
        val bash = File("/bin/bash")
        org.junit.Assume.assumeTrue("Linux host integration needs Bash", bash.canExecute())
        val sh = File("/bin/sh")
        Files.createSymbolicLink(File(native,"libneko_bash.so").toPath(), bash.toPath())
        val workspace = tmp.newFolder()
        val tools = TerminalTools(native, tmp.newFolder())
        val shell = LocalShell(availableSpace = { it.usableSpace }, initialHome = workspace,
            shellExecutable = sh, tools = tools)
        val lines = mutableListOf<String>()
        val command = "for i in {1..60}; do echo \$i; done; echo '{1..60}'"
        val result = requireNotNull(shell.execute(
            line = command, workspace = { workspace }, onShellOutput = lines::add, confirmOverwrite = { false }))
        assertEquals(0, result.exitCode)
        assertEquals((1..60).map { it.toString() } + "{1..60}", lines)
    }
}
