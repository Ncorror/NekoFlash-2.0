package ru.forum.adbfastboottool

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalCommandRoutingPolicyTest {
    @Test fun cachedInventoryIsOnlyAnExactLocalAppInquiry() {
        fun route(line: String, interactive: Boolean = false) =
            TerminalCommandRoutingPolicy.resolve(line, "fastboot", interactive)
        assertEquals(TerminalCommandRoutingPolicy.Route.CachedInventory, route(":inventory"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Local(":inventory extra"), route(":inventory extra"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Local(":inventory"), route("local :inventory"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Adb("shell :inventory"), route("adb shell :inventory"))
        assertEquals(TerminalCommandRoutingPolicy.Route.InteractiveAdb(":inventory", "fastboot", ":inventory"),
            route(":inventory", interactive = true))
        assertEquals(TerminalCommandRoutingPolicy.Route.Fastboot("getvar all"), route("fastboot getvar all"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Fastboot("inventory"), route("fastboot inventory"))
    }

    @Test fun onlyExactRefreshStartsAnExplicitFastbootInventory() {
        fun route(line: String, interactive: Boolean = false) =
            TerminalCommandRoutingPolicy.resolve(line, "local", interactive)
        assertEquals(TerminalCommandRoutingPolicy.Route.RefreshInventory, route(":inventory refresh"))
        assertEquals("FASTBOOT", TerminalInput.target(":inventory refresh"))
        assertEquals(TerminalCommandRoutingPolicy.Route.CachedInventory, route(":inventory"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Local(":inventory refresh all"), route(":inventory refresh all"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Local(":inventory refresh"), route("local :inventory refresh"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Fastboot("inventory refresh"), route("fastboot inventory refresh"))
        assertEquals(TerminalCommandRoutingPolicy.Route.Adb("shell :inventory refresh"), route("adb shell :inventory refresh"))
        assertEquals(TerminalCommandRoutingPolicy.Route.InteractiveAdb(":inventory refresh", "local", ":inventory refresh"),
            route(":inventory refresh", interactive = true))
    }

    @Test fun bareHostCommandsWinOverTheSelectedAdbOrFastbootTab() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("ls"),
            TerminalCommandRoutingPolicy.resolve("ls", "adb", interactiveAdbShellActive = false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("cd \"ROM files\""),
            TerminalCommandRoutingPolicy.resolve("cd \"ROM files\"", "fastboot", interactiveAdbShellActive = false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("pwd"),
            TerminalCommandRoutingPolicy.resolve("pwd", "adb", interactiveAdbShellActive = false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("help"),
            TerminalCommandRoutingPolicy.resolve("help", "fastboot", interactiveAdbShellActive = false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("ls && pwd"),
            TerminalCommandRoutingPolicy.resolve("ls && pwd", "adb", interactiveAdbShellActive = false),
        )
    }


    @Test fun hostBinariesRunLocallyByDefaultInEveryTab() {
        for (context in listOf("home", "flash", "sideload", "unlock", "settings", "adb", "fastboot")) {
            assertEquals(
                TerminalCommandRoutingPolicy.Route.Local("toybox ls -la"),
                TerminalCommandRoutingPolicy.resolve("toybox ls -la", context, false),
            )
            assertEquals(
                TerminalCommandRoutingPolicy.Route.Local("stat /system/bin/sh"),
                TerminalCommandRoutingPolicy.resolve("stat /system/bin/sh", context, false),
            )
            assertEquals(
                TerminalCommandRoutingPolicy.Route.Local("getprop ro.build.version.release"),
                TerminalCommandRoutingPolicy.resolve("getprop ro.build.version.release", context, false),
            )
        }
    }

    @Test fun explicitShellEntrypointsNeverInheritTheSelectedDeviceTransport() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("bash $(ls)"),
            TerminalCommandRoutingPolicy.resolve("bash $(ls)", "fastboot", false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("sh $(find . -name '*.sh')"),
            TerminalCommandRoutingPolicy.resolve("sh $(find . -name '*.sh')", "adb", false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("bash $(ls)"),
            TerminalCommandRoutingPolicy.resolve("bash $(ls)", "adb", true),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("bash $(ls)"),
            TerminalCommandRoutingPolicy.resolve("local bash $(ls)", "fastboot", false),
        )
    }

    @Test fun explicitAdbAndFastbootPrefixesRemainAuthoritative() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Adb("shell ls"),
            TerminalCommandRoutingPolicy.resolve("adb shell ls", "fastboot", interactiveAdbShellActive = false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Adb("devices"),
            TerminalCommandRoutingPolicy.resolve("adb devices", "adb", interactiveAdbShellActive = true),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.InteractiveAdb("adb shell ls", "adb", "shell ls"),
            TerminalCommandRoutingPolicy.resolve("adb shell ls", "adb", interactiveAdbShellActive = true),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.InteractiveAdb("adb SHELL", "adb", "SHELL"),
            TerminalCommandRoutingPolicy.resolve("adb SHELL", "adb", interactiveAdbShellActive = true),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Fastboot("flash boot boot.img"),
            TerminalCommandRoutingPolicy.resolve("fastboot flash boot boot.img", "adb", interactiveAdbShellActive = false),
        )
    }

    @Test fun explicitLocalPrefixCanStillForceHostCommands() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("cd /storage/emulated/0"),
            TerminalCommandRoutingPolicy.resolve("local cd /storage/emulated/0", "adb", interactiveAdbShellActive = true),
        )
    }

    @Test fun connectedDeviceCommandsRequireAnExplicitAdbPrefixOutsideInteractiveShell() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("getprop ro.build.version.release"),
            TerminalCommandRoutingPolicy.resolve("getprop ro.build.version.release", "adb", false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Adb("shell getprop ro.build.version.release"),
            TerminalCommandRoutingPolicy.resolve("adb shell getprop ro.build.version.release", "home", false),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.InteractiveAdb("getprop ro.build.version.release", "adb", "getprop ro.build.version.release"),
            TerminalCommandRoutingPolicy.resolve("getprop ro.build.version.release", "adb", true),
        )
    }

    @Test fun activeInteractiveAdbShellOwnsBareInputButLocalPrefixRemainsAnOverride() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.InteractiveAdb("ls", "adb", "ls"),
            TerminalCommandRoutingPolicy.resolve("ls", "adb", interactiveAdbShellActive = true),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.InteractiveAdb("echo hello", "adb", "echo hello"),
            TerminalCommandRoutingPolicy.resolve("echo hello", "adb", interactiveAdbShellActive = true),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("echo hello"),
            TerminalCommandRoutingPolicy.resolve("local echo hello", "adb", interactiveAdbShellActive = true),
        )
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Local("bash $(ls)"),
            TerminalCommandRoutingPolicy.resolve("bash $(ls)", "adb", interactiveAdbShellActive = true),
        )
    }

    @Test fun explicitFastbootCommandsDoNotLeakIntoAnInteractiveAdbShell() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Fastboot("reboot"),
            TerminalCommandRoutingPolicy.resolve("fastboot reboot", "adb", interactiveAdbShellActive = true),
        )
    }

    @Test fun mixedFastbootCommandsUseTheExistingConfirmedScriptBridge() {
        val route = TerminalCommandRoutingPolicy.resolve(
            "fastboot flash boot boot.img && echo \"Done, now boot into ROM\"",
            "fastboot",
            interactiveAdbShellActive = false,
        )
        assertTrue(route is TerminalCommandRoutingPolicy.Route.FastbootShell)
        assertEquals(
            "sh -c 'fastboot flash boot boot.img && echo \"Done, now boot into ROM\"'",
            (route as TerminalCommandRoutingPolicy.Route.FastbootShell).command,
        )
    }

    @Test fun operatorsInsideQuotesDoNotConvertOrdinaryFastbootArgumentsIntoScripts() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Fastboot("oem \"label && keep\""),
            TerminalCommandRoutingPolicy.resolve(
                "fastboot oem \"label && keep\"",
                "fastboot",
                interactiveAdbShellActive = false,
            ),
        )
    }

    @Test fun explicitDevicePrefixesRemainDistinctFromLocalShellSyntax() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Adb("shell bash $(ls)"),
            TerminalCommandRoutingPolicy.resolve("adb shell bash $(ls)", "fastboot", false),
        )
        val fastbootChain = TerminalCommandRoutingPolicy.resolve(
            "fastboot flash boot boot.img && echo \"Done, now boot into ROM\"",
            "adb",
            false,
        )
        assertTrue(fastbootChain is TerminalCommandRoutingPolicy.Route.FastbootShell)
    }

    @Test fun adbRemoteShellChainsRemainDeviceSide() {
        assertEquals(
            TerminalCommandRoutingPolicy.Route.Adb("shell ls && echo done"),
            TerminalCommandRoutingPolicy.resolve("adb shell ls && echo done", "fastboot", false),
        )
    }
}
