package ch.nokillswit

import ch.nokillswit.infra.crypto.FieldCipher
import java.security.GeneralSecurityException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Pure unit tests for the AES-256-GCM field cipher (no container, no Ktor). */
class FieldCipherTest {

    private val keyA = "0000000000000000000000000000000000000000000000000000000000000001"
    private val keyB = "0000000000000000000000000000000000000000000000000000000000000002"
    private val cipher = FieldCipher(keyA)

    @Test
    fun `roundtrip preserves content including unicode and empty string`() {
        for (plain in listOf("secret-password", "zażółć gęślą jaźń 🥬", "")) {
            val enveloped = cipher.encrypt(plain, HERE)
            assertTrue(enveloped.startsWith(FieldCipher.PREFIX))
            assertEquals(plain, cipher.decrypt(enveloped, HERE))
        }
    }

    @Test
    fun `every encryption uses a fresh nonce`() {
        // Identical plaintexts must not produce identical ciphertexts, or the DB would leak equality.
        assertNotEquals(cipher.encrypt("same", HERE), cipher.encrypt("same", HERE))
    }

    @Test
    fun `a value without the envelope prefix is refused, never passed through as plaintext`() {
        val refused = assertFailsWith<IllegalArgumentException> { cipher.decrypt("pre-encryption row", HERE) }
        assertEquals("Not a ciphertext envelope", refused.message)
    }

    @Test
    fun `tampered ciphertext fails to decrypt`() {
        val enveloped = cipher.encrypt("integrity matters", HERE)
        // Flip the last base64 char (part of the GCM tag) — authentication must fail.
        val tampered = enveloped.dropLast(2) + if (enveloped[enveloped.length - 2] == 'A') "B=" else "A="
        assertFailsWith<GeneralSecurityException> { cipher.decrypt(tampered, HERE) }
    }

    @Test
    fun `a wrong key fails cleanly`() {
        val enveloped = cipher.encrypt("for key A only", HERE)
        assertFailsWith<GeneralSecurityException> { FieldCipher(keyB).decrypt(enveloped, HERE) }
    }

    @Test
    fun `rotation - the previous key is a decrypt-only fallback`() {
        val oldValue = FieldCipher(keyA).encrypt("written under the old key", HERE)
        val rotated = FieldCipher(keyB, previousKeyHex = keyA)
        // Reads both generations…
        assertEquals("written under the old key", rotated.decrypt(oldValue, HERE))
        assertEquals("fresh", rotated.decrypt(rotated.encrypt("fresh", HERE), HERE))
        // …but writes only under the current key: key A alone cannot read new ciphertext.
        assertFailsWith<GeneralSecurityException> { FieldCipher(keyA).decrypt(rotated.encrypt("new", HERE), HERE) }
    }

    @Test
    fun `malformed keys are rejected`() {
        for (bad in listOf("", "abc", "z".repeat(64), keyA + "00")) {
            assertFailsWith<IllegalArgumentException> { FieldCipher(bad) }
        }
    }

    @Test
    fun `a truncated envelope is rejected`() {
        assertFailsWith<IllegalArgumentException> { cipher.decrypt("${FieldCipher.PREFIX}AAAA", HERE) }
    }

    @Test
    fun `a value opens only where it was stored, under either key`() {
        val stored = cipher.encrypt("for this server only", HERE)
        assertFailsWith<GeneralSecurityException> { cipher.decrypt(stored, "elsewhere") }
        assertFailsWith<GeneralSecurityException> { FieldCipher(keyB, previousKeyHex = keyA).decrypt(stored, "elsewhere") }
    }

    private companion object {
        const val HERE = "db.example.test 5432 reader"
    }
}
