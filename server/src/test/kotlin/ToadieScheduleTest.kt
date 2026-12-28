package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieReading
import ch.nokillswit.toadie.ToadieReadingState
import ch.nokillswit.toadie.ToadieRefresh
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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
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
            "claimed_until = NULL, next_reading_at = 0",
    )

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

    private fun schedule(address: String = SCHEDULE_ADDRESS, refreshSeconds: Int = SCHEDULE_SECONDS) = ToadieSchedule(
        ToadieRefresh(ScheduledCopyDatabase.database, toadie, address, refreshSeconds) { clock },
        scope,
        refreshSeconds,
    ) { clock }

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    @AfterTest
    fun stop() {
        scope.cancel()
    }

    private suspend fun ToadieSchedule.settled(): ToadieReadingState = withTimeout(20.seconds) {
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
    fun `the clock ticks as often as the interval and at least every 30 seconds, and not at all for an interval of 0`() {
        assertNull(toadieTick(0))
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
            val clockJob = scope.toadieClock(5.milliseconds) {
                val round = rounds.incrementAndGet()
                if (round == 3) third.complete(Unit)
                check(round != 1) { "https://toadie.internal.example said something" }
            }
            withTimeout(20.seconds) { third.await() }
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

                schedule.readNow(42u, ToadieProblem.REVISION_WENT_BACK)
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
            val queue = ConcurrentLinkedQueue<Runnable>()
            val held = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) {
                    queue.add(block)
                }
            }
            val job = SupervisorJob()
            val asked = ToadieSchedule(
                ToadieRefresh(ScheduledCopyDatabase.database, toadie, SCHEDULE_ADDRESS, SCHEDULE_SECONDS) { clock },
                CoroutineScope(job + held),
                SCHEDULE_SECONDS,
            ) { clock }
            ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")
            asked.readNow(42u, ToadieProblem.REVISION_WENT_BACK)
            // Another instance takes the reading before this one's attempt has begun.
            ScheduledCopyDatabase.sql("UPDATE toadie_status SET claimed_until = ${clock + LONG_AFTER}")
            withTimeout(20.seconds) {
                while (job.children.any { it.isActive }) {
                    queue.poll()?.run() ?: delay(20.milliseconds)
                }
            }
            job.cancel()

            val told = capture.events.filter { it.message.startsWith("toadie.") }
                .map { event -> event.message to event.keyValuePairs.orEmpty().associate { it.key to it.value } }
            assertEquals(
                listOf("toadie.refresh_not_accepted" to mapOf<String, Any?>("byUserId" to 42L, "hold" to "REVISION_WENT_BACK")),
                told,
            )
        }
    }

    @Test
    fun `a reading asked for again starts nothing while one runs, and is refused for a moment after it`() = runBlocking<Unit> {
        val schedule = schedule(refreshSeconds = 0)
        val gate = CompletableDeferred<Unit>()
        toadie.gate = gate

        assertTrue(schedule.readNow(1u).running)
        assertTrue(schedule.readNow(1u).running)
        assertFailsWith<ConflictException> { schedule.readNow(1u, ToadieProblem.REVISION_WENT_BACK) }
        gate.complete(Unit)
        val state = schedule.settled()
        assertEquals(1, toadie.reads.get())
        assertFalse(state.scheduled)

        clock += 3_500
        val refused = assertFailsWith<TooManyRequestsException> { schedule.readNow(1u) }
        assertEquals(7, refused.retryAfterSeconds)

        clock += 6_500
        schedule.readNow(1u)
        schedule.settled()
        assertEquals(1, toadie.reads.get(), "asked, and Toadie has nothing new")
        assertEquals(1, toadie.probes.get())
    }
}
