package ch.nokillswit

import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a stored password is asked, it is asked without making text of it: a list of the databases, a read of one and the look at
 * every password at a start tell whether it opens, and whether it is the empty text of a Redis that has none, by the size of the bytes
 * ([FieldCipher.openedSize]), so that no password becomes a `String` that lives until it is collected.
 */
class PasswordTextTest {
    private val key = strongEncryptionKey()

    /** Counts every call that makes a `String` of a stored value. */
    private class CountingCipher(key: String) : FieldCipher(key) {
        val texts = AtomicInteger()

        override fun decrypt(value: String, context: String): String {
            texts.incrementAndGet()
            return super.decrypt(value, context)
        }
    }

    @Test
    fun `the size of what opens is told without a text, and what does not open has none`() {
        val cipher = FieldCipher(key)
        assertEquals(0, cipher.openedSize(cipher.encrypt("", "here"), "here"))
        assertEquals(10, cipher.openedSize(cipher.encrypt("zażółć", "here"), "here"), "bytes, not characters")
        assertNull(cipher.openedSize(cipher.encrypt("pw", "here"), "elsewhere"))
        assertNull(cipher.openedSize(FieldCipher(strongEncryptionKey()).encrypt("pw", "here"), "here"))
        assertNull(cipher.openedSize("pre-encryption row", "here"))
        assertEquals(2, FieldCipher(strongEncryptionKey(), key).openedSize(cipher.encrypt("pw", "here"), "here"), "the previous key")
    }

    @Test
    fun `listing and reading the databases, and looking at every stored password, make no text of any`() = testApplication {
        usePostgresTestcontainer()
        val cipher = CountingCipher(key)
        val databases = DatabaseService(sharedDatabaseForTests(), cipher)
        val user = TestUsers.seed(uniqueEmail("texts"), "pw")
        val named = freshName("texts")
        val postgres = DatabaseConnectionRequest("db.example.test", 5432, "x", "u", "pw", TlsMode.DISABLED)
        val redis = DatabaseConnectionRequest("cache.example.test", 6379, "0", "default", null, TlsMode.DISABLED, noPassword = true)
        val ids = listOf(
            databases.create(DatabaseRequest("$named-pg", DatabaseEngine.POSTGRESQL, postgres), user, forKey = null).id,
            databases.create(DatabaseRequest("$named-redis", DatabaseEngine.REDIS, redis), user, forKey = null).id,
        )
        try {
            val created = cipher.texts.get()
            val paging = PageRequest(1, 50, listOf(SortField("name", descending = false)))
            val page = databases.list(named, null, paging, Reach.EVERYTHING, asAdministrator = true)
            assertEquals(2, page.items.size)
            val connections = page.items.associate { it.engine to checkNotNull(it.connection) }
            assertTrue(checkNotNull(connections[DatabaseEngine.POSTGRESQL]).hasPassword)
            assertFalse(checkNotNull(connections[DatabaseEngine.REDIS]).hasPassword)
            assertFalse(connections.values.any { it.passwordUnreadable })
            ids.forEach { assertNotNull(databases.read(it, asAdministrator = true)) }
            databases.settlePasswords(rewrite = false)
            assertEquals(created, cipher.texts.get(), "a text was made of a stored password where only its size was needed")
        } finally {
            ids.forEach { databases.delete(it, user) }
        }
    }
}
