package ch.nokillswit

import ch.nokillswit.infra.crypto.sha256Hex
import ch.nokillswit.plugins.BURNED_JWT_SECRET_FINGERPRINTS
import ch.nokillswit.plugins.burnedJwtSecretFingerprints
import ch.nokillswit.plugins.isBurnedJwtSecret
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The JWT-secret fail-closed check (plugins/Security.kt): a blank, placeholder, or published secret is refused in production mode;
 * in development a blank one is replaced by one Hypatia made (`LocalKeysBootTest`) and a published one that was set is warned about. The
 * check runs before Flyway/Bootstrap, so no seed handling is needed. The secret that used to be committed is not in the repository
 * any more, so a published one is stood in for by one these tests make, registered by its fingerprint (`burnedJwtSecretFingerprints`).
 */
class SecurityConfigTest {

    private fun assertRefusedInProduction(vararg overrides: Pair<String, String>) = testApplication {
        configureApp(*overrides)
        serverConfig { developmentMode = false }
        assertStartupFails("JWT secret") { startApplication() }
    }

    @Test
    fun `production mode refuses an unset secret`() {
        assertRefusedInProduction("jwt.secret" to "")
    }

    @Test
    fun `production mode refuses a blank secret, and generates nothing`() {
        val directory = Files.createTempDirectory("hypatia-keys-").resolve("keys")
        try {
            assertRefusedInProduction("jwt.secret" to "", "security.localKeys.dir" to directory.toString())
            assertFalse(Files.exists(directory), "production mode never makes a secret, nor the directory for one")
        } finally {
            directory.parent.toFile().deleteRecursively()
        }
    }

    @Test
    fun `the published secret is listed by fingerprint, and a secret is recognised by its fingerprint`() {
        // The SHA-256 of the secret that was committed to docker-compose.yaml; the value itself is no longer in the repository.
        assertEquals(setOf("910efed3a5c86d0c2d693a9c89414c0689127fa48a8924e4ed745910460c5f9a"), BURNED_JWT_SECRET_FINGERPRINTS)
        val standIn = "stand-in-${java.util.UUID.randomUUID()}"
        assertFalse(isBurnedJwtSecret(standIn))
        burnedJwtSecretFingerprints = BURNED_JWT_SECRET_FINGERPRINTS + sha256Hex(standIn)
        try {
            assertTrue(isBurnedJwtSecret(standIn))
        } finally {
            burnedJwtSecretFingerprints = BURNED_JWT_SECRET_FINGERPRINTS
        }
        assertFalse(isBurnedJwtSecret(standIn))
        assertTrue(isBurnedJwtSecret("secret") && isBurnedJwtSecret("CHANGE-ME-openssl-rand-hex-32"), "the placeholders")
    }

    @Test
    fun `production mode refuses a published secret`() {
        val published = "published-${java.util.UUID.randomUUID()}"
        burnedJwtSecretFingerprints = BURNED_JWT_SECRET_FINGERPRINTS + sha256Hex(published)
        try {
            assertRefusedInProduction("jwt.secret" to published)
        } finally {
            burnedJwtSecretFingerprints = BURNED_JWT_SECRET_FINGERPRINTS
        }
    }

    @Test
    fun `production mode refuses the placeholder secret`() {
        assertRefusedInProduction("jwt.secret" to "secret")
    }

    @Test
    fun `production mode refuses the k8s secret template placeholder`() {
        assertRefusedInProduction("jwt.secret" to "CHANGE-ME-openssl-rand-hex-32")
    }

    @Test
    fun `development mode boots with no secret set, on one it makes`() = testApplication {
        configureApp("jwt.secret" to "")
        startApplication()
    }
}
