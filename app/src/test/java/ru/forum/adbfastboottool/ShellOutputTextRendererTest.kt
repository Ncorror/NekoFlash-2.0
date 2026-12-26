package ru.forum.adbfastboottool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellOutputTextRendererTest {
    @Test fun redrawReplacesOnlyThePendingPtyLineAndSplitCrLfCommitsOnce() {
        val lines = mutableListOf<String>()
        var live = ""
        val renderer = ShellOutputTextRenderer(false, lines::add).apply { preview = { text, _ -> live = text } }
        for (chunk in listOf("10%\r", "20%", "\r", "100%\r")) {
            renderer.accept(chunk.toByteArray())
            renderer.flushVisibleFragment()
            assertTrue(lines.isEmpty())
        }
        assertEquals("100%", live)
        renderer.accept("\nnext\r".toByteArray())
        renderer.finish()
        assertEquals(listOf("│ 100%", "│ next"), lines)
        assertEquals("", live)
    }

    @Test fun fragmentedControlsEditTheLiveLineWithoutLeakingTitleOrDuplicatingEcho() {
        val lines = mutableListOf<String>()
        val display = ShellOutputTextRenderer(false, lines::add)
        var live = "" to 0
        display.preview = { value, tail -> live = value to tail }
        fun write(text: String) {
            for (byte in text.toByteArray()) {
                display.accept(byteArrayOf(byte))
                display.flushVisibleFragment()
            }
        }
        write("\u001b]0;title\u001b\\\u001b[?25lЯ🌙b\u001b[2D")
        assertEquals("Я🌙b" to 3, live)
        write("\u001b[@а\u001b[P")
        assertEquals("Яаb" to 1, live)
        write("\u001b[1D\u001b[K!\r\n")
        write("progress 99%\r\u001b[2KOK\u001b[?25h")
        display.finish()
        assertEquals(listOf("│ Я!", "│ OK"), lines)
        assertEquals("" to 0, live)
    }

    @Test fun progressIsVisibleWithoutIdleTicksAndCommittedOnlyOnce() {
        val events = mutableListOf<String>()
        var live = ""
        val renderer = ShellOutputTextRenderer(false, events::add)
        renderer.preview = { value, _ -> live = value }
        renderer.accept("10%".toByteArray())
        assertEquals("10%", live)
        repeat(400) { renderer.accept("\rframe $it".toByteArray()) }
        renderer.accept("\r\u001b[32m100%\u001b[0m\r\n".toByteArray())
        renderer.finish()
        assertEquals(listOf("│ \u001b[32m100%"), events)
    }

    @Test fun splitUtf8CodePointsAreReassembledBeforeRendering() {
        val events = mutableListOf<String>()
        val renderer = ShellOutputTextRenderer(false, events::add)
        val bytes = "Привет 🌙 Байт\n".toByteArray(Charsets.UTF_8)
        bytes.forEach { renderer.accept(byteArrayOf(it)) }
        renderer.finish()
        assertEquals(listOf("│ Привет 🌙 Байт"), events)
    }

    @Test fun crlfAndPartialLinesSpanArbitraryPackets() {
        val events = mutableListOf<String>()
        val renderer = ShellOutputTextRenderer(false, events::add)
        listOf("first\r", "\nsecond", " par", "t\r", "\n", "tail").forEach {
            renderer.accept(it.toByteArray(Charsets.UTF_8))
        }
        assertEquals(listOf("│ first", "│ second part"), events)
        renderer.finish()
        renderer.finish() // duplicate close must not produce duplicate terminal lines
        assertEquals(listOf("│ first", "│ second part", "│ tail"), events)
    }

    @Test fun progressOverCarriageReturnsIsVisibleBeforeCommandExits() {
        val events = mutableListOf<String>()
        val renderer = ShellOutputTextRenderer(false, events::add)
        renderer.accept("10%\r20".toByteArray(Charsets.UTF_8))
        assertEquals(listOf("│ 10%"), events)
        renderer.accept("%\r100%\r\n".toByteArray(Charsets.UTF_8))
        assertEquals(listOf("│ 10%", "│ 20%", "│ 100%"), events)
        renderer.finish()
        assertEquals(3, events.size)
    }

    @Test fun stdoutAndStderrKeepSeparateUtf8DecoderState() {
        val events = mutableListOf<String>()
        val out = ShellOutputTextRenderer(false, events::add)
        val err = ShellOutputTextRenderer(true, events::add)
        val stdout = "🐈".toByteArray(Charsets.UTF_8)
        val stderr = "⚠".toByteArray(Charsets.UTF_8)
        out.accept(stdout.copyOfRange(0, 2))
        err.accept(stderr.copyOfRange(0, 1))
        out.accept(stdout.copyOfRange(2, stdout.size))
        err.accept(stderr.copyOfRange(1, stderr.size))
        out.finish()
        err.finish()
        assertEquals(listOf("│ 🐈", "│ stderr: ⚠"), events)
    }

    @Test fun continuousHugeLineIsRenderedInBoundedFragmentsWithoutTruncation() {
        val events = mutableListOf<String>()
        val renderer = ShellOutputTextRenderer(false, events::add)
        val text = "abc🌙".repeat(10_000)
        val bytes = text.toByteArray(Charsets.UTF_8)
        var offset = 0
        while (offset < bytes.size) {
            val count = minOf(7, bytes.size - offset)
            renderer.accept(bytes.copyOfRange(offset, offset + count))
            offset += count
        }
        renderer.finish()
        assertTrue("Expected multiple bounded display fragments", events.size >= 3)
        assertTrue(events.all { it.removePrefix("│ ").length <= 8193 }) // surrogate pair may add one UTF-16 code unit
        assertEquals(text, events.joinToString("") { it.removePrefix("│ ") })
    }

    @Test fun promptIsShownWithoutNewlineWhileSplitEmojiStaysValid() {
        val events = mutableListOf<String>()
        val renderer = ShellOutputTextRenderer(false, events::add)
        val emoji = "🌙".toByteArray(Charsets.UTF_8)
        renderer.accept("shell@device:$ ".toByteArray(Charsets.UTF_8))
        renderer.accept(emoji.copyOfRange(0, 2))
        renderer.flushVisibleFragment()
        assertEquals(listOf("│ shell@device:$ "), events)
        renderer.accept(emoji.copyOfRange(2, 4))
        renderer.accept(" готово".toByteArray(Charsets.UTF_8))
        renderer.flushVisibleFragment()
        renderer.accept("\n".toByteArray(Charsets.UTF_8))
        renderer.finish()
        assertEquals(listOf("│ shell@device:$ ", "│ 🌙 готово"), events)
    }

    @Test fun splitUtf8ChannelsStayIndependentWhenPtyCloses() {
        val events = mutableListOf<String>()
        val stdout = ShellOutputTextRenderer(false, events::add)
        val stderr = ShellOutputTextRenderer(true, events::add)
        val out = "Привет".toByteArray(Charsets.UTF_8)
        val err = "Ошибка".toByteArray(Charsets.UTF_8)
        out.forEachIndexed { i, b ->
            stdout.accept(byteArrayOf(b))
            if (i < err.size) stderr.accept(byteArrayOf(err[i]))
        }
        if (err.size > out.size) stderr.accept(err.copyOfRange(out.size, err.size))
        stdout.flushVisibleFragment()
        stderr.finish()
        stdout.finish()
        assertEquals(listOf("│ Привет", "│ stderr: Ошибка"), events)
    }

    @Test fun binaryNulIsOnlyHiddenInTextViewAndMalformedUtf8DoesNotCrash() {
        val events = mutableListOf<String>()
        val renderer = ShellOutputTextRenderer(true, events::add)
        renderer.accept(byteArrayOf('A'.code.toByte(), 0, 0xC3.toByte()))
        renderer.finish()
        assertEquals(listOf("│ stderr: A\uFFFD"), events)
    }
}
