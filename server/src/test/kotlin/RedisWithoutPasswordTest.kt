package ch.nokillswit

import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.RedisConnector
import ch.nokillswit.catalog.OverviewResponse
import ch.nokillswit.sync.SyncRunDetail
import ch.nokillswit.sync.SyncRunPage
import ch.nokillswit.sync.SyncStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A Redis that has no password: what "checked" comes to without `AUTH` (a `PING` for the default user and `AUTH user ""` for another),
 * what a server answers when it has a password that was not given, or has none and was given one, on the versions that differ, and
 * what an administrator may say about it through the API.
 */
class RedisWithoutPasswordTest {
    private val connector = RedisConnector()

    private fun problemOf(block: () -> Unit): ConnectionProblem = assertFailsWith<ConnectorException> { block() }.problem

    @Test
    fun `a Redis with no password is tested and read, with no word and without TLS, and nothing but what is documented is sent`() {
        val open = RedisSource.OPEN.shop()
        val target = open.target(permitted = false)
        assertEquals("", target.password)
        val facts = connector.test(target)
        assertTrue(facts.version.startsWith("Redis 8."), facts.version)
        assertEquals(listOf("db0", "db1"), facts.schemas)
        val withPassword = RedisSource.PLAIN.shop()
        val names = { source: RedisSource ->
            connector.import(source.target()).schemas.associate { it.name to it.tables.map { table -> table.name }.sorted() }
        }
        assertEquals(names(withPassword), names(open))
        assertFalse(connector.import(target).sampled)
    }

    @Test
    fun `a Redis that is not told a password it needs says so, and a wrong one is still a wrong one`() {
        val plain = RedisSource.PLAIN.shop()
        assertEquals(ConnectionProblem.PASSWORD_REQUIRED, problemOf { connector.test(plain.target(password = "")) })
        assertEquals(ConnectionProblem.PASSWORD_REQUIRED, problemOf { connector.import(plain.target(password = "")) })
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(plain.target(password = "not-it")) })
        // Another user is signed in with an empty password, which a user with a password, and one that is not there, refuse alike.
        plain.user("has-a-password", RedisSource.READER_RULES)
        for (user in listOf("has-a-password", "nobody")) {
            val problem = problemOf { connector.test(plain.target(username = user, password = "")) }
            assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problem, user)
        }
    }

    @Test
    fun `a Redis with no password that is given one says it has none`() {
        val open = RedisSource.OPEN.shop()
        assertEquals(ConnectionProblem.PASSWORD_NOT_SET, problemOf { connector.test(open.target(password = "a-password")) })
        assertEquals(ConnectionProblem.PASSWORD_NOT_SET, problemOf { connector.import(open.target(password = "a-password")) })
        // A user is another thing: whatever the password, a server that does not know the user refuses it.
        assertEquals(
            ConnectionProblem.AUTHENTICATION_FAILED,
            problemOf { connector.test(open.target(username = "nobody", password = "a-password")) },
        )
    }

    @Test
    fun `an ACL user that has no password signs in with none, and reads with what the documented list gives`() {
        val open = RedisSource.own().also { it.cli("CONFIG", "SET", "requirepass", "") }
        val rules = RedisSource.READER_RULES.split(" ").toTypedArray()
        check(open.cli("ACL", "SETUSER", "open-reader", "on", "nopass", *rules) == "OK")
        open.script("for i = 1, 25 do redis.call('SET', 'order:' .. i, 'v') end")
        val target = open.target(username = "open-reader", password = "", permitted = false)
        assertTrue(connector.test(target).version.startsWith("Redis 8."))
        assertEquals(listOf("order:{id}"), connector.import(target).schemas.single().tables.map { it.name })
    }

    @Test
    fun `the versions of Redis that differ answer the same, as far as Hypatia can tell`() {
        for (image in listOf(REDIS_6, REDIS_7)) {
            val open = RedisSource.of(image, password = "")
            val locked = RedisSource.of(image, password = "redis-root-in-a-test")
            val version = connector.test(open.target(permitted = false)).version
            assertTrue(version.startsWith("Redis "), version)
            assertEquals(version, connector.test(locked.target()).version)
            assertEquals(ConnectionProblem.PASSWORD_REQUIRED, problemOf { connector.test(locked.target(password = "")) }, image)
            assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(locked.target(password = "not-it")) }, image)
            assertEquals(ConnectionProblem.PASSWORD_NOT_SET, problemOf { connector.test(open.target(password = "a-password")) }, image)
            assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(open.target(username = "nobody")) }, image)
        }
    }

    @Test
    fun `Redis 5 answers a wrong password with a plain error, which is told from no password by one PING`() {
        val open = RedisSource.of(REDIS_5, password = "")
        val locked = RedisSource.of(REDIS_5, password = "redis-root-in-a-test")
        assertTrue(connector.test(open.target(permitted = false)).version.startsWith("Redis 5."))
        assertTrue(connector.test(locked.target()).version.startsWith("Redis 5."))
        // "ERR invalid password" is a wrong password, and "ERR Client sent AUTH, but no password is set" is no password to give.
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(locked.target(password = "not-it")) })
        assertEquals(ConnectionProblem.PASSWORD_NOT_SET, problemOf { connector.test(open.target(password = "a-password")) })
        assertEquals(ConnectionProblem.PASSWORD_REQUIRED, problemOf { connector.test(locked.target(password = "")) })
        // Redis 5 has no users: a name is a password that was not given where the server has one, and a password it does not have.
        val nobody = locked.target(username = "nobody", password = "")
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, problemOf { connector.test(nobody) })
        assertEquals(ConnectionProblem.PASSWORD_NOT_SET, problemOf { connector.test(open.target(username = "nobody", password = "")) })
    }

    private fun connection(source: RedisSource, password: String? = null, noPassword: Boolean = false): DatabaseConnectionRequest {
        val target = source.target()
        return connectionTo(target.host, target.port, "0", "default", password).copy(noPassword = noPassword)
    }

    private suspend fun HttpClient.shown(id: UInt) = checkNotNull(get("/api/v1/databases/$id").body<DatabaseResponse>().connection)

    private suspend fun HttpClient.replace(db: DatabaseResponse, connection: DatabaseConnectionRequest?, name: String = db.name) =
        putJson("/api/v1/databases/${db.id}", DatabaseRequest(name, DatabaseEngine.REDIS, connection))

    @Test
    fun `an administrator catalogues a Redis that has no password, and says so`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val open = RedisSource.OPEN.shop()
        // The word means nothing without a password, and is not kept; without TLS none is needed.
        val said = connection(open, noPassword = true).copy(passwordToUnverifiedServer = true)
        val db = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = said)
        val shown = admin.shown(db.id)
        assertFalse(shown.hasPassword)
        assertFalse(shown.passwordUnreadable)
        assertFalse(shown.passwordToUnverifiedServer)
        assertEquals(TlsMode.DISABLED, shown.tls)

        val test = admin.connectionTest(db.id)
        assertTrue(test.ok, "${test.problem}")
        assertEquals(listOf("db0", "db1"), test.schemas)
        val run = admin.importOverConnection(db.id)
        assertEquals(SyncStatus.SUCCEEDED, run.run.status, "${run.run.problem}")

        // The same server with a password it does not have, and one with a password that was not given, are told apart.
        val sent = connection(open, "a-password").copy(passwordToUnverifiedServer = true)
        val given = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = sent)
        assertEquals(ConnectionProblem.PASSWORD_NOT_SET, admin.connectionTest(given.id).problem)
        val locked = RedisSource.PLAIN.shop()
        val missing = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = connection(locked, noPassword = true))
        assertEquals(ConnectionProblem.PASSWORD_REQUIRED, admin.connectionTest(missing.id).problem)
        assertEquals(ConnectionProblem.PASSWORD_REQUIRED, admin.importOverConnection(missing.id).run.problem)
    }

    @Test
    fun `that a named Redis has no password is told to an administrator only, wherever a run is read`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val given = admin.addDatabase(
            engine = DatabaseEngine.REDIS,
            connection = connection(RedisSource.OPEN.shop(), "a-password").copy(passwordToUnverifiedServer = true),
        )
        val run = admin.importOverConnection(given.id).run
        assertEquals(ConnectionProblem.PASSWORD_NOT_SET, run.problem)
        // The administrator reads it in the list, in the run, on the database and in the totals.
        val notSet = ConnectionProblem.PASSWORD_NOT_SET
        assertEquals(notSet, admin.get("/api/v1/databases/${given.id}/sync-runs").body<SyncRunPage>().items.first().problem)
        assertEquals(notSet, admin.get("/api/v1/databases/${given.id}").body<DatabaseResponse>().lastSync?.problem)
        assertTrue(admin.get("/api/v1/overview").body<OverviewResponse>().recentSyncs.any { it.run.problem == notSet })
        // Everybody else reads a failed sign-in: it would tell them that a named server takes a connection with no password.
        val failed = ConnectionProblem.AUTHENTICATION_FAILED
        assertEquals(failed, user.get("/api/v1/databases/${given.id}/sync-runs").body<SyncRunPage>().items.first().problem)
        assertEquals(failed, user.get("/api/v1/databases/${given.id}/sync-runs/${run.id}").body<SyncRunDetail>().run.problem)
        assertEquals(failed, user.get("/api/v1/databases/${given.id}").body<DatabaseResponse>().lastSync?.problem)
        val totals = user.get("/api/v1/overview").body<OverviewResponse>().recentSyncs.filter { it.run.databaseId == given.id }
        assertTrue(totals.isNotEmpty() && totals.all { it.run.problem == failed })
        assertFalse("PASSWORD_NOT_SET" in user.get("/api/v1/databases/${given.id}/sync-runs").bodyAsText())
    }

    @Test
    fun `no password is said, and a password that is only left out is still a forgotten field`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val base = connectionTo("redis.example.test", 6379, "0", "default", null, TlsMode.VERIFIED)
        suspend fun create(engine: DatabaseEngine, connection: DatabaseConnectionRequest) =
            admin.postJson("/api/v1/databases", DatabaseRequest(freshName("r"), engine, connection))

        val forgotten = create(DatabaseEngine.REDIS, base)
        assertEquals(HttpStatusCode.BadRequest, forgotten.status)
        assertContains(forgotten.bodyAsText(), "password is required")
        // An empty password is no more than a field that was left empty.
        assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.REDIS, base.copy(password = "")).status)

        val both = create(DatabaseEngine.REDIS, base.copy(password = "pw", noPassword = true))
        assertEquals(HttpStatusCode.BadRequest, both.status)
        assertContains(both.bodyAsText(), "noPassword cannot be sent with a password")
        assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.POSTGRESQL, base.copy(noPassword = true)).status)
        assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.CLICKHOUSE, base.copy(noPassword = true)).status)
        assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.MYSQL, base.copy(noPassword = true)).status)

        // With no password there is nothing to guard: neither TLS nor the word is asked for.
        for (tls in TlsMode.entries) {
            assertEquals(HttpStatusCode.Created, create(DatabaseEngine.REDIS, base.copy(noPassword = true, tls = tls)).status, "$tls")
        }
        // The password of a Redis still is guarded.
        assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.REDIS, base.copy(password = "pw", tls = TlsMode.DISABLED)).status)
    }

    @Test
    fun `an edit never takes a password away unless it says no password, and a Redis without one is not asked for one`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        withAuditCapture { capture ->
            val locked = RedisSource.PLAIN.shop()
            val with = connection(locked, "redis-root-in-a-test").copy(passwordToUnverifiedServer = true)
            val db = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = with)
            assertTrue(admin.shown(db.id).hasPassword)

            // Saved without a password and without saying so, it keeps the one that was stored (as every connection does).
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, with.copy(password = null), name = "${db.name}-renamed").status)
            assertTrue(admin.shown(db.id).hasPassword)
            assertTrue(admin.connectionTest(db.id).ok)

            // Said, it is taken away, and the audit trail says so; the server then asks for one.
            val dropped = admin.replace(db, with.copy(password = null, noPassword = true), name = "${db.name}-renamed")
            assertEquals(HttpStatusCode.NoContent, dropped.status)
            val after = admin.shown(db.id)
            assertFalse(after.hasPassword)
            assertFalse(after.passwordUnreadable)
            assertFalse(after.passwordToUnverifiedServer)
            val removed = assertNotNull(
                capture.awaitEvent {
                    it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                        it.hasKeyValue("passwordRemoved", true)
                },
            )
            assertTrue(removed.hasKeyValue("noPassword", true))
            assertEquals(ConnectionProblem.PASSWORD_REQUIRED, admin.connectionTest(db.id).problem)

            // A Redis saved without one stays so when it is saved as it is, and when it is moved: no password goes anywhere.
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, connection(locked), name = "${db.name}-again").status)
            assertFalse(admin.shown(db.id).hasPassword)
            val moved = connection(locked).copy(host = "elsewhere.example.test", tls = TlsMode.REQUIRED)
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, moved).status)
            assertFalse(admin.shown(db.id).hasPassword)
            // The place that changed is said, never where to.
            val placed = assertNotNull(
                capture.awaitEvent {
                    it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) && it.hasKeyValue("placeChanged", true)
                },
            )
            assertFalse("elsewhere" in placed.formattedMessage + placed.keyValuePairs.orEmpty().joinToString())
            // The word has nothing to guard where there is no password: whatever the request says, it is stored off.
            fun updates() = capture.events.filter { it.message == "database.updated" && it.hasKeyValue("databaseId", db.id.toLong()) }
            val before = updates().size
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, moved.copy(passwordToUnverifiedServer = true)).status)
            assertFalse(admin.shown(db.id).passwordToUnverifiedServer)
            // What the trail says is what was stored, and not what the request asked for.
            assertNotNull(capture.awaitEvent { updates().size > before })
            assertTrue(updates().last().hasKeyValue("passwordToUnverifiedServer", false), "the word as it was stored")
            val saidBoth = moved.copy(passwordToUnverifiedServer = true, noPassword = true)
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, saidBoth).status)
            assertFalse(admin.shown(db.id).passwordToUnverifiedServer)
            assertTrue(capture.events.none { it.message == "database.password_not_kept" && it.hasKeyValue("databaseId", db.id.toLong()) })

            // A password that is entered is guarded as ever, and then it is stored and seals where it may go.
            val unguarded = connection(locked, "redis-root-in-a-test")
            val refused = admin.replace(db, unguarded)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertContains(refused.bodyAsText(), "Redis is given the password as it is")
            assertNotNull(
                capture.awaitEvent {
                    it.message == "database.password_not_kept" && it.hasKeyValue("databaseId", db.id.toLong()) &&
                        it.hasKeyValue("reasons", "unguarded")
                },
            )
            assertEquals(HttpStatusCode.NoContent, admin.replace(db, unguarded.copy(passwordToUnverifiedServer = true)).status)
            assertTrue(admin.shown(db.id).hasPassword)
            assertTrue(admin.connectionTest(db.id).ok)
            // The password was entered for this place: it does not go with a move, nor does the word go away without it.
            val elsewhere = unguarded.copy(password = null, port = 6380, passwordToUnverifiedServer = true)
            assertEquals(HttpStatusCode.BadRequest, admin.replace(db, elsewhere).status)
        }
    }

    @Test
    fun `a database without a connection cannot get one by leaving the password out`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase(engine = DatabaseEngine.REDIS)
        val refused = admin.replace(db, connection(RedisSource.OPEN).copy(tls = TlsMode.VERIFIED))
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertContains(refused.bodyAsText(), "password is required")
        assertEquals(HttpStatusCode.NoContent, admin.replace(db, connection(RedisSource.OPEN, noPassword = true)).status)
        assertFalse(admin.shown(db.id).hasPassword)
    }

    private companion object {
        /** `redis:5`, `redis:6.2` and `redis:7`, by their digests like the one the other tests read: what they say is what they say. */
        const val REDIS_5 = "redis@sha256:fc5ecd863862f89f04334b7cbb57e93c9790478ea8188a49f6e57b0967d38c75"
        const val REDIS_6 = "redis@sha256:c1198c5ef10fbd0fefe26662bf27eec3fec17dbae77b025e1a45aeb6b9a4f231"
        const val REDIS_7 = "redis@sha256:19f8c410eb398a34e767a57c9fd37cb9fb6e8c7b34439db8e8b856d861c10669"
    }
}
