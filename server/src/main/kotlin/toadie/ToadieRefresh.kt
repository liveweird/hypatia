package ch.nokillswit.toadie

import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.crypto.sha256Hex
import ch.nokillswit.plugins.safeForLog
import java.net.URI
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.slf4j.LoggerFactory

/** How long a claim holds: longer than a reading may take (5 minutes, `ToadieReadLimits`) and the publish after it. */
internal val TOADIE_CLAIM_LEASE = 10.minutes

/**
 * The least wait after a failure that came once a reading had started: a whole one costs hundreds of requests. Not after
 * [ToadieProblem.SOURCE_CHANGED]: a Toadie that people are working in is no fault, and waiting longer would not find it quieter.
 */
private val WAIT_AFTER_READING = 15.minutes

/** What an instance that does not read by the clock (`TOADIE_REFRESH_SECONDS=0`) waits between attempts it was asked for. */
private const val DEFAULT_INTERVAL_SECONDS = 300

private val RELEASE_PATIENCE = 5.seconds

private const val HTTP_PORT = 80
private const val HTTPS_PORT = 443

/** The state of the copy, as the one row of `toadie_status` says it. */
data class ToadieStatus(
    /**
     * As of when the copy was last known to be current: when the attempt began that published it or found Toadie's revision
     * unchanged. Null before the first time.
     */
    val lastSuccessAt: Long?,
    val lastAttemptAt: Long?,
    /** Why the last attempt failed or was held back; null when it did not. */
    val problem: ToadieProblem?,
    /**
     * What waits for a person: [ToadieProblem.REVISION_WENT_BACK] or [ToadieProblem.SOURCE_IS_ANOTHER], whatever the last attempt
     * said. It is what [ToadieRefresh.refresh] accepts.
     */
    val heldBack: ToadieProblem?,
    /** The entities of the copy that are still in Toadie. */
    val entityCount: Int,
    /** Toadie's revision of the stored copy. */
    val revision: Long?,
    /** Whether somebody holds a reading at this moment. */
    val running: Boolean,
    /** No reading by the clock before this. */
    val nextReadingAt: Long,
)

/** What one attempt did. */
sealed interface ToadieAttempt {
    /** Nothing: it is not time yet, or somebody else is reading. */
    data object NotClaimed : ToadieAttempt

    /** Toadie's revision is the copy's: only the time of the last success moved. */
    data object Unchanged : ToadieAttempt

    /** The copy is what [reading] brought. [idsForgotten]: a hold was accepted, and the references' entities were looked for again. */
    data class Published(val reading: ToadieReading, val idsForgotten: Boolean) : ToadieAttempt

    /** The copy is as it was; [problem] is recorded (a reading that was held back included). */
    data class Failed(val problem: ToadieProblem) : ToadieAttempt

    /** The claim ran out and a later one took over: this attempt changed nothing. */
    data object Overtaken : ToadieAttempt
}

/**
 * Keeps the copy of Toadie (`.claude/docs/persistence.md` "Toadie copy"): one [refresh] claims the reading for this instance, asks
 * Toadie whether anything changed, reads it into the staging tables when it did, publishes, and records what happened. Whatever goes
 * wrong, the copy of the last good reading stays. When to attempt is the caller's clock; several instances may call at once.
 */
class ToadieRefresh(
    database: R2dbcDatabase,
    private val source: ToadieSource,
    /** `TOADIE_BASE_URL` of [source]; only its digest is stored. */
    baseUrl: String,
    refreshSeconds: Int,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(ToadieRefresh::class.java)
    private val store = ToadieStore(database)
    private val publisher = ToadiePublisher(database)
    private val address = toadieSourceDigest(baseUrl)
    private val intervalMillis = (refreshSeconds.takeIf { it > 0 } ?: DEFAULT_INTERVAL_SECONDS).seconds.inWholeMilliseconds

    suspend fun status(): ToadieStatus = store.status(now())

    /**
     * One attempt. [asked] is a person's: it does not wait for the next reading's time, and nothing else. [accept] is the hold that
     * the person saw in [ToadieStatus.heldBack]: exactly that recorded hold is overridden, so a hold met for the first time, or
     * another one, is recorded and held back all the same. Neither takes over a reading that is running. An attempt that accepts
     * nothing while a recorded hold stands takes no claim, so that it neither counts as running nor stands in the way of an
     * acceptance. Fails only when the claim, or the look at a standing hold, does; every later failure is the answer and is
     * recorded.
     */
    suspend fun refresh(asked: Boolean = false, accept: ToadieProblem? = null): ToadieAttempt {
        val at = now()
        if (accept == null) {
            store.heldStill(at, at + intervalMillis, asked, address)?.let { return ToadieAttempt.Failed(it) }
        }
        val claim = store.claim(at, at + TOADIE_CLAIM_LEASE.inWholeMilliseconds, asked, address) ?: return ToadieAttempt.NotClaimed
        val attempt = try {
            catchingFailures({ attempt(claim, accept?.takeIf { it == claim.stored.heldBack }) }) { failure ->
                record(claim, problemOf(failure))
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { release(claim) }
            throw cancelled
        }
        if (attempt is ToadieAttempt.Unchanged || attempt is ToadieAttempt.Published) resolveReferences()
        return attempt
    }

    private suspend fun attempt(claim: ToadieClaim, accepted: ToadieProblem?): ToadieAttempt =
        withoutReading(claim, accepted)
            ?: catchingFailures({ readAndPublish(claim, accepted) }) { failure ->
                val problem = problemOf(failure)
                record(claim, problem, if (problem == ToadieProblem.SOURCE_CHANGED) Duration.ZERO else WAIT_AFTER_READING)
            }

    /** How an attempt ends that needs no reading, or null when one does. A hold that nobody accepted asks Toadie nothing. */
    private suspend fun withoutReading(claim: ToadieClaim, accepted: ToadieProblem?): ToadieAttempt? {
        val stored = claim.stored
        val hold = when {
            stored.isOfAnotherSource(address) -> ToadieProblem.SOURCE_IS_ANOTHER
            stored.heldBack == ToadieProblem.REVISION_WENT_BACK -> ToadieProblem.REVISION_WENT_BACK
            else -> null
        }
        if (hold != null) return if (accepted == hold) null else record(claim, hold)
        val known = stored.revision?.takeIf { stored.source == address } ?: return null
        val current = source.revision()
        if (current > known) return null
        if (current < known) return record(claim, ToadieProblem.REVISION_WENT_BACK)
        return if (store.unchanged(claim, now() + intervalMillis)) ToadieAttempt.Unchanged else overtaken(claim)
    }

    private suspend fun readAndPublish(claim: ToadieClaim, accepted: ToadieProblem?): ToadieAttempt {
        val reading = source.read(ToadieStaging(store, claim.number))
        if (reading.skippedValues > 0) logger.info("Reading Toadie left out {} entities, teams or relation values", reading.skippedValues)
        return when (val published = publisher.publish(claim, reading, address, accepted, now() + intervalMillis)) {
            is ToadiePublished.Done -> ToadieAttempt.Published(reading, published.idsForgotten)
            is ToadiePublished.HeldBack -> record(claim, published.problem)
            ToadiePublished.Overtaken -> overtaken(claim)
        }
    }

    private fun problemOf(failure: Exception): ToadieProblem {
        if (failure is ToadieReadException) return failure.problem
        logInternal("Keeping the copy of Toadie failed", failure)
        return ToadieProblem.INTERNAL_FAILURE
    }

    /**
     * Records why nothing was published, the next attempt [atLeast] that long from now. A hold is logged when it starts. When not
     * even the record can be written, the claim runs out by itself.
     */
    private suspend fun record(claim: ToadieClaim, problem: ToadieProblem, atLeast: Duration = Duration.ZERO): ToadieAttempt =
        catchingFailures({
            val next = now() + maxOf(intervalMillis, atLeast.inWholeMilliseconds)
            if (!store.failed(claim, problem, next)) return@catchingFailures ToadieAttempt.Overtaken
            if (problem != claim.stored.heldBack) logger.warn("Reading Toadie failed or was held back: {}", problem)
            ToadieAttempt.Failed(problem)
        }) { failure ->
            logInternal("The failure of a reading of Toadie could not be recorded", failure)
            ToadieAttempt.Failed(problem)
        }

    private suspend fun overtaken(claim: ToadieClaim): ToadieAttempt {
        catchingFailures({ store.forget(claim.number) }) {
            logInternal("The rows of an overtaken reading of Toadie stay for the next one", it)
        }
        return ToadieAttempt.Overtaken
    }

    private suspend fun release(claim: ToadieClaim) {
        catchingFailures({ withTimeoutOrNull(RELEASE_PATIENCE) { store.release(claim) } }) {
            logInternal("The claim on reading Toadie could not be released; it runs out by itself", it)
        }
    }

    /** A transaction of its own after the reading: what it misses or fails at, the next attempt finds. */
    private suspend fun resolveReferences() {
        catchingFailures({ store.resolveReferences() }) { logInternal("References to Toadie could not be matched to its entities", it) }
    }

    /** A database failure as its SQLSTATE and classes, anything else as its class: a message could hold text of Toadie or its address. */
    private fun logInternal(what: String, failure: Exception) {
        val safe = failure.safeForLog()
        if (safe !== failure) logger.error(what, safe) else logger.error("{} ({})", what, failure.javaClass.name)
    }
}

/**
 * What `toadie_status.source_address_sha256` holds. How the address is normalised must not change between versions, or every stored
 * copy reads as another source: the scheme and host in lower case, no default port, no trailing slash.
 */
internal fun toadieSourceDigest(baseUrl: String): String {
    val uri = URI(baseUrl)
    val scheme = uri.scheme.lowercase()
    val usual = if (scheme == "https") HTTPS_PORT else HTTP_PORT
    val port = uri.port.takeIf { it != -1 && it != usual }
    val suffix = port?.let { ":$it" }.orEmpty() + uri.rawPath.orEmpty().trimEnd('/')
    return sha256Hex("$scheme://${uri.host.lowercase()}$suffix")
}
