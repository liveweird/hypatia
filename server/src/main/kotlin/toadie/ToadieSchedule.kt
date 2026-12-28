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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

/** Both published only where reading Toadie is enabled. */
val ToadieRefreshKey = AttributeKey<ToadieRefresh>("ToadieRefresh")
val ToadieScheduleKey = AttributeKey<ToadieSchedule>("ToadieSchedule")

/** Test seam for where Toadie is read from; production never sets it and reads `TOADIE_BASE_URL`. */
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

/**
 * When Toadie is read on this instance: by the clock (`TOADIE_REFRESH_SECONDS`, 0 = never) and when an administrator asks. Both run
 * in [scope], which is the application's, and tell the audit trail how the state of the reading changed.
 */
class ToadieSchedule(
    private val refresh: ToadieRefresh,
    private val scope: CoroutineScope,
    private val refreshSeconds: Int,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val asking = Mutex()

    @Volatile
    private var asked: Job? = null
    private var askedAt: Long? = null

    suspend fun state(): ToadieReadingState {
        val status = refresh.status()
        return ToadieReadingState(
            enabled = true,
            scheduled = refreshSeconds > 0,
            running = status.running || asked?.isActive == true,
            lastSuccessAt = status.lastSuccessAt,
            lastAttemptAt = status.lastAttemptAt,
            problem = status.problem,
            heldBack = status.heldBack,
            entityCount = status.entityCount,
        )
    }

    /** Starts the clock, when this instance reads by itself. */
    fun start() {
        val every = toadieTick(refreshSeconds) ?: return
        scope.toadieClock(every) { tick() }
    }

    /** One round of the clock: reads when a reading is due and nobody else holds it. */
    suspend fun tick() = attempt(byUserId = null, accept = null)

    /**
     * A person's "read now": starts a reading and returns without waiting for it. While a reading runs nothing more is started.
     * One asked for within [TOADIE_ASKING_PAUSE] of the last is a `429`; while a hold stands, one that does not accept it asks
     * Toadie nothing and is not counted. [accept] is the hold the person saw and accepts: a `409` when that is not what is held,
     * or while a reading runs, since nothing would then be accepted.
     */
    suspend fun readNow(byUserId: UInt, accept: ToadieProblem? = null): ToadieReadingState = asking.withLock {
        val state = state()
        if (accept != null) {
            if (state.heldBack != accept) throw ConflictException("No reading is held back for ${accept.name}")
            if (state.running) throw ConflictException("A reading is running; accept again once it is over")
        }
        if (!state.running) {
            if (accept != null || state.heldBack == null) countAsking()
            asked = scope.launch { toadieRound { attempt(byUserId, accept) } }
        }
        state.copy(running = true)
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

    private suspend fun attempt(byUserId: UInt?, accept: ToadieProblem?) {
        val before = refresh.status()
        val attempt = refresh.refresh(asked = byUserId != null, accept = accept)
        // Another instance claimed the reading between the look at the state and ours: what was accepted was not.
        if (accept != null && (attempt == ToadieAttempt.NotClaimed || attempt == ToadieAttempt.Overtaken)) {
            audit("toadie.refresh_not_accepted", "byUserId" to byUserId?.toLong(), "hold" to accept.name)
        }
        auditOutcome(before, attempt, byUserId)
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

/** How often the clock ticks: null when this instance does not read by itself. */
internal fun toadieTick(refreshSeconds: Int): Duration? =
    refreshSeconds.takeIf { it > 0 }?.let { minOf(it, MAX_TICK_SECONDS).seconds }

/** Runs [round] after every [tick], whatever became of the one before. */
internal fun CoroutineScope.toadieClock(tick: Duration, round: suspend () -> Unit): Job = launch {
    while (isActive) {
        delay(tick)
        toadieRound(round)
    }
}

/**
 * A round that fails, because our own database is away for a moment, must not be the last one. The log gets the class of the
 * failure, for a database one its SQLSTATE, and no message: it could hold text of Toadie or its address.
 */
private suspend fun toadieRound(round: suspend () -> Unit) = catchingFailures({ round() }) { failure ->
    val safe = failure.safeForLog()
    if (safe !== failure) {
        logger.error("Toadie could not be read", safe)
    } else {
        logger.error("Toadie could not be read ({})", failure.javaClass.name)
    }
}

/**
 * Where reading Toadie is enabled, builds what keeps the copy and starts its clock; otherwise nothing of it exists. It waits for
 * [ApplicationStarted], so that a test's `application {}` override of [ToadieSourceKey] is seen, and stops at
 * [ApplicationStopping], before the connection pool is disposed, so that a reading that runs gives its claim back.
 */
fun Application.configureToadieSchedule() {
    val config = attributes[ToadieConfigKey]
    val connection = config.connection ?: return
    monitor.subscribe(ApplicationStarted) { app ->
        val source = app.attributes.getOrNull(ToadieSourceKey) ?: toadieSource(connection, app.developmentMode)
        val refresh = ToadieRefresh(app.attributes[DatabaseKey], source, connection.baseUrl, config.refreshSeconds)
        val job = SupervisorJob()
        val schedule = ToadieSchedule(refresh, CoroutineScope(job + Dispatchers.Default), config.refreshSeconds)
        app.attributes.put(ToadieRefreshKey, refresh)
        app.attributes.put(ToadieScheduleKey, schedule)
        app.monitor.subscribe(ApplicationStopping) {
            job.cancel()
            runBlocking { withTimeoutOrNull(SHUTDOWN_JOIN_TIMEOUT) { job.join() } }
        }
        schedule.start()
    }
}
