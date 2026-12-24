package cc.bzcom.ledstripcontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceSettingsTest {
    private val red = LedColor(255, 0, 0)
    private val teal = LedColor(1, 128, 254)
    private val settings = IntArray(18).also {
        it[4] = red.highRegister; it[5] = red.lowRegister
        it[7] = teal.highRegister; it[8] = teal.lowRegister
    }

    @Test
    fun color_survivesTheRegisterFormat() {
        assertEquals(0x80FE, teal.lowRegister)
        assertEquals(teal, LedColor.fromRegisters(teal.highRegister, teal.lowRegister))
        assertEquals(teal, LedColor.fromRegisters(0xAB00 or teal.highRegister, teal.lowRegister))
    }

    @Test
    fun switchingStaticMode_switchesTheColor() {
        val colors = EditColors().loadedFrom(settings)
        assertEquals(red, colors.forMode(LedMode.STATIC1))
        assertEquals(teal, colors.forMode(LedMode.STATIC2))

        val edited = colors.withColor(LedMode.STATIC1, LedColor(9, 9, 9))
        assertEquals(teal, edited.forMode(LedMode.STATIC2))
        assertEquals(LedColor(9, 9, 9), edited.forMode(LedMode.STATIC1))
    }

    @Test
    fun brush_isKeptWhenSettingsAreReadAgain() {
        assertEquals(red, EditColors().loadedFrom(settings).forMode(LedMode.CUSTOM_PIXELS))
        val painted = EditColors().withColor(LedMode.CUSTOM_PIXELS, teal).loadedFrom(settings)
        assertEquals(teal, painted.forMode(LedMode.CUSTOM_PIXELS))
        assertEquals(red, painted.forMode(LedMode.STATIC1))
    }

    @Test
    fun picture_isCompleteOnlyWhenEveryLedArrived() {
        val load = PictureLoad()
        assertEquals(listOf(0..19, 20..39, 40..49), load.missingBlocks(50))
        (0..49).filter { it !in 20..39 }.forEach { assertTrue(load.markReceived(it)) }
        assertFalse(load.isComplete(50))
        assertEquals(listOf(20..39), load.missingBlocks(50)) // only the lost block is read again
        (20..39).forEach(load::markReceived)
        assertTrue(load.isComplete(50))
        assertTrue(load.missingBlocks(50).isEmpty())
        assertFalse(load.markReceived(0)) // a late second reply must not undo edits
    }

    @Test
    fun picture_needsNewLedsAfterTheCountGrows() {
        val load = PictureLoad()
        (0..59).forEach(load::markReceived)
        assertFalse(load.isComplete(100))
        load.shrinkTo(30)
        assertTrue(load.isComplete(30))
        assertFalse(load.isComplete(60))
        load.reset()
        assertFalse(load.isComplete(1))
    }

    @Test
    fun firmwareFile_isRecognisedByItsModelName() {
        val model = FirmwareFile.MODEL.toByteArray()
        assertTrue(FirmwareFile.isForThisStrip(ByteArray(500) { 0xE9.toByte() } + model + ByteArray(9)))
        assertTrue(FirmwareFile.isForThisStrip(ByteArray(3) + model))
        assertFalse(FirmwareFile.isForThisStrip(ByteArray(500) + model.copyOf(model.size - 1)))
        assertFalse(FirmwareFile.isForThisStrip(ByteArray(0)))
        assertFalse(FirmwareFile.isForThisStrip(ByteArray(5)))
    }

    @Test
    fun otaMinMtu_leavesRoomForAWholeChunk() {
        assertEquals(244, LedProtocol.OTA_MIN_MTU)
        assertEquals(LedProtocol.OTA_MIN_MTU - 3, LedProtocol.otaData(ByteArray(LedProtocol.OTA_CHUNK_BYTES)).size)
    }
}
