// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.database

import android.util.Base64
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.security.AlgorithmParameters
import java.security.InvalidAlgorithmParameterException
import java.security.InvalidKeyException
import java.security.Key
import java.security.Provider
import java.security.SecureRandom
import java.security.Security
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.Cipher
import javax.crypto.CipherSpi
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals

/**
 * Pins the AES-GCM clipboard codec. Robolectric has no AndroidKeyStore, so most tests use a
 * software key. A software key takes an IV from the caller and a Keystore key does not, which hid
 * that no clip was ever encrypted on a device: [KeystoreLikeKey] refuses one as the Keystore does.
 */
@RunWith(RobolectricTestRunner::class)
class GcmCodecTest {

    private fun softwareKey(): SecretKey =
        KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun roundTripsIncludingUnicode() {
        val key = softwareKey()
        val plain = "secret clip 😀 — symbols & \"quotes\"\nnewline"
        assertEquals(plain, GcmCodec.decrypt(key, GcmCodec.encrypt(key, plain)))
    }

    @Test
    fun sameInputProducesDifferentCiphertext() {
        // Random per-call IV → identical plaintext must not yield identical ciphertext.
        val key = softwareKey()
        assertNotEquals(GcmCodec.encrypt(key, "repeat"), GcmCodec.encrypt(key, "repeat"))
    }

    @Test
    fun tamperedCiphertextIsRejected() {
        val key = softwareKey()
        val raw = Base64.decode(GcmCodec.encrypt(key, "important"), Base64.NO_WRAP)
        raw[raw.size - 1] = (raw[raw.size - 1] + 1).toByte() // corrupt the GCM authentication tag
        assertFailsWith<DamagedClipException> { GcmCodec.decrypt(key, Base64.encodeToString(raw, Base64.NO_WRAP)) }
    }

    @Test
    fun wrongKeyIsRejected() {
        val encoded = GcmCodec.encrypt(softwareKey(), "data")
        assertFailsWith<DamagedClipException> { GcmCodec.decrypt(softwareKey(), encoded) }
    }

    @Test
    fun wrongDataIsDamagedButAFailingKeyIsNot() {
        for (wrong in listOf("", "plain text", "AAAA", "ä%&"))
            assertFailsWith<DamagedClipException>(wrong) { GcmCodec.decrypt(softwareKey(), wrong) }
        // The key itself fails, as with a Keystore that is not ready: the row has to stay.
        val failure = assertFailsWith<InvalidKeyException> {
            GcmCodec.decrypt(SecretKeySpec(ByteArray(5), "AES"), GcmCodec.encrypt(softwareKey(), "data"))
        }
        assertFalse(failure is DamagedClipException)
    }

    @Test
    fun aKeyThatRefusesTheIvOfTheCallerWorks() {
        val provider = KeystoreLikeProvider()
        Security.insertProviderAt(provider, 1)
        try {
            val key = KeystoreLikeKey(softwareKey())
            assertFailsWith<InvalidAlgorithmParameterException>("the key has to behave as in the Keystore") {
                Cipher.getInstance("AES/GCM/NoPadding").init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, ByteArray(12)))
            }
            val encoded = GcmCodec.encrypt(key, "hello clipboard")
            assertEquals("hello clipboard", GcmCodec.decrypt(key, encoded))
            assertNotEquals(encoded, GcmCodec.encrypt(key, "hello clipboard"))
        } finally {
            Security.removeProvider(provider.name)
        }
    }
}

/** Only a handle: a Keystore key has no readable bytes, so just its own provider can use it. */
private class KeystoreLikeKey(val software: SecretKey) : SecretKey {
    override fun getAlgorithm() = "AES"
    override fun getFormat(): String? = null
    override fun getEncoded(): ByteArray? = null
}

private class KeystoreLikeProvider : Provider("KeystoreLike", 1.0, "refuses the IV of the caller") {
    init { put("Cipher.AES/GCM/NoPadding", KeystoreLikeCipher::class.java.name) }
}

/** The Android Keystore cipher: makes the IV itself, and refuses one given for encryption. */
class KeystoreLikeCipher : CipherSpi() {
    private val delegate = Cipher.getInstance("AES/GCM/NoPadding", "SunJCE")

    private fun software(key: Key) = (key as? KeystoreLikeKey)?.software ?: throw InvalidKeyException("not a Keystore key")

    override fun engineInit(opmode: Int, key: Key, random: SecureRandom?) = delegate.init(opmode, software(key))
    override fun engineInit(opmode: Int, key: Key, params: AlgorithmParameterSpec?, random: SecureRandom?) {
        val softwareKey = software(key)
        if (opmode == Cipher.ENCRYPT_MODE && params != null)
            throw InvalidAlgorithmParameterException("Caller-provided IV not permitted")
        delegate.init(opmode, softwareKey, params)
    }
    override fun engineInit(opmode: Int, key: Key, params: AlgorithmParameters?, random: SecureRandom?) {
        throw InvalidAlgorithmParameterException("not used here")
    }

    override fun engineSetMode(mode: String?) = Unit
    override fun engineSetPadding(padding: String?) = Unit
    override fun engineGetBlockSize() = delegate.blockSize
    override fun engineGetOutputSize(inputLen: Int) = delegate.getOutputSize(inputLen)
    override fun engineGetIV(): ByteArray = delegate.iv
    override fun engineGetParameters(): AlgorithmParameters = delegate.parameters
    override fun engineUpdate(input: ByteArray, offset: Int, len: Int): ByteArray? = delegate.update(input, offset, len)
    override fun engineUpdate(input: ByteArray, offset: Int, len: Int, output: ByteArray, outputOffset: Int) =
        delegate.update(input, offset, len, output, outputOffset)
    override fun engineDoFinal(input: ByteArray?, offset: Int, len: Int): ByteArray =
        if (input == null) delegate.doFinal() else delegate.doFinal(input, offset, len)
    override fun engineDoFinal(input: ByteArray, offset: Int, len: Int, output: ByteArray, outputOffset: Int) =
        delegate.doFinal(input, offset, len, output, outputOffset)
}
