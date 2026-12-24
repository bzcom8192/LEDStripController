package cc.bzcom.ledstripcontroller

/** A colour as the device stores it: R in the low byte of the first register, then G (high) and B (low). */
data class LedColor(val r: Int, val g: Int, val b: Int) {
    val highRegister get() = r
    val lowRegister get() = (g shl 8) or b

    companion object {
        val BLACK = LedColor(0, 0, 0)

        fun fromRegisters(high: Int, low: Int) = LedColor(high and 0xFF, (low shr 8) and 0xFF, low and 0xFF)
    }
}

/**
 * The colours the sliders edit: Static 1, Static 2 and the brush for custom pixels each have their
 * own, so picking another mode can never send the colour of the previous one.
 */
data class EditColors(
    val static1: LedColor = LedColor.BLACK,
    val static2: LedColor = LedColor.BLACK,
    val brush: LedColor = LedColor.BLACK
) {
    fun forMode(mode: Int) = when (mode) {
        LedMode.STATIC1 -> static1
        LedMode.STATIC2 -> static2
        else -> brush
    }

    fun withColor(mode: Int, color: LedColor) = when (mode) {
        LedMode.STATIC1 -> copy(static1 = color)
        LedMode.STATIC2 -> copy(static2 = color)
        else -> copy(brush = color)
    }

    /** Takes over both static colours from the device's settings. An unused brush starts with Static 1. */
    fun loadedFrom(settings: IntArray): EditColors {
        val first = LedColor.fromRegisters(settings[4], settings[5])
        return EditColors(first, LedColor.fromRegisters(settings[7], settings[8]), if (brush == LedColor.BLACK) first else brush)
    }
}

/**
 * Which LEDs of the stored custom picture have been received since connecting. Sending the picture
 * back before all of them have arrived would overwrite the missing ones with black.
 */
class PictureLoad {
    private val received = mutableSetOf<Int>()

    fun reset() = received.clear()

    /** LEDs from [count] on are gone. If they come back, they have to be read again. */
    fun shrinkTo(count: Int) {
        received.removeAll { it >= count }
    }

    /** False if this LED had already arrived. */
    fun markReceived(led: Int): Boolean = received.add(led)

    fun isComplete(count: Int) = (0 until count).all { it in received }

    /** The blocks that still have to be read. */
    fun missingBlocks(count: Int): List<IntRange> =
        (0 until count step BLOCK_LEDS)
            .map { it until minOf(it + BLOCK_LEDS, count) }
            .filter { block -> block.any { it !in received } }

    companion object {
        const val BLOCK_LEDS = 20
    }
}

/** Protects against picking the wrong file. This is no security check. */
object FirmwareFile {
    /** Model name from the firmware's src/version.h; every image of this project contains it. */
    const val MODEL = "ESP32C3-LED-AudioBLE"

    fun isForThisStrip(file: ByteArray): Boolean {
        val model = MODEL.toByteArray(Charsets.US_ASCII)
        return (0..file.size - model.size).any { start -> model.indices.all { file[start + it] == model[it] } }
    }
}
