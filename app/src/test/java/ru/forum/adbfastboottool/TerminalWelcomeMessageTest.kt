package ru.forum.adbfastboottool

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.forum.adbfastboottool.CompactLogRenderPolicy.Tone

class TerminalWelcomeMessageTest {
    @Test fun summaryKeepsLongTranslatedTextAndCopiesAllThreeLines() {
        val route = "local → этот телефон · adb shell → подключённое устройство"
        val help = "Примеры команд для локального терминала и подключённого устройства"
        val summary = TerminalWelcomeMessage.summary("Android 16 · API 36", "arm64-v8a", route, help)
        assertEquals(listOf("Android 16 · API 36 · arm64-v8a", route, "local help  $help"), summary.lines())
        val terminal = TerminalTranscript().apply { append(summary); append("> local pwd") }
        assertEquals("$summary\n> local pwd", TerminalTranscript.plainText(terminal.snapshot()))
    }

    @Test fun commandAndStatusColorsDoNotRewriteThePayload() {
        val examples = mapOf(
            "> local ls" to Tone.COMMAND,
            "> [Local] error.log" to Tone.LOCAL_OUTPUT,
            "> [Local] 0 warnings" to Tone.LOCAL_OUTPUT,
            "> [Local] ERROR: read failed" to Tone.ERROR,
            "> ✓ ready" to Tone.SUCCESS,
            "> ✕ read failed" to Tone.ERROR,
            "> ! cancelled" to Tone.WARNING,
            "stderr: progress" to Tone.WARNING,
            "exit: 0" to Tone.SUCCESS,
            "exit: 17" to Tone.ERROR,
        )
        for ((text, expected) in examples) {
            val result = CompactLogRenderPolicy.format(text)
            assertEquals(text, result.text)
            assertEquals(text, expected, result.tone)
        }
    }
}
