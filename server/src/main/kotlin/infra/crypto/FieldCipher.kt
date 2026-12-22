package ch.nokillswit.infra.crypto

import java.security.GeneralSecurityException
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Application-level field encryption (AES-256-GCM) for sensitive DB columns, so a database-level
 * attacker (SQL access, pg_dump, stolen volume/backup) sees only ciphertext. The key lives with
 * the app (env var / k8s Secret), never in the database.
 *
 * Envelope format: `enc:v1:<base64(nonce || ciphertext+tag)>` — a fresh random 12-byte nonce per
 * value, 128-bit tag. A value without the prefix was never encrypted by this class and is refused.
 *
 * A value is bound to its `context` (GCM's associated data): it opens only where it was stored, so whoever can write to the
 * database cannot move a ciphertext to a row that would send the plain text somewhere else.
 *
 * [previousKeyHex] is a decrypt-only fallback for key rotation: [decrypt] tries the current key
 * first (GCM's auth tag makes a wrong-key attempt fail cleanly), then the previous one. While it
 * is set, the bootstrap re-encrypts every stored value under the current key (infra/db/Bootstrap.kt).
 */
open class FieldCipher(currentKeyHex: String, previousKeyHex: String? = null) {
    private val currentKey = parseKey(currentKeyHex)
    private val previousKey = previousKeyHex?.takeIf { it.isNotBlank() }?.let { parseKey(it) }
    private val random = SecureRandom()

    fun encrypt(plain: String, context: String): String {
        val nonce = ByteArray(NONCE_LENGTH).also(random::nextBytes)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, currentKey, GCMParameterSpec(TAG_LENGTH_BITS, nonce))
        cipher.updateAAD(context.toByteArray(Charsets.UTF_8))
        val ciphertext = cipher.doFinal(plain.toByteArray(Charsets.UTF_8))
        return PREFIX + Base64.getEncoder().encodeToString(nonce + ciphertext)
    }

    /** Open, so that a test can count who makes a `String` of a stored value: the lists and the start never should. */
    open fun decrypt(value: String, context: String): String = decryptBytes(value, context).toText()

    /**
     * Whether [value] opens for [context] under the current key or the previous one. Nothing is made of the plain text but the bytes
     * the cipher returns, and those are wiped before this answers, so that asking about a whole list leaves no password in memory.
     * A text that is no envelope does not open.
     */
    fun opens(value: String, context: String): Boolean = try {
        decryptBytes(value, context).fill(0)
        true
    } catch (_: GeneralSecurityException) {
        false
    } catch (_: IllegalArgumentException) { // not an envelope at all
        false
    }

    /**
     * How many bytes the plain text of [value] has for [context], or null where it does not open (as [opens]). Made for telling an
     * empty text from a password without making a `String` of either: the bytes are wiped before this answers.
     */
    fun openedSize(value: String, context: String): Int? = try {
        decryptBytes(value, context).let { bytes -> bytes.size.also { bytes.fill(0) } }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) { // not an envelope at all
        null
    }

    private fun decryptBytes(value: String, context: String): ByteArray {
        val (nonce, ciphertext) = split(value)
        return try {
            decryptWith(currentKey, nonce, ciphertext, context)
        } catch (e: GeneralSecurityException) {
            val fallback = previousKey ?: throw e
            decryptWith(fallback, nonce, ciphertext, context)
        }
    }

    private fun split(value: String): Pair<ByteArray, ByteArray> {
        require(value.startsWith(PREFIX)) { "Not a ciphertext envelope" }
        val bytes = Base64.getDecoder().decode(value.removePrefix(PREFIX))
        require(bytes.size > NONCE_LENGTH) { "Truncated ciphertext envelope" }
        return bytes.copyOfRange(0, NONCE_LENGTH) to bytes.copyOfRange(NONCE_LENGTH, bytes.size)
    }

    private fun decryptWith(key: SecretKeySpec, nonce: ByteArray, ciphertext: ByteArray, context: String): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_LENGTH_BITS, nonce))
        cipher.updateAAD(context.toByteArray(Charsets.UTF_8))
        return cipher.doFinal(ciphertext)
    }

    private fun ByteArray.toText(): String = try {
        toString(Charsets.UTF_8)
    } finally {
        fill(0)
    }

    companion object {
        const val PREFIX = "enc:v1:"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val NONCE_LENGTH = 12
        private const val TAG_LENGTH_BITS = 128
        private const val KEY_HEX_LENGTH = 64

        private fun parseKey(hex: String): SecretKeySpec {
            require(hex.length == KEY_HEX_LENGTH && hex.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }) {
                "Data encryption key must be $KEY_HEX_LENGTH hex characters (32 bytes) — generate one with: openssl rand -hex 32"
            }
            val bytes = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
            return SecretKeySpec(bytes, "AES")
        }
    }
}
