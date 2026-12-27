package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.CONNECTABLE_ENGINES
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.SchemaConnector
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.ServerFacts
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.sync.IMPORT_TIMEOUT
import ch.nokillswit.sync.ImportContent
import ch.nokillswit.sync.SchemaDocumentRequest
import ch.nokillswit.sync.SyncRunDetail
import ch.nokillswit.sync.SyncService
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.sync.TEST_PATIENCE
import io.ktor.server.testing.testApplication
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** The import service with connectors the test controls: what it does when a read ends, fails, hangs, or is one too many. */
class SyncServiceTest {
    private class FakeConnector(
        override val engine: DatabaseEngine,
        val reading: (ConnectionTarget) -> List<SchemaSnapshot> = { listOf(SchemaSnapshot("public")) },
        val testing: (ConnectionTarget) -> ServerFacts = { ServerFacts("1.0", emptyList()) },
    ) : SchemaConnector {
        val reads = AtomicInteger()

        override fun test(target: ConnectionTarget): ServerFacts = testing(target)

        override fun read(target: ConnectionTarget): List<SchemaSnapshot> {
            reads.incrementAndGet()
            return reading(target)
        }
    }

    /** A read that stays inside until the test lets it go: how many have entered, and the most that were inside at once. */
    private class HeldReads {
        private val inside = AtomicInteger()
        private val go = java.util.concurrent.Semaphore(0)
        val entered = AtomicInteger()
        val most = AtomicInteger()

        val read: (ConnectionTarget) -> List<SchemaSnapshot> = { _ ->
            entered.incrementAndGet()
            most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
            try {
                check(go.tryAcquire(30, TimeUnit.SECONDS)) { "the test never let the read go" }
                listOf(SchemaSnapshot("public"))
            } finally {
                inside.decrementAndGet()
            }
        }

        fun letGo(reads: Int = 1) = go.release(reads)

        suspend fun awaitEntered(count: Int) = withTimeout(30_000) { while (entered.get() < count) delay(10) }
    }

    /** Starts an application first: that is what migrates the shared database. */
    private fun catalogTest(block: suspend () -> Unit) = testApplication {
        usePostgresTestcontainer()
        block()
    }

    private val database = sharedDatabaseForTests()
    private val databases = DatabaseService(database, FieldCipher(strongEncryptionKey()))
    private val services = mutableListOf<SyncService>()

    @AfterTest
    fun closeServices() = services.forEach { it.close() }

    private fun service(
        postgres: FakeConnector = FakeConnector(DatabaseEngine.POSTGRESQL),
        timeout: Duration? = null,
        patience: Duration? = null,
    ): SyncService {
        val connectors = CONNECTABLE_ENGINES.associateWith<DatabaseEngine, SchemaConnector> {
            if (it == DatabaseEngine.POSTGRESQL) postgres else FakeConnector(it)
        }
        return SyncService(
            database, databases, connectors, timeout ?: IMPORT_TIMEOUT, patience ?: TEST_PATIENCE,
        ).also { services += it }
    }

    private suspend fun adminId(): UInt = TestUsers.seed(uniqueEmail("sync-service"), "pw")

    private suspend fun newDatabase(userId: UInt, connected: Boolean = true): UInt = databases.create(
        DatabaseRequest(
            freshName("svc"),
            DatabaseEngine.POSTGRESQL,
            if (connected) DatabaseConnectionRequest(
                "db.example.test",
                5432,
                "x",
                "u",
                "svc-password",
                TlsMode.DISABLED,
                listOf("public"),
            ) else null,
        ),
        userId,
        forKey = null,
    ).id

    private suspend fun SyncService.finished(databaseId: UInt, runId: UInt): SyncRunDetail = withTimeout(30_000) {
        var detail = checkNotNull(detail(databaseId, runId))
        while (detail.run.status == SyncStatus.RUNNING) {
            delay(25)
            detail = checkNotNull(detail(databaseId, runId))
        }
        detail
    }

    private fun latched(latch: CountDownLatch): (ConnectionTarget) -> List<SchemaSnapshot> = { _ ->
        check(latch.await(30, TimeUnit.SECONDS)) { "the test never released the connector" }
        listOf(SchemaSnapshot("public"))
    }

    @Test
    fun `an import over a connection runs in the background and ends as a run with its summary`() = catalogTest {
        val seen = mutableListOf<ConnectionTarget>()
        val connector = FakeConnector(DatabaseEngine.POSTGRESQL, reading = { seen += it; listOf(shopSchema()) })
        val service = service(connector)
        val user = adminId()
        val id = newDatabase(user)

        val started = checkNotNull(service.start(id, preview = false, startedBy = user))
        val done = service.finished(id, started.id)

        assertEquals(SyncStatus.SUCCEEDED, done.run.status)
        assertEquals(AssetCounts(schemas = 1, tables = 3, columns = 8), done.run.summary.added)
        assertEquals("db.example.test", seen.single().host)
        assertEquals("svc-password", seen.single().password, "the stored password is decrypted for the connector, and only there")
        assertEquals(listOf("public"), seen.single().schemas)
        assertEquals("ConnectionTarget(***)", seen.single().toString())
        assertNull(service.start(999_999_999u, false, user))
    }

    @Test
    fun `an import that makes the catalog noticeably larger leaves the planner knowing it`() = catalogTest {
        suspend fun rows(sql: String) = suspendTransaction(database) { SqlText(sql).rows { it.long("n") }.single() }
        // What the planner knows is left by whatever ran before, more rows than there are included: then no import of a tenth is large.
        suspendTransaction(database) { SqlText("ANALYZE assets").execute() }
        val columns = (1..rows("SELECT count(*) / 9 + 1 AS n FROM assets")).map { ColumnSnapshot("c$it", "text") }
        val schema = SchemaSnapshot("public", tables = listOf(TableSnapshot("wide", columns = columns)))
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = { listOf(schema) }))
        val user = adminId()
        val id = newDatabase(user)

        service.finished(id, checkNotNull(service.start(id, preview = false, startedBy = user)).id)

        val known = rows("SELECT reltuples::bigint AS n FROM pg_class WHERE oid = 'assets'::regclass")
        assertEquals(rows("SELECT count(*) AS n FROM assets").toDouble(), known.toDouble(), columns.size / 2.0)
    }

    @Test
    fun `a preview over a connection writes nothing`() = catalogTest {
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = { listOf(shopSchema()) }))
        val user = adminId()
        val id = newDatabase(user)

        val run = service.finished(id, checkNotNull(service.start(id, preview = true, startedBy = user)).id)

        assertTrue(run.run.preview)
        assertEquals(AssetCounts(schemas = 1, tables = 3, columns = 8), run.run.summary.added)
        assertEquals(AssetCounts(), checkNotNull(databases.read(id)).counts)
    }

    @Test
    fun `a connector that fails ends the run with its problem, and any other failure with FAILED and no text`() = catalogTest {
        val user = adminId()
        val root = LogCapture("ROOT")
        for ((failure, expected, detail) in listOf(
            Triple(ConnectorException(ConnectionProblem.AUTHENTICATION_FAILED, "ours"), ConnectionProblem.AUTHENTICATION_FAILED, "ours"),
            Triple(ConnectorException(ConnectionProblem.TOO_LARGE), ConnectionProblem.TOO_LARGE, null),
            // Each of the three that tell what is wrong with a certificate fits the column of the run and is read back by its name.
            Triple(ConnectorException(ConnectionProblem.CERTIFICATE_NOT_TRUSTED), ConnectionProblem.CERTIFICATE_NOT_TRUSTED, null),
            Triple(ConnectorException(ConnectionProblem.CERTIFICATE_OTHER_HOST), ConnectionProblem.CERTIFICATE_OTHER_HOST, null),
            Triple(ConnectorException(ConnectionProblem.CERTIFICATE_EXPIRED), ConnectionProblem.CERTIFICATE_EXPIRED, null),
            Triple(ConnectorException(ConnectionProblem.PASSWORD_UNREADABLE), ConnectionProblem.PASSWORD_UNREADABLE, null),
            Triple(IllegalStateException("password svc-password rejected by db.example.test"), ConnectionProblem.FAILED, null),
        )) {
            val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = { throw failure }))
            val id = newDatabase(user)

            val run = service.finished(id, checkNotNull(service.start(id, false, user)).id)

            assertEquals(SyncStatus.FAILED, run.run.status)
            assertEquals(expected, run.run.problem)
            assertEquals(detail, run.run.problemDetail)
            assertNotNull(run.run.finishedAt)
            assertEquals(AssetCounts(), checkNotNull(databases.read(id)).counts)
            assertFalse("svc-password" in run.toString())
        }
        root.detach()
        assertFalse("svc-password" in root.text(), "what a connector throws can quote what it was given")
        assertTrue("java.lang.IllegalStateException at SyncServiceTest.kt:" in root.text(), "but its class and place are known")
    }

    @Test
    fun `a connection test that fails in any way is an answer, never an error`() = catalogTest {
        val user = adminId()
        for (failure in listOf(IllegalArgumentException("Unexpected char in header: svc-password"), StackOverflowError("svc-password"))) {
            val root = LogCapture("ROOT")
            val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, testing = { throw failure }))

            val answer = checkNotNull(service.testConnection(newDatabase(user)))

            root.detach()
            assertFalse(answer.ok)
            assertEquals(ConnectionProblem.FAILED, answer.problem)
            assertFalse("svc-password" in root.text())
        }
    }

    @Test
    fun `a server that answers a byte at a time does not keep a reader after the import ran out of time`() = catalogTest {
        ServerSocket(0).use { server ->
            val stop = AtomicBoolean()
            val trickle = thread(isDaemon = true) {
                // Each is served as it comes: the second import reads only once the first has ended. The accept is the pause.
                server.soTimeout = 20
                val clients = mutableListOf<Socket>()
                while (!stop.get()) {
                    runCatching { clients += server.accept() }
                    clients.forEach { runCatching { it.getOutputStream().write(0) } }
                }
                clients.forEach { it.close() }
            }
            val hanging = AtomicInteger(2)
            val connector = FakeConnector(DatabaseEngine.POSTGRESQL, reading = {
                if (hanging.getAndDecrement() > 0) Socket("127.0.0.1", server.localPort).use { it.getInputStream().readAllBytes() }
                listOf(SchemaSnapshot("public"))
            })
            val service = service(connector, timeout = 2_000.milliseconds)
            val user = adminId()
            val stuck = List(2) { newDatabase(user) }.map { id -> id to checkNotNull(service.start(id, false, user)).id }
            for ((id, run) in stuck) assertEquals(ConnectionProblem.TIMED_OUT, service.finished(id, run).run.problem)

            val next = newDatabase(user)
            assertEquals(SyncStatus.SUCCEEDED, service.finished(next, checkNotNull(service.start(next, false, user)).id).run.status)
            stop.set(true)
            trickle.join()
        }
    }

    @Test
    fun `an import that outlasts its time is ended as timed out`() = catalogTest {
        val release = CountDownLatch(1)
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = latched(release)), timeout = 300.milliseconds)
        val user = adminId()
        val id = newDatabase(user)

        val run = service.finished(id, checkNotNull(service.start(id, false, user)).id)
        release.countDown()

        assertEquals(SyncStatus.FAILED, run.run.status)
        assertEquals(ConnectionProblem.TIMED_OUT, run.run.problem)
    }

    @Test
    fun `an import cut off by a shutdown is ended as interrupted`() = catalogTest {
        val release = CountDownLatch(1)
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = latched(release)))
        val user = adminId()
        val id = newDatabase(user)
        val started = checkNotNull(service.start(id, false, user))
        awaitReader(service, id, started.id)

        service.close()

        val run = withTimeout(30_000) {
            var detail = checkNotNull(service.detail(id, started.id))
            while (detail.run.status == SyncStatus.RUNNING) {
                delay(25)
                detail = checkNotNull(service.detail(id, started.id))
            }
            detail
        }
        release.countDown()
        assertEquals(ConnectionProblem.INTERRUPTED, run.run.problem)
    }

    private suspend fun awaitReader(service: SyncService, databaseId: UInt, runId: UInt) {
        withTimeout(30_000) {
            while (checkNotNull(service.detail(databaseId, runId)).run.status != SyncStatus.RUNNING) delay(10)
            delay(100)
        }
    }

    @Test
    fun `a second import of one database is refused while one runs, and only two imports run at once`() = catalogTest {
        val release = CountDownLatch(1)
        val connector = FakeConnector(DatabaseEngine.POSTGRESQL, reading = latched(release))
        val service = service(connector)
        val user = adminId()
        val first = newDatabase(user)
        val second = newDatabase(user)
        val third = newDatabase(user)

        val running = mutableListOf(checkNotNull(service.start(first, false, user)))
        val again = assertFailsWith<ConflictException> { service.start(first, false, user) }
        running += checkNotNull(service.start(second, false, user))
        val tooMany = assertFailsWith<TooManyRequestsException> { service.start(third, false, user) }
        val documentRefused = assertFailsWith<TooManyRequestsException> {
            service.importDocument(
                third, SchemaDocumentRequest(schemas = emptyList()), user, ImportContent.STRUCTURE, Reach.EVERYTHING,
                refuseConnection = false,
            )
        }

        assertEquals("An import of this database is already running", again.message)
        assertEquals("Other schema imports or connection tests are running: try again when they finish", tooMany.message)
        assertEquals(tooMany.message, documentRefused.message)
        release.countDown()
        running.forEach { assertEquals(SyncStatus.SUCCEEDED, service.finished(it.databaseId, it.id).run.status) }
        val afterwards = checkNotNull(service.start(third, false, user))
        assertEquals(SyncStatus.SUCCEEDED, service.finished(third, afterwards.id).run.status)
    }

    @Test
    fun `a caller that leaves while its import is being started leaves no run behind`() = catalogTest {
        val service = service()
        val user = adminId()
        val id = newDatabase(user)

        coroutineScope {
            for (millis in 0L..40L) {
                val caller = launch(Dispatchers.Default) { runCatching { service.start(id, false, user) } }
                delay(millis)
                caller.cancelAndJoin()
            }
        }

        // Every run that was recorded ends, and both permits are back.
        withTimeout(30_000) {
            val page = PageRequest(1, 100, listOf(SortField("id", descending = false)))
            while (checkNotNull(service.list(id, page)).items.any { it.status == SyncStatus.RUNNING }) delay(25)
        }
        val afterwards = listOf(id, newDatabase(user)).map { checkNotNull(service.start(it, false, user)) }
        afterwards.forEach { assertEquals(SyncStatus.SUCCEEDED, service.finished(it.databaseId, it.id).run.status) }
    }

    @Test
    fun `a database cannot be led elsewhere while an import reads it, but can be renamed`() = catalogTest {
        val release = CountDownLatch(1)
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = latched(release)))
        val user = adminId()
        val id = newDatabase(user)
        val connection = DatabaseConnectionRequest("db.example.test", 5432, "x", "u", "svc-password", TlsMode.DISABLED, listOf("public"))
        val run = checkNotNull(service.start(id, false, user))

        val elsewhere = DatabaseRequest(freshName("svc"), DatabaseEngine.POSTGRESQL, connection.copy(databaseName = "y"))
        assertFailsWith<ConflictException> { databases.update(id, elsewhere, user) }
        assertEquals(1, databases.update(id, elsewhere.copy(connection = connection), user))

        release.countDown()
        assertEquals(SyncStatus.SUCCEEDED, service.finished(id, run.id).run.status)
        assertEquals(1, databases.update(id, elsewhere, user))
    }

    @Test
    fun `a database that left the catalog during its import ends the run as failed`() = catalogTest {
        val user = adminId()
        val id = newDatabase(user)
        val connector = FakeConnector(
            DatabaseEngine.POSTGRESQL,
            reading = {
                runBlocking {
                    suspendTransaction(database) { SqlText("UPDATE databases SET marked_as_deleted = TRUE WHERE id = ").bind(id).execute() }
                }
                listOf(shopSchema())
            },
        )
        val service = service(connector)

        val run = service.finished(id, checkNotNull(service.start(id, false, user)).id)

        assertEquals(ConnectionProblem.FAILED, run.run.problem)
    }

    @Test
    fun `a read that misses what the connection selects fails instead of removing everything`() = catalogTest {
        val user = adminId()
        val id = newDatabase(user)
        var answer = listOf(shopSchema())
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = { answer }))
        service.finished(id, checkNotNull(service.start(id, false, user)).id)

        val misses = listOf(listOf(shopSchema("other")) to "cannot see: public", emptyList<SchemaSnapshot>() to "sees no schema")
        for ((seen, detail) in misses) {
            answer = seen
            val run = service.finished(id, checkNotNull(service.start(id, false, user)).id).run
            assertEquals(ConnectionProblem.PERMISSION_DENIED, run.problem)
            assertTrue(detail in run.problemDetail.orEmpty(), run.problemDetail)
        }
        val removed = suspendTransaction(database) {
            SqlText("SELECT count(*) FROM assets WHERE state <> 'ACTIVE' AND database_id = ").bind(id).long()
        }
        assertEquals(0, removed)
    }

    @Test
    fun `a connection test reports the server or the problem, and a database without a connection is a conflict`() = catalogTest {
        val user = adminId()
        val id = newDatabase(user)
        val ok = service(FakeConnector(DatabaseEngine.POSTGRESQL, testing = { ServerFacts("18.1", listOf("a", "b")) }))
        val bad = service(
            FakeConnector(DatabaseEngine.POSTGRESQL, testing = { throw ConnectorException(ConnectionProblem.PERMISSION_DENIED) }),
        )

        val good = checkNotNull(ok.testConnection(id))
        val refused = checkNotNull(bad.testConnection(id))

        assertTrue(good.ok)
        assertEquals("18.1", good.serverVersion)
        assertEquals(listOf("a", "b"), good.schemas)
        assertNull(good.problem)
        assertFalse(refused.ok)
        assertEquals(ConnectionProblem.PERMISSION_DENIED, refused.problem)
        assertNull(refused.serverVersion)
        assertNull(ok.testConnection(999_999_999u))
        assertFailsWith<ConflictException> { ok.testConnection(newDatabase(user, connected = false)) }
        assertFailsWith<ConflictException> { ok.start(newDatabase(user, connected = false), false, user) }
    }

    @Test
    fun `a connection test is turned away while one import runs, but not what needs no waiting`() = catalogTest {
        val reads = HeldReads()
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = reads.read), patience = 200.milliseconds)
        val user = adminId()
        val id = newDatabase(user)
        val run = checkNotNull(service.start(id, false, user))
        reads.awaitEntered(1)

        val refused = assertFailsWith<TooManyRequestsException> { service.testConnection(id) }

        assertEquals("Other schema imports or connection tests are running: try again when they finish", refused.message)
        assertEquals(1, service.pressure().running, "a test that is turned away took no permit")
        assertNull(service.testConnection(999_999_999u))
        assertFailsWith<ConflictException> { service.testConnection(newDatabase(user, connected = false)) }
        assertEquals(1L, service.pressure().refusals)
        reads.letGo()
        assertEquals(SyncStatus.SUCCEEDED, service.finished(id, run.id).run.status)
        assertEquals(true, checkNotNull(service.testConnection(id)).ok, "and answered once the import has ended")
    }

    @Test
    fun `a connection test that finds the turn free and no permit gives the turn back`() = catalogTest {
        val service = service(patience = 200.milliseconds)
        val user = adminId()
        val importing = listOf(newDatabase(user), newDatabase(user))
        val id = newDatabase(user)
        // Recording a run waits for the row of its database: so two imports have the permits and neither has the turn yet.
        val holder = holdLocks("SELECT id FROM databases WHERE id IN (${importing.joinToString()}) FOR UPDATE")

        coroutineScope {
            val starting = importing.map { async(Dispatchers.Default) { checkNotNull(service.start(it, false, user)) } }
            try {
                withTimeout(30_000) { while (service.pressure().running < 2) delay(10) }
                assertFailsWith<TooManyRequestsException> { service.testConnection(id) }
                assertTrue(starting.none { it.isCompleted }, "no import had got as far as the turn")
            } finally {
                holder.release()
            }
            starting.awaitAll().forEach { assertEquals(SyncStatus.SUCCEEDED, service.finished(it.databaseId, it.id).run.status) }
        }
        assertEquals(true, checkNotNull(service.testConnection(id)).ok)
        assertEquals(1L, service.pressure().refusals)
    }

    @Test
    fun `a connection test that waits gets the turn when the import ends, and does not read before`() = catalogTest {
        val reads = HeldReads()
        val user = adminId()
        val id = newDatabase(user)
        var runId = 0u
        val tests = AtomicInteger()
        val importAtTest = AtomicReference<SyncStatus>()
        var probe: SyncService? = null
        val service = service(
            FakeConnector(DatabaseEngine.POSTGRESQL, reading = reads.read, testing = {
                tests.incrementAndGet()
                importAtTest.set(runBlocking { probe?.detail(id, runId)?.run?.status })
                ServerFacts("1", emptyList())
            }),
            patience = 30.seconds,
        )
        probe = service
        runId = checkNotNull(service.start(id, false, user)).id
        reads.awaitEntered(1)

        coroutineScope {
            val waiting = async(Dispatchers.Default) { service.testConnection(id) }
            delay(500)
            assertEquals(0, tests.get())
            reads.letGo()
            assertEquals(true, checkNotNull(withTimeout(30_000) { waiting.await() }).ok)
        }
        assertEquals(SyncStatus.SUCCEEDED, importAtTest.get(), "the import had planned and written")
        assertEquals(0L, service.pressure().refusals)
    }

    @Test
    fun `connection tests never read at once, and an import that starts during one waits for it`() = catalogTest {
        val inside = AtomicInteger()
        val most = AtomicInteger()
        val tests = AtomicInteger()
        val go = java.util.concurrent.Semaphore(0)
        val testsAtRead = AtomicInteger(-1)
        val connector = FakeConnector(
            DatabaseEngine.POSTGRESQL,
            reading = {
                testsAtRead.set(inside.get())
                listOf(SchemaSnapshot("public"))
            },
            testing = {
                tests.incrementAndGet()
                most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
                try {
                    check(go.tryAcquire(30, TimeUnit.SECONDS)) { "the test never let it go" }
                    ServerFacts("1", emptyList())
                } finally {
                    inside.decrementAndGet()
                }
            },
        )
        val service = service(connector, patience = 30.seconds)
        val user = adminId()
        val id = newDatabase(user)

        coroutineScope {
            val answers = (1..2).map { async(Dispatchers.Default) { service.testConnection(id) } }
            withTimeout(30_000) { while (tests.get() < 1) delay(10) }
            delay(500) // Long enough for the other to have reached its server, if nothing held it back.
            assertEquals(1, tests.get())
            assertEquals(1, service.pressure().running, "the one that waits holds no permit")
            val run = checkNotNull(service.start(id, false, user))
            delay(500)
            assertEquals(0, connector.reads.get())
            assertEquals(SyncStatus.RUNNING, checkNotNull(service.detail(id, run.id)).run.status)
            go.release()
            assertEquals(SyncStatus.SUCCEEDED, service.finished(id, run.id).run.status)
            go.release()
            assertTrue(answers.awaitAll().all { checkNotNull(it).ok })
        }
        assertEquals(1, most.get())
        assertEquals(0, testsAtRead.get())
        assertEquals(0, service.pressure().running)
        assertEquals(0L, service.pressure().refusals)
    }

    @Test
    fun `a document is turned away while a connection test has the turn, and leaves no run`() = catalogTest {
        val release = CountDownLatch(1)
        val tests = AtomicInteger()
        val service = service(
            FakeConnector(DatabaseEngine.POSTGRESQL, testing = {
                tests.incrementAndGet()
                check(release.await(30, TimeUnit.SECONDS))
                ServerFacts("1", emptyList())
            }),
            patience = 200.milliseconds,
        )
        val user = adminId()
        val id = newDatabase(user)
        val documented = newDatabase(user, connected = false)

        coroutineScope {
            val test = async(Dispatchers.Default) { service.testConnection(id) }
            withTimeout(30_000) { while (tests.get() < 1) delay(10) }
            assertFailsWith<TooManyRequestsException> { service.document(documented, user) }
            assertEquals(emptyList(), service.runs(documented))
            release.countDown()
            assertEquals(true, checkNotNull(test.await()).ok)
        }
        assertEquals(SyncStatus.SUCCEEDED, checkNotNull(service.document(documented, user)).detail.run.status)
    }

    @Test
    fun `a connection test gives the turn and its permit back whatever the connector does`() = catalogTest {
        val failing = AtomicInteger()
        val service = service(
            FakeConnector(
                DatabaseEngine.POSTGRESQL,
                testing = {
                    when (failing.incrementAndGet()) {
                        1 -> throw ConnectorException(ConnectionProblem.UNREACHABLE)
                        2 -> error("not a connector's own failure")
                        else -> ServerFacts("1", emptyList())
                    }
                },
            ),
        )
        val user = adminId()
        val id = newDatabase(user)
        suspend fun importSucceeds() {
            val run = checkNotNull(service.start(id, false, user))
            assertEquals(SyncStatus.SUCCEEDED, service.finished(id, run.id).run.status)
        }

        for (ok in listOf(false, false, true)) {
            assertEquals(ok, checkNotNull(service.testConnection(id)).ok)
            assertEquals(0, service.pressure().running)
            importSucceeds()
        }
        assertNull(service.testConnection(999_999_999u), "no database is no turn and no permit")
        assertFailsWith<ConflictException> { service.testConnection(newDatabase(user, connected = false)) }
        assertEquals(0, service.pressure().running)
        importSucceeds()
    }

    @Test
    fun `a caller that leaves its connection test, waiting or connected, leaves neither the turn nor a permit behind`() = catalogTest {
        val reads = HeldReads()
        val release = CountDownLatch(1)
        val tests = AtomicInteger()
        val service = service(
            FakeConnector(DatabaseEngine.POSTGRESQL, reading = reads.read, testing = {
                tests.incrementAndGet()
                check(release.await(30, TimeUnit.SECONDS))
                ServerFacts("1", emptyList())
            }),
            patience = 30.seconds,
        )
        val user = adminId()
        val id = newDatabase(user)
        val first = checkNotNull(service.start(id, false, user))
        reads.awaitEntered(1)

        coroutineScope {
            val waiting = launch(Dispatchers.Default) { service.testConnection(id) }
            delay(500)
            waiting.cancelAndJoin()
            assertEquals(1, service.pressure().running, "the import's alone")
            reads.letGo()
            assertEquals(SyncStatus.SUCCEEDED, service.finished(id, first.id).run.status)
            assertEquals(0, tests.get())

            val connected = launch(Dispatchers.Default) { service.testConnection(id) }
            withTimeout(30_000) { while (tests.get() < 1) delay(10) }
            connected.cancelAndJoin()
            assertEquals(0, service.pressure().running)
        }
        val next = checkNotNull(service.start(id, false, user))
        reads.letGo()
        assertEquals(SyncStatus.SUCCEEDED, service.finished(id, next.id).run.status)
        assertEquals(0L, service.pressure().refusals)
    }

    @Test
    fun `two imports never read at once, and the second reads once the first has succeeded`() = catalogTest {
        val reads = HeldReads()
        val user = adminId()
        val one = newDatabase(user)
        val two = newDatabase(user)
        var firstRun = 0u
        val firstAtSecondRead = AtomicReference<SyncStatus>()
        var probe: SyncService? = null
        val service = service(
            FakeConnector(DatabaseEngine.POSTGRESQL, reading = { target ->
                if (reads.entered.get() == 1) firstAtSecondRead.set(runBlocking { probe?.detail(one, firstRun)?.run?.status })
                reads.read(target)
            }),
        )
        probe = service

        firstRun = checkNotNull(service.start(one, false, user)).id
        reads.awaitEntered(1)
        val second = checkNotNull(service.start(two, false, user))
        delay(500) // Long enough for the second to have reached its read, if nothing held it back.

        assertEquals(1, reads.entered.get())
        assertEquals(SyncStatus.RUNNING, checkNotNull(service.detail(two, second.id)).run.status)
        assertEquals(2, service.pressure().running)
        assertEquals(1, service.pressure().connectorActive)
        reads.letGo()
        reads.awaitEntered(2)
        assertEquals(SyncStatus.SUCCEEDED, firstAtSecondRead.get())
        reads.letGo()
        assertEquals(SyncStatus.SUCCEEDED, service.finished(two, second.id).run.status)
        assertEquals(1, reads.most.get())
    }

    @Test
    fun `an import that fails gives the turn to the one that waits, whatever it failed of`() = catalogTest {
        val user = adminId()
        for ((failure, expected) in listOf(
            ConnectorException(ConnectionProblem.UNREACHABLE) to ConnectionProblem.UNREACHABLE,
            IllegalStateException("not a connector's own failure") to ConnectionProblem.FAILED,
        )) {
            val release = CountDownLatch(1)
            val entered = AtomicInteger()
            val service = service(
                FakeConnector(DatabaseEngine.POSTGRESQL, reading = { target ->
                    if (entered.incrementAndGet() == 1) {
                        latched(release)(target)
                        throw failure
                    }
                    listOf(SchemaSnapshot("public"))
                }),
            )
            val one = newDatabase(user)
            val two = newDatabase(user)
            val first = checkNotNull(service.start(one, false, user))
            withTimeout(30_000) { while (entered.get() < 1) delay(10) }
            val second = checkNotNull(service.start(two, false, user))
            release.countDown()

            assertEquals(expected, service.finished(one, first.id).run.problem)
            assertEquals(SyncStatus.SUCCEEDED, service.finished(two, second.id).run.status)
        }
    }

    @Test
    fun `the time of an import starts with its turn, so one that waited all of another's is not timed out`() = catalogTest {
        val release = CountDownLatch(1)
        val entered = AtomicInteger()
        val service = service(
            FakeConnector(DatabaseEngine.POSTGRESQL, reading = { target ->
                if (entered.incrementAndGet() == 1) latched(release)(target) else Thread.sleep(1_000)
                listOf(SchemaSnapshot("public"))
            }),
            timeout = 5.seconds,
        )
        val user = adminId()
        val one = newDatabase(user)
        val two = newDatabase(user)

        val first = checkNotNull(service.start(one, false, user))
        withTimeout(30_000) { while (entered.get() < 1) delay(10) }
        val second = checkNotNull(service.start(two, false, user))

        assertEquals(ConnectionProblem.TIMED_OUT, service.finished(one, first.id).run.problem)
        assertEquals(SyncStatus.SUCCEEDED, service.finished(two, second.id).run.status)
        release.countDown()
    }

    @Test
    fun `a shutdown ends the import that waits for its turn as interrupted too, and it never reads`() = catalogTest {
        val reads = HeldReads()
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = reads.read))
        val user = adminId()
        val runs = List(2) { newDatabase(user) }.map { it to checkNotNull(service.start(it, false, user)).id }
        reads.awaitEntered(1)
        delay(500) // The other one is queued by now.

        service.close()

        for ((databaseId, runId) in runs) assertEquals(ConnectionProblem.INTERRUPTED, service.finished(databaseId, runId).run.problem)
        reads.letGo(2)
        assertEquals(1, reads.entered.get())
    }

    private fun oneSchema() = SchemaDocumentRequest(schemas = listOf(SchemaSnapshot("public")))

    private suspend fun SyncService.document(databaseId: UInt, userId: UInt) =
        importDocument(databaseId, oneSchema(), userId, ImportContent.STRUCTURE, Reach.EVERYTHING, refuseConnection = false)

    private suspend fun SyncService.runs(databaseId: UInt) =
        checkNotNull(list(databaseId, PageRequest(1, 10, listOf(SortField("id", descending = false))))).items

    @Test
    fun `a document is turned away while an import has the turn, leaves no run and keeps nothing`() = catalogTest {
        val reads = HeldReads()
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = reads.read), patience = 200.milliseconds)
        val user = adminId()
        val id = newDatabase(user)
        val documented = newDatabase(user, connected = false)
        val run = checkNotNull(service.start(id, false, user))
        reads.awaitEntered(1)

        val refused = assertFailsWith<TooManyRequestsException> { service.document(documented, user) }

        assertEquals("Other schema imports or connection tests are running: try again when they finish", refused.message)
        assertEquals(emptyList(), service.runs(documented))
        assertEquals(1, service.pressure().running, "its permit is back")
        assertEquals(1L, service.pressure().refusals)
        reads.letGo()
        assertEquals(SyncStatus.SUCCEEDED, service.finished(id, run.id).run.status)
        assertEquals(SyncStatus.SUCCEEDED, checkNotNull(service.document(documented, user)).detail.run.status, "the turn was not kept")
    }

    @Test
    fun `a document that waits gets the turn when the import ends, and one whose caller leaves gets and keeps nothing`() = catalogTest {
        val reads = HeldReads()
        val service = service(FakeConnector(DatabaseEngine.POSTGRESQL, reading = reads.read), patience = 30.seconds)
        val user = adminId()
        val id = newDatabase(user)
        val documented = newDatabase(user, connected = false)
        val first = checkNotNull(service.start(id, false, user))
        reads.awaitEntered(1)

        coroutineScope {
            val leaving = launch(Dispatchers.Default) { service.document(documented, user) }
            delay(500)
            leaving.cancelAndJoin()
            assertEquals(emptyList(), service.runs(documented))
            assertEquals(1, service.pressure().running, "its permit is back")

            val waiting = async(Dispatchers.Default) { service.document(documented, user) }
            delay(500)
            assertEquals(emptyList(), service.runs(documented), "no run before the turn")
            reads.letGo()
            assertEquals(SyncStatus.SUCCEEDED, checkNotNull(withTimeout(30_000) { waiting.await() }).detail.run.status)
        }
        assertEquals(SyncStatus.SUCCEEDED, service.finished(id, first.id).run.status)
        assertEquals(1, service.runs(documented).size)
        assertEquals(0, service.pressure().running)
        assertEquals(0L, service.pressure().refusals)
    }

    @Test
    fun `a connection test that waits holds no permit, and the import that queues for the turn goes first`() = catalogTest {
        val reads = HeldReads()
        val user = adminId()
        val one = newDatabase(user)
        val two = newDatabase(user)
        var secondRun = 0u
        val tests = AtomicInteger()
        val secondAtTest = AtomicReference<SyncStatus>()
        var probe: SyncService? = null
        val service = service(
            FakeConnector(DatabaseEngine.POSTGRESQL, reading = reads.read, testing = {
                tests.incrementAndGet()
                secondAtTest.set(runBlocking { probe?.detail(two, secondRun)?.run?.status })
                ServerFacts("1", emptyList())
            }),
            patience = 30.seconds,
        )
        probe = service
        val first = checkNotNull(service.start(one, false, user))
        reads.awaitEntered(1)

        coroutineScope {
            val test = async(Dispatchers.Default) { service.testConnection(one) }
            delay(500) // The test is polling by now.
            secondRun = checkNotNull(service.start(two, false, user)).id
            delay(500) // And the second import is queued for the turn.
            reads.letGo()
            reads.awaitEntered(2)
            assertEquals(0, tests.get())
            reads.letGo()
            assertEquals(true, checkNotNull(withTimeout(30_000) { test.await() }).ok)
        }
        assertEquals(SyncStatus.SUCCEEDED, secondAtTest.get())
        assertEquals(SyncStatus.SUCCEEDED, service.finished(one, first.id).run.status)
        assertEquals(0L, service.pressure().refusals)
    }

    @Test
    fun `runs left running at boot are failed as interrupted, and the count is returned`() = catalogTest {
        val service = service()
        val user = adminId()
        val one = newDatabase(user)
        val two = newDatabase(user)
        val runs = listOf(one, two).map { it to insertRunningRun(it, user) }

        val failed = service.failInterruptedRuns()

        assertTrue(failed >= 2)
        for ((databaseId, runId) in runs) {
            val run = checkNotNull(service.detail(databaseId, runId)).run
            assertEquals(SyncStatus.FAILED, run.status)
            assertEquals(ConnectionProblem.INTERRUPTED, run.problem)
        }
        assertEquals(0, service.failInterruptedRuns())
    }
}
