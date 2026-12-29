package ru.forum.adbfastboottool

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class P1IndependentPushTest : WirelessDaemonFixture() {
    @Test fun shorterAndLongerInputCannotTruncateOrPublishPreviousNamedFile() {
        for (length in listOf(1024, 8192)) {
            val old = "/sdcard/qa/prior"
            val oldModified = AtomicBoolean(false)
            val read = AtomicBoolean(false)
            val commits = CopyOnWriteArrayList<String>()
            val events = CopyOnWriteArrayList<String>()
            val ending = AtomicBoolean(false)
            withWirelessServer(serve = { input, out ->
                try {
                    var remote = 0
                    while (!ending.get()) {
                        val open = input.readPacket()
                        if (open.command == "CLSE") continue
                        assertEquals("OPEN",open.command)
                        val id = ++remote
                        out.sendPacket("OKAY", id, open.arg0)
                        when {
                            open.payload == "sync:\u0000" -> {
                                var target: String? = null
                                val data = mutableListOf<Byte>()
                                while (true) {
                                    val req = input.readPacket()
                                    if (req.command == "CLSE") break
                                    if (req.command == "OKAY") continue
                                    assertEquals("WRTE",req.command)
                                    val raw = req.rawPayload
                                    val tag = String(raw,0,4)
                                    out.sendPacket("OKAY", id, open.arg0)
                                    when (tag) {
                                        "STAT" -> {
                                            // The fake legacy peer already has a regular file at the requested destination.
                                            assertEquals(old, String(raw,8,raw.size-8))
                                            val stat = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
                                                .put("STAT".toByteArray()).putInt(0x81A4).putInt(77).putInt(42).array()
                                            out.sendPacket("WRTE",id,open.arg0,stat)
                                        }
                                        "SEND" -> {
                                            target = String(raw,8,raw.size-8).substringBeforeLast(',')
                                            events.add("SEND:" + target)
                                            // A real daemon may truncate the path on SEND, before DONE.
                                            if (target == old) oldModified.set(true)
                                        }
                                        "DATA" -> { data += raw.copyOfRange(8,raw.size).toList() }
                                        "DONE" -> {
                                            commits.add(requireNotNull(target))
                                            out.sendPacket("WRTE",id,open.arg0,"OKAY\u0000\u0000\u0000\u0000")
                                        }
                                        else -> error("unsupported sync path in fixture: " + tag)
                                    }
                                }
                            }
                            open.payload.startsWith("shell:") -> {
                                // Confirm only a safe legacy capability probe or cleanup of our own
                                // staging path. No shell is executed on the host or a device.
                                val command = open.payload.drop(6).trimEnd('\u0000')
                                val receipt = command.substringAfterLast(" && echo ", "")
                                when {
                                    command.startsWith("command -v mv >/dev/null 2>&1 && command -v rm >/dev/null 2>&1 && echo ") ->
                                        assertTrue(receipt.matches(Regex("""NEKO_PUSH_MV_[0-9a-f-]{36}""")))
                                    command.startsWith("rm -f -- ") -> {
                                        val stage = events.single().removePrefix("SEND:")
                                        assertFalse(stage == old)
                                        assertEquals("rm -f -- '$stage' && echo $receipt", command)
                                        assertTrue(receipt.matches(Regex("""NEKO_REMOVED_[0-9a-f-]{36}""")))
                                    }
                                    else -> error("unexpected shell action: " + command)
                                }
                                out.sendPacket("WRTE",id,open.arg0,receipt + "\n")
                                assertEquals("OKAY",input.readPacket().command)
                                out.sendPacket("CLSE",id,open.arg0)
                                assertEquals("CLSE",input.readPacket().command)
                            }
                            else -> error("unexpected service: " + open.payload)
                        }
                    }
                } catch (e: Exception) {
                    if (!ending.get() || e !is java.io.IOException) throw e
                }
            }) { host, port ->
                val log = CopyOnWriteArrayList<String>()
                val p = AdbProtocol(AdbKeyStore(temporary.newFolder()) {}, host, port, log::add, rawShellLogsDir=temporary.newFolder())
                try {
                    assertTrue(log.toString(), p.connect())
                    val source = AdbProtocol.PushSource("prior",4096,42) {
                        read.set(true)
                        ByteArrayInputStream(ByteArray(length) { 0x31 })
                    }
                    val result = p.pushDocuments(listOf(source),"/sdcard/qa") {}
                    assertTrue("fixture must actually open source before rejecting it",read.get())
                    assertFalse("wrong-size input returned success: " + log, result)
                    assertTrue("wrong-size contents reached DONE: " + commits, commits.isEmpty())
                    assertFalse("directly overwrote prior destination: " + events, oldModified.get())
                } finally { ending.set(true); p.disconnect() }
            }
        }
    }
}
