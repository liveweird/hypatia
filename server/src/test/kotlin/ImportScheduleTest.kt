package ch.nokillswit

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.CONNECTABLE_ENGINES
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.ImportScheduleRequest
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.SchemaConnector
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.ServerFacts
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.sync.ImportNotices
import ch.nokillswit.sync.ImportSchedule
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.SyncService
import ch.nokillswit.sync.SyncSource
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.sync.SyncSummary
import ch.nokillswit.sync.importNoticeBody
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.net.ServerSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE

/** Imports that start themselves: when, in whose name, what they leave behind and what they tell. */
class ImportScheduleTest {
    /** Reads whatever [schema] gives at that moment. */
    private class Source(override val engine: DatabaseEngine) : SchemaConnector {
        var schema: () -> SchemaSnapshot = { SchemaSnapshot("public") }

        override fun test(target: ConnectionTarget) = ServerFacts("1.0", emptyList())

        override fun read(target: ConnectionTarget) = listOf(schema())
    }

    private class Post : Mailer {
        val sent = mutableListOf<Triple<String, String, String>>()
        var broken = false

        override suspend fun send(to: String, subject: String, body: String) {
            if (broken) error("smtp says no to $to")
            sent += Triple(to, subject, body)
        }
    }

    private val database = sharedDatabaseForTests()
    private val databases = DatabaseService(database, FieldCipher(strongEncryptionKey()))
    private val source = Source(DatabaseEngine.POSTGRESQL)
    private val connectors = CONNECTABLE_ENGINES.associateWith { if (it == source.engine) source else Source(it) }
    private val sync = SyncService(database, databases, connectors)
    private val post = Post()
    private val schedule = ImportSchedule(databases, sync, ImportNotices(UserService(database), post, "https://hypatia.example"))

    @AfterTest
    fun close() = sync.close()

    private fun request(schedule: ImportScheduleRequest?, name: String = freshName("plan")) = DatabaseRequest(
        name, DatabaseEngine.POSTGRESQL,
        DatabaseConnectionRequest("db.example.test", 5432, "x", "u", "pw", TlsMode.DISABLED, listOf("public"), schedule),
    )

    private suspend fun next(id: UInt): Long? = checkNotNull(databases.read(id)).connection?.schedule?.nextAt

    private suspend fun runs(id: UInt): List<SyncRunResponse> =
        checkNotNull(sync.list(id, PageRequest(1, 50, listOf(SortField("id", descending = true))))).items

    /** A database on a schedule, gone afterwards: what is due is due for every test on the shared database. */
    private fun scheduled(
        hours: Int,
        mail: Boolean = false,
        block: suspend (id: UInt, user: UInt, email: String) -> Unit,
    ) = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("schedule")
        val user = TestUsers.seed(email, "pw")
        val id = databases.create(request(ImportScheduleRequest(hours, mail)), user)
        try {
            block(id, user, email)
        } finally {
            databases.delete(id, user)
        }
    }

    @Test
    fun `an import runs when it is due, in the name of whoever scheduled it, and the next one keeps the hour`() =
        scheduled(6) { id, _, _ ->
            val first = assertNotNull(next(id))
            assertEquals(0, schedule.runDue(first - 1))
            assertEquals(emptyList(), runs(id))

            assertEquals(1, schedule.runDue(first + 20_000))
            val run = runs(id).single()
            assertTrue(run.scheduled)
            assertFalse(run.preview)
            assertEquals(SyncStatus.SUCCEEDED, run.status)
            assertEquals(SyncSource.CONNECTION, run.source)
            assertEquals("Test", run.startedByName)
            assertEquals(first + 6 * HOUR, next(id), "not six hours after it ran")

            // Nobody was there for three days: one import makes up for all of them, at the old hour.
            assertEquals(1, schedule.runDue(first + 72 * HOUR + 1))
            assertEquals(first + 78 * HOUR, next(id))
            assertEquals(emptyList(), post.sent, "nobody asked for mail")
        }

    @Test
    fun `of imports that find nothing only the latest is kept`() = scheduled(1) { id, user, _ ->
        suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
        hour()
        val found = runs(id).single()
        val byHand = checkNotNull(sync.start(id, preview = false, startedBy = user))
        while (runs(id).first().status == SyncStatus.RUNNING) delay(20)
        repeat(3) { hour() }

        val kept = runs(id)
        assertEquals(listOf(byHand.id, found.id), kept.drop(1).map { it.id }, "what found something or was asked for stays")
        assertEquals(3, kept.size)
        assertFalse(kept[1].scheduled)
    }

    @Test
    fun `whoever scheduled it hears of changes and of the first failure`() = scheduled(1, mail = true) { id, _, email ->
        suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
        source.schema = { shopSchema() }
        hour()
        hour()
        val (to, subject, body) = post.sent.single()
        val name = checkNotNull(databases.read(id)).name
        assertEquals(email, to)
        assertEquals("Hypatia: the schema of $name changed", subject)
        assertContains(body, "- Added: schemas 1, tables 3, columns 8")
        assertContains(body, "https://hypatia.example/databases/$id")

        source.schema = { throw ConnectorException(ConnectionProblem.UNREACHABLE) }
        repeat(3) { hour() }
        assertEquals("Hypatia: the import of $name failed", post.sent.last().second)
        assertEquals(2, post.sent.size, "a server that stays away is not news every hour")
        assertEquals(3, runs(id).count { it.status == SyncStatus.FAILED })

        source.schema = { shopSchema() }
        hour()
        source.schema = { throw ConnectorException(ConnectionProblem.UNREACHABLE) }
        post.broken = true
        assertEquals(1, hour(), "mail that cannot be sent does not stop the schedule")
        assertEquals(2, post.sent.size)
        post.broken = false
        hour()
        assertEquals(3, post.sent.size, "what did not leave is sent with the next failure")
    }

    @Test
    fun `an account that is gone gets no mail and its schedule goes on`() = scheduled(1, mail = true) { id, user, _ ->
        UserService(database).deleteGuarded(user)
        assertEquals(1, schedule.runDue(checkNotNull(next(id))))
        assertEquals(SyncStatus.SUCCEEDED, runs(id).first().status)
        assertEquals(emptyList(), post.sent)
    }

    @Test
    fun `a password that can no longer be read fails the run and says so`() = scheduled(1) { id, _, _ ->
        val other = DatabaseService(database, FieldCipher(strongEncryptionKey()))
        SyncService(database, other, connectors).use { strange ->
            ImportSchedule(other, strange, ImportNotices(UserService(database), post, null)).runDue(checkNotNull(next(id)))
        }
        val run = runs(id).single()
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, run.problem)
        assertContains(run.problemDetail.orEmpty(), "enter it again")
    }

    @Test
    fun `a schedule waits for people who import and skips a database somebody is importing`() = scheduled(6) { id, user, _ ->
        val release = CountDownLatch(1)
        source.schema = { SchemaSnapshot("public").also { check(release.await(30, TimeUnit.SECONDS)) } }
        val others = List(2) { databases.create(request(null), user) }
        val due = checkNotNull(next(id))
        try {
            sync.start(id, preview = true, startedBy = user)
            assertEquals(0, schedule.runDue(due), "it is being imported")
            sync.start(others[0], preview = false, startedBy = user)
            assertEquals(0, schedule.runDue(due + 5 * MINUTE), "both places are taken")
            assertEquals(1, runs(id).size)
            release.countDown()
            for (one in others + id) while (runs(one).firstOrNull()?.status == SyncStatus.RUNNING) delay(20)

            assertEquals(0, schedule.runDue(due + 9 * MINUTE))
            assertEquals(1, schedule.runDue(due + 10 * MINUTE), "it comes back soon")
            assertEquals(due + 6 * HOUR, next(id), "and the next one keeps the hour")
            assertEquals(0, schedule.runDue(due + 6 * HOUR - 1))
        } finally {
            release.countDown()
            for (one in others + id) while (runs(one).firstOrNull()?.status == SyncStatus.RUNNING) delay(20)
            others.forEach { databases.delete(it, user) }
        }
    }

    @Test
    fun `an import that was cut off is tried again, and two instances never take the same one`() = scheduled(6) { id, _, _ ->
        val due = checkNotNull(next(id))
        val taken = coroutineScope { List(4) { async { databases.takeDueImport(due, retryAt = due + 15 * MINUTE) } }.awaitAll() }
        assertEquals(listOf(id), taken.filterNotNull().map { it.databaseId })

        // Whoever took it is gone without a word.
        assertEquals(0, schedule.runDue(due + 14 * MINUTE))
        assertEquals(1, schedule.runDue(due + 15 * MINUTE))
        assertEquals(0, schedule.runDue(due + 60 * MINUTE))
        assertEquals(due + 6 * HOUR, next(id))
    }

    @Test
    fun `the clock runs what is due and outlives a failure`() = testApplication {
        configureApp("imports.scheduleTickSeconds" to "1")
        startApplication()
        val admin = seededClient("clock", UserRole.ADMIN)
        val closed = ServerSocket(0).use { it.localPort }
        val connection = checkNotNull(request(ImportScheduleRequest(24)).connection).copy(host = "127.0.0.1", port = closed)
        val db = admin.addDatabase(engine = DatabaseEngine.POSTGRESQL, connection = connection)
        try {
            suspendTransaction(database) { SqlText("UPDATE databases SET next_import_at = 1 WHERE id = ").bind(db.id).execute() }
            withTimeout(20_000) { while (runs(db.id).firstOrNull()?.status != SyncStatus.FAILED) delay(100) }
            assertEquals(ConnectionProblem.UNREACHABLE, runs(db.id).single().problem)
            assertTrue(checkNotNull(next(db.id)) > System.currentTimeMillis())
        } finally {
            admin.delete("/api/v1/databases/${db.id}")
        }
    }

    @Test
    fun `an administrator sets a schedule, and saving for another reason does not take it over`() = testApplication {
        usePostgresTestcontainer()
        val anna = seededClient("anna", UserRole.ADMIN)
        val bob = seededClient("bob", UserRole.ADMIN)
        val db = anna.addDatabase(engine = DatabaseEngine.POSTGRESQL, connection = request(ImportScheduleRequest(24)).connection)
        suspend fun stored() = anna.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection?.schedule
        suspend fun save(client: HttpClient, schedule: ImportScheduleRequest?) =
            client.putJson("/api/v1/databases/${db.id}", request(schedule, db.name)).status
        try {
            val first = assertNotNull(stored())
            assertEquals(24, first.everyHours)
            assertFalse(first.mail)

            assertEquals(HttpStatusCode.NoContent, save(bob, ImportScheduleRequest(24)))
            assertEquals(first, stored(), "nothing about it changed")
            assertEquals(HttpStatusCode.NoContent, save(bob, ImportScheduleRequest(1, mail = true)))
            val second = assertNotNull(stored())
            assertTrue(second.mail)
            assertTrue(second.nextAt < first.nextAt)
            assertEquals(HttpStatusCode.NoContent, save(anna, ImportScheduleRequest(1)))
            val third = assertNotNull(stored())
            assertEquals(second.nextAt, third.nextAt, "only the interval moves the next import")
            for (hours in listOf(0, 169)) assertEquals(HttpStatusCode.BadRequest, save(anna, ImportScheduleRequest(hours)))
            assertEquals(HttpStatusCode.NoContent, save(anna, null))
            assertNull(stored())
        } finally {
            anna.delete("/api/v1/databases/${db.id}")
        }
    }

    @Test
    fun `a schedule passes to whoever changes it, or saves it once its owner is gone`() = scheduled(6) { id, user, _ ->
        val other = TestUsers.seed(uniqueEmail("heir"), "pw")
        val name = checkNotNull(databases.read(id)).name
        suspend fun save(hours: Int, by: UInt) = databases.update(id, request(ImportScheduleRequest(hours), name), by)
        suspend fun owner(): UInt {
            val due = checkNotNull(databases.takeDueImport(Long.MAX_VALUE / 2, retryAt = 0))
            databases.settleImport(id, retryAt = 1)
            return due.setBy
        }
        suspend fun named() = checkNotNull(checkNotNull(databases.read(id)).connection?.schedule).setByName

        save(6, other)
        assertEquals(user, owner())
        UserService(database).deleteGuarded(user)
        assertNull(named(), "nobody gets the mail")
        save(6, other)
        assertEquals(other, owner())
        assertEquals("Test", named())
        assertEquals(1, databases.update(id, request(null, name), user))
        assertNull(next(id))
    }

    @Test
    fun `a notice speaks the language of its reader`() {
        val run = SyncRunResponse(
            1u, 7u, SyncSource.CONNECTION, preview = false, scheduled = true, SyncStatus.SUCCEEDED, 0, 1, "Anna", false, null, null,
            SyncSummary(removed = AssetCounts(tables = 2)),
        )
        val pl = importNoticeBody("Anna", "sklep 100%", run, null, "pl")
        assertContains(pl, "Cześć Anna,")
        assertContains(pl, "zmiany w bazie sklep 100%:")
        assertContains(pl, "- Usunięte: schematy 0, tabele 2, kolumny 0")
        assertFalse("http" in pl, "without a public address there is nothing to link to")
        val failed = importNoticeBody("Anna", "shop", run.copy(status = SyncStatus.FAILED), "https://h.example", "en")
        assertContains(failed, "A scheduled import of the database shop failed.")
        assertContains(failed, "https://h.example/databases/7")
    }
}
