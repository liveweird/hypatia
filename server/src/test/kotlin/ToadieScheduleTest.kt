package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.toadie.ToadieAcceptance
import ch.nokillswit.toadie.ToadieConnectionService
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieReading
import ch.nokillswit.toadie.ToadieReadingState
import ch.nokillswit.toadie.ToadieSchedule
import ch.nokillswit.toadie.ToadieSink
import ch.nokillswit.toadie.ToadieSource
import ch.nokillswit.toadie.toadieClock
import ch.nokillswit.toadie.toadieFailure
import ch.nokillswit.toadie.toadieTick
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactoryOptions
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabaseConfig

/** A publish reaches every reference there is and the status is one row, so the tests that run the schedule have their own database. */
internal object ScheduledCopyDatabase {
    private val name = "toadie_schedule_${UUID.randomUUID().toString().replace("-", "").take(10)}"

    val jdbcUrl: String by lazy {
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use { admin ->
            admin.createStatement().use { it.execute("CREATE DATABASE $name") }
        }
        val url = PostgresTestSupport.jdbcUrl.replace("/hypatia_test", "/$name")
        Flyway.configure().dataSource(url, PostgresTestSupport.user, PostgresTestSupport.password)
            .locations("classpath:db/migration").load().migrate()
        url
    }

    val r2dbcUrl: String by lazy {
        jdbcUrl
        PostgresTestSupport.r2dbcUrl.replace("/hypatia_test", "/$name")
    }

    val database: R2dbcDatabase by lazy {
        val options = ConnectionFactoryOptions.parse(r2dbcUrl).mutate()
            .option(ConnectionFactoryOptions.USER, PostgresTestSupport.user)
            .option(ConnectionFactoryOptions.PASSWORD, PostgresTestSupport.password)
            .build()
        R2dbcDatabase.connect(
            connectionFactory = ConnectionFactories.get(options),
            databaseConfig = R2dbcDatabaseConfig.Builder().apply { connectionFactoryOptions = options },
        )
    }

    fun connect(): Connection = DriverManager.getConnection(jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password)

    fun sql(vararg statements: String) = connect().use { db ->
        db.createStatement().use { statement -> statements.forEach { statement.execute(it) } }
    }

    fun emptyCopy() = sql(
        "TRUNCATE toadie_entities, toadie_entity_teams, toadie_relations, asset_toadie_references",
        "UPDATE toadie_status SET last_success_at = NULL, last_attempt_at = NULL, problem = NULL, held_back = NULL, " +
            "revision_hold_covered = FALSE, revision = NULL, source_address_sha256 = NULL, entity_count = 0, " +
            "claimed_until = NULL, next_reading_at = 0, connection_revision = 0",
        "UPDATE toadie_connection SET base_url = NULL, browser_url = NULL, api_key_enc = NULL, enabled = FALSE, " +
            "refresh_seconds = 300, revision = 0, updated_at = NULL, updated_by = NULL, usage_relations = DEFAULT",
    )

    /** So that the clock of an application finds no reading due and reads nothing behind a test's back. */
    fun postponeClock() = sql("UPDATE toadie_status SET next_reading_at = ${Long.MAX_VALUE / 2} WHERE id = 1")

    fun claimed(): Boolean = connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT claimed_until IS NOT NULL FROM toadie_status").use { it.next() && it.getBoolean(1) }
        }
    }
}

/** A Toadie of one service held in memory; [gate] holds a reading until it is completed. */
internal class OneServiceToadie : ToadieSource {
    @Volatile var revision = 7L

    @Volatile var failure: ToadieProblem? = null

    @Volatile var gate: CompletableDeferred<Unit>? = null
    val probes = AtomicInteger()
    val reads = AtomicInteger()

    override suspend fun revision(): Long {
        probes.incrementAndGet()
        failure?.let { toadieFailure(it) }
        return revision
    }

    override suspend fun read(sink: ToadieSink): ToadieReading {
        reads.incrementAndGet()
        gate?.await()
        failure?.let { toadieFailure(it) }
        sink.accept(listOf(ToadieEntity(1u, "service", "checkout", "Checkout", emptyList(), emptyList())))
        return ToadieReading(revision, 1, 0, 0)
    }
}

private const val SCHEDULE_ADDRESS = "https://toadie.scheduled.example"
private const val SCHEDULE_SECONDS = 300
private val SCHEDULE_INTERVAL = SCHEDULE_SECONDS.seconds.inWholeMilliseconds

/** Past the longest wait after a failure. */
private val LONG_AFTER = 20.minutes.inWholeMilliseconds

/** The clock of the readings, a person's "read now", and what the audit trail is told of both (`toadie/ToadieSchedule.kt`). */
class ToadieScheduleTest {
    @Volatile
    private var clock = 1_000_000L
    private val toadie = OneServiceToadie()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val connections = ToadieConnectionService(
        ScheduledCopyDatabase.database, FieldCipher(strongEncryptionKey()), developmentMode = true,
    )

    /** A schedule over a saved connection, as it runs where somebody entered one. */
    private suspend fun schedule(refreshSeconds: Int = SCHEDULE_SECONDS, on: CoroutineScope = scope): ToadieSchedule {
        connections.saveForTest(SCHEDULE_ADDRESS, refreshSeconds = refreshSeconds)
        return ToadieSchedule(ScheduledCopyDatabase.database, connections, { toadie }, on) { clock }
    }

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    @AfterTest
    fun stop() {
        scope.cancel()
    }

    /** Accepts [hold] as a person who has just looked does. */
    private suspend fun ToadieSchedule.accept(hold: ToadieProblem) =
        readNow(42u, ToadieAcceptance(hold, state().connectionRevision))

    /** What the audit trail was told of the readings, with the members of each event. */
    private fun LogCapture.told() = events.filter { it.message.startsWith("toadie.") }
        .map { event -> event.message to event.keyValuePairs.orEmpty().associate { it.key to it.value } }

    private fun notAccepted() =
        "toadie.refresh_not_accepted" to mapOf<String, Any?>("byUserId" to 42L, "hold" to "REVISION_WENT_BACK")

    private fun heldForAPerson() = ScheduledCopyDatabase.sql(
        "UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK', problem = 'REVISION_WENT_BACK' WHERE id = 1",
    )

    private fun entities(): Int = ScheduledCopyDatabase.connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT entity_count FROM toadie_status").use { it.next(); it.getInt(1) }
        }
    }

    /** Runs what was dispatched to it only when [drain] is called, so that a test puts something between. */
    private class Held : CoroutineDispatcher() {
        private val queue = ConcurrentLinkedQueue<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.add(block)
        }

        suspend fun drain(job: Job) = withTimeout(EVENT_LIMIT) {
            while (job.children.any { it.isActive }) {
                queue.poll()?.run() ?: delay(20.milliseconds)
            }
        }
    }

    private suspend fun ToadieSchedule.settled(): ToadieReadingState = withTimeout(EVENT_LIMIT) {
        var state = state()
        while (state.running) {
            delay(20.milliseconds)
            state = state()
        }
        state
    }

    @Test
    fun `a round of the clock reads when a reading is due and not before`() = runBlocking<Unit> {
        val schedule = schedule()

        schedule.tick()
        assertEquals(1, toadie.reads.get())
        assertEquals(clock, schedule.state().lastSuccessAt)

        clock += SCHEDULE_INTERVAL - 1
        schedule.tick()
        assertEquals(1, toadie.reads.get())
        assertEquals(0, toadie.probes.get())

        clock += 1
        schedule.tick()
        assertEquals(1, toadie.probes.get(), "due again, and Toadie has nothing new")
        assertEquals(1, toadie.reads.get())
        assertEquals(clock, schedule.state().lastSuccessAt)
    }

    @Test
    fun `the clock ticks as often as the interval and at least every 30 seconds, also where nothing is read`() {
        assertEquals(30.seconds, toadieTick(null))
        assertEquals(1.seconds, toadieTick(1))
        assertEquals(30.seconds, toadieTick(30))
        assertEquals(30.seconds, toadieTick(60))
        assertEquals(30.seconds, toadieTick(3_600))
    }

    @Test
    fun `the clock goes on after a round that fails, and logs no message of the failure`() = runBlocking<Unit> {
        val capture = LogCapture("ch.nokillswit.toadie.ToadieSchedule")
        try {
            val rounds = AtomicInteger()
            val third = CompletableDeferred<Unit>()
            val clockJob = scope.toadieClock({ 5.milliseconds }) {
                val round = rounds.incrementAndGet()
                if (round == 3) third.complete(Unit)
                check(round != 1) { "https://toadie.internal.example said something" }
            }
            withTimeout(EVENT_LIMIT) { third.await() }
            clockJob.cancelAndJoin()
            val logged = capture.text()
            assertTrue("java.lang.IllegalStateException" in logged, logged)
            assertFalse("toadie.internal.example" in logged, logged)
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `the audit trail hears of a problem when it changes, of the recovery, of a hold once and of ids found again`() =
        runBlocking<Unit> {
            withAuditCapture { capture ->
                val schedule = schedule()
                suspend fun round(failure: ToadieProblem? = null, revision: Long = toadie.revision) {
                    toadie.failure = failure
                    toadie.revision = revision
                    clock += LONG_AFTER
                    schedule.tick()
                }
                fun told() = capture.events.filter { it.message.startsWith("toadie.") }
                    .map { event -> event.message to event.keyValuePairs.orEmpty().associate { it.key to it.value } }

                round()
                round(ToadieProblem.TIMEOUT)
                round(ToadieProblem.TIMEOUT)
                round(ToadieProblem.AUTHENTICATION_FAILED)
                round()
                round(revision = 3)
                round()
                val byTheClock = listOf(
                    "toadie.refresh_failed" to mapOf<String, Any?>("problem" to "TIMEOUT"),
                    "toadie.refresh_failed" to mapOf<String, Any?>("problem" to "AUTHENTICATION_FAILED"),
                    "toadie.refresh_recovered" to mapOf<String, Any?>("problem" to "AUTHENTICATION_FAILED"),
                    "toadie.refresh_held_back" to mapOf<String, Any?>("problem" to "REVISION_WENT_BACK"),
                )
                assertEquals(byTheClock, told())

                // An ordinary "read now" publishes nothing that is held, and does not stand in the way of accepting it.
                schedule.readNow(42u)
                assertEquals(ToadieProblem.REVISION_WENT_BACK, schedule.settled().heldBack)
                assertEquals(byTheClock, told())

                schedule.accept(ToadieProblem.REVISION_WENT_BACK)
                val state = schedule.settled()
                assertNull(state.problem)
                assertNull(state.heldBack)
                assertEquals(
                    listOf(
                        "toadie.refresh_forgot_ids" to mapOf<String, Any?>("byUserId" to 42L),
                        "toadie.refresh_recovered" to mapOf<String, Any?>("problem" to "REVISION_WENT_BACK"),
                    ),
                    told().drop(byTheClock.size),
                )
                assertFalse("scheduled.example" in capture.text(), "no address")
            }
        }

    @Test
    fun `an acceptance that another instance's reading overtook is told as not accepted`() = runBlocking<Unit> {
        withAuditCapture { capture ->
            val held = Held()
            val job = SupervisorJob()
            val asked = schedule(on = CoroutineScope(job + held))
            heldForAPerson()
            asked.accept(ToadieProblem.REVISION_WENT_BACK)
            // Another instance takes the reading before this one's attempt has begun.
            ScheduledCopyDatabase.sql("UPDATE toadie_status SET claimed_until = ${clock + LONG_AFTER}")
            held.drain(job)
            job.cancel()

            assertEquals(listOf(notAccepted()), capture.told())
        }
    }

    @Test
    fun `a connection saved between an acceptance and its round leaves the round nothing to do`() = runBlocking<Unit> {
        withAuditCapture { capture ->
            val held = Held()
            val job = SupervisorJob()
            val asked = schedule(on = CoroutineScope(job + held))
            heldForAPerson()
            asked.accept(ToadieProblem.REVISION_WENT_BACK)
            // The same server, saved again: the round would read it, claim and publish.
            connections.saveForTest(SCHEDULE_ADDRESS, refreshSeconds = 600)
            held.drain(job)
            job.cancel()

            assertEquals(listOf(notAccepted()), capture.told())
            assertEquals(0, toadie.reads.get() + toadie.probes.get())
            assertEquals(0, entities())
            assertEquals(ToadieProblem.REVISION_WENT_BACK, asked.state().heldBack)
        }
    }

    @Test
    fun `an accepting round that a save here cancels is told as not accepted`() = runBlocking<Unit> {
        withAuditCapture { capture ->
            val job = SupervisorJob()
            val schedule = schedule(on = CoroutineScope(job + Dispatchers.Default))
            heldForAPerson()
            toadie.gate = CompletableDeferred()
            schedule.accept(ToadieProblem.REVISION_WENT_BACK)
            withTimeout(EVENT_LIMIT) { while (toadie.reads.get() == 0) delay(20.milliseconds) }

            val saved = connections.saveForTest(SCHEDULE_ADDRESS, enabled = false)
            schedule.connectionChanged(saved.revision)
            withTimeout(EVENT_LIMIT) { job.children.toList().forEach { it.join() } }

            assertEquals(listOf(notAccepted()), capture.told())
            job.cancel()
        }
    }

    @Test
    fun `an accepted publish that is cancelled while it waits is told as not accepted`() =
        cancelledAroundThePublish(whileItWaits = true)

    @Test
    fun `a publish that committed is told also when the cancellation hits the step after it`() =
        cancelledAroundThePublish(whileItWaits = false)

    /**
     * An accepted reading whose publish waits for the table of the entities, and whose next step, matching the references, waits
     * for the status row: the round is cancelled during the one or the other.
     */
    private fun cancelledAroundThePublish(whileItWaits: Boolean) = runBlocking<Unit> {
        withAuditCapture { capture ->
            val job = SupervisorJob()
            val schedule = schedule(on = CoroutineScope(job + Dispatchers.Default))
            heldForAPerson()
            val table = holdLocks("LOCK TABLE toadie_entities IN EXCLUSIVE MODE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                coroutineScope {
                    schedule.accept(ToadieProblem.REVISION_WENT_BACK)
                    // The publish holds the status row and waits for the table; the next holder of the row queues behind it.
                    awaitBlockedBy(table.pid)
                    val row = async(Dispatchers.IO) {
                        holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
                    }
                    awaitBlockedBehindWaiterOf(table.pid)
                    if (whileItWaits) {
                        job.cancel()
                        // The statement that is running ends first: only then does the transaction roll back.
                        delay(200.milliseconds)
                    }
                    table.release()
                    val holder = row.await()
                    try {
                        if (!whileItWaits) {
                            awaitBlockedBy(holder.pid)
                            job.cancel()
                        }
                    } finally {
                        holder.release()
                    }
                }
            } finally {
                table.release()
            }
            withTimeout(EVENT_LIMIT) { job.join() }

            val published = listOf(
                "toadie.refresh_forgot_ids" to mapOf<String, Any?>("byUserId" to 42L),
                "toadie.refresh_recovered" to mapOf<String, Any?>("problem" to "REVISION_WENT_BACK"),
            )
            assertEquals(if (whileItWaits) 0 else 1, entities())
            assertEquals(if (whileItWaits) listOf(notAccepted()) else published, capture.told())
        }
    }

    @Test
    fun `a reading asked for again starts nothing while one runs, and is refused for a moment after it`() = runBlocking<Unit> {
        val schedule = schedule()
        val gate = CompletableDeferred<Unit>()
        toadie.gate = gate

        assertTrue(schedule.readNow(1u).running)
        assertTrue(schedule.readNow(1u).running)
        assertFailsWith<ConflictException> { schedule.accept(ToadieProblem.REVISION_WENT_BACK) }
        gate.complete(Unit)
        val state = schedule.settled()
        assertEquals(1, toadie.reads.get())

        clock += 3_500
        val refused = assertFailsWith<TooManyRequestsException> { schedule.readNow(1u) }
        assertEquals(7, refused.retryAfterSeconds)

        clock += 6_500
        schedule.readNow(1u)
        schedule.settled()
        assertEquals(1, toadie.reads.get(), "asked, and Toadie has nothing new")
        assertEquals(1, toadie.probes.get())
        assertTrue(state.enabled)
    }
}
