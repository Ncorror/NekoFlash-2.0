package ru.forum.adbfastboottool

import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

/** Runs the production sideload service against a real loopback ADB/TLS fake Recovery. */
class SideloadWireTest : WirelessDaemonFixture() {
    @Test fun preflightRejectsBeforeOpenAndRecoveryReceivesTheDescriptorThatWasChecked() {
        val original = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zip ->
                zip.putNextEntry(ZipEntry("META-INF/com/google/android/update-binary"))
                zip.write("dummy recovery fixture".toByteArray())
                zip.closeEntry()
            }
        }.toByteArray()
        val file = temporary.newFile("update.zip").apply { writeText("not a ZIP file") }
        val source = FirmwareSource.WorkspaceFile(file)
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val opened = input.readPacket()
            assertEquals("sideload-host:${original.size}:65536\u0000", opened.payload)
            val id = opened.arg0
            out.sendPacket("OKAY", 7, id)
            out.sendPacket("WRTE", 7, id, "00000000")
            assertEquals("OKAY", input.readPacket().command)
            assertArrayEquals(original, input.readPacket().rawPayload)
            out.sendPacket("OKAY", 7, id)
            out.sendPacket("WRTE", 7, id, "DONEDONE")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals("CLSE", input.readPacket().command)
        }) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            try {
                assertTrue(p.connect())
                assertThrows(SideloadPackage.Invalid::class.java) {
                    p.sideloadZip(source) { fd, _ -> SideloadPackage.inspect(file.name, null, fd) }
                }
                file.writeBytes(original)
                val result = p.sideloadZip(source) { fd, _ ->
                    SideloadPackage.inspect(file.name, original.size.toLong(), fd)
                    assertTrue(file.renameTo(java.io.File(file.parentFile, "reviewed.zip")))
                    file.writeText("a different object at the same path")
                }
                assertEquals(AdbProtocol.SideloadResult.TransferComplete, result)
            } finally { p.disconnect() }
        }
    }

    @Test fun smallAndLargeMaxdataPreserveFuseBlocksAndPartialTail() {
        for (limit in listOf(4096, 65536)) {
            val file = temporary.newFile()
            val bytes = ByteArray(65536 + 321) { ((it * 31 + it / 257) and 255).toByte() }
            file.writeBytes(bytes)
            withWirelessServer(banner = "sideload::", maxdata = limit, serve = { input, out ->
                val open = input.readPacket()
                val id = open.arg0
                assertEquals("sideload-host:${bytes.size}:65536\u0000", open.payload)
                out.sendPacket("OKAY", 8, id)
                for ((i, block) in listOf(1, 0, 0).withIndex()) {
                    if (i == 0) out.sendPacket("WRTE", 8, id, "%08d".format(java.util.Locale.US, block))
                    assertEquals("OKAY", input.readPacket().command)
                    val blockBytes = bytes.copyOfRange(block * 65536, minOf((block + 1) * 65536, bytes.size))
                    val wire = ByteArrayOutputStream()
                    while (wire.size() < blockBytes.size) {
                        val packet = input.readPacket()
                        assertEquals("WRTE", packet.command)
                        assertEquals(id, packet.arg0)
                        assertEquals(8, packet.arg1)
                        assertTrue(packet.rawPayload.size in 1..limit)
                        wire.write(packet.rawPayload)
                        // ADB directions are independent; pipeline next request before final OKAY.
                        if (wire.size() == blockBytes.size) {
                            out.sendPacket("WRTE", 8, id, if (i == 2) "DONEDONE" else "00000000")
                        }
                        out.sendPacket("OKAY", 8, id)
                    }
                    assertArrayEquals(blockBytes, wire.toByteArray())
                }
                assertEquals("OKAY", input.readPacket().command)
                assertEquals("CLSE", input.readPacket().command)
            }) { host, port ->
                val logs = mutableListOf<String>()
                val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, { synchronized(logs) { logs.add(it) } },
                    rawShellLogsDir = temporary.newFolder())
                try {
                    assertTrue(p.connect())
                    assertEquals(AdbProtocol.SideloadResult.TransferComplete, p.sideloadZip(file))
                } finally { p.disconnect() }
            }
        }
    }

    @Test fun closeHalfwayThroughFragmentedBlockDoesNotCountItOrClaimVerification() {
        val file = temporary.newFile().apply { writeBytes(ByteArray(65536)) }
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val id = input.readPacket().arg0
            out.sendPacket("OKAY", 7, id)
            out.sendPacket("WRTE", 7, id, "00000000")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals(4096, input.readPacket().rawPayload.size)
            out.sendPacket("OKAY", 7, id)
            assertEquals(4096, input.readPacket().rawPayload.size)
            out.sendPacket("CLSE", 7, id)
            assertEquals("CLSE", input.readPacket().command)
        }) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            try {
                assertTrue(p.connect())
                assertTrue(p.sideloadZip(file) is AdbProtocol.SideloadResult.Failed)
            } finally { p.disconnect() }
        }
    }

    @Test fun recoveryCanPauseElevenSecondsAfterServingAllBytesThenRequestBlockAgain() {
        val file = temporary.newFile().apply { writeBytes(ByteArray(321) { it.toByte() }) }
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val id = input.readPacket().arg0
            out.sendPacket("OKAY", 7, id)
            repeat(2) { pass ->
                if (pass == 1) Thread.sleep(11_000) // beyond 1029's fixed 10-second false close
                out.sendPacket("WRTE", 7, id, "00000000")
                assertEquals("OKAY", input.readPacket().command)
                assertArrayEquals(file.readBytes(), input.readPacket().rawPayload)
                out.sendPacket("OKAY", 7, id)
            }
            out.sendPacket("WRTE", 7, id, "DONEDONE")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals("CLSE", input.readPacket().command)
        }) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            try {
                assertTrue(p.connect())
                assertEquals(AdbProtocol.SideloadResult.TransferComplete, p.sideloadZip(file))
            } finally { p.disconnect() }
        }
    }

    @Test fun actualDetachAfterCompleteCoverageIsPendingVerificationNotCancelledOrSuccess() {
        val file = temporary.newFile().apply { writeBytes(ByteArray(31)) }
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val id = input.readPacket().arg0
            out.sendPacket("OKAY", 7, id)
            out.sendPacket("WRTE", 7, id, "00000000")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals(31, input.readPacket().rawPayload.size)
            out.sendPacket("OKAY", 7, id)
            // return and drop TLS/TCP without a CLSE or DONEDONE
        }) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            try {
                assertTrue(p.connect())
                val result = p.sideloadZip(file)
                assertTrue(result.toString(), result is AdbProtocol.SideloadResult.TransferClosedBeforeDoneDone)
                assertEquals(31L, (result as AdbProtocol.SideloadResult.TransferClosedBeforeDoneDone).servedBytes)
            } finally { p.disconnect() }
        }
    }

    @Test fun cancelIdleRecoveryClosesOnlyThatStreamAndIgnoresItsLateDone() {
        val file = temporary.newFile().apply { writeBytes(ByteArray(32)) }
        val opened = CountDownLatch(1)
        withWirelessServer(banner = "sideload::", serve = { input, out ->
            val first = input.readPacket().arg0
            out.sendPacket("OKAY", 7, first)
            // Synchronize after a real block (not merely the OPEN handshake).
            out.sendPacket("WRTE", 7, first, "00000000")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals("WRTE", input.readPacket().command)
            out.sendPacket("OKAY", 7, first)
            opened.countDown()
            assertEquals("CLSE", input.readPacket().command)
            val second = input.readPacket().arg0
            assertNotEquals(first, second)
            out.sendPacket("WRTE", 7, first, "DONEDONE")
            out.sendPacket("OKAY", 11, second)
            out.sendPacket("WRTE", 11, second, "00000000")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals(32, input.readPacket().rawPayload.size)
            out.sendPacket("OKAY", 11, second)
            out.sendPacket("WRTE", 11, second, "DONEDONE")
            assertEquals("OKAY", input.readPacket().command)
            assertEquals("CLSE", input.readPacket().command)
        }) { host, port ->
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, {}, rawShellLogsDir = temporary.newFolder())
            val worker = Executors.newSingleThreadExecutor()
            try {
                assertTrue(p.connect())
                val first = worker.submit<AdbProtocol.SideloadResult> { p.sideloadZip(file) }
                assertTrue(opened.await(5, TimeUnit.SECONDS))
                p.cancel()
                assertEquals(AdbProtocol.SideloadResult.Cancelled, first.get(2, TimeUnit.SECONDS))
                assertEquals(AdbProtocol.SideloadResult.TransferComplete, p.sideloadZip(file))
            } finally { p.disconnect(); worker.shutdownNow() }
        }
    }
}
