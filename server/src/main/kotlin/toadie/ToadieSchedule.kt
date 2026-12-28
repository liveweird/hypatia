package ch.nokillswit.toadie

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.plugins.safeForLog
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopping
import io.ktor.util.AttributeKey
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.slf4j.LoggerFactory

val ToadieScheduleKey = AttributeKey<ToadieSchedule>("ToadieSchedule")

/** Test seam for where Toadie is read and tested from; production never sets it and calls the address of the connection. */
val ToadieSourceKey = AttributeKey<ToadieSource>("ToadieSource")

/** The clock looks whether a reading is due at least this often; whether one is, [ToadieRefresh.refresh] knows. */
private const val MAX_TICK_SECONDS = 30

/**
 * The least time between two readings that a person asks of one instance. A reading paces its own requests (600 ms apart, 100 a
 * minute); what starts one anew does not wait for the last request of the one before, and Toadie takes 120 a minute from a key.
 */
internal val TOADIE_ASKING_PAUSE = 10.seconds

/** Longer than the release of a claim may take (`ToadieRefresh`), so that a stopping instance gives its claim back. */
private val SHUTDOWN_JOIN_TIMEOUT = 6.seconds

private const val MILLIS_PER_SECOND = 1_000L

private val logger = LoggerFactory.getLogger(ToadieSchedule::class.java)

/** What reads one revision of the connection; kept only while the row still says the same. */
private class Built(val on: ToadieNow.On, val refresh: ToadieRefresh) {
    fun serves(now: ToadieNow.On): Boolean = on.revision == now.revision && on.refreshSeconds == now.refreshSeconds &&
        on.connection.baseUrl == now.connection.baseUrl && on.connection.apiKey == now.connection.apiKey
}

/** A person accepts the [hold] they saw, of the connection that was at [connectionRevision] then. */
class ToadieAcceptance(val hold: ToadieProblem, val connectionRevision: Long)

/**
 * When Toadie is read on this instance: by the clock, which runs always, when an administrator asks, and at once after a save of
 * the connection here. Each of them reads the connection's row first, so a save takes effect on every instance. All run in [scope],
 * which is the application's, and tell the audit trail how the state of the reading changed.
 */
class ToadieSchedule(
    private val database: R2dbcDatabase,
    private val connections: ToadieConnectionService,
    private val source: (ToadieConnection) -> ToadieSource,
    private val scope: CoroutineScope,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val store = ToadieStore(database)
    private val asking = Mutex()

    /** The rounds that run here and the revision each reads, so that a change of the connection made here can stop them. */
    private val rounds = ConcurrentHashMap<Job, Long>()
    private val woken = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var built: Built? = null

    @Volatile
    private var pause: Duration = toadieTick(null)

    @Volatile
    private var asked: Job? = null
    private var askedAt: Long? = null

    /** The revision of an unusable connection that was said in the log, so that the clock does not say it at every round. */
    @Volatile
    private var toldUnusable: Long? = null

    /** Where Toadie is not read, every member is empty. */
    suspend fun state(): ToadieReadingState {
        if (!connections.isEnabled()) return ToadieReadingState()
        val status = store.status(now())
        return ToadieReadingState(
            enabled = true,
            running = status.running || asked?.isActive == true,
            lastSuccessAt = status.lastSuccessAt,
            lastAttemptAt = status.lastAttemptAt,
            problem = status.problem,
            heldBack = status.heldBack,
            entityCount = status.entityCount,
            connectionRevision = status.connectionRevision,
        )
    }

    /** What reads the connection as its row has it now, or null where nothing is to be read. */
    suspend fun refresher(): ToadieRefresh? = reader()?.refresh

    private suspend fun reader(): Built? {
        val current = connections.current()
        pause = toadieTick((current as? ToadieNow.On)?.refreshSeconds)
        if (current !is ToadieNow.On) {
            // Nothing of a connection that is not read stays in memory.
            built = null
            if (current is ToadieNow.Unusable) tellUnusable(current.revision)
            return null
        }
        built?.takeIf { it.serves(current) }?.let { return it }
        val connection = current.connection
        if (connection.baseUrl.startsWith("http://")) {
            // Only development mode gets this far with such an address.
            logger.warn("The Toadie address is a plain http address: the key is sent unencrypted (permitted in development only)")
        }
        val refresh = ToadieRefresh(
            database, source(connection), connection.baseUrl, current.refreshSeconds, current.revision, now,
        )
        return Built(current, refresh).also { built = it }
    }

    private fun tellUnusable(revision: Long) {
        if (toldUnusable == revision) return
        toldUnusable = revision
        logger.warn("Toadie is not read: the stored key cannot be read or the address may not be called. Enter the connection again")
    }

    /** Starts the clock. */
    fun start() {
        scope.toadieClock({ pause }, woken, first = { refresher() }) { tick() }
    }

    /** One round of the clock: reads when a reading is due and nobody else holds it. */
    suspend fun tick() = round(byUserId = null, accept = null)

    /**
     * After a save here that changed how Toadie is read, as [revision] of the connection: the rounds that run for an older one stop
     * (what they read could not be published any more), and, where it is on, one starts at once, which the pause between asked
     * readings does not count. Only older ones: they can claim nothing since the save, so stopping one leaves no claim behind.
     */
    suspend fun connectionChanged(revision: Long) = asking.withLock {
        val stopped = rounds.filterValues { it < revision }.keys.toList()
        stopped.forEach { it.cancel() }
        val on = refresher() != null
        woken.trySend(Unit)
        if (on) {
            asked = scope.launch {
                stopped.forEach { it.join() }
                tick()
            }
        }
    }

    /**
     * A person's "read now": starts a reading and returns without waiting for it. While a reading runs nothing more is started.
     * One asked for within [TOADIE_ASKING_PAUSE] of the last is a `429`; while a hold stands, one that does not accept it asks
     * Toadie nothing and is not counted. [accept] is the hold the person saw and accepts: a `409` when the connection was saved
     * since, when that is not what is held, or while a reading runs, since nothing would then be accepted. A `409` also where
     * nothing is read.
     */
    suspend fun readNow(byUserId: UInt, accept: ToadieAcceptance? = null): ToadieReadingState = asking.withLock {
        when (connections.current()) {
            ToadieNow.Off -> throw ToadieNotEnabled()
            is ToadieNow.Unusable -> throw ToadieConnectionUnusable()
            is ToadieNow.On -> Unit
        }
        val state = state()
        if (accept != null) refuseUnlessHeld(accept, state)
        if (!state.running) {
            if (accept != null || state.heldBack == null) countAsking()
            asked = scope.launch { round(byUserId, accept) }
        }
        state.copy(running = true)
    }

    private fun refuseUnlessHeld(accept: ToadieAcceptance, state: ToadieReadingState) {
        val refusal = when {
            state.connectionRevision != accept.connectionRevision ->
                "The Toadie connection was saved since that hold was seen; look at it again"
            state.heldBack != accept.hold -> "No reading is held back for ${accept.hold.name}"
            state.running -> "A reading is running; accept again once it is over"
            else -> return
        }
        throw ConflictException(refusal)
    }

    /** Under [asking]. */
    private fun countAsking() {
        val at = now()
        val wait = askedAt?.let { it + TOADIE_ASKING_PAUSE.inWholeMilliseconds - at } ?: 0
        if (wait > 0) {
            val seconds = ((wait + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
            throw TooManyRequestsException("Toadie was read a moment ago; try again in $seconds s", retryAfterSeconds = seconds)
        }
        askedAt = at
    }

    /** One attempt as a job of its own, which [connectionChanged] can cancel; a failure of it is logged and ends here. */
    private suspend fun round(byUserId: UInt?, accept: ToadieAcceptance?) = supervisorScope {
        val job = launch(start = CoroutineStart.LAZY) { toadieRound { attempt(byUserId, accept) } }
        job.invokeOnCompletion { rounds -= job }
        job.join()
    }

    /**
     * One round. An acceptance is for the connection the person saw, so a reader of another revision does nothing with it. A
     * round that a save or the stop of the application cancels still says what was not accepted, and one whose outcome is
     * known by then has said that already.
     */
    private suspend fun attempt(byUserId: UInt?, accept: ToadieAcceptance?) {
        var told = false
        try {
            val reader = reader()
            if (reader == null || (accept != null && reader.on.revision != accept.connectionRevision)) {
                notAccepted(byUserId, accept)
                return
            }
            rounds[currentCoroutineContext().job] = reader.on.revision
            val refresh = reader.refresh
            val before = refresh.status()
            refresh.refresh(asked = byUserId != null, accept = accept?.hold) { attempt ->
                told = true
                // Another instance claimed the reading, or saved the connection, between the look at the state and ours: what
                // was accepted was not.
                if (attempt == ToadieAttempt.NotClaimed || attempt == ToadieAttempt.Overtaken) notAccepted(byUserId, accept)
                auditOutcome(before, attempt, byUserId)
            }
        } catch (cancelled: CancellationException) {
            if (!told) notAccepted(byUserId, accept)
            throw cancelled
        }
    }

    private fun notAccepted(byUserId: UInt?, accept: ToadieAcceptance?) {
        if (accept != null) audit("toadie.refresh_not_accepted", "byUserId" to byUserId?.toLong(), "hold" to accept.hold.name)
    }

    /** Only what changed: a Toadie that stays away, and a hold that stands, are told once, not at every reading. */
    private fun auditOutcome(before: ToadieStatus, attempt: ToadieAttempt, byUserId: UInt?) {
        when (attempt) {
            is ToadieAttempt.Published -> {
                if (attempt.idsForgotten) audit("toadie.refresh_forgot_ids", "byUserId" to byUserId?.toLong())
                recovered(before.problem)
            }
            ToadieAttempt.Unchanged -> recovered(before.problem)
            is ToadieAttempt.Failed -> failed(before, attempt.problem)
            ToadieAttempt.NotClaimed, ToadieAttempt.Overtaken -> Unit
        }
    }

    private fun recovered(before: ToadieProblem?) {
        if (before != null) audit("toadie.refresh_recovered", "problem" to before.name)
    }

    private fun failed(before: ToadieStatus, problem: ToadieProblem) {
        val hold = problem == ToadieProblem.REVISION_WENT_BACK || problem == ToadieProblem.SOURCE_IS_ANOTHER
        when {
            hold && problem != before.heldBack -> audit("toadie.refresh_held_back", "problem" to problem.name)
            !hold && problem != before.problem -> audit("toadie.refresh_failed", "problem" to problem.name)
        }
    }
}

/** How long the clock waits before it looks again: the interval, at least every 30 s, and 30 s where nothing is read. */
internal fun toadieTick(refreshSeconds: Int?): Duration = minOf(refreshSeconds ?: MAX_TICK_SECONDS, MAX_TICK_SECONDS).seconds

/**
 * Runs [first], then [round] after every [pause], whatever became of the one before. Something sent to [woken] only makes it ask
 * [pause] again.
 */
internal fun CoroutineScope.toadieClock(
    pause: () -> Duration,
    woken: ReceiveChannel<Unit> = Channel(),
    first: suspend () -> Unit = {},
    round: suspend () -> Unit,
): Job = launch {
    toadieRound(first)
    while (isActive) {
        if (withTimeoutOrNull(pause()) { woken.receive() } == null) toadieRound(round)
    }
}

/**
 * A round that fails, because our own database is away for a moment, must not be the last one. The log gets the class of the
 * failure, for a database one its SQLSTATE, and no message: it could hold text of Toadie or its address.
 */
internal suspend fun toadieRound(round: suspend () -> Unit) = catchingFailures({ round() }) { failure ->
    val safe = failure.safeForLog()
    if (safe !== failure) {
        logger.error("Toadie could not be read", safe)
    } else {
        logger.error("Toadie could not be read ({})", failure.javaClass.name)
    }
}

/**
 * Builds the clock of the readings and the test of a connection, on every instance: whether anything is read the row of the
 * connection says, at every round. The clock starts at [ApplicationStarted], so that a test's `application {}` override of
 * [ToadieSourceKey] is seen, and stops at [ApplicationStopping], before the connection pool is disposed, so that a reading that
 * runs gives its claim back.
 */
fun Application.configureToadieSchedule() {
    val connections = attributes[ToadieConnectionServiceKey]
    val application = this
    val source = { connection: ToadieConnection ->
        application.attributes.getOrNull(ToadieSourceKey) ?: toadieSource(connection, application.developmentMode)
    }
    val job = SupervisorJob()
    val schedule = ToadieSchedule(attributes[DatabaseKey], connections, source, CoroutineScope(job + Dispatchers.Default))
    attributes.put(ToadieScheduleKey, schedule)
    attributes.put(ToadieConnectionCheckKey, ToadieConnectionCheck(connections, source))
    monitor.subscribe(ApplicationStarted) { app ->
        app.monitor.subscribe(ApplicationStopping) {
            job.cancel()
            runBlocking { withTimeoutOrNull(SHUTDOWN_JOIN_TIMEOUT) { job.join() } }
        }
        schedule.start()
    }
}
