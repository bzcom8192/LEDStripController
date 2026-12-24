package cc.bzcom.ledstripcontroller

import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OtaAuthTest {
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val keyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec("secp256r1"))
        generateKeyPair()
    }
    private val params = (keyPair.public as ECPublicKey).params

    private fun publicKey(x: BigInteger, y: BigInteger) =
        KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(ECPoint(x, y), params)) as ECPublicKey

    // The firmware's testSharedVector() checks the same key, message and signature.
    private val vectorKey = hex(
        "04d2fdca9c78968ba8d220e1b62d07c89891fe0b65a3a5b7201399e364fa5deea" +
            "513bd2162426436487036d1b8ce43b3846b2459e505dd57898fa5d30c86b20d77"
    )
    private val vectorDer = hex(
        "3045022037f6c4b6fa68d7d044a67d864d792bb02822e4ad50701430e898edf88350d1a" +
            "f022100990945ef23383c66f179def1eed8f9e996c20575c4ef0488e07f0b91f78f4dd6"
    )
    private val vectorRaw = hex(
        "37f6c4b6fa68d7d044a67d864d792bb02822e4ad50701430e898edf88350d1af" +
            "990945ef23383c66f179def1eed8f9e996c20575c4ef0488e07f0b91f78f4dd6"
    )
    private val vectorImage = ByteArray(1000) { (it * 7).toByte() }
    private val vectorNonce = ByteArray(16) { it.toByte() }

    @Test
    fun sharedVector_messageAndSignatureMatchTheFirmware() {
        val key = publicKey(BigInteger(1, vectorKey.copyOfRange(1, 33)), BigInteger(1, vectorKey.copyOfRange(33, 65)))
        assertArrayEquals(vectorKey, OtaAuth.encodePublicKey(key))
        assertArrayEquals(hex("d342b5ae47d84903"), OtaAuth.keyId(vectorKey))
        assertArrayEquals(vectorRaw, OtaAuth.rawSignature(vectorDer))

        val verifier = Signature.getInstance("SHA256withECDSA").apply { initVerify(key) }
        verifier.update(OtaAuth.message(vectorNonce, 1000, OtaAuth.sha256(vectorImage)))
        assertTrue(verifier.verify(vectorDer))
    }

    @Test
    fun message_hasPrefixNonceSizeAndHash() {
        val hash = ByteArray(32) { 0x55 }
        val message = OtaAuth.message(vectorNonce, 0x01020304, hash)
        assertArrayEquals("LEDSTRIP-OTA-1".toByteArray() + vectorNonce + byteArrayOf(1, 2, 3, 4) + hash, message)
    }

    @Test
    fun rawSignature_keepsLeadingZerosOfRealSignatures() {
        // r or s is shorter than 32 bytes in about 1 of 128 signatures.
        val signer = Signature.getInstance("SHA256withECDSA")
        repeat(600) { i ->
            signer.initSign(keyPair.private)
            signer.update(i.toByte())
            val der = signer.sign()
            val raw = OtaAuth.rawSignature(der)
            assertEquals(64, raw.size)
            val rLength = der[3].toInt()
            assertEquals(BigInteger(der.copyOfRange(4, 4 + rLength)), BigInteger(1, raw.copyOf(32)))
            assertEquals(BigInteger(der.copyOfRange(6 + rLength, der.size)), BigInteger(1, raw.copyOfRange(32, 64)))
        }
    }

    @Test
    fun rawSignature_padsShortNumbers() {
        val raw = OtaAuth.rawSignature(hex("3006020101020102"))
        assertArrayEquals(ByteArray(31) + byteArrayOf(1) + ByteArray(31) + byteArrayOf(2), raw)
    }

    @Test
    fun rawSignature_rejectsMalformedInput() {
        listOf(
            "", "3006", "3106020101020102", "3007020101020102", "3006030101020102", "3006020501020102",
            "3006020001020102", "30060201010201", "300802010102010200ff", "30060201ff020102"
        ).forEach { text ->
            assertThrows(text, IllegalArgumentException::class.java) { OtaAuth.rawSignature(hex(text)) }
        }
    }

    @Test
    fun encodePublicKey_isAlways65Bytes() {
        val generator = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }
        repeat(300) {
            val key = generator.generateKeyPair().public as ECPublicKey
            val encoded = OtaAuth.encodePublicKey(key)
            assertEquals(65, encoded.size)
            assertEquals(4, encoded[0].toInt())
            assertEquals(key.w.affineX, BigInteger(1, encoded.copyOfRange(1, 33)))
            assertEquals(key.w.affineY, BigInteger(1, encoded.copyOfRange(33, 65)))
        }
    }

    @Test
    fun signedStart_layoutAndSizeFitOnePacket() {
        val hash = OtaAuth.sha256(vectorImage)
        val frame = LedProtocol.otaStart(0x123456, hash, vectorRaw)
        assertEquals(105, frame.size)
        assertArrayEquals(byteArrayOf(104, 1, 0x80.toByte(), 0, 0x12, 0x34, 0x56), frame.copyOf(7))
        assertArrayEquals(hash, frame.copyOfRange(7, 39))
        assertArrayEquals(vectorRaw, frame.copyOfRange(39, 103))
        // The firmware tells the two start frames apart by length.
        assertEquals(11, LedProtocol.otaStartLegacy(0x123456).size)
    }

    @Test
    fun challengeAndEnroll_haveTheSizesTheFirmwareChecks() {
        val challenge = LedProtocol.otaChallenge(OtaAuth.keyId(vectorKey))
        assertEquals(LedProtocol.FUNC_OTA_CHALLENGE, LedProtocol.function(challenge))
        assertEquals(1 + 4 + 8, challenge.size)
        val enroll = LedProtocol.otaEnroll(vectorKey)
        assertEquals(LedProtocol.FUNC_OTA_ENROLL, LedProtocol.function(enroll))
        assertEquals(1 + 4 + 65, enroll.size)
    }

    @Test
    fun parseChallenge_readsTrustAndNonce() {
        fun reply(vararg head: Byte, nonce: ByteArray = vectorNonce) =
            LedProtocol.frame(LedProtocol.FUNC_OTA_CHALLENGE, head + nonce)

        val trusted = LedProtocol.parseChallenge(reply(1, 1))!!
        assertTrue(trusted.trusted)
        assertArrayEquals(vectorNonce, trusted.nonce)
        assertFalse(LedProtocol.parseChallenge(reply(1, 0))!!.trusted)

        assertNull(LedProtocol.parseChallenge(reply(1, 1, nonce = ByteArray(15))))
        assertNull(LedProtocol.parseChallenge(LedProtocol.otaAbort()))
        // A future version still parses, so the app can say "update the app".
        assertEquals(2, LedProtocol.parseChallenge(reply(2, 0, nonce = ByteArray(40)))!!.version)
        assertNotNull(LedProtocol.parseChallenge(reply(2, 0, nonce = ByteArray(0))))
    }

    @Test
    fun otaValue_readsShortRepliesOnly() {
        val approved = LedProtocol.frame(LedProtocol.FUNC_OTA_ENROLL, byteArrayOf(0, 0, 0, 1))
        assertEquals(OtaAuth.ENROLL_APPROVED, LedProtocol.otaValue(approved))
        assertNull(LedProtocol.otaValue(LedProtocol.otaAbort()))
    }
}
