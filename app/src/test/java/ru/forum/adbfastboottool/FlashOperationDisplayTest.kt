package ru.forum.adbfastboottool

import android.content.Context
import android.content.res.Configuration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FlashOperationDisplayTest {
    private val mib = 1L shl 20
    private fun lang(tag: String): Context = RuntimeEnvironment.getApplication().createConfigurationContext(
        Configuration().apply { setLocale(Locale.forLanguageTag(tag)) })

    @Test fun liveTransferUsesConfirmedBytesAndLocalizedBinaryUnitsNotDriverDetails() {
        val sample = NativeTransferProgress.calculate(51 * mib, 128 * mib, 1213)
        assertEquals(39, sample.percent)
        for ((language, expects) in listOf(
            "ru" to listOf("Образ: recovery.img", "Передано 51 МиБ из 128 МиБ", "42,04 МиБ/с", "00:02"),
            "en" to listOf("Image: recovery.img", "Transferred 51 MiB of 128 MiB", "42.04 MiB/s", "00:02")
        )) {
            val label = lang(language).flashTransferDetail(sample, "recovery.img", null)
            expects.forEach { assertTrue(label, it in label) }
            listOf("Native", "USBFS", "pipeline", " MB", "ETA ").forEach { assertFalse(label, it in label) }
        }
    }

    @Test fun noRateOrEtaBeforeDataAndNoEtaAfterLastByte() {
        val ctx = lang("en")
        val starting = ctx.flashTransferDetail(NativeTransferProgress.calculate(0, 5L shl 30, 0), null, null)
        assertEquals("Transferred 0 B of 5 GiB", starting)
        val dataComplete = ctx.flashTransferDetail(NativeTransferProgress.calculate(5L shl 30, 5L shl 30, 120000), "test.img", "Part 4/4")
        assertTrue(dataComplete, "Part 4/4" in dataComplete)
        assertFalse(dataComplete, "left" in dataComplete)
        assertFalse(dataComplete, "success" in dataComplete)
    }

    @Test fun terminalReceiptUsesDataOnlyDurationAndSeparatesWireVolumeFromFileSize() {
        val ru = lang("ru")
        val receipt = ru.flashReceipt(listOf("recovery"), "recovery.img", 128 * mib, 128 * mib, 3_026_000_000L)
        listOf("Раздел recovery успешно прошит", "Образ: recovery.img", "Размер образа: 128 МиБ",
            "Средняя скорость передачи: 42,3 МиБ/с", "Время передачи: 3 с").forEach { assertTrue(receipt, it in receipt) }
        listOf("осталось", "ETA", "Native", "Всего передано", "Время записи").forEach { assertFalse(receipt, it in receipt) }
        val both = lang("en").flashReceipt(listOf("boot_a","boot_b"), "boot.img", 128*mib, 256*mib, 5_000_000_000)
        assertTrue(both, "boot_a, boot_b" in both && "Image size: 128 MiB" in both && "Transferred in total: 256 MiB" in both)
    }

    @Test fun rebootLabelsCoverExactWireCommandsAndNeverClaimABoot() {
        for (c in listOf("reboot","reboot-recovery","reboot-bootloader","reboot-fastboot")) assertNotNull(fastbootRebootTitle(c))
        assertEquals(fastbootRebootTitle("reboot-recovery"), fastbootRebootTitle("reboot:recovery"))
        assertEquals(fastbootRebootTitle("reboot-bootloader"), fastbootRebootTitle("reboot:bootloader"))
        assertEquals(fastbootRebootTitle("reboot-fastboot"), fastbootRebootTitle("reboot:fastboot"))
        assertEquals("Reboot to EDL", lang("en").fastbootOperationTitle("reboot-edl"))
        assertEquals("Перезагрузка в Recovery", lang("ru").getString(fastbootRebootTitle("reboot-recovery")!!))
        for (c in listOf("getvar:reboot", "oem reboot", "reboot-recovery x")) assertNull(fastbootRebootTitle(c))
        assertTrue(lang("ru").getString(R.string.op_reboot_accepted).contains("Загрузка не проверена"))
        assertEquals("Fastboot: getvar:product", lang("en").fastbootOperationTitle("getvar:product"))
        assertEquals("Fastboot command", lang("en").fastbootOperationTitle("oem auth never-log-this-value"))
    }
}
