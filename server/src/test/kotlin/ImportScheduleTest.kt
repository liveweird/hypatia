package ch.nokillswit

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.CONNECTABLE_ENGINES
import ch.nokillswit.catalog.CertificatesUnreadable
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.DueImport
import ch.nokillswit.catalog.ImportScheduleRequest
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.catalog.TrustedCertificate
import ch.nokillswit.catalog.importTimeAfter
import ch.nokillswit.catalog.sanitized
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.SchemaConnector
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.sha256
import ch.nokillswit.connectors.ServerFacts
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.mail.MailNotSentException
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.sync.CUT_OFF_AFTER
import ch.nokillswit.sync.ImportNotices
import ch.nokillswit.sync.ImportSchedule
import ch.nokillswit.sync.RUN_LIFETIME
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.SyncService
import ch.nokillswit.sync.SyncSource
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.sync.SyncSummary
import ch.nokillswit.sync.expiringBody
import ch.nokillswit.sync.importNoticeBody
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.ServerSocket
import java.time.Instant
import java.time.ZoneId
import java.time.zone.ZoneOffsetTransition
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import okhttp3.tls.HeldCertificate
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val MINUTE = 60_000L
private const val HOUR = 60 * MINUTE
private const val DAY = 24 * HOUR

/** Imports that start themselves: when, in whose name, what they leave behind and what they tell. */
class ImportScheduleTest {
    @Test
    fun `an import is taken for cut off no sooner than its run stops counting`() = assertTrue(CUT_OFF_AFTER >= RUN_LIFETIME)

    /** Reads whatever [schema] gives at that moment. */
    private class Source(override val engine: DatabaseEngine) : SchemaConnector {
        var schema: () -> SchemaSnapshot = { SchemaSnapshot("public") }

        override fun test(target: ConnectionTarget) = ServerFacts("1.0", emptyList())

        override fun read(target: ConnectionTarget) = listOf(schema())
    }

    /** A mail server: takes the message, refuses it for certain (`broken`), or takes it and answers too late (`late`). */
    private class Post : Mailer {
        val sent = mutableListOf<Triple<String, String, String>>()
        var broken = false
        var late = false
        var cancelled = false

        override suspend fun send(to: String, subject: String, body: String) {
            sendOnce(to, subject, body)
        }

        override suspend fun sendOnce(to: String, subject: String, body: String) {
            if (cancelled) throw CancellationException("the application is stopping")
            if (broken) throw MailNotSentException(IllegalStateException("smtp says no to $to"))
            sent += Triple(to, subject, body)
            if (late) throw java.io.IOException("read timed out, and the server had the message")
        }
    }

    private val database = sharedDatabaseForTests()
    private val databases = DatabaseService(database, FieldCipher(strongEncryptionKey()))
    private val source = Source(DatabaseEngine.POSTGRESQL)
    private val connectors = CONNECTABLE_ENGINES.associateWith { if (it == source.engine) source else Source(it) }
    private val sync = SyncService(database, databases, connectors)
    private val post = Post()
    private val schedule = ImportSchedule(databases, sync, ImportNotices(UserService(database), fixedMail(post, "https://hypatia.example")))

    @AfterTest
    fun close() = sync.close()

    private fun request(
        schedule: ImportScheduleRequest?,
        name: String = freshName("plan"),
        certificates: List<HeldCertificate> = emptyList(),
    ): DatabaseRequest {
        val tls = if (certificates.isEmpty()) TlsMode.DISABLED else TlsMode.VERIFIED
        val pem = certificates.takeIf { it.isNotEmpty() }?.joinToString("") { it.certificatePem() }
        val connection =
            DatabaseConnectionRequest("db.example.test", 5432, "x", "u", "pw", tls, listOf("public"), schedule, trustedCertificates = pem)
        return DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection).sanitized()
    }

    private suspend fun next(id: UInt): Long? = checkNotNull(databases.read(id)).connection?.schedule?.nextAt

    private suspend fun runs(id: UInt): List<SyncRunResponse> =
        checkNotNull(sync.list(id, PageRequest(1, 50, listOf(SortField("id", descending = true))))).items

    /** Waits (bounded, so that a run that never ends fails here) until no run of the database is left running. */
    private suspend fun finished(id: UInt) =
        withTimeout(20_000) { while (runs(id).firstOrNull()?.status == SyncStatus.RUNNING) delay(20) }

    /** A database on a schedule, gone afterwards: what is due is due for every test on the shared database. */
    private fun scheduled(
        hours: Int,
        mail: Boolean = false,
        certificates: List<HeldCertificate> = emptyList(),
        block: suspend (id: UInt, user: UInt, email: String) -> Unit,
    ) = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("schedule")
        val user = TestUsers.seed(email, "pw")
        val asked = request(ImportScheduleRequest(hours, mail), certificates = certificates)
        val id = databases.create(asked, user, forKey = null).id
        try {
            block(id, user, email)
        } finally {
            databases.delete(id, user)
        }
    }

    @Test
    fun `an import runs when it is due, in the name of whoever scheduled it, and the next one keeps the hour`() =
        scheduled(6) { id, user, _ ->
            withAuditCapture { audit ->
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
                val started = assertNotNull(
                    audit.awaitEvent { it.message == "database.schema_import_started" && it.hasKeyValue("runId", run.id.toLong()) },
                )
                assertTrue(started.hasKeyValue("scheduled", true), "the audit trail says it started by itself")
                assertTrue(started.hasKeyValue("byUserId", user.toLong()), "and in whose name")

                // Nobody was there for three days: one import makes up for all of them, at the old hour.
                assertEquals(1, schedule.runDue(first + 72 * HOUR + 1))
                assertEquals(first + 78 * HOUR, next(id))
                assertEquals(emptyList(), post.sent, "nobody asked for mail")
            }
        }

    @Test
    fun `of imports that find nothing only the latest is kept`() = scheduled(1) { id, user, _ ->
        suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
        hour()
        val found = runs(id).single()
        val byHand = checkNotNull(sync.start(id, preview = false, startedBy = user))
        finished(id)
        repeat(3) { hour() }

        val kept = runs(id)
        assertEquals(listOf(byHand.id, found.id), kept.drop(1).map { it.id }, "what found something or was asked for stays")
        assertEquals(3, kept.size)
        assertFalse(kept[1].scheduled)
    }

    @Test
    fun `whoever scheduled it hears of changes and of the first failure`() = scheduled(1, mail = true) { id, user, email ->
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
        val audit = LogCapture("ch.nokillswit.audit")
        try {
            assertEquals(1, hour(), "mail that cannot be sent does not stop the schedule")
            assertEquals(2, post.sent.size)
            val failed = assertNotNull(
                audit.awaitEvent { it.message == "import_notice.send_failed" && it.hasKeyValue("userId", user.toLong()) },
            )
            assertTrue(failed.hasKeyValue("errorType", "IllegalStateException"), "the class of the failure, and nothing the provider said")
            assertTrue(failed.keyValuePairs.orEmpty().none { email in it.value.toString() }, "no address in the event")
        } finally {
            audit.detach()
        }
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
            val notices = ImportNotices(UserService(database), fixedMail(post, publicUrl = null))
            ImportSchedule(other, strange, notices).runDue(checkNotNull(next(id)))
        }
        val run = runs(id).single()
        assertEquals(ConnectionProblem.PASSWORD_UNREADABLE, run.problem, "said as what it is, not as a server that refused it")
        assertNull(run.problemDetail, "the code says it, and the page has the words")
    }

    @Test
    fun `certificates that no longer parse fail the run as a TLS failure, not as a password, and say so`() = scheduled(1) { id, _, _ ->
        suspendTransaction(database) {
            SqlText("UPDATE databases SET tls = 'VERIFIED', trusted_certificates = 'garbage' WHERE id = ").bind(id).execute()
        }
        schedule.runDue(checkNotNull(next(id)))
        val run = runs(id).single()
        assertEquals(SyncStatus.FAILED, run.status)
        assertEquals(ConnectionProblem.TLS_FAILED, run.problem)
        assertEquals(CertificatesUnreadable.MESSAGE, run.problemDetail)
    }

    @Test
    fun `a schedule waits for people who import and skips a database somebody is importing`() = scheduled(6) { id, user, _ ->
        val release = CountDownLatch(1)
        source.schema = { SchemaSnapshot("public").also { check(release.await(30, TimeUnit.SECONDS)) } }
        val others = List(2) { databases.create(request(null), user, forKey = null).id }
        val due = checkNotNull(next(id))
        try {
            sync.start(id, preview = true, startedBy = user)
            assertEquals(0, schedule.runDue(due), "it is being imported")
            sync.start(others[0], preview = false, startedBy = user)
            assertEquals(0, schedule.runDue(due + 5 * MINUTE), "both places are taken")
            assertEquals(1, runs(id).size)
            release.countDown()
            (others + id).forEach { finished(it) }

            assertEquals(0, schedule.runDue(due + 9 * MINUTE))
            assertEquals(1, schedule.runDue(due + 10 * MINUTE), "it comes back soon")
            assertEquals(due + 6 * HOUR, next(id), "and the next one keeps the hour")
            assertEquals(0, schedule.runDue(due + 6 * HOUR - 1))
        } finally {
            release.countDown()
            (others + id).forEach { finished(it) }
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

    private suspend fun HttpClient.saveSchedule(id: UInt, name: String, schedule: ImportScheduleRequest?) =
        putJson("/api/v1/databases/$id", request(schedule, name))

    private suspend fun owner(id: UInt): UInt = suspendTransaction(database) {
        SqlText("SELECT import_set_by FROM databases WHERE id = ").bind(id).rows { it.id("import_set_by") }.single()
    }

    /** Two administrators, each with a client: [annaId] and [bobId] are who the schedule can belong to. */
    private data class Admins(val anna: HttpClient, val annaId: UInt, val bob: HttpClient, val bobId: UInt)

    private suspend fun ApplicationTestBuilder.administrators(): Admins {
        val annaEmail = uniqueEmail("anna")
        val bobEmail = uniqueEmail("bob")
        val annaId = TestUsers.seed(annaEmail, "pw", role = UserRole.ADMIN)
        val bobId = TestUsers.seed(bobEmail, "pw", role = UserRole.ADMIN)
        return Admins(authedClient(annaEmail, "pw"), annaId, authedClient(bobEmail, "pw"), bobId)
    }

    @Test
    fun `sending back what was read changes nothing and takes nothing over, also after the schedule has moved on`() = testApplication {
        usePostgresTestcontainer()
        val admins = administrators()
        val (anna, annaId, bob) = admins
        val bobId = admins.bobId
        val db = anna.addDatabase(engine = DatabaseEngine.POSTGRESQL, connection = request(ImportScheduleRequest(24)).connection)
        suspend fun stored() = checkNotNull(anna.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection?.schedule)
        try {
            val read = stored()
            assertEquals("UTC", read.timeZone)
            val form = ImportScheduleRequest(24, read.mail, nextAt = read.nextAt, timeZone = read.timeZone)
            assertEquals(HttpStatusCode.NoContent, bob.saveSchedule(db.id, db.name, form).status)
            assertEquals(read, stored(), "the form was read and sent back")

            // It ran meanwhile: the next import is a day on, and the form that was read still says the one before.
            databases.takeDueImport(read.nextAt, retryAt = read.nextAt + 15 * MINUTE)
            databases.settleImport(db.id)
            val moved = stored()
            assertEquals(read.nextAt + 24 * HOUR, moved.nextAt)
            assertEquals(HttpStatusCode.NoContent, bob.saveSchedule(db.id, db.name, form).status)
            assertEquals(moved, stored(), "one of its own earlier times moves nothing and takes nothing over")
            val zoneOnly = ImportScheduleRequest(24, timeZone = "Europe/Warsaw")
            assertEquals(HttpStatusCode.NoContent, bob.saveSchedule(db.id, db.name, zoneOnly).status)
            assertEquals(moved, stored(), "a zone without a time changes nothing")
            assertEquals(HttpStatusCode.NoContent, bob.saveSchedule(db.id, db.name, ImportScheduleRequest(24)).status)
            assertEquals(moved, stored(), "a form without a time keeps the times")
            assertEquals(annaId, owner(db.id), "and none of it took the schedule over")

            // The same moment by another clock is a change: from now on the time of day is Warsaw's.
            val mine = ImportScheduleRequest(24, nextAt = moved.nextAt, timeZone = "Europe/Warsaw")
            assertEquals(HttpStatusCode.NoContent, bob.saveSchedule(db.id, db.name, mine).status)
            assertEquals(moved.copy(timeZone = "Europe/Warsaw"), stored())
            assertEquals(bobId, owner(db.id))
            assertEquals(HttpStatusCode.NoContent, anna.saveSchedule(db.id, db.name, mine).status)
            assertEquals(bobId, owner(db.id), "and sending that back is none")
        } finally {
            anna.delete("/api/v1/databases/${db.id}")
        }
    }

    @Test
    fun `a time of its own postpones, starts the schedule anew and takes it over, with the zone that comes with it`() = testApplication {
        usePostgresTestcontainer()
        val admins = administrators()
        val (anna, annaId, bob) = admins
        val bobId = admins.bobId
        val db = anna.addDatabase(engine = DatabaseEngine.POSTGRESQL, connection = request(ImportScheduleRequest(24)).connection)
        suspend fun stored() = checkNotNull(anna.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection?.schedule)
        try {
            val first = stored()
            assertEquals(annaId, owner(db.id))
            val later = first.nextAt + 5 * HOUR + 7 * MINUTE
            assertEquals(HttpStatusCode.NoContent, bob.saveSchedule(db.id, db.name, ImportScheduleRequest(24, nextAt = later)).status)
            val postponed = stored()
            assertEquals(later, postponed.nextAt, "later than the next import: a postponement")
            assertEquals("UTC", postponed.timeZone, "the zone it had")
            assertEquals(bobId, owner(db.id), "a time of its own is a change, and the schedule is theirs")

            val future = System.currentTimeMillis() + 3 * 24 * HOUR + 11 * MINUTE
            assertEquals(
                HttpStatusCode.NoContent,
                anna.saveSchedule(db.id, db.name, ImportScheduleRequest(24, nextAt = future, timeZone = "Europe/Warsaw")).status,
            )
            val anew = stored()
            assertEquals(Pair(future, "Europe/Warsaw"), Pair(anew.nextAt, anew.timeZone))
            assertEquals(annaId, owner(db.id))

            val past = System.currentTimeMillis() - 2 * 24 * HOUR - 13 * MINUTE
            val before = System.currentTimeMillis()
            assertEquals(
                HttpStatusCode.NoContent,
                anna.saveSchedule(db.id, db.name, ImportScheduleRequest(24, nextAt = past, timeZone = "Europe/Warsaw")).status,
            )
            val zone = ZoneId.of("Europe/Warsaw")
            assertEquals(importTimeAfter(past, 24, zone, before), stored().nextAt, "a start in the past: the first time still ahead")

            val hourly = ImportScheduleRequest(1)
            val sentAt = System.currentTimeMillis()
            assertEquals(HttpStatusCode.NoContent, anna.saveSchedule(db.id, db.name, hourly).status)
            val rescheduled = stored()
            assertTrue(rescheduled.nextAt in sentAt + HOUR..System.currentTimeMillis() + HOUR, "another interval: one of it from now")
            assertEquals("Europe/Warsaw", rescheduled.timeZone)
        } finally {
            anna.delete("/api/v1/databases/${db.id}")
        }
    }

    @Test
    fun `a bad zone and a start too far ahead are refused, naming the field`() = testApplication {
        usePostgresTestcontainer()
        val anna = seededClient("anna", UserRole.ADMIN)
        val db = anna.addDatabase(engine = DatabaseEngine.POSTGRESQL, connection = request(ImportScheduleRequest(24)).connection)
        try {
            val now = System.currentTimeMillis()
            val soon = now + 3 * 24 * HOUR + 17 * MINUTE
            val refused = listOf(
                ImportScheduleRequest(24, nextAt = soon, timeZone = "Mars/Olympus") to "schedule.timeZone",
                ImportScheduleRequest(24, nextAt = soon, timeZone = "+01:00") to "schedule.timeZone",
                ImportScheduleRequest(24, nextAt = soon, timeZone = "SystemV/AST4") to "schedule.timeZone",
                ImportScheduleRequest(24, timeZone = "x".repeat(65)) to "schedule.timeZone",
                ImportScheduleRequest(24, nextAt = now + 367 * 24 * HOUR) to "schedule.nextAt",
                ImportScheduleRequest(0) to "schedule.everyHours",
                ImportScheduleRequest(169) to "schedule.everyHours",
            )
            for ((schedule, field) in refused) {
                val response = anna.saveSchedule(db.id, db.name, schedule)
                assertEquals(HttpStatusCode.BadRequest, response.status, "$schedule")
                assertContains(response.bodyAsText(), field)
            }
            val created = anna.postJson("/api/v1/databases", request(ImportScheduleRequest(24, timeZone = "Mars/Olympus")))
            assertEquals(HttpStatusCode.BadRequest, created.status)
            assertContains(created.bodyAsText(), "schedule.timeZone")
            // A zone that is not used is not looked at: nothing changes, and nothing is refused that was not going to be used.
            val unused = ImportScheduleRequest(24, timeZone = "Mars/Olympus")
            assertEquals(HttpStatusCode.NoContent, anna.saveSchedule(db.id, db.name, unused).status)
            val nearly = ImportScheduleRequest(24, nextAt = now + 366 * 24 * HOUR - MINUTE)
            assertEquals(HttpStatusCode.NoContent, anna.saveSchedule(db.id, db.name, nearly).status)
        } finally {
            anna.delete("/api/v1/databases/${db.id}")
        }
    }

    @Test
    fun `a daily import keeps its hour over the next change of the clocks`() = testApplication {
        usePostgresTestcontainer()
        val user = TestUsers.seed(uniqueEmail("dst"), "pw")
        val warsaw = ZoneId.of("Europe/Warsaw")
        // The first change that has an evening at 03:00 before it still ahead, so that the test holds on any date.
        fun eve(change: ZoneOffsetTransition) = change.dateTimeBefore.toLocalDate().minusDays(1).atTime(3, 0).atZone(warsaw).toInstant()
        val change = generateSequence(warsaw.rules.nextTransition(Instant.now())) { warsaw.rules.nextTransition(it.instant) }
            .first { eve(it).toEpochMilli() > System.currentTimeMillis() + HOUR }
        val start = eve(change).toEpochMilli()
        val asked = request(ImportScheduleRequest(24, nextAt = start, timeZone = "Europe/Warsaw"))
        val id = databases.create(asked, user, forKey = null).id
        try {
            assertEquals(start, next(id))
            assertEquals(id, databases.takeDueImport(start, retryAt = start + 15 * MINUTE)?.databaseId)
            val expected = change.dateTimeBefore.toLocalDate().atTime(3, 0).atZone(warsaw).toInstant().toEpochMilli()
            assertEquals(expected, next(id), "03:00 the day after, by the clock of Warsaw")
            assertEquals(24 * HOUR - change.duration.toMillis(), expected - start, "which is not 24 hours later that day")
        } finally {
            databases.delete(id, user)
        }
    }

    @Test
    fun `a schedule damaged in the database stops no other schedule`() = testApplication {
        usePostgresTestcontainer()
        val user = TestUsers.seed(uniqueEmail("damaged"), "pw")
        // Nothing in the app writes these. Counting in steps of -1 hours would never end, so that one must not even be taken.
        val damages = listOf(
            "next_import_at = NULL, import_retry_at = 1",
            "next_import_at = 1, import_set_by = NULL",
            "next_import_at = 1, import_every_hours = NULL",
            "next_import_at = 1, import_every_hours = 0",
            "next_import_at = 1, import_every_hours = -1",
        )
        val damaged = damages.map { databases.create(request(ImportScheduleRequest(6)), user, forKey = null).id }
        val sound = databases.create(request(ImportScheduleRequest(6)), user, forKey = null).id
        try {
            val now = System.currentTimeMillis()
            suspendTransaction(database) {
                damages.zip(damaged).forEach { (damage, id) ->
                    SqlText("UPDATE databases SET ").sql(damage).sql(" WHERE id = ").bind(id).execute()
                }
                SqlText("UPDATE databases SET next_import_at = 2 WHERE id = ").bind(sound).execute()
            }
            val taken = List(2) { databases.takeDueImport(now, retryAt = now + 15 * MINUTE)?.databaseId }
            assertEquals(listOf(sound, null), taken)
        } finally {
            (damaged + sound).forEach { databases.delete(it, user) }
        }
    }

    @Test
    fun `a stored zone that is not known stops no other schedule`() = testApplication {
        usePostgresTestcontainer()
        val user = TestUsers.seed(uniqueEmail("zone"), "pw")
        val gone = databases.create(request(ImportScheduleRequest(6)), user, forKey = null).id
        val other = databases.create(request(ImportScheduleRequest(6)), user, forKey = null).id
        try {
            val now = System.currentTimeMillis() + 30 * 24 * HOUR
            suspendTransaction(database) {
                SqlText("UPDATE databases SET import_time_zone = 'Mars/Olympus', import_anchor_at = 1, next_import_at = 2 WHERE id = ")
                    .bind(gone).execute()
                SqlText("UPDATE databases SET next_import_at = 3 WHERE id = ").bind(other).execute()
            }
            val taken = List(3) { databases.takeDueImport(now, retryAt = now + 15 * MINUTE)?.databaseId }
            assertEquals(setOf(gone, other), taken.filterNotNull().toSet())
            assertNull(taken.last(), "nothing else is due")
            assertEquals(importTimeAfter(1, 6, ZoneId.of("UTC"), now), next(gone), "counted in UTC")
            assertTrue(checkNotNull(next(other)) > now)
            assertEquals("Mars/Olympus", checkNotNull(databases.read(gone)).connection?.schedule?.timeZone, "what is stored is not hidden")
        } finally {
            databases.delete(gone, user)
            databases.delete(other, user)
        }
    }

    private data class Columns(val anchor: Long?, val zone: String?, val next: Long?, val retry: Long?)

    private suspend fun columns(id: UInt): Columns = suspendTransaction(database) {
        SqlText("SELECT import_anchor_at, import_time_zone, next_import_at, import_retry_at FROM databases WHERE id = ").bind(id)
            .rows {
                Columns(
                    it.longOrNull("import_anchor_at"), it.textOrNull("import_time_zone"),
                    it.longOrNull("next_import_at"), it.longOrNull("import_retry_at"),
                )
            }.single()
    }

    private val none = Columns(null, null, null, null)

    @Test
    fun `switching a schedule off or deleting the database leaves no time behind`() = scheduled(6) { id, user, _ ->
        val name = checkNotNull(databases.read(id)).name
        val first = checkNotNull(next(id))
        databases.takeDueImport(first, retryAt = first + 15 * MINUTE)
        assertEquals(Columns(first, "UTC", first + 6 * HOUR, first + 15 * MINUTE), columns(id))

        assertEquals(1, databases.update(id, request(null, name), user))
        assertEquals(none, columns(id))

        val again = databases.update(id, request(ImportScheduleRequest(6), name), user)
        assertEquals(1, again)
        val second = checkNotNull(next(id))
        databases.takeDueImport(second, retryAt = second + 15 * MINUTE)
        assertEquals(1, databases.delete(id, user))
        assertEquals(none, columns(id))
    }

    @Test
    fun `a pending retry is cleared when new times are set, and stays when they are not`() = scheduled(6) { id, user, _ ->
        val name = checkNotNull(databases.read(id)).name
        val first = checkNotNull(next(id))
        databases.takeDueImport(first, retryAt = first + 15 * MINUTE)
        assertEquals(first + 15 * MINUTE, columns(id).retry)

        databases.update(id, request(ImportScheduleRequest(6, mail = true, nextAt = first + 6 * HOUR), name), user)
        assertEquals(first + 15 * MINUTE, columns(id).retry, "the time that was read is no new time")

        val later = first + 9 * HOUR + 5 * MINUTE
        databases.update(id, request(ImportScheduleRequest(6, nextAt = later), name), user)
        assertEquals(Columns(later, "UTC", later, null), columns(id))
    }

    @Test
    fun `a row without a start or with a start behind its next import goes on from its next import`() = scheduled(6) { id, user, _ ->
        val due = System.currentTimeMillis() + 30 * 24 * HOUR
        suspend fun set(anchor: String, zone: String) = suspendTransaction(database) {
            SqlText("UPDATE databases SET import_retry_at = NULL, next_import_at = 10, import_anchor_at = ").sql(anchor)
                .sql(", import_time_zone = ").sql(zone).sql(" WHERE id = ").bind(id).execute()
        }
        set("NULL", "NULL")
        assertEquals("UTC", checkNotNull(databases.read(id)).connection?.schedule?.timeZone)
        assertEquals(id, databases.takeDueImport(due, retryAt = due + 15 * MINUTE)?.databaseId)
        assertEquals(importTimeAfter(10, 6, ZoneId.of("UTC"), due), next(id))

        // An older server moved the next import back before the start; the start would put the schedule a century ahead.
        set("${10 + 36_500 * 24 * HOUR}", "'UTC'")
        assertEquals(id, databases.takeDueImport(due, retryAt = due + 15 * MINUTE)?.databaseId)
        assertEquals(importTimeAfter(10, 6, ZoneId.of("UTC"), due), next(id))
        val name = checkNotNull(databases.read(id)).name
        assertEquals(1, databases.update(id, request(ImportScheduleRequest(6, nextAt = next(id)), name), user))
    }

    @Test
    fun `2 30 every day stays 2 30 after the night it is skipped`() = scheduled(24) { id, _, _ ->
        val warsaw = ZoneId.of("Europe/Warsaw")
        val spring = generateSequence(warsaw.rules.nextTransition(Instant.now())) { warsaw.rules.nextTransition(it.instant) }
            .first { it.isGap }
        val day = spring.dateTimeBefore.toLocalDate()
        val start = day.minusDays(1).atTime(2, 30).atZone(warsaw).toInstant().toEpochMilli()
        suspendTransaction(database) {
            SqlText("UPDATE databases SET import_anchor_at = ").bind(start).sql(", import_time_zone = 'Europe/Warsaw', next_import_at = ")
                .bind(start).sql(" WHERE id = ").bind(id).execute()
        }
        databases.takeDueImport(start, retryAt = start + 15 * MINUTE)
        val skipped = checkNotNull(next(id))
        assertEquals(day.atTime(3, 30).atZone(warsaw).toInstant().toEpochMilli(), skipped, "02:30 does not exist that night")
        databases.settleImport(id)
        databases.takeDueImport(skipped, retryAt = skipped + 15 * MINUTE)
        assertEquals(day.plusDays(1).atTime(2, 30).atZone(warsaw).toInstant().toEpochMilli(), next(id), "and the day after it is back")
    }

    @Test
    fun `sending back what was read is no error when the zone is no longer known`() = testApplication {
        usePostgresTestcontainer()
        val anna = seededClient("anna", UserRole.ADMIN)
        val db = anna.addDatabase(engine = DatabaseEngine.POSTGRESQL, connection = request(ImportScheduleRequest(24)).connection)
        try {
            suspendTransaction(database) {
                SqlText("UPDATE databases SET import_time_zone = 'Mars/Olympus' WHERE id = ").bind(db.id).execute()
            }
            val read = checkNotNull(anna.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection?.schedule)
            assertEquals("Mars/Olympus", read.timeZone)
            val form = ImportScheduleRequest(24, read.mail, nextAt = read.nextAt, timeZone = read.timeZone)
            assertEquals(HttpStatusCode.NoContent, anna.saveSchedule(db.id, db.name, form).status)
            assertEquals(read, anna.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection?.schedule)
        } finally {
            anna.delete("/api/v1/databases/${db.id}")
        }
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

    // Certificates that run out: a mail, once, to whoever scheduled the imports and asked for mail.

    private fun ending(inDays: Long, name: String) = TestCertificates.server(
        name, dates = (System.currentTimeMillis() - 3 * DAY)..(System.currentTimeMillis() + inDays * DAY + HOUR),
    )

    private fun certificateMails() = post.sent.filter { "a certificate of" in it.second || "certyfikat" in it.second }

    private suspend fun noticed(id: UInt): String? = suspendTransaction(database) {
        SqlText("SELECT certificate_expiry_noticed FROM databases WHERE id = ").bind(id)
            .rows { it.textOrNull("certificate_expiry_noticed").orEmpty() }.single().ifEmpty { null }
    }

    @Test
    fun `a certificate that comes within a month of its end is written about once, and only that one`() {
        val soon = ending(10, "soon.internal")
        val alsoSoon = ending(20, "also-soon.internal")
        val lapsed = TestCertificates.server("lapsed.internal", dates = TestCertificates.expired())
        scheduled(1, mail = true, certificates = listOf(soon, alsoSoon, lapsed)) { id, user, email ->
            suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
            val name = checkNotNull(databases.read(id)).name
            withAuditCapture { audit ->
                hour()
                val (to, subject, body) = certificateMails().single()
                assertEquals(email, to)
                assertEquals("Hypatia: a certificate of $name runs out soon", subject)
                assertContains(body, soon.certificate.sha256())
                assertContains(body, alsoSoon.certificate.sha256())
                assertContains(body, "https://hypatia.example/databases/$id")
                assertFalse(lapsed.certificate.sha256() in body, "one that has run out is told by the failed import")
                assertEquals(setOf(soon.certificate.sha256(), alsoSoon.certificate.sha256()), noticed(id)?.split(",")?.toSet())
                val sent = assertNotNull(
                    audit.awaitEvent { it.message == "import_notice.certificates_sent" && it.hasKeyValue("userId", user.toLong()) },
                )
                assertTrue(sent.hasKeyValue("count", 2))
                val fingerprint = soon.certificate.sha256()
                assertTrue(sent.keyValuePairs.orEmpty().none { fingerprint in it.value.toString() }, "no fingerprint in the trail")
            }
            repeat(3) { hour() }
            assertEquals(1, certificateMails().size, "once per certificate, not with every import")
        }
    }

    @Test
    fun `a certificate that could not be written about is tried again, and nobody who asked for no mail is written to`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, _, _ ->
            suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
            post.broken = true
            hour()
            assertEquals(emptyList(), certificateMails())
            assertNull(noticed(id), "what did not leave is not counted as told")
            post.broken = false
            hour()
            assertEquals(1, certificateMails().size)
        }
        post.sent.clear()
        scheduled(1, mail = false, certificates = listOf(soon)) { id, _, _ ->
            schedule.runDue(checkNotNull(next(id)))
            assertEquals(emptyList(), post.sent, "nobody asked for mail")
            assertNull(noticed(id), "and so nothing is recorded: asking later still brings the mail")
        }
    }

    @Test
    fun `an account that is gone is not written to, and what is no longer trusted is forgotten`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, user, _ ->
            UserService(database).deleteGuarded(user)
            schedule.runDue(checkNotNull(next(id)))
            assertEquals(emptyList(), post.sent)
            assertNull(noticed(id))
            databases.settleCertificatesTold(id, listOf(soon.certificate.sha256(), "ab".repeat(32)))
            assertEquals(soon.certificate.sha256(), noticed(id), "a fingerprint that is not one of the connection's is not kept")
        }
    }

    @Test
    fun `a certificate that is replaced already is no alarm, and the alarm comes when the replacement runs out too`() {
        val old = ending(10, "old.internal")
        val replacement = ending(200, "replacement.internal")
        scheduled(1, mail = true, certificates = listOf(old, replacement)) { id, _, _ ->
            schedule.runDue(checkNotNull(next(id)))
            assertEquals(emptyList(), certificateMails(), "an in-date certificate that stays is a rotation, and imports will not fail")
            assertNull(noticed(id))
            val name = checkNotNull(databases.read(id)).name
            val both = listOf(old, ending(12, "next.internal"))
            databases.update(id, request(ImportScheduleRequest(1, true), name, both), TestUsers.seed(uniqueEmail("editor"), "pw"))
            schedule.runDue(checkNotNull(next(id)))
            assertEquals(1, certificateMails().size, "nothing that stays is left")
            val body = certificateMails().single().third
            assertContains(body, old.certificate.sha256())
            assertContains(body, both.last().certificate.sha256())
        }
    }

    @Test
    fun `a certificate that is taken away and comes back is written about anew`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, user, _ ->
            val name = checkNotNull(databases.read(id)).name
            schedule.runDue(checkNotNull(next(id)))
            assertEquals(1, certificateMails().size)
            databases.update(id, request(ImportScheduleRequest(1, true), name, listOf(ending(300, "other.internal"))), user)
            assertNull(noticed(id), "saving the connection forgets what it no longer trusts")
            databases.update(id, request(ImportScheduleRequest(1, true), name, listOf(soon)), user)
            schedule.runDue(checkNotNull(next(id)))
            assertEquals(2, certificateMails().size)
        }
    }

    @Test
    fun `a notice that cannot be recorded never ends the round of imports`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, _, _ ->
            val trigger = "never_note_$id"
            suspendTransaction(database) {
                exec("CREATE OR REPLACE FUNCTION $trigger() RETURNS trigger AS 'BEGIN RAISE EXCEPTION ''no''; END' LANGUAGE plpgsql")
                exec(
                    "CREATE TRIGGER $trigger BEFORE UPDATE OF certificate_expiry_noticed ON databases " +
                        "FOR EACH ROW WHEN (NEW.id = $id) EXECUTE FUNCTION $trigger()",
                )
            }
            try {
                val ran = schedule.runDue(checkNotNull(next(id)))
                assertEquals(1, ran, "the import ran, and the failure of the notice is no failure of the round")
                assertEquals(1, certificateMails().size)
                assertNull(noticed(id))
            } finally {
                suspendTransaction(database) {
                    exec("DROP TRIGGER IF EXISTS $trigger ON databases")
                    exec("DROP FUNCTION IF EXISTS $trigger()")
                }
            }
            schedule.runDue(checkNotNull(next(id)))
            assertEquals(2, certificateMails().size, "what was not recorded is written about again")
            assertEquals(soon.certificate.sha256(), noticed(id))
        }
    }

    @Test
    fun `a database whose TLS mode is damaged has no certificate to write about, and nothing breaks`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, _, _ ->
            assertEquals(1, databases.certificatesRunningOut(id, System.currentTimeMillis()).size)
            suspendTransaction(database) { SqlText("UPDATE databases SET tls = 'NOT_A_MODE' WHERE id = ").bind(id).execute() }
            assertEquals(emptyList(), databases.certificatesRunningOut(id, System.currentTimeMillis()))
            assertEquals(emptyList(), certificateMails())
        }
    }

    @Test
    fun `a certificate notice whose answer came too late may have been taken, so it is not written again`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, user, _ ->
            suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
            post.late = true
            withAuditCapture { audit ->
                hour()
                assertEquals(1, certificateMails().size, "the server had it")
                assertEquals(soon.certificate.sha256(), noticed(id), "and so it counts as told")
                val uncertain = assertNotNull(
                    audit.awaitEvent { it.message == "import_notice.send_uncertain" && it.hasKeyValue("userId", user.toLong()) },
                )
                assertTrue(uncertain.hasKeyValue("errorType", "IOException"), "the class of the failure, and nothing the provider said")
            }
            post.late = false
            repeat(2) { hour() }
            assertEquals(1, certificateMails().size, "a lost mail is better than one that comes twice")
        }
    }

    @Test
    fun `a certificate notice that the server took is counted as told, and one it refused is not`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, _, _ ->
            suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
            post.broken = true
            hour()
            assertEquals(emptyList(), certificateMails())
            assertNull(noticed(id))
            post.broken = false
            hour()
            assertEquals(1, certificateMails().size)
            assertEquals(soon.certificate.sha256(), noticed(id))
        }
    }

    @Test
    fun `the notice of a failing import that came too late is not written again with the next failure`() =
        scheduled(1, mail = true) { id, _, _ ->
            suspend fun hour() = schedule.runDue(checkNotNull(next(id)))
            source.schema = { throw ConnectorException(ConnectionProblem.UNREACHABLE) }
            post.late = true
            hour()
            assertEquals(1, post.sent.size, "the server had it")
            post.late = false
            repeat(2) { hour() }
            assertEquals(1, post.sent.size, "a server that stays away is not news, and the mail that may have left is not sent twice")
        }

    @Test
    fun `a notice that is cancelled is not swallowed by the courtesy that guards it`() {
        val soon = ending(5, "soon.internal")
        scheduled(1, mail = true, certificates = listOf(soon)) { id, _, _ ->
            post.cancelled = true
            try {
                assertFailsWith<CancellationException> { schedule.runDue(checkNotNull(next(id))) }
            } finally {
                post.cancelled = false
            }
            assertNull(noticed(id))
        }
    }

    @Test
    fun `the subject of a certificate cannot start a line of the mail`() {
        val subject = "CN=db\r\nBcc: x@evil.test\u0000"
        val due = TrustedCertificate("pem", subject, "CN=ca", 0, 1_798_675_200_000, "f".repeat(64), false, false, emptyList())
        val body = expiringBody("Anna", DueImport(7u, "shop", 1u, mail = true, tellFailure = false), listOf(due), null, "en")
        assertContains(body, "- CN=dbBcc: x@evil.test, valid until 2026-12-31 (SHA-256")
        assertTrue(body.lines().none { it.startsWith("Bcc:") }, "no header-looking line")
        assertTrue(body.none { it.isISOControl() && it != '\n' })
    }

    @Test
    fun `a notice about certificates speaks the language of its reader`() {
        val due = TrustedCertificate("pem", "CN=db.internal", "CN=ca", 0, 1_798_675_200_000, "f".repeat(64), false, false, emptyList())
        val pl = expiringBody("Anna", DueImport(7u, "sklep", 1u, mail = true, tellFailure = false), listOf(due), "https://h.example", "pl")
        assertContains(pl, "Cześć Anna,")
        assertContains(pl, "- CN=db.internal, ważny do 2026-12-31 (SHA-256 ${"f".repeat(64)})")
        assertContains(pl, "https://h.example/databases/7")
    }
}
