package cc.bzcom.ledstripcontroller

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LedProtocolTest {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    private fun holdResponse(start: Int, vararg values: Int): ByteArray {
        val body = listOf(start, values.size, *values.toTypedArray()).flatMap { listOf(it shr 8, it and 0xFF) }
        return LedProtocol.frame(LedProtocol.FUNC_READ_HOLD, bytes(*body.toIntArray()))
    }

    @Test
    fun crc_matchesStandardModbusVector() {
        // Modbus "01 03 00 00 00 0A" carries CRC bytes C5 CD on the wire.
        assertEquals(0xC5CD, LedProtocol.crc16(bytes(1, 3, 0, 0, 0, 0x0A)))
    }

    @Test
    fun writeLedCount_encodesRegister18BigEndian() {
        val frame = LedProtocol.writeSingle(LedProtocol.REG_LED_COUNT, 300)
        assertArrayEquals(bytes(8, 1, 0x06, 0, 18, 0x01, 0x2C), frame.copyOf(7))
        assertEquals(9, frame.size)
        assertEquals(LedProtocol.crc16(frame.copyOfRange(1, 7)), LedProtocol.word(frame, 7))
    }

    @Test
    fun writeMulti_hasQuantityAndByteCount() {
        val frame = LedProtocol.writeMulti(32, intArrayOf(0x00FF, 0x1234))
        assertArrayEquals(bytes(13, 1, 0x10, 0, 32, 0, 2, 4, 0, 0xFF, 0x12, 0x34), frame.copyOf(12))
    }

    @Test
    fun paddedFrames_keepTheirOriginalLayout() {
        assertArrayEquals(bytes(10, 1, 0x33, 0, 0, 1, 1, 0, 0), LedProtocol.writeBit(0, 1, 1).copyOf(9))
        assertArrayEquals(bytes(10, 1, 0x80, 0, 0x12, 0x34, 0x56, 0, 0), LedProtocol.otaStart(0x123456).copyOf(9))
    }

    @Test
    fun largestFramesSentByTheApp_fitTheLengthByte() {
        assertEquals(170, LedProtocol.writeMulti(32, IntArray(80)).size)
        assertEquals(241, LedProtocol.otaData(ByteArray(236)).size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun oversizedFrame_isRejected() {
        LedProtocol.writeMulti(32, IntArray(130))
    }

    @Test
    fun parseRegisters_usesAddressFromTheResponse() {
        val block = LedProtocol.parseRegisters(holdResponse(LedProtocol.REG_LED_COUNT, 144))!!
        assertEquals(LedProtocol.REG_LED_COUNT, block.start)
        assertArrayEquals(intArrayOf(144), block.values)
    }

    @Test
    fun parseRegisters_rejectsWriteEchoAndQuantityMismatch() {
        assertNull(LedProtocol.parseRegisters(LedProtocol.writeSingle(18, 144)))
        assertNull(LedProtocol.parseRegisters(LedProtocol.frame(0x03, bytes(0, 18, 0, 2, 0, 1))))
    }

    @Test
    fun assembler_joinsFragmentsAndSplitsCoalescedFrames() {
        val a = holdResponse(0, 1, 2, 3)
        val b = holdResponse(18, 60)
        val assembler = FrameAssembler()
        assertTrue(assembler.append(a.copyOf(5)).isEmpty())
        val frames = assembler.append(a.copyOfRange(5, a.size) + b)
        assertEquals(2, frames.size)
        assertArrayEquals(a, frames[0])
        assertArrayEquals(b, frames[1])
    }

    @Test
    fun assembler_recoversAfterCorruptFrame() {
        val good = holdResponse(18, 60)
        val bad = good.copyOf().also { it[7] = 9 }
        val assembler = FrameAssembler()
        assertTrue(assembler.append(bad).isEmpty())
        assertEquals(1, assembler.append(good).size)
        assertTrue(assembler.append(bytes(0, 0)).isEmpty())
        assertEquals(1, assembler.append(good).size)
    }

    @Test
    fun assembler_resetDropsPartialFrameFromOldConnection() {
        val good = holdResponse(18, 60)
        val assembler = FrameAssembler()
        assembler.append(good.copyOf(4))
        assembler.reset()
        assertEquals(1, assembler.append(good).size)
    }

    @Test
    fun ledCount_acceptsOnlyTheAgreedRange() {
        listOf(1, 120, 300).forEach { assertTrue(LedCount.isValid(it)) }
        // 0 is also what firmware without the register reports.
        listOf(-1, 0, 301, 65535).forEach { assertFalse(LedCount.isValid(it)) }
    }

    @Test
    fun ledCount_parseRejectsBadInput() {
        assertEquals(144, LedCount.parse("144"))
        listOf("", "0", "301", "-5", "12a", "99999999999").forEach { assertNull(LedCount.parse(it)) }
    }

    @Test
    fun christmasMode_isWrittenToRegister1() {
        assertArrayEquals(bytes(8, 1, 0x06, 0, 1, 0, 14), LedProtocol.writeSingle(1, 14).copyOf(7))
    }

    @Test
    fun otaAbort_hasNoBody() {
        val frame = LedProtocol.otaAbort()
        assertArrayEquals(bytes(4, 1, 0x83), frame.copyOf(3))
        assertEquals(5, frame.size)
    }

    @Test
    fun pixelColours_surviveReadingAndSendingUnchanged() {
        for (v in 0..255) {
            val (high, low) = LedProtocol.pixelRegisters(v / 255f, (255 - v) / 255f, v / 255f)
            assertEquals(v, high)
            assertEquals(((255 - v) shl 8) or v, low)
        }
    }
}
