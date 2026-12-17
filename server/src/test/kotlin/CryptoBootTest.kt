package ch.nokillswit

import ch.nokillswit.infra.crypto.COMPOSE_DATA_ENCRYPTION_KEY
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The data-encryption-key fail-closed check (infra/crypto/Crypto.kt): a burned or blank key is
 * tolerated in development but refuses production; a malformed key refuses in any mode.
 */
class CryptoBootTest {

    @Test
    fun `production mode refuses the committed dev default key`() = testApplication {
        configureApp("jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled")
        serverConfig { developmentMode = false }
        assertStartupFails("Data encryption key") { startApplication() }
    }

    @Test
    fun `production mode refuses the committed demo key, however it is spelled`() {
        for (key in listOf(COMPOSE_DATA_ENCRYPTION_KEY, COMPOSE_DATA_ENCRYPTION_KEY.uppercase())) testApplication {
            configureApp("jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled", "security.encryption.key" to key)
            serverConfig { developmentMode = false }
            assertStartupFails("Data encryption key") { startApplication() }
        }
    }

    @Test
    fun `production mode refuses a database password anybody can read in the repository`() {
        for (password in listOf("", "hypatia", "CHANGE-ME")) testApplication {
            configureApp(
                "jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled", "security.encryption.key" to strongEncryptionKey(),
                "postgres.password" to password,
            )
            serverConfig { developmentMode = false }
            assertStartupFails("database password") { startApplication() }
        }
    }

    @Test
    fun `production mode refuses a blank key`() = testApplication {
        configureApp("jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled", "security.encryption.key" to "")
        serverConfig { developmentMode = false }
        assertStartupFails("Data encryption key") { startApplication() }
    }

    @Test
    fun `a malformed key refuses to start even in development`() = testApplication {
        configureApp("security.encryption.key" to "CHANGE-ME-openssl-rand-hex-32")
        assertStartupFails("hex characters") { startApplication() }
    }

    @Test
    fun `development mode tolerates the dev default, and a rotation previous key is accepted`() = testApplication {
        configureApp("security.encryption.previousKey" to strongEncryptionKey())
        startApplication() // the dev default is burned but permitted here; the previous key is decrypt-only
    }

    @Test
    fun `a previous key that is a published demo key is accepted in production and said to be a risk, once`() {
        for (previous in listOf(COMPOSE_DATA_ENCRYPTION_KEY, COMPOSE_DATA_ENCRYPTION_KEY.uppercase())) testApplication {
            configureApp(
                "jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled", "security.encryption.key" to strongEncryptionKey(),
                "security.encryption.previousKey" to previous,
            )
            serverConfig { developmentMode = false }
            val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                // The person who started with the demo key and rotates away from it needs exactly this, once: the key check lets it
                // through, and what stops this start is the seed admin, which comes after it and has nothing to do with the keys.
                assertStartupFails("well-known seed password") { startApplication() }
                val said = logs.events.filter { "DATA_ENCRYPTION_KEY_PREVIOUS is a publicly known value" in it.formattedMessage }
                assertEquals(1, said.size)
                assertEquals("WARN", said.single().level.toString())
                assertFalse(previous.lowercase() in logs.text().lowercase(), "a key in a log")
            } finally {
                logs.detach()
            }
        }
    }

    @Test
    fun `a previous key that is private says nothing`() = testApplication {
        configureApp("security.encryption.key" to strongEncryptionKey(), "security.encryption.previousKey" to strongEncryptionKey())
        val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            startApplication()
            assertFalse("DATA_ENCRYPTION_KEY_PREVIOUS is a publicly known value" in logs.text())
        } finally {
            logs.detach()
        }
    }
}
