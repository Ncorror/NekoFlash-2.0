package ru.forum.adbfastboottool

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FlashFormPolicyTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun missingSlotVariableAloneDoesNotIdentifyAOnly() {
        assertFalse(FlashFormPolicy.confirmedAOnly(null, null))
        assertFalse(FlashFormPolicy.confirmedAOnly(FastbootProtocol.DeviceDiagnostics(product = "other", slotCount = "FAIL"), null))
        assertTrue(FlashFormPolicy.confirmedAOnly(FastbootProtocol.DeviceDiagnostics(product = "vayu"), null))
        assertTrue(FlashFormPolicy.confirmedAOnly(FastbootProtocol.DeviceDiagnostics(product = "other", slotCount = "0"), null))
    }

    @Test fun positiveCurrentSlotOrMultiSlotEvidenceWinsOverLegacyProduct() {
        val known = FastbootProtocol.DeviceDiagnostics(product = "vayu", slotCount = "1")
        assertFalse(FlashFormPolicy.confirmedAOnly(known.copy(currentSlot = "b"), null))
        assertFalse(FlashFormPolicy.confirmedAOnly(known.copy(slotCount = "2", isUserspace = "yes"), null))
        assertFalse(FlashFormPolicy.confirmedAOnly(known.copy(slotSuffix = "_a"), null))
    }

    @Test fun pickerReportsHeaderFormatAndActualSizeNotTheExtension() {
        val examples = listOf(
            byteArrayOf(0x3a, 0xff.toByte(), 0x26, 0xed.toByte(), 0, 0, 0, 0) to SelectedImageFormat.ANDROID_SPARSE,
            "ANDROID!".toByteArray() to SelectedImageFormat.ANDROID_BOOT,
            "VNDRBOOT".toByteArray() to SelectedImageFormat.VENDOR_BOOT,
            byteArrayOf(0x3a) to SelectedImageFormat.RAW
        )
        for ((bytes, expected) in examples) {
            val file = File(folder.root, "unchanged-name.img").apply { writeBytes(bytes) }
            var format: SelectedImageFormat? = null
            val checked = FirmwareSelection.from(FirmwareSource.WorkspaceFile(file)).verify(inspectFormat = { format = it })
            assertEquals(expected, format)
            assertEquals(bytes.size.toLong(), checked.expectedSizeBytes)
        }
    }
}
