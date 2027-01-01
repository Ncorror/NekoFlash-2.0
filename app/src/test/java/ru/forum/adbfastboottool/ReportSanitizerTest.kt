package ru.forum.adbfastboottool

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportSanitizerTest {
    @Test
    fun explicitFastbootSerialSelectorIsRedactedInShareCopy() {
        val raw = "fastboot -s cc16218c getvar all"
        val sanitized = ReportSanitizer.sanitizeText(raw)
        assertTrue(sanitized.contains("fastboot -s ${ReportSanitizer.REDACTED_SERIAL} getvar all"))
        assertFalse(sanitized.contains("cc16218c"))
    }

    @Test
    fun quotedAdbSerialSelectorIsRedactedInShareCopy() {
        val raw = "adb -s \"device with spaces\" shell getprop ro.product.device"
        val sanitized = ReportSanitizer.sanitizeText(raw)
        assertTrue(sanitized.contains("adb -s ${ReportSanitizer.REDACTED_SERIAL} shell"))
        assertFalse(sanitized.contains("device with spaces"))
    }

    @Test
    fun selectorsAreCaseSensitiveAndCanRepeatInOneCommand() {
        val raw = "fastboot -S 256M -sABC123 -s 'other device' getvar product"
        val filtered = ReportSanitizer.sanitizeText(raw)
        assertTrue(filtered.contains("-S 256M"))
        assertTrue(filtered.endsWith("getvar product"))
        assertFalse(filtered.contains("ABC123"))
        assertFalse(filtered.contains("other device"))
    }

    @Test
    fun localizedDiagnosticsAreFilteredOnlyInTheShareCopy() {
        val source = listOf(
            "Fastboot -s Asked23: selected device serial is Connected37. Select the matching device.",
            "Fastboot -s Asked23: серийный номер выбранного устройства — Connected37. Выбери нужное устройство.",
            "Signed in to Mi Account · ID 12345678",
            "Вход в Mi-аккаунт выполнен · ID 12345678",
            "Запрашиваю доступ к Test Phone · VID=18, PID=27",
            "Requesting access to Test Phone · VID=18, PID=27",
            "USB /dev/bus/usb/002/028",
            "ADB по Wi-Fi · 192.0.2.24:44321",
            "ADB over Wi-Fi · 192.0.2.24:44321",
        )
        val scope = ReportSanitizer.Scope()
        val copies = source.map(ReportSanitizer.lineFilter(scope))
        assertTrue(copies == ReportSanitizer.sanitizeLines(source, scope))
        for (i in source.indices) {
            assertFalse(source[i] == copies[i])
            assertFalse(copies[i].contains("Asked23"))
            assertFalse(copies[i].contains("Connected37"))
            assertFalse(copies[i].contains("12345678"))
            assertFalse(copies[i].contains("Test Phone"))
            assertFalse(copies[i].contains("/dev/bus/usb/"))
            assertFalse(copies[i].contains("192.0.2.24"))
            if (source[i].contains("VID=")) assertTrue(copies[i].contains("VID=18, PID=27"))
        }
    }

    @Test
    fun mixedPlainTextAndJsonKeepTheirOwnFilters() {
        val filter = ReportSanitizer.lineFilter(ReportSanitizer.Scope())
        val plain = "progress 1/5"
        assertTrue(filter(plain) == plain)
        val json = """{"serial":"s42","userId":"u42","model":"m42","android_id":"a42"}"""
        val result = filter(json)
        for (secret in listOf("s42", "u42", "m42", "a42")) assertFalse(secret in result)
        assertTrue(ReportSanitizer.REDACTED_SERIAL in result)
        assertTrue(ReportSanitizer.REDACTED_ACCOUNT_ID in result)
        assertTrue(ReportSanitizer.REDACTED_HOST in result)
        assertTrue(ReportSanitizer.REDACTED_DEVICE_ID in result)
        assertTrue(ReportSanitizer.REDACTED_USB_NAME in filter("Fastboot — Demo Phone"))
        assertTrue(ReportSanitizer.REDACTED_USB_NAME in filter("Устройство: Demo Phone"))
        assertFalse("private.txt" in filter("/sdcard/Download/private.txt"))
        assertTrue(filter(plain) == plain)
    }

    @Test
    fun ordinarySerialFieldsRemainRedacted() {
        val sanitized = ReportSanitizer.sanitizeText("serial=ABC123 serialno:XYZ987")
        assertFalse(sanitized.contains("ABC123"))
        assertFalse(sanitized.contains("XYZ987"))
        assertTrue(sanitized.contains(ReportSanitizer.REDACTED_SERIAL))
    }
}
