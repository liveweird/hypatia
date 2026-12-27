package ch.nokillswit

import ch.nokillswit.catalog.CertificatesUnreadable
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.PasswordUnreadable
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * A stored password that no longer opens, and stored certificates that no longer parse, say so: on the connection that an
 * administrator is shown, and as a `409` of their own type for a person who tries to use it. Nothing is connected to meanwhile (a
 * listener counts what comes), and a person's attempt is in the audit trail.
 */
class UnreadableConnectionTest {
    private val password = "unreadable-pw"

    private fun connectionTo(port: Int, tls: TlsMode = TlsMode.DISABLED) = connectionTo("127.0.0.1", port, "x", "reader", password, tls)

    private suspend fun write(id: UInt, set: String, value: String?) {
        suspendTransaction(sharedDatabaseForTests()) {
            val statement = SqlText("UPDATE databases SET $set = ")
            (if (value == null) statement.sql("NULL") else statement.bind(value)).sql(" WHERE id = ").bind(id).execute()
        }
    }

    private suspend fun writePort(id: UInt, port: Int) = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE databases SET port = ").bind(port.toLong()).sql(" WHERE id = ").bind(id).execute()
    }

    private suspend fun HttpClient.shown(id: UInt) = get("/api/v1/databases/$id").body<DatabaseResponse>().connection

    private suspend fun HttpClient.replace(
        db: DatabaseResponse,
        connection: DatabaseConnectionRequest?,
        name: String = db.name,
    ): HttpResponse =
        putJson("/api/v1/databases/${db.id}", DatabaseRequest(name, db.engine, connection))

    private suspend fun HttpClient.refusedWith(response: HttpResponse, type: String, message: String) {
        assertEquals(HttpStatusCode.Conflict, response.status)
        val problem = response.body<ProblemDetail>()
        assertEquals(type, problem.type)
        assertEquals(message, problem.detail, "words of ours that name nothing")
    }

    private suspend fun runs(id: UInt): Long = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) AS n FROM sync_runs WHERE database_id = ").bind(id).rows { it.long("n") }.single()
    }

    // The password: every part of where it was stored, written past the service.

    /** One part of where a password was stored, written past the service; [moved] is the connection as the row says afterwards. */
    private class Move(
        val what: String,
        val change: suspend (UInt, AcceptCounter) -> Unit,
        val moved: (DatabaseConnectionRequest, AcceptCounter) -> DatabaseConnectionRequest,
    )

    private val moves = listOf(
        Move("host", { id, _ -> write(id, "host", "localhost") }, { connection, _ -> connection.copy(host = "localhost") }),
        Move("port", { id, elsewhere -> writePort(id, elsewhere.port) }, { connection, other -> connection.copy(port = other.port) }),
        Move("username", { id, _ -> write(id, "username", "other") }, { connection, _ -> connection.copy(username = "other") }),
    )

    @Test
    fun `a password stored for another place says so, is refused with its own type, and nothing is connected to`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        for (move in moves) AcceptCounter().use { here ->
            AcceptCounter().use { elsewhere ->
                val db = admin.addDatabase(connection = connectionTo(here.port))

                // The control: as it was stored, the connection is gone to, so that "nothing came" below is not a deaf listener.
                assertEquals(false, admin.shown(db.id)?.passwordUnreadable, move.what)
                admin.post("/api/v1/databases/${db.id}/connection-test")
                assertEquals(1, here.connections(), "${move.what}: the control connected")

                move.change(db.id, elsewhere)
                val shown = assertNotNull(admin.shown(db.id), move.what)
                assertTrue(shown.hasPassword && shown.passwordUnreadable, "${move.what}: a password is stored and it cannot be opened")
                assertFalse(shown.trustedCertificatesUnreadable, move.what)
                val test = admin.post("/api/v1/databases/${db.id}/connection-test")
                admin.refusedWith(test, PasswordUnreadable.PROBLEM_TYPE, PasswordUnreadable.MESSAGE)
                admin.refusedWith(
                    admin.postJson("/api/v1/databases/${db.id}/sync-runs", SyncRequest(false)),
                    PasswordUnreadable.PROBLEM_TYPE,
                    PasswordUnreadable.MESSAGE,
                )
                assertEquals(0, runs(db.id), "${move.what}: no run was made for an import that could not start")
                assertEquals(1, here.connections(), "${move.what}: the unreadable password was handed to a server")
                assertEquals(0, elsewhere.connections(), "${move.what}: or to the one it was moved to")

                // Entering the password again is the way out, and then the connection is made, to the place the row says.
                val again = move.moved(connectionTo(here.port), elsewhere).copy(password = password)
                assertEquals(HttpStatusCode.NoContent, admin.replace(db, again).status, move.what)
                assertEquals(false, admin.shown(db.id)?.passwordUnreadable, move.what)
                admin.post("/api/v1/databases/${db.id}/connection-test")
                val toNewPlace = if (move.what == "port") elsewhere else here
                assertEquals(if (move.what == "port") 1 else 2, toNewPlace.connections(), "${move.what}: entered again, it connects")
            }
        }
    }

    @Test
    fun `a Redis with no stored text at all, or a marker that does not open, is refused like any other engine`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            AcceptCounter().use { here ->
                val noPassword = connectionTo("127.0.0.1", here.port, "0", "default", null).copy(noPassword = true)
                val db = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = noPassword)
                val shown = assertNotNull(admin.shown(db.id))
                assertFalse(shown.hasPassword || shown.passwordUnreadable, "saved with no password, and sealed so")
                val moved = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = noPassword)
                // Somebody who can write the row empties it, or points the marker at a server of their own: it is not "no password".
                write(db.id, "password_enc", null)
                write(moved.id, "host", "localhost")
                for ((what, id) in listOf("a NULL" to db.id, "a marker of another place" to moved.id)) {
                    assertTrue(assertNotNull(admin.shown(id)).passwordUnreadable, what)
                    admin.refusedWith(
                        admin.post("/api/v1/databases/$id/connection-test"),
                        PasswordUnreadable.PROBLEM_TYPE,
                        PasswordUnreadable.MESSAGE,
                    )
                    admin.refusedWith(
                        admin.postJson("/api/v1/databases/$id/sync-runs", SyncRequest(false)),
                        PasswordUnreadable.PROBLEM_TYPE,
                        PasswordUnreadable.MESSAGE,
                    )
                }
                assertEquals(0, here.connections(), "nothing was connected to")
            }
        }

    @Test
    fun `a stored password that opens, and a connection that has none to open, are not unreadable`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = connectionTo(1))
        val connection = assertNotNull(admin.shown(db.id))
        assertTrue(connection.hasPassword)
        assertFalse(connection.passwordUnreadable)
        assertFalse(connection.trustedCertificatesUnreadable)
        assertNull(admin.addDatabase().connection, "a database without a connection has no flag to carry")
    }

    @Test
    fun `an unreadable password can still be renamed and rescheduled, and still says so`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = connectionTo(1))
        write(db.id, "host", "elsewhere.example.test")
        val moved = connectionTo(1).copy(host = "elsewhere.example.test", password = null)

        assertEquals(HttpStatusCode.NoContent, admin.replace(db, moved, name = freshName("renamed")).status)

        assertTrue(assertNotNull(admin.shown(db.id)).passwordUnreadable, "a rename is no way to read a password")
    }

    @Test
    fun `only an administrator is shown the connection, and with it either flag`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val db = admin.addDatabase(connection = connectionTo(1, TlsMode.VERIFIED))
        write(db.id, "host", "elsewhere.example.test")
        write(db.id, "trusted_certificates", "garbage")

        val seenByAdmin = assertNotNull(admin.shown(db.id))
        assertTrue(seenByAdmin.passwordUnreadable && seenByAdmin.trustedCertificatesUnreadable)
        for (path in listOf("/api/v1/databases/${db.id}", "/api/v1/databases?q=${db.name}")) {
            val body = user.get(path).bodyAsText()
            assertFalse("Unreadable" in body, "$path: a flag reached somebody who may not see how the database is reached")
            assertFalse("elsewhere" in body, path)
        }
        assertNull(user.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection)
        val listed = admin.get("/api/v1/databases?q=${db.name}").body<DatabasePage>().items.single()
        assertTrue(assertNotNull(listed.connection).passwordUnreadable, "the list says it too, for the card")
    }

    @Test
    fun `inside the server, and for whoever is not an administrator, nothing is worked out of what is stored with a connection`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val db = admin.addDatabase(connection = connectionTo(1, TlsMode.VERIFIED))
            write(db.id, "host", "elsewhere.example.test")
            write(db.id, "trusted_certificates", "garbage")
            val service = application.attributes[DatabaseServiceKey]
            val byName = PageRequest(1, 50, listOf(SortField("name", descending = false)))

            val inside = listOfNotNull(
                service.read(db.id),
                service.findByName(db.name, Reach.EVERYTHING),
                service.list(db.name, null, byName, Reach.EVERYTHING).items.single { it.id == db.id },
            )
            assertEquals(3, inside.size)
            for (seen in inside) {
                val connection = assertNotNull(seen.connection)
                assertFalse(connection.passwordUnreadable)
                assertFalse(connection.trustedCertificatesUnreadable)
            }
            val asAdministrator = assertNotNull(assertNotNull(service.read(db.id, asAdministrator = true)).connection)
            assertTrue(asAdministrator.passwordUnreadable && asAdministrator.trustedCertificatesUnreadable)
        }

    // The certificates: the same, for text that was written by somebody who is not this program.

    @Test
    fun `stored certificates that no longer parse say so beside an empty list, and with their own type`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        AcceptCounter().use { server ->
            val db = admin.addDatabase(connection = connectionTo(server.port, TlsMode.VERIFIED))
            write(db.id, "trusted_certificates", "garbage")

            val shown = assertNotNull(admin.shown(db.id))
            assertEquals(emptyList(), shown.trustedCertificates, "shown as none")
            assertTrue(shown.trustedCertificatesUnreadable, "and it is said that none is not what was stored")
            // The password is sealed with the certificates as they are stored, so it no longer opens either; the connection says
            // what is wrong with the certificates first, which is what an administrator can mend.
            assertTrue(shown.passwordUnreadable)
            admin.refusedWith(
                admin.post("/api/v1/databases/${db.id}/connection-test"),
                CertificatesUnreadable.PROBLEM_TYPE,
                CertificatesUnreadable.MESSAGE,
            )
            admin.refusedWith(
                admin.postJson("/api/v1/databases/${db.id}/sync-runs", SyncRequest(false)),
                CertificatesUnreadable.PROBLEM_TYPE,
                CertificatesUnreadable.MESSAGE,
            )
            assertEquals(0, server.connections())
        }
    }

    @Test
    fun `certificates that mean nothing are not judged, and not said to be unreadable`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = connectionTo(1, TlsMode.REQUIRED))
        write(db.id, "trusted_certificates", "garbage")
        assertFalse(assertNotNull(admin.shown(db.id)).trustedCertificatesUnreadable, "the certificate is not checked there")
    }

    // The trail: who tried, on which database, and nothing of where it leads.

    @Test
    fun `a person's attempt with a password that cannot be read is in the audit trail, and an attempt that failed otherwise is not`() =
        testApplication {
            usePostgresTestcontainer()
            val (admin, adminId) = catalogAdminAndId()
            val db = admin.addDatabase(connection = connectionTo(1))
            val without = admin.addDatabase()
            write(db.id, "host", "secret-host.example.test")
            withAuditCapture { audit ->
                admin.post("/api/v1/databases/${without.id}/connection-test") // a conflict of another kind
                assertEquals(HttpStatusCode.Conflict, admin.post("/api/v1/databases/${db.id}/connection-test").status)
                assertEquals(HttpStatusCode.Conflict, admin.postJson("/api/v1/databases/${db.id}/sync-runs", SyncRequest(true)).status)

                val events = awaitUnreadable(audit, 2)
                assertEquals(2, events.size, "one for each attempt")
                for (event in events) {
                    assertTrue(event.hasKeyValue("byUserId", adminId.toLong()))
                    assertTrue(event.hasKeyValue("databaseId", db.id.toLong()))
                    assertTrue(event.hasKeyValue("reason", "password"))
                    val keys = event.keyValuePairs.orEmpty().map { it.key }.toSet()
                    assertEquals(setOf("byUserId", "databaseId", "reason"), keys, "nothing else")
                }
                val everything = audit.events.joinToString("\n") { event ->
                    event.formattedMessage + event.keyValuePairs.orEmpty().joinToString(" ") { pair -> "${pair.key}=${pair.value}" }
                }
                assertFalse("secret-host" in everything, "where the connection leads is not in the trail")
                assertTrue(events.none { it.hasKeyValue("databaseId", without.id.toLong()) }, "no connection is no unreadable password")
            }
        }

    private suspend fun awaitUnreadable(audit: LogCapture, wanted: Int): List<ch.qos.logback.classic.spi.ILoggingEvent> {
        fun seen() = audit.events.filter { it.message == "database.connection_unreadable" }
        audit.awaitEvent { seen().size >= wanted }
        return seen()
    }

    @Test
    fun `the problem a run is stored with, and the words of both exceptions, are the ones the contract names`() {
        assertEquals("urn:hypatia:connection-password-unreadable", PasswordUnreadable.PROBLEM_TYPE)
        assertEquals("urn:hypatia:trusted-certificates-unreadable", CertificatesUnreadable.PROBLEM_TYPE)
        assertTrue(ConnectionProblem.PASSWORD_UNREADABLE.name.length < 30, "the column of a run is no wider")
    }
}
