package ru.forum.adbfastboottool

import org.junit.Assert.*
import org.junit.Test

class AdbShellCommandTextTest {
    @Test fun doubleQuotedLoopRunsOnPeerWithoutExpandingAnythingOnHost() {
        val loop = "for i in 1 2 3; do echo \\\"\\\$i\\\"; done"
        val script = AdbShellCommandText.remote("\"$loop\"")
        assertEquals("for i in 1 2 3; do echo \"\$i\"; done", script)
        val p = ProcessBuilder("/bin/sh", "-c", script).start()
        assertEquals(listOf("1","2","3"), p.inputStream.bufferedReader().readLines())
        assertEquals(0, p.waitFor())
    }

    @Test fun individualWordsRemainVerbatimAndSingleQuotesKeepBackslashes() {
        listOf("echo \"two words\"", "'/path with space' 'a b'", "'a''bc'", "echo \$HOME", "").forEach {
            assertEquals(it, AdbShellCommandText.remote(it))
        }
        assertEquals("printf 'n=%s\\n' \"\$n\"", AdbShellCommandText.remote("\"printf 'n=%s\\n' \\\"\$n\\\"\""))
        assertEquals("echo \\x", AdbShellCommandText.remote("'echo \\x'"))
        assertEquals(":", AdbShellCommandText.remote("''"))
    }
}
