package cc.bzcom.ledstripcontroller

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec

/**
 * This phone's update-signing key. Android Keystore creates it on the phone and never hands out
 * the private part. Uninstalling the app deletes it; the strip then has to approve the phone again.
 */
object OtaKeyStore {
    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "ota-signing"

    /** Creates the key on first use. Slow, and throws if the Keystore fails: not for the main thread. */
    @Synchronized
    fun publicKey(): ByteArray {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val key = store.getCertificate(ALIAS)?.publicKey ?: generate()
        return OtaAuth.encodePublicKey(key as ECPublicKey)
    }

    /** Signs [message] and returns the raw 64-byte form the firmware expects. */
    fun sign(message: ByteArray): ByteArray {
        val store = KeyStore.getInstance(PROVIDER).apply { load(null) }
        val signature = Signature.getInstance("SHA256withECDSA")
        signature.initSign(store.getKey(ALIAS, null) as PrivateKey)
        signature.update(message)
        return OtaAuth.rawSignature(signature.sign())
    }

    private fun generate() = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER).run {
        initialize(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .build()
        )
        generateKeyPair().public
    }
}
