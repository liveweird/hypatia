package ch.nokillswit

import ch.nokillswit.catalog.CertificatesUnreadable
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.PasswordUnreadable
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.sync.SyncRequest
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.security.MessageDigest
import java.util.HexFormat
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.tls.HeldCertificate
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * A stored password opens only with the protection it was stored with: engine, host, port, user, TLS mode, the permission to send it to
 * an unverified server and the certificates the connection trusts. Whoever can write Hypatia's own database, but has no key, can
 * change any of them, so each is part of what the password is sealed with (`v2` + the settings, in order). What is claimed here is
 * claimed about the seal as it is written down in `.claude/docs/security.md`, not about the class that makes it: the format is
 * spelled out in [sealOf]. A listener counts what connects, so "does not open" also means "was not connected to".
 */
class PasswordSealTest {
    private val password = "sealed-pw"
    private val key = strongEncryptionKey()

    private fun authority(name: String = "127.0.0.1") = TestCertificates.server(name)

    private fun pem(vararg certificates: HeldCertificate) = certificates.joinToString("") { it.certificatePem() }

    /** What a stored password is sealed with, as security.md writes it down: independent of the code that makes it. */
    private fun sealOf(
        engine: String,
        host: String,
        port: Int,
        username: String,
        tls: String,
        permission: Boolean,
        certificates: String?,
    ): String {
        val digest = certificates?.let {
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8)))
        }
        return listOf("v2", engine, host, port.toString(), username, tls, if (permission) "1" else "0", digest.orEmpty()).joinToString("\n")
    }

    private fun oldSealOf(host: String, port: Int, username: String) = "$host\n$port\n$username"

    private suspend fun column(id: UInt, column: String): String? = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT $column::text AS v FROM databases WHERE id = ").bind(id)
            .rows { it.textOrNull("v").orEmpty() }.single().takeIf { it.isNotEmpty() }
    }

    private suspend fun set(id: UInt, column: String, value: String?) = suspendTransaction(sharedDatabaseForTests()) {
        val statement = SqlText("UPDATE databases SET $column = ")
        (if (value == null) statement.sql("NULL") else statement.bind(value)).sql(" WHERE id = ").bind(id).execute()
    }

    private suspend fun setNumber(id: UInt, column: String, value: Int) = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET $column = ").bind(value.toLong()).sql(" WHERE id = ").bind(id).execute()
    }

    private suspend fun setFlag(id: UInt, column: String, value: Boolean) = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET $column = ").bind(value).sql(" WHERE id = ").bind(id).execute()
    }

    /** Re-encryption at startup reads every stored password, so those other tests left under other keys must go first. */
    private suspend fun clearOthers() = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET password_enc = NULL WHERE password_enc IS NOT NULL").execute()
    }

    private suspend fun HttpClient.shown(id: UInt) = checkNotNull(get("/api/v1/databases/$id").body<DatabaseResponse>().connection)

    private suspend fun HttpClient.replace(
        db: DatabaseResponse,
        connection: DatabaseConnectionRequest,
        name: String = db.name,
    ): HttpResponse =
        putJson("/api/v1/databases/${db.id}", DatabaseRequest(name, db.engine, connection))

    private fun connection(
        port: Int,
        tls: TlsMode = TlsMode.DISABLED,
        permission: Boolean = false,
        certificates: String? = null,
        host: String = "127.0.0.1",
        username: String = "reader",
    ) = connectionTo(host, port, "x", username, password, tls, permission).copy(trustedCertificates = certificates)

    /** The connection as the row has it now, without a password: the form of a save that leaves the password alone. */
    private fun asStored(port: Int, tls: TlsMode, permission: Boolean, certificates: String?, host: String = "127.0.0.1") =
        connection(port, tls, permission, certificates, host).copy(password = null)

    /** Both the test and the start of an import are refused as an unreadable password, and nothing was connected to. */
    private suspend fun HttpClient.assertUnusable(id: UInt, what: String, refusedAs: String = PasswordUnreadable.PROBLEM_TYPE) {
        assertTrue(shown(id).passwordUnreadable, "$what: the password opens although the row is not what it was stored for")
        val attempts = listOf(
            post("/api/v1/databases/$id/connection-test"),
            postJson("/api/v1/databases/$id/sync-runs", SyncRequest(false)),
        )
        for (response in attempts) {
            assertEquals(HttpStatusCode.Conflict, response.status, what)
            assertEquals(refusedAs, response.body<ProblemDetail>().type, what)
        }
    }

    // 1: every part of the seal, changed past the service.

    private class Change(
        val what: String,
        val engine: DatabaseEngine = DatabaseEngine.POSTGRESQL,
        val tls: TlsMode = TlsMode.DISABLED,
        val permission: Boolean = false,
        val certificates: String? = null,
        /** Certificates that cannot be read are refused as that, before the password is looked at; the password is flagged all the same. */
        val refusedAs: String = PasswordUnreadable.PROBLEM_TYPE,
        val apply: suspend PasswordSealTest.(id: UInt, elsewhere: AcceptCounter) -> Unit,
    )

    private fun changes(): List<Change> {
        val a = authority()
        val b = authority()
        return listOf(
            Change("tls weaker", tls = TlsMode.VERIFIED) { id, _ -> set(id, "tls", "REQUIRED") },
            Change("tls weaker still", tls = TlsMode.REQUIRED) { id, _ -> set(id, "tls", "DISABLED") },
            Change("tls stronger", tls = TlsMode.REQUIRED) { id, _ -> set(id, "tls", "VERIFIED") },
            Change("the permission on", tls = TlsMode.REQUIRED) { id, _ -> setFlag(id, "password_to_unverified", true) },
            Change("the permission off", tls = TlsMode.REQUIRED, permission = true) { id, _ ->
                setFlag(id, "password_to_unverified", false)
            },
            Change("a certificate put in its place", tls = TlsMode.VERIFIED, certificates = pem(a)) { id, _ ->
                set(id, "trusted_certificates", pem(b))
            },
            Change("the certificates taken away", tls = TlsMode.VERIFIED, certificates = pem(a)) { id, _ ->
                set(id, "trusted_certificates", null)
            },
            Change("certificates added where there were none", tls = TlsMode.VERIFIED) { id, _ -> set(id, "trusted_certificates", pem(b)) },
            Change(
                "certificates that no longer parse",
                tls = TlsMode.VERIFIED,
                certificates = pem(a),
                refusedAs = CertificatesUnreadable.PROBLEM_TYPE,
            ) { id, _ ->
                set(id, "trusted_certificates", "garbage")
            },
            Change("the same certificates, with other line ends", tls = TlsMode.VERIFIED, certificates = pem(a)) { id, _ ->
                set(id, "trusted_certificates", pem(a).replace("\n", "\r\n"))
            },
            Change("the engine", engine = DatabaseEngine.POSTGRESQL) { id, _ -> set(id, "engine", "MARIADB") },
            Change("the engine, to the one that sends it with every request", engine = DatabaseEngine.MYSQL) { id, _ ->
                set(id, "engine", "CLICKHOUSE")
            },
            Change("the host") { id, _ -> set(id, "host", "localhost") },
            Change("the port") { id, elsewhere -> setNumber(id, "port", elsewhere.port) },
            Change("the user") { id, _ -> set(id, "username", "somebody-else") },
        )
    }

    @Test
    fun `each part of what a password is sealed with, changed past the service, closes it`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        for (change in changes()) AcceptCounter().use { here ->
            AcceptCounter().use { elsewhere ->
                val connection = connection(here.port, change.tls, change.permission, change.certificates)
                val db = admin.addDatabase(engine = change.engine, connection = connection)

                // The control: as it was stored it opens, and is gone to, so that "nothing came" below is not a deaf listener.
                assertFalse(admin.shown(db.id).passwordUnreadable, "${change.what}: not even stored it opens")
                admin.post("/api/v1/databases/${db.id}/connection-test")
                assertEquals(1, here.connections(), "${change.what}: the control connected")

                change.apply(this@PasswordSealTest, db.id, elsewhere)

                admin.assertUnusable(db.id, change.what, change.refusedAs)
                assertEquals(1, here.connections(), "${change.what}: a password that does not open was handed to a server")
                assertEquals(0, elsewhere.connections(), change.what)
            }
        }
    }

    // 4: a ciphertext copied to another row.

    @Test
    fun `a ciphertext copied to a row that differs in one setting does not open there`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        val a = authority()
        val b = authority()
        AcceptCounter().use { here ->
            val base = connection(here.port, TlsMode.VERIFIED, certificates = pem(a))
            val source = admin.addDatabase(connection = base)
            val ciphertext = checkNotNull(column(source.id, "password_enc"))
            val others = mapOf(
                "another user" to base.copy(username = "other"),
                "another host" to base.copy(host = "localhost"),
                "another port" to base.copy(port = base.port + 1),
                "less TLS" to base.copy(tls = TlsMode.REQUIRED, trustedCertificates = null),
                "the permission" to base.copy(tls = TlsMode.REQUIRED, trustedCertificates = null, passwordToUnverifiedServer = true),
                "other certificates" to base.copy(trustedCertificates = pem(b)),
                "no certificates" to base.copy(trustedCertificates = null),
                "another engine" to base,
            )
            for ((what, connection) in others) {
                val engine = if (what == "another engine") DatabaseEngine.MARIADB else DatabaseEngine.POSTGRESQL
                val target = admin.addDatabase(engine = engine, connection = connection)
                assertFalse(admin.shown(target.id).passwordUnreadable, what)
                set(target.id, "password_enc", ciphertext)
                admin.assertUnusable(target.id, "copied to $what")
            }
            val twin = admin.addDatabase(connection = base)
            set(twin.id, "password_enc", ciphertext)
            assertFalse(admin.shown(twin.id).passwordUnreadable, "the same settings are what the password was stored for")
            assertEquals(0, here.connections())
            admin.post("/api/v1/databases/${twin.id}/connection-test")
            assertEquals(1, here.connections(), "and it is used there")
        }
    }

    // 2: the old form opens nowhere.

    @Test
    fun `a password sealed the old way under the current key never opens, not at use and not at any start`() {
        val other = strongEncryptionKey()
        AcceptCounter().use { here ->
            var id = 0u
            var healthy = 0u
            var old = ""
            testApplication {
                configureApp("security.encryption.key" to key)
                startApplication()
                clearOthers()
                val admin = catalogAdmin()
                healthy = admin.addDatabase(connection = connection(here.port)).id
                val db = admin.addDatabase(connection = connection(here.port))
                id = db.id
                old = FieldCipher(key).encrypt(password, oldSealOf("127.0.0.1", here.port, "reader"))
                set(id, "password_enc", old)

                admin.assertUnusable(db.id, "at use")
                assertEquals(0, here.connections())
            }
            // At a start with no previous key, one that is the same as the current one (it counts as none), and one that is another.
            for (previous in listOf(null, key, key.uppercase(), other)) testApplication {
                val settings = listOfNotNull("security.encryption.key" to key, previous?.let { "security.encryption.previousKey" to it })
                configureApp(*settings.toTypedArray())
                startApplication()
                assertEquals(old, column(id, "password_enc"), "a start rewrote it: previous ${if (previous == null) "none" else "set"}")
                val admin = catalogAdmin()
                admin.assertUnusable(id, "after a start with previous $previous")
                assertFalse(admin.shown(healthy).passwordUnreadable, "a healthy row is the control")
                assertEquals(0, here.connections())
            }
        }
    }

    // 3: nothing is carried over from the form before the seal: it opens at no start, whichever key is the current or the previous.

    @Test
    fun `a password stored the old way opens at no start, under the current key or the previous one, and stays as it is`() {
        val keyB = strongEncryptionKey()
        AcceptCounter().use { here ->
            var id = 0u
            var old = ""
            testApplication {
                configureApp("security.encryption.key" to key)
                startApplication()
                clearOthers()
                id = catalogAdmin().addDatabase(connection = connection(here.port, TlsMode.REQUIRED)).id
                old = FieldCipher(key).encrypt(password, oldSealOf("127.0.0.1", here.port, "reader"))
                set(id, "password_enc", old)
            }
            // The key that made it: as the previous one beside another current one (a rotation), as the current one beside another
            // previous one, as both, and alone.
            val starts = listOf<Pair<String, String?>>(keyB to key, key to keyB, key to key, key to null, keyB to null)
            for ((current, previous) in starts) testApplication {
                val rotation = previous?.let { "security.encryption.previousKey" to it }
                configureApp(*listOfNotNull("security.encryption.key" to current, rotation).toTypedArray())
                startApplication()
                assertEquals(old, column(id, "password_enc"), "a start wrote it again: ${current == key}, ${previous == key}")
                catalogAdmin().assertUnusable(id, "after a start")
            }
            assertEquals(0, here.connections())
        }
    }

    // 2 and 9: every start says which passwords do not open, and none stops it.

    @Test
    fun `every start says how many stored passwords do not open and which, and none is stopped by them`() {
        val keyB = strongEncryptionKey()
        AcceptCounter().use { here ->
            var sealed = 0u
            var rekeyed = 0u
            var moved = 0u
            var older = 0u
            var parked = 0u
            var parkedBefore: String? = null
            testApplication {
                configureApp("security.encryption.key" to key)
                startApplication()
                clearOthers()
                val admin = catalogAdmin()
                rekeyed = admin.addDatabase(connection = connection(here.port)).id
                moved = admin.addDatabase(connection = connection(here.port)).id
                older = admin.addDatabase(connection = connection(here.port)).id
                parked = admin.addDatabase(connection = connection(here.port)).id
                parkedBefore = column(parked, "password_enc")
                setFlag(parked, "marked_as_deleted", true)
                set(moved, "host", "elsewhere.example.test")
                set(older, "password_enc", FieldCipher(key).encrypt(password, oldSealOf("127.0.0.1", here.port, "reader")))
            }
            // Stored under the key that is current from now on: it opens at both starts.
            testApplication {
                configureApp("security.encryption.key" to keyB)
                startApplication()
                sealed = catalogAdmin().addDatabase(connection = connection(here.port)).id
            }
            // Without a previous key: the one stored under the old key does not open either.
            testApplication {
                configureApp("security.encryption.key" to keyB)
                val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    startApplication()
                    val said = logs.events.filter { "cannot be read" in it.formattedMessage }
                    assertEquals(1, said.size, "one line, and not one per row")
                    val line = said.single().formattedMessage
                    assertTrue("3 stored connection password(s)" in line, line)
                    assertTrue("databases [$rekeyed, $moved, $older]" in line, line)
                    assertTrue("older version" in line && "must be entered again" in line, line)
                    assertEquals("WARN", said.single().level.toString())
                    assertTrue(logs.events.none { "re-encrypted" in it.formattedMessage }, "nothing is rewritten without a previous key")
                    assertFalse(password in logs.text() || key in logs.text() || keyB in logs.text(), "a secret in a log")
                } finally {
                    logs.detach()
                }
            }
            // With the old key as the previous one: the rotation rewrites the two that open, and says which two do not.
            testApplication {
                configureApp("security.encryption.key" to keyB, "security.encryption.previousKey" to key)
                val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    startApplication()
                    val said = logs.events.filter { "cannot be read" in it.formattedMessage }
                    assertEquals(1, said.size)
                    val line = said.single().formattedMessage
                    assertTrue("2 stored connection password(s)" in line && "databases [$moved, $older]" in line, line)
                    assertTrue(logs.events.any { "re-encrypted 2 connection password(s)" in it.formattedMessage }, logs.text())
                    assertFalse(catalogAdmin().shown(rekeyed).passwordUnreadable, "carried to the new key by the rotation")
                    assertFalse(catalogAdmin().shown(sealed).passwordUnreadable)
                    assertTrue(catalogAdmin().shown(moved).passwordUnreadable)
                    assertEquals(parkedBefore, column(parked, "password_enc"), "a deleted database's is not carried to the new key")
                } finally {
                    logs.detach()
                }
            }
        }
    }

    @Test
    fun `a previous key that opens nothing does not stop a start, and the line says so`() {
        val keyB = strongEncryptionKey()
        var id = 0u
        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()
            clearOthers()
            id = catalogAdmin().addDatabase(connection = connection(1)).id
        }
        val before = runBlocking { column(id, "password_enc") }
        testApplication {
            configureApp("security.encryption.key" to keyB, "security.encryption.previousKey" to strongEncryptionKey())
            val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                startApplication()
                val line = logs.events.single { "cannot be read" in it.formattedMessage }.formattedMessage
                assertTrue("DATA_ENCRYPTION_KEY_PREVIOUS" in line, "the way out when a rotation was meant: $line")
                assertEquals(before, column(id, "password_enc"), "left as it is, for the right key to come back")
            } finally {
                logs.detach()
            }
        }
    }

    @Test
    fun `no more than twenty ids are in the line, and how many more`() {
        val ids = ArrayList<UInt>()
        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()
            clearOthers()
            val admin = catalogAdmin()
            repeat(23) { ids += admin.addDatabase(connection = connection(1)).id }
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("UPDATE databases SET host = 'moved.example.test' WHERE password_enc IS NOT NULL").execute()
            }
        }
        testApplication {
            configureApp("security.encryption.key" to key)
            val logs = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                startApplication()
                val line = logs.events.single { "cannot be read" in it.formattedMessage }.formattedMessage
                assertTrue("23 stored connection password(s)" in line, line)
                assertTrue("databases ${ids.sorted().take(20)} and 3 more" in line, line)
            } finally {
                logs.detach()
            }
        }
    }

    // 5: the rows are read as they are after a save that is under way, not as they were before it.

    @Test
    fun `a save under way while the passwords are looked at is read as it is after it`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        clearOthers()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = connection(1, TlsMode.REQUIRED))
        val before = checkNotNull(column(db.id, "password_enc"))
        val service = application.attributes[DatabaseServiceKey]
        coroutineScope {
            val locked = CompletableDeferred<Unit>()
            val committed = CompletableDeferred<Unit>()
            // An older version saving: the TLS mode changes, the ciphertext stays, and the transaction is still open.
            val saving = async(Dispatchers.IO) {
                suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("UPDATE databases SET tls = 'DISABLED' WHERE id = ").bind(db.id).execute()
                    locked.complete(Unit)
                    committed.await()
                }
            }
            locked.await()
            val settling = async(Dispatchers.IO) { service.settlePasswords(rewrite = true) }
            // The start is waiting for the row: asked of the database, not guessed with a pause.
            withTimeout(60_000) {
                while (suspendTransaction(sharedDatabaseForTests()) {
                        SqlText("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' ")
                            .sql("AND query LIKE '%password_enc%'").long()
                    } == 0L
                ) {
                    delay(20)
                }
            }
            committed.complete(Unit)
            saving.await()
            val settled = settling.await()

            assertEquals(listOf(db.id), settled.unreadable, "read after the save, where it does not open any more")
            assertEquals(0, settled.rewritten, "and nothing was written for it")
            assertEquals(before, column(db.id, "password_enc"))
        }
    }

    // 11 and 12: a row that cannot be sealed is unreadable, and stops nothing.

    @Test
    fun `a row without a password but with a host, and rows with an engine or a TLS mode nobody knows, are unreadable and stop nothing`() {
        val name = freshName("damaged") // of all four, so that the list can be asked for them among whatever other tests left
        var healthy = 0u
        var nobody = 0u
        var engine = 0u
        var tls = 0u
        AcceptCounter().use { here ->
            testApplication {
                configureApp("security.encryption.key" to key)
                startApplication()
                clearOthers()
                val admin = catalogAdmin()
                healthy = admin.addDatabase("$name-healthy", connection = connection(here.port)).id
                nobody = admin.addDatabase("$name-nobody", connection = connection(here.port)).id
                engine = admin.addDatabase("$name-engine", connection = connection(here.port)).id
                tls = admin.addDatabase("$name-tls", connection = connection(here.port)).id
                set(nobody, "password_enc", null)
                set(engine, "engine", "NOBODY-KNOWS")
                set(tls, "tls", "NOBODY-KNOWS")
            }
            // At a start without a previous key and at one with (the rotation walks every row).
            for (previous in listOf(null, strongEncryptionKey())) testApplication {
                val settings = listOfNotNull("security.encryption.key" to key, previous?.let { "security.encryption.previousKey" to it })
                configureApp(*settings.toTypedArray())
                startApplication() // it started
                val admin = catalogAdmin()
                DamagedRows.forget() // what a row's damage says is said once; each start says it again
                val logs = LogCapture(DamagedRows::class.java.name)
                val list = try {
                    admin.get("/api/v1/databases?q=$name")
                } finally {
                    logs.detach()
                }
                assertEquals(HttpStatusCode.OK, list.status, "the list of the others: ${list.bodyAsText().take(200)}")
                for (id in listOf(engine, tls)) {
                    assertTrue(logs.events.any { "Database $id is left out" in it.formattedMessage }, "the log names $id: ${logs.text()}")
                }
                assertEquals(setOf(healthy, nobody), list.body<DatabasePage>().items.map { it.id }.toSet(), "those that can be told")
                assertFalse(admin.shown(healthy).passwordUnreadable)
                assertTrue(admin.shown(nobody).passwordUnreadable, "no password at all is a password that cannot be read")
                admin.assertUnusable(nobody, "without a password")
                for (damaged in listOf(engine, tls)) {
                    val refused = admin.post("/api/v1/databases/$damaged/connection-test")
                    assertEquals(HttpStatusCode.Conflict, refused.status, "$damaged: ${refused.bodyAsText().take(200)}")
                }
                admin.post("/api/v1/databases/$healthy/connection-test")
            }
            assertEquals(2, here.connections(), "the healthy one, once per start, and nothing else")
        }
    }

    // 14: a row written with line breaks is not read as the settings its lines would spell.

    @Test
    fun `a row with a line break in its host or user, sealed for the text its lines would make, does not open`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        AcceptCounter().use { here ->
            val host = "127.0.0.1\n${here.port}\nreader"
            val user = "reader\nDISABLED"
            for ((what, setHost, setUser) in listOf(Triple("host", host, "reader"), Triple("user", "127.0.0.1", user))) {
                val db = admin.addDatabase(connection = connection(here.port))
                set(db.id, "host", setHost)
                set(db.id, "username", setUser)
                // What a seal that did not refuse would be: the lines of the settings, line breaks and all.
                val naive = listOf("v2", "POSTGRESQL", setHost, here.port.toString(), setUser, "DISABLED", "0", "").joinToString("\n")
                set(db.id, "password_enc", FieldCipher(key).encrypt(password, naive))
                admin.assertUnusable(db.id, "a line break in the $what")
            }
            assertEquals(0, here.connections())
        }
    }

    // 10c: setting the connection back to what the password was stored for needs no password.

    @Test
    fun `a password that opens under exactly the settings that are sent is kept, and any other is asked for`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        AcceptCounter().use { here ->
            val db = admin.addDatabase(connection = connection(here.port, TlsMode.REQUIRED))
            val before = checkNotNull(column(db.id, "password_enc"))
            set(db.id, "tls", "DISABLED")
            set(db.id, "host", "elsewhere.example.test")
            assertTrue(admin.shown(db.id).passwordUnreadable)

            // What it is stored for is what is sent: it is kept as it is.
            val original = asStored(here.port, TlsMode.REQUIRED, false, null)
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, original).status)
            assertEquals(before, column(db.id, "password_enc"), "kept byte for byte")
            assertFalse(admin.shown(db.id).passwordUnreadable)

            // Another thing than what it is stored for: asked for, and nothing written.
            set(db.id, "host", "elsewhere.example.test")
            val other = asStored(here.port, TlsMode.VERIFIED, false, null, host = "elsewhere.example.test")
            assertEquals(HttpStatusCode.BadRequest, admin.replace(db, other).status)
            assertEquals(before, column(db.id, "password_enc"))
        }
    }

    // 10b: what the trail says of a save.

    @Test
    fun `an update says in the trail if a password was entered, if the stored one could not be read, and the TLS mode`() =
        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()
            val admin = catalogAdmin()
            val db = admin.addDatabase(connection = connection(1, TlsMode.REQUIRED))
            withAuditCapture { audit ->
                fun saysAbout(entered: Boolean): (ch.qos.logback.classic.spi.ILoggingEvent) -> Boolean = {
                    it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                        it.hasKeyValue("passwordEntered", entered)
                }
                // A save that leaves the password alone, with the TLS mode as it was: the mode is there although it did not change.
                assertEquals(HttpStatusCode.NoContent, admin.replace(db, asStored(1, TlsMode.REQUIRED, false, null)).status)
                val kept = assertNotNull(audit.awaitEvent(saysAbout(false)), "the event is not there")
                assertTrue(kept.hasKeyValue("storedPasswordUnreadable", false), kept.keyValuePairs.toString())
                assertTrue(kept.hasKeyValue("tls", "REQUIRED"), kept.keyValuePairs.toString())

                // A password entered over one that could not be read, with the TLS mode it ends as.
                set(db.id, "host", "elsewhere.example.test")
                val entered = connection(1, TlsMode.VERIFIED).copy(host = "elsewhere.example.test")
                assertEquals(HttpStatusCode.NoContent, admin.replace(db, entered).status)
                val event = assertNotNull(audit.awaitEvent(saysAbout(true)), "the event is not there")
                assertTrue(event.hasKeyValue("storedPasswordUnreadable", true), event.keyValuePairs.toString())
                assertTrue(event.hasKeyValue("tls", "VERIFIED"), event.keyValuePairs.toString())
                assertFalse(event.keyValuePairs.toString().contains(password), "a password in the trail")
            }
        }

    // 7: unreadable certificates are said in the trail too, with a reason, in the one event.

    @Test
    fun `an attempt refused for certificates that cannot be read is in the trail, with its reason`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        val a = authority()
        AcceptCounter().use { here ->
            val db = admin.addDatabase(connection = connection(here.port, TlsMode.VERIFIED, certificates = pem(a)))
            set(db.id, "trusted_certificates", "garbage")
            withAuditCapture { audit ->
                admin.post("/api/v1/databases/${db.id}/connection-test")
                val event = assertNotNull(
                    audit.awaitEvent { it.message == "database.connection_unreadable" && it.hasKeyValue("databaseId", db.id.toLong()) },
                )
                assertTrue(event.hasKeyValue("reason", "certificates"), event.keyValuePairs.toString())
            }
        }
    }

    // 7 and 8: what is kept re-seals, and what cannot be read is not guessed at.

    @Test
    fun `a password that is kept follows the connection into what it is changed to`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        val a = authority("127.0.0.1")
        val b = authority("127.0.0.1")
        AcceptCounter().use { here ->
            class Keep(
                val what: String,
                val from: DatabaseConnectionRequest,
                val to: DatabaseConnectionRequest,
                val sealed: String,
            )
            val port = here.port
            val both = pem(a, b)
            val keeps = listOf(
                Keep(
                    "TLS made stronger",
                    connection(port, TlsMode.REQUIRED),
                    asStored(port, TlsMode.VERIFIED, false, null),
                    sealOf("POSTGRESQL", "127.0.0.1", port, "reader", "VERIFIED", false, null),
                ),
                Keep(
                    "the permission switched off",
                    connection(port, TlsMode.REQUIRED, permission = true),
                    asStored(port, TlsMode.REQUIRED, false, null),
                    sealOf("POSTGRESQL", "127.0.0.1", port, "reader", "REQUIRED", false, null),
                ),
                Keep(
                    "one of two certificates taken away",
                    connection(port, TlsMode.VERIFIED, certificates = both),
                    asStored(port, TlsMode.VERIFIED, false, pem(a)),
                    sealOf("POSTGRESQL", "127.0.0.1", port, "reader", "VERIFIED", false, pem(a)),
                ),
                Keep(
                    "the same two certificates, the other way round",
                    connection(port, TlsMode.VERIFIED, certificates = both),
                    asStored(port, TlsMode.VERIFIED, false, pem(b, a)),
                    sealOf("POSTGRESQL", "127.0.0.1", port, "reader", "VERIFIED", false, pem(b, a)),
                ),
                Keep(
                    "the permission replaced by a certificate",
                    connection(port, TlsMode.REQUIRED, permission = true),
                    asStored(port, TlsMode.VERIFIED, false, pem(a)),
                    sealOf("POSTGRESQL", "127.0.0.1", port, "reader", "VERIFIED", false, pem(a)),
                ),
            )
            for ((index, keep) in keeps.withIndex()) {
                val db = admin.addDatabase(connection = keep.from)
                val before = checkNotNull(column(db.id, "password_enc"))
                assertEquals(HttpStatusCode.NoContent, admin.replace(db, keep.to).status, keep.what)
                val after = checkNotNull(column(db.id, "password_enc"))

                assertNotEquals(before, after, "${keep.what}: it is sealed with the new settings, so it is written anew")
                assertEquals(password, FieldCipher(key).decrypt(after, keep.sealed), "${keep.what}: opens with the seal as stored")
                assertFalse(admin.shown(db.id).passwordUnreadable, keep.what)
                admin.post("/api/v1/databases/${db.id}/connection-test")
                assertEquals(index + 1, here.connections(), "${keep.what}: and is used")
            }
        }
    }

    @Test
    fun `a password that nothing under its seal has changed for is kept byte for byte, one that cannot be read too`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = connection(1, TlsMode.REQUIRED))
        val before = checkNotNull(column(db.id, "password_enc"))
        val renamed = admin.replace(db, asStored(1, TlsMode.REQUIRED, false, null), name = freshName("renamed"))
        assertEquals(HttpStatusCode.NoContent, renamed.status)
        assertEquals(before, column(db.id, "password_enc"), "a rename is no reason to write the password again")

        set(db.id, "host", "elsewhere.example.test")
        val unreadable = checkNotNull(column(db.id, "password_enc"))
        val moved = asStored(1, TlsMode.REQUIRED, false, null, host = "elsewhere.example.test")
        assertEquals(HttpStatusCode.NoContent, admin.replace(db, moved, name = freshName("renamed-again")).status)
        assertEquals(unreadable, column(db.id, "password_enc"), "a rename must not need the password, and must not lose it")
        assertTrue(admin.shown(db.id).passwordUnreadable)
    }

    @Test
    fun `a change under the seal of a password that cannot be read, sent without one, is refused and audited`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = connection(1, TlsMode.REQUIRED))
        set(db.id, "username", "somebody-else")
        val unreadable = checkNotNull(column(db.id, "password_enc"))
        val stronger = connection(1, TlsMode.VERIFIED, username = "somebody-else").copy(password = null)
        withAuditCapture { audit ->
            val refused = admin.replace(db, stronger)

            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertEquals(unreadable, column(db.id, "password_enc"), "nothing was written")
            assertEquals("REQUIRED", column(db.id, "tls"), "and the connection is as it was")
            val event = assertNotNull(
                audit.awaitEvent { it.message == "database.password_not_kept" && it.hasKeyValue("databaseId", db.id.toLong()) },
            )
            assertTrue(event.hasKeyValue("reasons", "unreadable"), "what the trail says: ${event.keyValuePairs}")
        }
        // Entering the password is the way out, and what it is sealed with is what is stored.
        assertEquals(HttpStatusCode.NoContent, admin.replace(db, stronger.copy(password = password)).status)
        val sealed = sealOf("POSTGRESQL", "127.0.0.1", 1, "somebody-else", "VERIFIED", false, null)
        assertEquals(password, FieldCipher(key).decrypt(checkNotNull(column(db.id, "password_enc")), sealed))
    }

    @Test
    fun `a password is sealed when the database is created, and what is sealed is what the contract and the row say`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        val a = authority()
        val connection = connection(5432, TlsMode.VERIFIED, certificates = pem(a), host = "db.example.test", username = "u")
        val db = admin.addDatabase(connection = connection)
        val stored = column(db.id, "trusted_certificates")
        assertEquals(
            password,
            FieldCipher(key).decrypt(
                checkNotNull(column(db.id, "password_enc")),
                sealOf("POSTGRESQL", "db.example.test", 5432, "u", "VERIFIED", false, stored),
            ),
            "the seal is of the certificates as they are stored, canonical, and not as they were sent",
        )
    }

    @Test
    fun `a host or a user with a line break cannot be written, so no two different places have the same seal`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        for (connection in listOf(connection(1, host = "a\n5432\nb"), connection(1, username = "u\nVERIFIED"))) {
            val refused = admin.postJson("/api/v1/databases", DatabaseRequest(freshName("sealed"), DatabaseEngine.POSTGRESQL, connection))
            assertEquals(HttpStatusCode.BadRequest, refused.status)
        }
        // And one that got there past the service has no seal: it does not open, and nothing is guessed from where the lines break.
        val db = admin.addDatabase(connection = connection(1))
        set(db.id, "username", "u\nDISABLED")
        assertTrue(admin.shown(db.id).passwordUnreadable)
    }

    @Test
    fun `a stored password that opens, and the engine it was sealed with, are the rows of every connectable engine`() = testApplication {
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        for (engine in listOf(DatabaseEngine.POSTGRESQL, DatabaseEngine.MYSQL, DatabaseEngine.MARIADB, DatabaseEngine.CLICKHOUSE)) {
            val db = admin.addDatabase(engine = engine, connection = connection(8123, TlsMode.REQUIRED, permission = true))
            assertEquals(
                password,
                FieldCipher(key).decrypt(
                    checkNotNull(column(db.id, "password_enc")),
                    sealOf(engine.name, "127.0.0.1", 8123, "reader", "REQUIRED", true, null),
                ),
                engine.name,
            )
        }
    }

    // A Redis that has no password is sealed like one that has: the empty text, and a missing text is no such thing.

    private fun redisWithout(tls: TlsMode = TlsMode.DISABLED) =
        connectionTo("127.0.0.1", 6379, "0", "default", null, tls).copy(noPassword = true)

    @Test
    fun `no password is the empty text sealed like a password, and a row with no text at all, or one that does not open, is unreadable`() =
        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()
            val admin = catalogAdmin()
            val db = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = redisWithout())
            val marker = checkNotNull(column(db.id, "password_enc"))
            assertEquals("", FieldCipher(key).decrypt(marker, sealOf("REDIS", "127.0.0.1", 6379, "default", "DISABLED", false, null)))
            val shown = admin.shown(db.id)
            assertFalse(shown.hasPassword)
            assertFalse(shown.passwordUnreadable)
            // Nothing that was written by hand is "no password": a NULL is unreadable for a Redis too.
            set(db.id, "password_enc", null)
            assertTrue(admin.shown(db.id).passwordUnreadable)
            admin.assertUnusable(db.id, "a Redis with a host and no text")
            // A marker that was sealed for another place does not open either, and so a changed host cannot make it a password-less read.
            set(db.id, "password_enc", marker)
            assertFalse(admin.shown(db.id).passwordUnreadable)
            set(db.id, "host", "elsewhere.example.test")
            admin.assertUnusable(db.id, "a marker for another place")
            set(db.id, "host", "127.0.0.1")
            set(db.id, "tls", "REQUIRED")
            admin.assertUnusable(db.id, "a marker for another TLS mode")
            // The empty text is no password of any other engine: a marker in a PostgreSQL row is a row that was written by hand.
            val postgres = admin.addDatabase(connection = connection(5432))
            val emptySeal = sealOf("POSTGRESQL", "127.0.0.1", 5432, "reader", "DISABLED", false, null)
            set(postgres.id, "password_enc", FieldCipher(key).encrypt("", emptySeal))
            admin.assertUnusable(postgres.id, "an empty password of a PostgreSQL")
        }

    @Test
    fun `the sealed no password is carried to the new key by the rotation like a password is`() {
        val keyB = strongEncryptionKey()
        var id = 0u
        val seal = sealOf("REDIS", "127.0.0.1", 6379, "default", "DISABLED", false, null)
        testApplication {
            configureApp("security.encryption.key" to key)
            startApplication()
            clearOthers()
            id = catalogAdmin().addDatabase(engine = DatabaseEngine.REDIS, connection = redisWithout()).id
        }
        testApplication {
            configureApp("security.encryption.key" to keyB, "security.encryption.previousKey" to key)
            startApplication()
            val admin = catalogAdmin()
            assertFalse(admin.shown(id).passwordUnreadable)
            assertFalse(admin.shown(id).hasPassword)
            assertEquals("", FieldCipher(keyB).decrypt(checkNotNull(column(id, "password_enc")), seal))
        }
        // Under the new key alone, without a previous one, it still opens: it was sealed anew, not only read.
        testApplication {
            configureApp("security.encryption.key" to keyB)
            startApplication()
            assertFalse(catalogAdmin().shown(id).passwordUnreadable)
        }
    }

    /**
     * The shared database outlives a test, and a later start with a previous key meets every password in it: one under a key that
     * nobody has any more would stop that start.
     */
    @AfterTest
    fun forgetEverything() = runBlocking { clearOthers() }
}
