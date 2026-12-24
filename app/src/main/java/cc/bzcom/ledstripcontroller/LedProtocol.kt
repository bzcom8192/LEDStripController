package cc.bzcom.ledstripcontroller

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/** Wire protocol shared with the esp-rgb2 firmware. Pure Kotlin so it can be unit tested. */
object LedProtocol {
    const val DEVICE_ID = 1

    const val FUNC_READ_HOLD = 0x03
    const val FUNC_READ_INPUT = 0x04
    const val FUNC_WRITE_SINGLE = 0x06
    const val FUNC_WRITE_MULTI = 0x10
    const val FUNC_WRITE_BIT = 0x33
    const val FUNC_OTA_START = 0x80
    const val FUNC_OTA_DATA = 0x81
    const val FUNC_OTA_END = 0x82
    const val FUNC_OTA_ABORT = 0x83

    /** Status registers the app polls. Every firmware version has all of them; unused ones are 0. */
    const val INPUT_POLL_COUNT = 8
    const val INPUT_MODE_COUNT = 6

    /** Firmware bytes per OTA chunk. */
    const val OTA_CHUNK_BYTES = 236

    /**
     * Smallest MTU a chunk fits: length, id, function and CRC take 5 bytes, the write itself 3.
     * Android cuts off longer writes without a word.
     */
    const val OTA_MIN_MTU = OTA_CHUNK_BYTES + 5 + 3

    const val REG_LED_COUNT = 18
    const val REG_CUSTOM_PIXELS = 32

    fun crc16(data: ByteArray, length: Int = data.size): Int {
        var crc = 0xFFFF
        for (i in 0 until length) {
            crc = crc xor (data[i].toInt() and 0xFF)
            repeat(8) {
                crc = if (crc and 0x0001 != 0) (crc shr 1) xor 0xA001 else crc shr 1
            }
        }
        return ((crc and 0xFF) shl 8) or ((crc shr 8) and 0xFF)
    }

    /** [length][id][func][body...][crc hi][crc lo] */
    fun frame(func: Int, body: ByteArray): ByteArray {
        val payload = byteArrayOf(DEVICE_ID.toByte(), func.toByte()) + body
        require(payload.size + 2 <= 255) { "Frame too long: ${payload.size + 2}" }
        val crc = crc16(payload)
        return byteArrayOf((payload.size + 2).toByte()) + payload +
            byteArrayOf((crc shr 8).toByte(), crc.toByte())
    }

    fun readHold(start: Int, quantity: Int) = frame(FUNC_READ_HOLD, words(start, quantity))
    fun readInput(start: Int, quantity: Int) = frame(FUNC_READ_INPUT, words(start, quantity))
    fun writeSingle(address: Int, value: Int) = frame(FUNC_WRITE_SINGLE, words(address, value))

    fun writeMulti(start: Int, values: IntArray) = frame(
        FUNC_WRITE_MULTI,
        words(start, values.size) + byteArrayOf((values.size * 2).toByte()) + words(*values)
    )

    // Two trailing zero bytes are what this app has always sent; the firmware ignores them.
    fun writeBit(address: Int, bitPos: Int, bitVal: Int) = frame(
        FUNC_WRITE_BIT, words(address) + byteArrayOf(bitPos.toByte(), bitVal.toByte(), 0, 0)
    )

    // Same here: the firmware reads the 4 size bytes and ignores the padding.
    fun otaStart(size: Int) = frame(FUNC_OTA_START, words(size ushr 16, size, 0))
    fun otaData(data: ByteArray) = frame(FUNC_OTA_DATA, data)
    fun otaEnd() = frame(FUNC_OTA_END, ByteArray(0))
    fun otaAbort() = frame(FUNC_OTA_ABORT, ByteArray(0))

    /** Registers carried by a read response, or null if [frame] is not a well-formed one. */
    fun parseRegisters(frame: ByteArray): RegisterBlock? {
        if (frame.size < 9) return null
        val func = frame[2].toInt() and 0xFF
        if (func != FUNC_READ_HOLD && func != FUNC_READ_INPUT) return null
        val quantity = word(frame, 5)
        if (quantity == 0 || frame.size != 9 + quantity * 2) return null
        return RegisterBlock(func, word(frame, 3), IntArray(quantity) { word(frame, 7 + it * 2) })
    }

    /** Two registers per LED: R in the low byte, then G (high) and B (low). Channels are 0..1. */
    fun pixelRegisters(red: Float, green: Float, blue: Float): Pair<Int, Int> =
        channel(red) to ((channel(green) shl 8) or channel(blue))

    // Rounded: cutting off the fraction would darken some values by one on every read and send.
    private fun channel(value: Float) = (value * 255f).roundToInt().coerceIn(0, 255)

    fun word(data: ByteArray, index: Int): Int =
        ((data[index].toInt() and 0xFF) shl 8) or (data[index + 1].toInt() and 0xFF)

    private fun words(vararg values: Int): ByteArray {
        val out = ByteArray(values.size * 2)
        values.forEachIndexed { i, v ->
            out[i * 2] = (v shr 8).toByte()
            out[i * 2 + 1] = v.toByte()
        }
        return out
    }
}

class RegisterBlock(val func: Int, val start: Int, val values: IntArray)

/** Rebuilds length-prefixed frames from BLE notifications and drops the ones with a bad CRC. */
class FrameAssembler {
    private val buffer = ByteArrayOutputStream()

    fun reset() = buffer.reset()

    fun append(chunk: ByteArray): List<ByteArray> {
        buffer.write(chunk, 0, chunk.size)
        val data = buffer.toByteArray()
        val frames = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < data.size) {
            val total = (data[pos].toInt() and 0xFF) + 1
            // Smallest frame is id + func + crc. Anything else means we lost sync.
            if (total < 5) return resync(frames)
            if (data.size - pos < total) break
            val frame = data.copyOfRange(pos, pos + total)
            val payload = frame.copyOfRange(1, total - 2)
            if (LedProtocol.crc16(payload) != LedProtocol.word(frame, total - 2)) return resync(frames)
            frames += frame
            pos += total
        }
        buffer.reset()
        buffer.write(data, pos, data.size - pos)
        return frames
    }

    private fun resync(frames: List<ByteArray>): List<ByteArray> {
        buffer.reset()
        return frames
    }
}

/** LED-count limits. Must match LED_COUNT_MIN/MAX in the firmware's src/led_config.h. */
object LedCount {
    const val MIN = 1
    const val MAX = 300
    const val LEGACY = 120 // fixed count in firmware without the register

    fun isValid(count: Int) = count in MIN..MAX

    fun parse(text: String): Int? = text.toIntOrNull()?.takeIf(::isValid)
}
