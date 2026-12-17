package ch.nokillswit

import ch.nokillswit.auth.LoginResponse
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.textOrNull
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.FileSystems
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.GeneralSecurityException
import kotlin.io.path.name
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Development mode makes the two keys whose variables are blank on its first start and keeps them (`infra/crypto/LocalKeys.kt`, the
 * section "Local keys" of `.claude/docs/security.md`); a variable that is set wins; and a database whose passwords were sealed with
 * another key (the one that used to be built in) is moved over by the existing rotation. The old key is stood in for by a key made here.
 */
class LocalKeysBootTest {
    private val password = "local-keys-pw"
    private val seal = "v2\nPOSTGRESQL\ndb.example.test\n5432\nu\nDISABLED\n0\n"
    private val made = mutableListOf<Path>()

    /** A directory that does not exist yet, as it is on a first start. */
    private fun keysDirectory(): Path = Files.createTempDirectory("hypatia-local-keys-").also(made::add).resolve("keys")

    @AfterTest
    fun cleanUp() {
        made.forEach { it.toFile().deleteRecursively() }
        made.clear()
    }

    private fun namesIn(directory: Path): List<String> = Files.list(directory).use { stream -> stream.map { it.name }.toList() }

    private fun keyIn(directory: Path, file: String): String = Files.readString(directory.resolve(file)).trim()

    private suspend fun stored(id: UInt): String = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT password_enc FROM databases WHERE id = ").bind(id).rows { it.textOrNull("password_enc").orEmpty() }.single()
    }

    private suspend fun forget(id: UInt) = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET password_enc = NULL WHERE id = ").bind(id).execute()
    }

    /** What other tests left under keys that are gone now: a start reads every password and would say so, confusing the line looked for. */
    private suspend fun clearOthers() = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET password_enc = NULL WHERE password_enc IS NOT NULL").execute()
    }

    @Test
    fun `the first start makes both keys, a second reads them, and the app signs in with the secret that was made`() {
        val directory = keysDirectory()
        val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            testApplication {
                configureApp("jwt.secret" to "", "security.localKeys.dir" to directory.toString())
                startApplication()
                assertEquals(setOf("data-encryption-key", "jwt-secret"), namesIn(directory).toSet())

                // The JWT secret in the file is the one that signs: a token of the app verifies with it, and with no other.
                val email = uniqueEmail("local-keys")
                TestUsers.seed(email = email, password = "pw")
                val token = jsonClient().login(email, "pw").body<LoginResponse>().token
                val secret = keyIn(directory, "jwt-secret")
                JWT.require(Algorithm.HMAC256(secret)).build().verify(token)
                assertFailsWith<com.auth0.jwt.exceptions.JWTVerificationException> {
                    JWT.require(Algorithm.HMAC256(strongJwtSecret())).build().verify(token)
                }
                val authed = authedClient(email, "pw")
                assertEquals(HttpStatusCode.OK, authed.get("/api/v1/overview").status)

                // The data key is a working AES key for the cipher the app holds.
                assertEquals(64, keyIn(directory, "data-encryption-key").length)
            }
            val first = Files.list(directory).use { stream -> stream.map { it.name to keyIn(directory, it.name) }.toList().toMap() }

            testApplication {
                configureApp("jwt.secret" to "", "security.localKeys.dir" to directory.toString())
                startApplication()
            }
            val second = Files.list(directory).use { stream -> stream.map { it.name to keyIn(directory, it.name) }.toList().toMap() }
            assertEquals(first, second, "a restart reads the keys, it does not make new ones")

            // One line per start says where the keys are and what happened to them, and no value.
            val lines = logs.events.filter { it.formattedMessage.startsWith("Local keys in ") }.map { it.formattedMessage }
            assertEquals(2, lines.size, lines.toString())
            assertTrue("DATA_ENCRYPTION_KEY generated and stored" in lines[0] && "JWT_SECRET generated and stored" in lines[0], lines[0])
            assertTrue("DATA_ENCRYPTION_KEY read from the directory" in lines[1], lines[1])
            assertTrue("JWT_SECRET read from the directory" in lines[1], lines[1])
            assertTrue(directory.toString() in lines[0])
            assertTrue(first.values.none { it in logs.text() }, "a key in a log")
        } finally {
            logs.detach()
        }
    }

    @Test
    fun `the files are 0600 in a directory of 0700`() {
        if (!FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) return
        val directory = keysDirectory()
        testApplication {
            configureApp("jwt.secret" to "", "security.localKeys.dir" to directory.toString())
            startApplication()
        }
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)))
        Files.list(directory).use { it.toList() }.forEach {
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(it)), it.name)
        }
    }

    @Test
    fun `a variable that is set wins over the file, for each key on its own, and makes no file it does not need`() {
        val directory = keysDirectory()
        val dataKey = strongEncryptionKey()
        val jwtSecret = strongJwtSecret()

        testApplication { // both set: nothing is made, not even the directory
            configureApp("security.localKeys.dir" to directory.toString(), "security.encryption.key" to dataKey, "jwt.secret" to jwtSecret)
            startApplication()
            val email = uniqueEmail("local-keys-set")
            TestUsers.seed(email = email, password = "pw")
            JWT.require(Algorithm.HMAC256(jwtSecret)).build().verify(jsonClient().login(email, "pw").body<LoginResponse>().token)
        }
        assertFalse(Files.exists(directory))

        testApplication { // only the data key set: the secret is made, and the data key is not
            configureApp("jwt.secret" to "", "security.localKeys.dir" to directory.toString(), "security.encryption.key" to dataKey)
            startApplication()
        }
        assertEquals(listOf("jwt-secret"), namesIn(directory))

        // Both files exist now; a set variable still wins over a file that is there.
        Files.writeString(directory.resolve("data-encryption-key"), "ab".repeat(32))
        testApplication {
            configureApp("security.localKeys.dir" to directory.toString(), "security.encryption.key" to dataKey, "jwt.secret" to jwtSecret)
            startApplication()
            val email = uniqueEmail("local-keys-wins")
            TestUsers.seed(email = email, password = "pw")
            JWT.require(Algorithm.HMAC256(jwtSecret)).build().verify(jsonClient().login(email, "pw").body<LoginResponse>().token)
        }
        assertEquals("ab".repeat(32), keyIn(directory, "data-encryption-key"), "a file that is not used is not touched")
    }

    @Test
    fun `without a directory the keys live as long as the process and the start says so`() {
        val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            testApplication {
                configureApp("jwt.secret" to "")
                startApplication()
                val email = uniqueEmail("local-keys-memory")
                TestUsers.seed(email = email, password = "pw")
                assertEquals(HttpStatusCode.OK, authedClient(email, "pw").get("/api/v1/overview").status)
            }
            val said = logs.events.single { it.formattedMessage.startsWith("Local keys: ") }
            assertEquals("WARN", said.level.toString())
            assertTrue("this process only" in said.formattedMessage && "LOCAL_KEYS_DIR" in said.formattedMessage, said.formattedMessage)
        } finally {
            logs.detach()
        }
    }

    @Test
    fun `a database stored under another key moves to the generated one when that key is the previous one`() {
        val directory = keysDirectory()
        val old = strongEncryptionKey() // stands in for the key that used to be built in
        var id = 0u
        var underOld = ""
        testApplication {
            configureApp("security.encryption.key" to old)
            startApplication()
            clearOthers()
            id = catalogAdmin().addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", password)).id
            underOld = stored(id)
            assertEquals(password, FieldCipher(old).decrypt(underOld, seal))
        }

        try {
            // First start with a key of its own and no previous key: the password is left as it is, and the line says what to do.
            val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                testApplication {
                    configureApp("jwt.secret" to "", "security.localKeys.dir" to directory.toString())
                    startApplication()
                    assertEquals(underOld, stored(id), "left as it was: the old key may be given")
                    val warning = logs.events.single { "cannot be read" in it.formattedMessage }.formattedMessage
                    assertTrue("databases [$id])" in warning, warning)
                    assertTrue("generated" in warning && "DATA_ENCRYPTION_KEY_PREVIOUS" in warning, warning)
                    assertTrue("key of the other runner" in warning && "./gradlew :server:run" in warning, warning)
                    assertFalse(old in logs.text())
                }
            } finally {
                logs.detach()
            }

            // With the old key as the previous one, the existing rotation does it: re-encrypted under the generated key.
            testApplication {
                configureApp(
                    "jwt.secret" to "", "security.localKeys.dir" to directory.toString(), "security.encryption.previousKey" to old,
                )
                startApplication()
                val generated = keyIn(directory, "data-encryption-key")
                val underNew = stored(id)
                assertNotEquals(underOld, underNew)
                assertEquals(password, FieldCipher(generated).decrypt(underNew, seal), "readable with the generated key alone")
                assertFailsWith<GeneralSecurityException> { FieldCipher(old).decrypt(underNew, seal) }
                assertEquals(password, checkNotNull(application.attributes[DatabaseServiceKey].connectionTarget(id)).second.password)
            }

            // And the next start needs nothing more.
            testApplication {
                configureApp("jwt.secret" to "", "security.localKeys.dir" to directory.toString())
                startApplication()
                assertEquals(password, checkNotNull(application.attributes[DatabaseServiceKey].connectionTarget(id)).second.password)
            }
        } finally {
            runBlocking { forget(id) }
        }
    }
}
