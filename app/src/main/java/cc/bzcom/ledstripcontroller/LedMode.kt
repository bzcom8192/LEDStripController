package cc.bzcom.ledstripcontroller

/**
 * Animation modes. The position in [NAMES] is the number the firmware saves and reports, so only
 * ever append. Must match enum Mode in the firmware's src/led_config.h.
 */
object LedMode {
    const val STATIC1 = 11
    const val STATIC2 = 12
    const val CUSTOM_PIXELS = 13

    /** Modes in firmware 0.1.1 and older, which does not report how many it has. */
    const val LEGACY_COUNT = 14

    val NAMES = listOf(
        "รุ้งวน (Rainbow)",
        "ดาวหาง (Comet)",
        "คลื่น (Waves)",
        "ปัดสี (Color Wipe)",
        "กวาดเร็ว (Fast Sweep)",
        "ดาวหางคู่ (Dual Comet)",
        "ฝนดาวตก (Meteor)",
        "พัลส์ (Pulse)",
        "เรดาร์ (Radar)",
        "สเปกตรัม (Spectrum)",
        "ผสมคลื่น (Mix Waves)",
        "สีคงที่ 1 (Static 1)",
        "สีคงที่ 2 (Static 2)",
        "กำหนดสีเอง (Custom)",
        "คริสต์มาส ทองระยิบ (Gold Twinkle)",
        "คริสต์มาส ไฟหลากสีวินเทจ (Vintage)",
        "คริสต์มาส แคนดี้แดงขาว (Candy Cane)",
    )

    fun name(mode: Int) = NAMES.getOrNull(mode) ?: "Unknown ($mode)"

    /** Number of modes the device has, from the first registers of its status block. */
    fun countFrom(inputRegisters: IntArray): Int =
        inputRegisters.getOrNull(LedProtocol.INPUT_MODE_COUNT)?.takeIf { it > 0 } ?: LEGACY_COUNT

    /**
     * Older firmware accepts and saves a mode it does not have and then shows nothing, so the app
     * must not send one.
     */
    fun isSupported(mode: Int, deviceModeCount: Int) = mode in NAMES.indices && mode < deviceModeCount
}
