package ru.forum.adbfastboottool

import java.io.DataInputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Actual XAPK entry point (incl. StatFs), real loopback wire, synthetic payloads only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class Stage2LegacyArchiveInstallTest : WirelessDaemonFixture() {
    private fun shell(input: DataInputStream, out: OutputStream, id: Int,
                      prefix: String, reply: (String) -> String) {
        val open = input.readPacket()
        assertTrue(open.payload, open.payload.startsWith("shell:$prefix"))
        out.sendPacket("OKAY", id, open.arg0)
        val data = reply(open.payload.trimEnd('\u0000'))
        if (data.isNotEmpty()) {
            out.sendPacket("WRTE",id,open.arg0,data)
            assertEquals("OKAY",input.readPacket().command)
        }
        out.sendPacket("CLSE",id,open.arg0)
        assertEquals("CLSE",input.readPacket().command)
    }
    private fun emptyApk(input: DataInputStream, out: OutputStream, id: Int) {
        shell(input,out,id,"command -v mv") { it.substringAfterLast("echo ") + "\n" }
        val open = input.readPacket()
        assertEquals("sync:\u0000",open.payload)
        out.sendPacket("OKAY",id+1,open.arg0)
        val send = input.readPacket()
        assertEquals("SEND",String(send.rawPayload,0,4))
        out.sendPacket("OKAY",id+1,open.arg0)
        assertEquals("DONE",String(input.readPacket().rawPayload,0,4))
        out.sendPacket("OKAY",id+1,open.arg0)
        out.sendPacket("WRTE",id+1,open.arg0,"OKAY".toByteArray()+ByteArray(4))
        assertEquals("OKAY",input.readPacket().command)
        assertEquals("CLSE",input.readPacket().command)
        shell(input,out,id+2,"mv -fT ") { it.substringAfterLast("echo ") + "\n" }
    }
    @Test fun failedCreateWriteOrCommitCannotStartObbOrReturnInstallSuccess() {
        val archive = temporary.newFile("example.xapk")
        ZipOutputStream(archive.outputStream()).use { z ->
            for (name in listOf("splits/base.apk", "splits/split_config.en.apk", "Android/obb/dev.example/main.1.dev.example.obb")) {
                z.putNextEntry(ZipEntry(name)); z.closeEntry()
            }
        }
        val hold = CountDownLatch(1)
        val failSteps = listOf("create", "write", "commit")
        withWirelessServer(serve = { input,out ->
            failSteps.forEachIndexed { i, failStep ->
                val base = 500 + i * 20
                emptyApk(input,out,base); emptyApk(input,out,base+3)
                fun step(id: Int, name: String, successText: String) {
                    shell(input,out,id,"pm install-$name ") { cmd ->
                        val marker = Regex("AFT_PM_INSTALL_RC_[a-f0-9-]{36}").find(cmd)!!.value
                        if (name == failStep) "Failure [INSTALL_FAILED_ABORTED]\n$marker:1\n" else "$successText\n$marker:0\n"
                    }
                }
                step(base+6,"create","Success: created install session [55]")
                if (failStep != "create") {
                    step(base+7,"write","Success: streamed 0 bytes")
                    if (failStep != "write") {
                        step(base+8,"write","Success: streamed 0 bytes")
                        step(base+9,"commit","Success")
                    }
                    shell(input,out,base+10,"pm install-abandon 55") { "Success\n" }
                }
                shell(input,out,base+11,"rm -f ") { "" }
                // A fence from the *next explicit command* on the same connection.
                // Any OBB mkdir/push or unexpected PM continuation is a test failure.
                shell(input,out,base+12,"echo fence") { "fence\n" }
            }
            assertTrue(hold.await(5,TimeUnit.SECONDS))
        }) { host,port ->
            val log = mutableListOf<String>()
            val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {},host,port,
                { synchronized(log) { log.add(it) } },rawShellLogsDir=temporary.newFolder())
            try {
                assertTrue(p.connect())
                for (unused in failSteps) {
                    assertFalse(log.joinToString("\n"), p.installPackage(archive,emptyList()))
                    assertEquals("fence\n",p.captureShellCommand("echo fence").stdout)
                }
                assertTrue(log.any { "Found OBB files" in it })
                assertFalse(log.any { it.contains("OBB 1/") || "OBB files sent" in it })
            } finally { hold.countDown(); p.disconnect() }
        }
    }
}
