package ru.forum.adbfastboottool

import java.io.FileOutputStream
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticOwnershipTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun identicalWallClockNeverSharesCompactTraceOrSummary() {
        val stores = (1..2).map { DiagnosticLogStore(temp.root, "2026-12-29-00-00-00") }
        val summaries = stores.mapIndexed { i, store ->
            store.appendCompact("# session $i\n")
            store.appendTrace("trace $i")
            store.writeSessionSummary("summary $i")
        }
        assertNotEquals(summaries[0], summaries[1])
        for (i in stores.indices) {
            assertEquals("# session $i\n", stores[i].compactFiles().single().readText())
            assertEquals("trace $i", stores[i].traceFiles().single().readText())
            assertEquals("summary $i", summaries[i].readText())
        }
    }

    @Test fun multipleStorageFaultsPreservePrimaryErrorAndSuppressedCauses() {
        var index = 0
        val streams = mutableListOf<FileOutputStream>()
        val record = AdbShellOutputRecord(temp.root, "shell", "fixture",
            sync = { throw IOException("sync ${++index}") },
            open = { file -> object : FileOutputStream(file, true) {
                override fun close() { super.close(); throw IOException("close ${++index}") }
            }.also(streams::add) })
        val error = assertThrows(IOException::class.java) { record.finish(0, true, false) }
        assertEquals("sync 1", error.message)
        assertEquals(listOf("sync 2", "close 3", "close 4"), error.suppressed.map { it.message })
        assertTrue(streams.none { it.fd.valid() })
        record.close()
    }

    @Test fun everySyncAndCloseFailureStillClosesBothDescriptorsAndRecordsPartial() {
        for (failAt in 0..3) {
            val streams = mutableListOf<FileOutputStream>()
            var step = 0
            val record = AdbShellOutputRecord(temp.root, "shell", "test",
                sync = { if (step++ == failAt) throw IOException("fault $failAt") },
                open = { file ->
                    object : FileOutputStream(file, true) {
                        override fun close() {
                            super.close()
                            if (step++ == failAt) throw IOException("fault $failAt")
                        }
                    }.also(streams::add)
                })
            record.writeStdout(byteArrayOf(42))
            try { record.finish(0, true, false); fail("must not report success") }
            catch (e: IOException) { assertEquals("fault $failAt", e.message) }
            assertTrue(streams.none { it.fd.valid() })
            assertTrue(record.metadataFile.readText().endsWith("status=FAILED_OR_INTERRUPTED\n"))
            record.close()
        }
    }
}
