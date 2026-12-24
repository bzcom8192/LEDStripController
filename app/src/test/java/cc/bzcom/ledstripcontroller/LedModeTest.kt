package cc.bzcom.ledstripcontroller

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LedModeTest {
    @Test
    fun existingModes_keepTheirNumbers() {
        assertTrue(LedMode.NAMES[0].contains("Rainbow"))
        assertTrue(LedMode.NAMES[10].contains("Mix Waves"))
        assertTrue(LedMode.NAMES[LedMode.STATIC1].contains("Static 1"))
        assertTrue(LedMode.NAMES[LedMode.STATIC2].contains("Static 2"))
        assertTrue(LedMode.NAMES[LedMode.CUSTOM_PIXELS].contains("Custom"))
    }

    @Test
    fun christmasModes_areAppendedInFirmwareOrder() {
        assertEquals(17, LedMode.NAMES.size)
        assertTrue(LedMode.NAMES[14].contains("Gold"))
        assertTrue(LedMode.NAMES[15].contains("Vintage"))
        assertTrue(LedMode.NAMES[16].contains("Candy"))
    }

    @Test
    fun firmware011_hasOnlyTheOldModes() {
        // Status block of 0.1.1: register 6 is unused and reads 0.
        val count = LedMode.countFrom(intArrayOf(3, 100, 0, 1, 0, 0, 0, 0))
        assertEquals(LedMode.LEGACY_COUNT, count)
        assertTrue(LedMode.isSupported(LedMode.CUSTOM_PIXELS, count))
        (14..16).forEach { assertFalse(LedMode.isSupported(it, count)) }
    }

    @Test
    fun newFirmware_supportsEveryMode() {
        val count = LedMode.countFrom(intArrayOf(14, 100, 0, 1, 0, 0, 17, 0))
        LedMode.NAMES.indices.forEach { assertTrue(LedMode.isSupported(it, count)) }
    }

    @Test
    fun shortStatusBlock_countsAsOldFirmware() {
        assertEquals(LedMode.LEGACY_COUNT, LedMode.countFrom(IntArray(6)))
    }

    @Test
    fun modesUnknownToThisApp_areNamedButNotOffered() {
        assertEquals("Unknown (17)", LedMode.name(17))
        assertEquals("Unknown (-1)", LedMode.name(-1))
        assertFalse(LedMode.isSupported(17, 20))
        assertFalse(LedMode.isSupported(-1, 20))
    }
}
