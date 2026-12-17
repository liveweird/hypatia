package ch.nokillswit

import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.call.body
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.security.GeneralSecurityException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** Stored connection passwords follow the data encryption key: re-encrypted at startup while the old key is configured. */
class ConnectionPasswordRotationTest {
    private val password = "rotating-pw"

    /** What the password of the connection these tests make is sealed with (`.claude/docs/security.md`): the settings, in order. */
    private val seal = "v2\nPOSTGRESQL\ndb.example.test\n5432\nu\nDISABLED\n0\n"

    private suspend fun stored(id: UInt): String = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT password_enc FROM databases WHERE id = ").bind(id).rows { it.textOrNull("password_enc").orEmpty() }.single()
    }

    /** The shared database outlives this test, and later startups must not meet a password under a key they never had. */
    private suspend fun forget(id: UInt) = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET password_enc = NULL WHERE id = ").bind(id).execute()
    }

    /** Re-encryption at startup reads every stored password, so those other tests left under the default key must go first. */
    private suspend fun clearOthers() = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET password_enc = NULL WHERE password_enc IS NOT NULL").execute()
    }

    @Test
    fun `a password is encrypted under the new key at startup while the old key is the previous one`() {
        val keyA = strongEncryptionKey()
        val keyB = strongEncryptionKey()
        var id = 0u
        var underA = ""
        testApplication {
            configureApp("security.encryption.key" to keyA)
            startApplication()
            clearOthers()
            id = catalogAdmin().addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", password)).id
            underA = stored(id)
            assertEquals(password, FieldCipher(keyA).decrypt(underA, seal))
        }

        testApplication {
            configureApp("security.encryption.key" to keyB, "security.encryption.previousKey" to keyA)
            startApplication()

            val underB = stored(id)
            assertNotEquals(underA, underB)
            assertEquals(password, FieldCipher(keyB).decrypt(underB, seal), "readable with the new key alone")
            assertFailsWith<GeneralSecurityException> { FieldCipher(keyA).decrypt(underB, seal) }
            val target = checkNotNull(application.attributes[DatabaseServiceKey].connectionTarget(id)).second
            assertEquals(password, target.password)
        }

        testApplication {
            configureApp("security.encryption.key" to keyB)
            startApplication()

            try {
                assertEquals(password, checkNotNull(application.attributes[DatabaseServiceKey].connectionTarget(id)).second.password)
            } finally {
                forget(id)
            }
        }
    }

    @Test
    fun `a password that cannot be read stops neither the start nor the others, and has to be entered again`() {
        val keyA = strongEncryptionKey()
        val keyB = strongEncryptionKey()
        val connection = connectionTo("db.example.test", 5432, "x", "u", password)
        var moved = 0u
        var sound = 0u
        testApplication {
            configureApp("security.encryption.key" to keyA)
            startApplication()
            clearOthers()
            val admin = catalogAdmin()
            moved = admin.addDatabase(connection = connection).id
            sound = admin.addDatabase(connection = connection).id
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("UPDATE databases SET host = 'elsewhere.example.test' WHERE id = ").bind(moved).execute()
            }
        }

        testApplication {
            configureApp("security.encryption.key" to keyB, "security.encryption.previousKey" to keyA)
            val before = stored(moved)
            val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                startApplication()

                assertEquals(before, stored(moved), "left as it was: the right key or address may come back")
                assertEquals(password, FieldCipher(keyB).decrypt(stored(sound), seal))
                assertTrue("databases [$moved])" in logs.text())
                val refused = catalogAdmin().post("/api/v1/databases/$moved/connection-test")
                assertEquals(HttpStatusCode.Conflict, refused.status)
                assertEquals("The stored password can no longer be read: enter it again", refused.body<ProblemDetail>().detail)
            } finally {
                logs.detach()
                forget(moved)
                forget(sound)
            }
        }
    }

    @Test
    fun `a wrong previous key does not stop the start, and what it could not open is left for the right key`() {
        val key = strongEncryptionKey()
        var id = 0u
        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()
            clearOthers()
            id = catalogAdmin().addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", password)).id
        }

        testApplication {
            configureApp("security.encryption.key" to strongEncryptionKey(), "security.encryption.previousKey" to strongEncryptionKey())
            try {
                startApplication() // what is not opened is said (PasswordSealTest), not a reason to refuse every other start
                assertEquals(password, FieldCipher(key).decrypt(stored(id), seal), "still there for the right key")
            } finally {
                forget(id)
            }
        }
    }

    @Test
    fun `without a previous key nothing is rewritten at startup`() {
        val key = strongEncryptionKey()
        var id = 0u
        var before = ""
        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()
            clearOthers()
            id = catalogAdmin().addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", password)).id
            before = stored(id)
        }

        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()

            try {
                assertEquals(before, stored(id))
            } finally {
                forget(id)
            }
        }
    }
}
