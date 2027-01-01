package ru.forum.adbfastboottool

import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class TerminalInputTest {
    @Test fun tabExpandsSharedPrefixWithoutPickingAnArbitraryCommand() {
        assertEquals("fastboot getvar ", TerminalInput.completion("fastboot g", emptyList()))
        assertNull(TerminalInput.completion("fastboot getvar ", emptyList()))
        assertEquals("echo 🌙", TerminalInput.expand("echo ", listOf("echo 🌙a", "echo 🌙b")))
    }

    @Test fun caretEditsKeepSurroundingCommandsAndArguments() {
        val raw = "pwd\nadb sh id\nls"
        val edit = TerminalInput.Edit(raw, 10, 10)
        assertEquals("adb sh", edit.prefix)
        assertEquals("adb sh id", edit.line)
        assertEquals("pwd\nadb shell id\nls", raw.replaceRange(edit.start, edit.endFor("adb shell"), "adb shell"))
        val selected = TerminalInput.Edit(raw, 10, 8)
        assertEquals("adb ", selected.prefix)
        assertEquals(10, selected.endFor("adb shell"))
        assertEquals("", TerminalInput.Edit("\nls", 0, 0).prefix)
    }

    @Test fun activeRouteWinsWhileTheNextLineIsBeingEdited() {
        assertEquals("FASTBOOT", TerminalInput.displayTarget(null, "FASTBOOT", ""))
        assertEquals("ADB", TerminalInput.displayTarget(null, "ADB", "local id"))
        assertEquals("LOCAL · sh", TerminalInput.displayTarget("LOCAL · sh", "LOCAL", "fastboot"))
        assertEquals("LOCAL", TerminalInput.displayTarget(null, null, "local id"))
        assertEquals("00:00", TerminalInput.clock(-1L))
        assertEquals("00:09", TerminalInput.clock(9999L))
        assertEquals("61:01", TerminalInput.clock(3661000L))
    }

    @Test fun shellShortcutsUseControlBytesAndEscapePrefixes() {
        assertArrayEquals(byteArrayOf(3), TerminalInput.modifiedBytes('c', "c", true, false))
        assertArrayEquals(byteArrayOf(4), TerminalInput.modifiedBytes('d', "d", true, false))
        assertArrayEquals(byteArrayOf(27, 98), TerminalInput.modifiedBytes('b', "b", false, true))
        assertArrayEquals(byteArrayOf(27, 3), TerminalInput.modifiedBytes('c', "c", true, true))
        assertNull(TerminalInput.modifiedBytes('?', "?", true, false))
    }

    @Test fun localPromptsFollowShellOutputWithoutGrantingRootFromCommandText() {
        val home = "/data/user/0/example/files/HOME"
        fun display(line: String, shell: String = "sh") = TerminalInput.shellPrompt(line, home, shell)
        assertEquals("sh:~ $ echo hi", display("generic_x86_64:$home $ echo hi"))
        assertEquals("sh:~ $ ", display(":$home $ ", "su"))
        assertEquals("127|su:~ # ", display("127|host:$home # ", "su"))
        assertEquals("sh:~/bin $ ", display(":$home/bin $ "))
        assertEquals("su:/ # id", display("host:/ # id"))
        assertEquals("sh:/sdcard $ ", display("host:/sdcard $ "))
        assertEquals("sh:$home.bak $ ", display(":$home.bak $ "))
        for (line in listOf("$home", "uid=0(root)", "path is host:$home $ hi", "Password:", "bash:~ $ ")) {
            assertEquals(line, display(line))
        }
        assertEquals("vayu:/ $ ", display("vayu:/ $ ", "adb"))
    }

    @Test fun displayAndCompletionKeepTheInputSeparateFromThePrompt() {
        assertEquals("~ $", TerminalInput.prompt("LOCAL", "~"))
        assertEquals("~ $", TerminalInput.prompt("ADB · SU?", "~/test"))
        assertEquals("~ $", TerminalInput.prompt("FASTBOOT", "~"))
        assertEquals("~/test $ " to "echo аб", TerminalInput.displayCommand("> ~/test echo аб"))
        assertEquals("~ $ " to "adb shell id", TerminalInput.displayCommand("> adb shell id"))
        assertNull(TerminalInput.completion("adb ", emptyList()))
        assertEquals("fastboot devices", TerminalInput.completion("fastboot dev", emptyList()))
        assertNull(TerminalInput.completion("", listOf("local id")))
    }

    @Test fun destinationsAreExplicitAndAnSuRequestIsNotAGrant() {
        assertEquals("LOCAL · SU?", TerminalInput.target("su -c id"))
        assertEquals("LOCAL · SU?", TerminalInput.target("local su -c id"))
        assertEquals("ADB · SU?", TerminalInput.target("adb shell su -c id"))
        assertEquals("ADB", TerminalInput.target("adb\tshell id"))
        assertEquals("FASTBOOT", TerminalInput.target("fastboot getvar product"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Adb("shell id"),
            TerminalCommandRoutingPolicy.resolve("adb\tshell id", "home", false))
    }

    @Test fun stripOnlyClipboardTerminatorsAndPreserveShellText() {
        val command = "  echo 'Привет 🌙' && ls -la  "
        for (suffix in listOf("", "\n", "\r", "\r\n", "\r\n\n")) {
            assertEquals(command, TerminalInput.pastedText(command + suffix))
            assertEquals("", TerminalInput.pastedText(suffix))
        }
        assertEquals("printf '\\n'", TerminalInput.pastedText("printf '\\n'\r"))
        assertEquals("", TerminalInput.firstCommand("\r\n  "))
    }

    @Test fun separateTargetsInClipboardAndRecentHistory() {
        val lines = listOf("adb shell id", "local id")
        val draft = TerminalInput.pastedText("adb shell id\r\n\nlocal id\n")
        assertEquals("adb shell id\n\nlocal id", draft)
        assertEquals(lines.first(), TerminalInput.firstCommand(draft))
        assertEquals(lines.last(), TerminalInput.afterFirstCommand(draft))
        assertEquals("ADB", TerminalInput.target("adb shell\nsu"))
        assertEquals("LOCAL", TerminalInput.target(TerminalInput.afterFirstCommand(draft)))
        assertEquals("", TerminalInput.afterFirstCommand("echo hello"))
        val found = TerminalInput.suggestions("id", lines + "local id")
        assertEquals(lines.reversed(), found.take(2))
        assertEquals("id", found[2])
        assertEquals("id", TerminalInput.suggestions("id", emptyList()).first())
        assertEquals("id", TerminalInput.suggestions("id", lines + "id").first())
        assertEquals(found.distinct(), found)
    }

    @Test fun unsafeRedirectsAreRejectedBeforeOpeningAnyFile() {
        for (command in listOf("id > 'broken", "id > f\\", "id > \"truncated")) {
            assertTrue(AdbShellRedirectPolicy.parse(command) is AdbShellRedirectPolicy.Parsed.Invalid)
        }
        assertEquals(AdbShellRedirectPolicy.Parsed.None, AdbShellRedirectPolicy.parse("su -c 'id > file'"))
    }

    @Test fun unexpectedDisconnectKeepsPreviousFileAndPublishesFragmentSeparately() {
        val dir = Files.createTempDirectory("capture").toFile()
        try {
            val file = File(dir, "hostfile").apply { writeText("ORIGINAL") }
            val raw = File(dir, "stdout").apply { writeText("part") }
            for (end in listOf(AdbShellRedirectPolicy.End.INTERRUPTED, AdbShellRedirectPolicy.End.NONZERO_EXIT)) {
                val partial = AdbShellRedirectPublisher.destination(file, end)
                assertFalse(AdbShellRedirectPolicy.shouldPublish(end, 0))
                assertEquals("partial", partial.extension)
                AdbShellRedirectPublisher.publish(raw, partial, false) { Long.MAX_VALUE }
                assertEquals("part", partial.readText())
                assertEquals("ORIGINAL", file.readText())
            }
            assertEquals(file, AdbShellRedirectPublisher.destination(file, AdbShellRedirectPolicy.End.STOPPED_BY_USER))
        } finally { dir.deleteRecursively() }
    }

    @Test fun adbdRootErrorsCannotLookSuccessful() {
        assertFalse(AdbServiceCompletionPolicy.rootAccepted("root:", "adbd cannot run as root in production builds"))
        assertFalse(AdbServiceCompletionPolicy.rootAccepted("root:", ""))
        assertTrue(AdbServiceCompletionPolicy.rootAccepted("root:", "restarting adbd as root\n"))
        assertTrue(AdbServiceCompletionPolicy.rootAccepted("unroot:", "adbd not running as root\n"))
    }

    @Test fun pendingPromptIsEditedInsteadOfLoggingOneLineForEachKey() {
        val lines = mutableListOf<String>()
        var shown = ""
        val renderer = ShellOutputTextRenderer(false) { lines.add(it) }.apply { this.preview = { text, _ -> shown = text } }
        for (part in listOf("host$ ", "m", "🚀", "\b", "y")) {
            renderer.accept(part.toByteArray())
            renderer.flushVisibleFragment()
        }
        assertEquals("host$ my", shown)
        assertTrue(lines.isEmpty())
        renderer.accept("\r\n".toByteArray())
        renderer.finish()
        assertEquals("", shown)
        assertEquals(listOf("│ host$ my"), lines)
    }

    @Test fun completeLocalPathsWithoutSendingAnythingToTheDevice() {
        val home = Files.createTempDirectory("suggestions").toFile()
        try {
            File(home, "a b.img").createNewFile()
            assertEquals(listOf("cat 'a b.img'"), TerminalInput.paths("cat a", home, home))
            assertTrue(TerminalInput.paths("adb shell cat a", home, home).isEmpty())
        } finally { home.deleteRecursively() }
    }
}
