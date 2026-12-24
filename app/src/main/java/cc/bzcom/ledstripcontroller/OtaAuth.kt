package cc.bzcom.ledstripcontroller

import java.math.BigInteger
import java.security.MessageDigest
import java.security.interfaces.ECPublicKey

/**
 * What the firmware needs to accept an update from this phone (src/ota_auth.h in esp-rgb2).
 * Pure Kotlin so it can be unit tested; the key itself lives in [OtaKeyStore].
 */
object OtaAuth {
    const val VERSION = 1
    const val KEY_ID_SIZE = 8
    const val NONCE_SIZE = 16

    // Values in the reply to OTA_ENROLL
    const val ENROLL_APPROVED = 1
    const val ENROLL_PRESS_BUTTON = 2

    private const val COORDINATE_SIZE = 32
    private val SIGN_PREFIX = "LEDSTRIP-OTA-1".toByteArray(Charsets.US_ASCII)

    fun sha256(data: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(data)

    /** Uncompressed point: 0x04, X, Y. */
    fun encodePublicKey(key: ECPublicKey): ByteArray =
        byteArrayOf(4) + fixedSize(key.w.affineX) + fixedSize(key.w.affineY)

    fun keyId(publicKey: ByteArray): ByteArray = sha256(publicKey).copyOf(KEY_ID_SIZE)

    /** The bytes to sign. The nonce makes every signature good for one update only. */
    fun message(nonce: ByteArray, size: Int, imageHash: ByteArray): ByteArray =
        SIGN_PREFIX + nonce + ByteArray(4) { (size ushr (24 - it * 8)).toByte() } + imageHash

    /** Android signs in DER (SEQUENCE of two INTEGERs); the firmware wants r and s, 32 bytes each. */
    fun rawSignature(der: ByteArray): ByteArray {
        // A P-256 signature is at most 72 bytes, so every length fits in one byte.
        require(der.size in 8..72 && der[0].toInt() == 0x30 && der[1].toInt() == der.size - 2) { "Bad signature" }
        var pos = 2
        fun integer(): ByteArray {
            require(pos + 2 <= der.size && der[pos].toInt() == 0x02) { "Bad signature" }
            val end = pos + 2 + der[pos + 1]
            require(end in pos + 3..der.size) { "Bad signature" }
            return fixedSize(BigInteger(der.copyOfRange(pos + 2, end))).also { pos = end }
        }
        val raw = integer() + integer()
        require(pos == der.size) { "Bad signature" }
        return raw
    }

    private fun fixedSize(value: BigInteger): ByteArray {
        require(value.signum() >= 0 && value.bitLength() <= COORDINATE_SIZE * 8) { "Number out of range" }
        // toByteArray() drops leading zeros and may add one for the sign.
        val bytes = value.toByteArray().takeLast(COORDINATE_SIZE).toByteArray()
        return ByteArray(COORDINATE_SIZE - bytes.size) + bytes
    }
}

/** The firmware's reply to OTA_CHALLENGE. */
class OtaChallenge(val version: Int, val trusted: Boolean, val nonce: ByteArray)

enum class OtaStep { CHECKING, WAITING_FOR_BUTTON, SENDING, VERIFYING }

enum class OtaResult {
    SUCCESS,
    NOT_CONNECTED,
    /** The phone could not create or use its signing key. */
    KEY_ERROR,
    /** The device speaks a newer version of the update protocol. */
    UNSUPPORTED_DEVICE,
    /** Nobody pressed the BOOT button in time. */
    NOT_APPROVED,
    /** The device refused to start. */
    REFUSED,
    TRANSFER_FAILED,
    /** Everything was sent but the device did not confirm the image. */
    NOT_CONFIRMED,
}
