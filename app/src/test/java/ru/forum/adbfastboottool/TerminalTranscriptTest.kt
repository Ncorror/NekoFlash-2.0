package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test

class TerminalTranscriptTest {
    @Test fun liveCursorIsCapturedWithTheCorrespondingSnapshot() {
        val transcript = TerminalTranscript()
        transcript.preview = "abc🌙"
        transcript.cursorTail = 2
        val frame = transcript.snapshot() as TerminalTranscript.WithPreview
        transcript.clear()
        assertEquals(2, frame.cursorTail)
        assertEquals(0, transcript.cursorTail)
        assertEquals("abc🌙", TerminalTranscript.plainText(frame))
    }

    @Test fun liveTailHasOneOwnerAndTheExportRetainsItsOriginalText() {
        val history = TerminalTranscript()
        history.append("sh")
        history.preview = "shell $ echo один"
        val first = history.snapshot() as TerminalTranscript.WithPreview
        history.preview = ""
        history.append("shell $ echo один")
        assertEquals(listOf("sh"), first.completed)
        assertEquals("shell $ echo один", first.echo)
        assertEquals("sh\nshell $ echo один", TerminalTranscript.plainText(first))
        assertEquals(history.snapshot(), first)
        assertFalse(history.snapshot() is TerminalTranscript.WithPreview)
    }

    private fun selected(s: String, terminal: Boolean = false, protocol: Boolean = false, input: Boolean = false) =
        TerminalTranscript.select(s, null, input, protocol, terminal)
    @Test fun routineDiagnosticsStayOutOfTheTerminal() {
        for (s in listOf("=== ADB CONNECTION ESTABLISHED ===", "Device/product: fixture", "Wake lock acquired", "[debug] interface descriptor")) {
            assertNull(selected(s)); assertNull(selected(s, true, true))
        }
    }
    @Test fun commandPayloadAndExitStatusArePreserved() {
        assertEquals("0 errors; bootloader LOCKED", selected("│ 0 errors; bootloader LOCKED", true, true))
        assertEquals("product: fixture", selected("↩ product: fixture", true, true))
        assertEquals("stderr: missing", selected("│ stderr: missing", true, true))
        assertEquals("exit: 7", selected("=== ADB SHELL EXIT: 7 ===", true, true))
        assertEquals("device list", selected("device list", input = true))
        assertEquals("> adb shell id", selected("> adb shell id"))
    }
    @Test fun errorsAndWarningsRemainVisibleWithoutACommand() {
        assertEquals("ERROR: unplugged", selected("ERROR: unplugged"))
        assertEquals("⚠️ cancelled", selected("⚠️ cancelled"))
        assertEquals("custom failure", TerminalTranscript.select("custom failure", DiagnosticLogPolicy.Level.ERROR, false, false, false))
    }
    @Test fun recoveredEarlyShellCloseIsInformationalAndTerminalOnlyShowsRealFailures() {
        // The wire-level CLSE still happens on Android 14, but the one-shot
        // shell-v2 decoder can recover a complete stdout and explicit EXIT=0.
        // Preserve the entire event in the disk journal; do not display it as
        // an alarming warning when no operation actually failed.
        val recovered = "ℹ️ ADB stream closed during write local=5, expectedRemote=4, " +
            "receivedRemote=4, payloadBytes=5, bufferedResponseBytes=26, " +
            "dispatcherGeneration=1, transportConnected=true"
        assertEquals(DiagnosticLogPolicy.Level.INFO, DiagnosticLogPolicy.classify(recovered).level)
        assertNull(selected(recovered, terminal = true, protocol = true))
        assertNull(selected(recovered))
        // A failed/nonrecoverable stream must still remain visible.
        val failed = recovered.replaceFirst("ℹ️", "❌")
        assertEquals(DiagnosticLogPolicy.Level.ERROR, DiagnosticLogPolicy.classify(failed).level)
        assertEquals(failed, selected(failed, terminal = true, protocol = true))
        assertEquals("exit: 0", selected("=== ADB SHELL EXIT: 0 ===", terminal = true, protocol = true))
        assertEquals("REV53_SHORT_OK", selected("│ REV53_SHORT_OK", terminal = true, protocol = true))
    }

    @Test fun repeatedOutputRemainsInOrderAndOnlyViewportIsBounded() {
        val transcript = TerminalTranscript()
        repeat(3500) { transcript.append("line $it") }
        transcript.append("same"); transcript.append("same")
        val lines = transcript.snapshot()
        assertEquals(3000, lines.size)
        assertEquals(listOf("same", "same"), lines.takeLast(2))
        transcript.clear(); assertTrue(transcript.snapshot().isEmpty())
    }
    @Test fun localTerminalUsesNormalShellPromptAndOutputLines() {
        assertEquals(
            CompactLogRenderPolicy.Tone.COMMAND,
            CompactLogRenderPolicy.format("> ~/ROM $ ls").tone,
        )
        assertEquals(
            CompactLogRenderPolicy.Tone.INFO,
            CompactLogRenderPolicy.format("boot.img").tone,
        )
        assertEquals(
            CompactLogRenderPolicy.Tone.ERROR,
            CompactLogRenderPolicy.format("❌ permission denied").tone,
        )
    }

    @Test fun taskCategoriesUseDistinctOutputTones() {
        assertEquals(CompactLogRenderPolicy.Tone.TRANSPORT,
            CompactLogRenderPolicy.format("ADB connection established").tone)
        assertEquals(CompactLogRenderPolicy.Tone.FASTBOOT,
            CompactLogRenderPolicy.format("Fastboot getvar: product").tone)
        assertEquals(CompactLogRenderPolicy.Tone.FILE,
            CompactLogRenderPolicy.format("File copied successfully").tone)
        assertEquals(CompactLogRenderPolicy.Tone.DATA,
            CompactLogRenderPolicy.format("Fastboot data transferred: 4 MB").tone)
        assertEquals(CompactLogRenderPolicy.Tone.OPERATION,
            CompactLogRenderPolicy.format("Operation wake lock acquired").tone)
        assertEquals(CompactLogRenderPolicy.Tone.INVENTORY,
            CompactLogRenderPolicy.format("Partition inventory complete").tone)
    }

    @Test fun formattingDoesNotDecoratePayloadOrTreatWordsAsErrors() {
        for (line in listOf("0 ERROR messages", "LOCKED=no", "=== output ===", "plain text")) {
            assertEquals(line, CompactLogRenderPolicy.format(line).text)
            assertEquals(CompactLogRenderPolicy.Tone.INFO, CompactLogRenderPolicy.format(line).tone)
        }
        assertEquals(CompactLogRenderPolicy.Tone.ERROR, CompactLogRenderPolicy.format("❌ failed").tone)
        assertEquals(
            CompactLogRenderPolicy.Tone.SYSTEM,
            CompactLogRenderPolicy.format("=== FLASH QUEUE 1/2: boot ===").tone,
        )
    }

    @Test fun previewFollowsWrappedBufferWithoutReplacingStoredRows() {
        val transcript = TerminalTranscript()
        transcript.preview = "prompt"
        assertEquals(listOf("prompt"), transcript.snapshot())
        val limit = CompactLogRenderPolicy.MAX_VISIBLE_LINES
        repeat(limit + 10) { transcript.append("row-$it") }
        val snapshot = transcript.snapshot()
        assertEquals(limit + 1, snapshot.size)
        assertEquals("row-10", snapshot.first())
        assertEquals("row-" + (limit + 9), snapshot[limit - 1])
        assertEquals("prompt", snapshot.last())
        transcript.preview = ""
        assertEquals(snapshot.dropLast(1), transcript.snapshot())
    }

    @Test fun publishingANewPreviewDoesNotMutatePriorSnapshots() {
        val transcript = TerminalTranscript()
        transcript.append("first")
        transcript.preview = "typing"
        val before = transcript.snapshot()
        transcript.preview = ""
        transcript.append("done")
        assertEquals(listOf("first", "typing"), before)
        assertEquals(listOf("first", "done"), transcript.snapshot())
        transcript.clear()
        assertEquals(listOf("first", "typing"), before)
    }

    @Test fun clipboardTextContainsEveryRetainedLineInOrderIncludingDuplicates() {
        val lines = listOf("first", "same", "same", "last")
        assertEquals("first\nsame\nsame\nlast", TerminalTranscript.plainText(lines))
    }
    @Test fun clipboardTextRemovesAnsiControlSequencesWithoutDroppingOutput() {
        assertEquals(
            "green text\nplain text",
            TerminalTranscript.plainText(listOf("\u001B[32mgreen text\u001B[0m", "plain text")),
        )
    }
}
