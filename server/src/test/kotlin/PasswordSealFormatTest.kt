package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.PasswordSeal
import ch.nokillswit.catalog.SealRefused
import ch.nokillswit.catalog.TlsMode
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

/**
 * The seal of a stored password ([PasswordSeal]) as a text: its form is pinned here, because a stored ciphertext opens only with
 * the same text, and so a change of one character is the loss of every stored password. The certificates are a made-up text here:
 * what is under test is the hash of the text as stored, whatever it holds.
 */
class PasswordSealFormatTest {
    private fun seal(
        engine: DatabaseEngine = DatabaseEngine.POSTGRESQL,
        host: String = "db.example.test",
        port: Int = 5432,
        username: String = "reader",
        tls: TlsMode = TlsMode.VERIFIED,
        permission: Boolean = false,
        certificates: String? = null,
    ) = PasswordSeal.of(engine, host, port, username, tls, permission, certificates)

    @Test
    fun `the seal is eight lines in a fixed order`() {
        assertEquals("v2\nPOSTGRESQL\ndb.example.test\n5432\nreader\nVERIFIED\n0\n", seal())
        assertEquals("v2\nMARIADB\nh\n3306\nu\nDISABLED\n1\n", seal(DatabaseEngine.MARIADB, "h", 3306, "u", TlsMode.DISABLED, true))
    }

    @Test
    fun `the certificates are in it as the SHA-256 of the text as stored, in lower case, and nothing for none`() {
        assertEquals(
            "v2\nPOSTGRESQL\ndb.example.test\n5432\nreader\nVERIFIED\n0\n$HASH",
            seal(certificates = "-----BEGIN-----\n"),
        )
        assertEquals("", seal(certificates = null).substringAfterLast('\n'))
        assertNotEquals(seal(certificates = null), seal(certificates = ""), "no certificates is not an empty text of them: that is a hash")
    }

    @Test
    fun `every part of it makes another seal when it changes`() {
        val base = seal(certificates = "a")
        val others = listOf(
            seal(engine = DatabaseEngine.MYSQL, certificates = "a"),
            seal(host = "other.example.test", certificates = "a"),
            seal(port = 5433, certificates = "a"),
            seal(username = "writer", certificates = "a"),
            seal(tls = TlsMode.REQUIRED, certificates = "a"),
            seal(permission = true, certificates = "a"),
            seal(certificates = "b"),
            seal(certificates = null),
        )
        assertEquals(others.size, others.toSet().size, "no two alike")
        for (other in others) assertNotEquals(base, other)
    }

    @Test
    fun `a host or a user name with a line break is refused, so that the lines cannot be moved into another place`() {
        for (text in listOf("a\nb", "\n", "a\n5432\nb", "a\r\nb")) {
            assertFailsWith<SealRefused> { seal(host = text) }
            assertFailsWith<SealRefused> { seal(username = text) }
        }
        // The certificates are many lines, and are hashed, so that they need no such refusal.
        seal(certificates = "line\nline\n")
    }

    @Test
    fun `a text that is not text is refused, not turned into a question mark that two texts have in common`() {
        for (lone in listOf("\uD800", "a\uDC00b", "\uD83Dx")) {
            assertFailsWith<SealRefused> { seal(host = lone) }
            assertFailsWith<SealRefused> { seal(username = lone) }
            assertFailsWith<SealRefused> { seal(certificates = lone) }
        }
        seal(host = "zażółć-🥬.example.test") // a pair is text
    }

    @Test
    fun `it is the same in every locale and every default charset`() {
        val expected = seal(host = "I.example.test", username = "İI", certificates = "ıi")
        val before = Locale.getDefault()
        try {
            for (tag in listOf("tr-TR", "ar-SA", "hi-IN", "th-TH-u-nu-thai", "de-CH", "en-US")) {
                Locale.setDefault(Locale.forLanguageTag(tag))
                assertEquals(expected, seal(host = "I.example.test", username = "İI", certificates = "ıi"), tag)
                assertEquals("v2\nPOSTGRESQL\ndb.example.test\n5432\nreader\nVERIFIED\n0\n", seal(), "$tag: nothing is localised")
                assertEquals(65535.toString(), seal(port = 65535).lines()[3], tag)
            }
        } finally {
            Locale.setDefault(before)
        }
    }

    private companion object {
        /** `printf -- '-----BEGIN-----\n' | shasum -a 256`, run outside this code base. */
        const val HASH = "3ca639361dd714a3ee5423fada3be223cbf108c80f9fae63ea391fb7124e279d"
    }
}
