package ch.nokillswit

import ch.nokillswit.infra.crypto.BURNED_DATA_KEY_FINGERPRINTS
import ch.nokillswit.infra.crypto.burnedDataKeyFingerprints
import ch.nokillswit.infra.crypto.isBurnedDataKey
import ch.nokillswit.infra.crypto.sha256Hex
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The data-encryption-key fail-closed check (infra/crypto/Crypto.kt): in development a blank key is made by Hypatia
 * (`LocalKeysBootTest`) and a published one tolerated; production refuses a blank or published one; a malformed key refuses in any mode.
 * The two keys that used to be committed are not in the repository any more, so a published key is stood in for by one these tests make
 * and register by its fingerprint (the seam `burnedDataKeyFingerprints`).
 */
class CryptoBootTest {

    /** Runs [block] with the fingerprint of [standIn] among the published ones, and the real list back after. */
    private fun <T> withPublished(standIn: String, block: () -> T): T {
        burnedDataKeyFingerprints = BURNED_DATA_KEY_FINGERPRINTS + sha256Hex(standIn.lowercase())
        try {
            return block()
        } finally {
            burnedDataKeyFingerprints = BURNED_DATA_KEY_FINGERPRINTS
        }
    }

    @Test
    fun `the published keys are listed by fingerprint, and a key is recognised by its fingerprint, in any case`() {
        // These are the SHA-256 of the two keys that were committed (application.yaml's default and docker-compose.yaml's demo value),
        // lower case: the values themselves are no longer anywhere in the repository.
        assertEquals(
            setOf(
                "7b2cd7ca462350b016bdc5738dea9b7889a6f552231543005677a6b5e7a0a519",
                "f4b6707f924f9ea3482273b20130d5585753e9f6620c9e730bfddc86f68fec60",
            ),
            BURNED_DATA_KEY_FINGERPRINTS,
        )
        val standIn = strongEncryptionKey()
        assertFalse(isBurnedDataKey(standIn), "a key of one's own is not published")
        withPublished(standIn) {
            assertTrue(isBurnedDataKey(standIn))
            assertTrue(isBurnedDataKey(standIn.uppercase()))
            assertFalse(isBurnedDataKey(strongEncryptionKey()))
        }
        assertFalse(isBurnedDataKey(standIn), "the list is back")
    }

    @Test
    fun `production mode refuses an unset key, and generates nothing`() {
        val directory = Files.createTempDirectory("hypatia-keys-").resolve("keys")
        try {
            testApplication {
                configureApp(
                    "jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled",
                    "security.localKeys.dir" to directory.toString(),
                )
                serverConfig { developmentMode = false }
                assertStartupFails("Data encryption key") { startApplication() }
            }
            assertFalse(Files.exists(directory), "production mode never makes a key, nor the directory for one")
        } finally {
            directory.parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun `production mode refuses a published key, however it is spelled`() {
        val published = strongEncryptionKey()
        withPublished(published) {
            for (key in listOf(published, published.uppercase())) testApplication {
                configureApp("jwt.secret" to strongJwtSecret(), "mail.transport" to "disabled", "security.encryption.key" to key)
                serverConfig { developmentMode = false }
                assertStartupFails("Data encryption key") { startApplication() }
            }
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
    fun `development mode tolerates a published key that was set, and a rotation previous key is accepted`() {
        val published = strongEncryptionKey()
        withPublished(published) {
            testApplication {
                configureApp("security.encryption.key" to published, "security.encryption.previousKey" to strongEncryptionKey())
                val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    // Published, but it was asked for, so permitted here with a warning; the previous key is decrypt-only.
                    startApplication()
                    assertTrue(
                        logs.events.any {
                            "publicly known value" in it.formattedMessage && "permitted in development only" in it.formattedMessage
                        },
                    )
                    assertFalse(published in logs.text(), "a key in a log")
                } finally {
                    logs.detach()
                }
            }
        }
    }

    @Test
    fun `a previous key that is a published key is accepted in production and said to be a risk, once`() {
        val published = strongEncryptionKey()
        withPublished(published) {
            for (previous in listOf(published, published.uppercase())) testApplication {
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
