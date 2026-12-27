package ch.nokillswit.catalog

import ch.nokillswit.authz.TooManyRequestsException
import io.ktor.util.AttributeKey
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.delay

/** Pictures of the lineage read at once: four at the cap stay under what eight measured (`persistence.md`). */
private const val MAX_LINEAGE_READS = 4

/** Of those, the most one account holds: never all of them. */
private const val MAX_LINEAGE_READS_PER_ACCOUNT = 2

/** How long a request waits for a slot before it answers that the server is busy. */
private val LINEAGE_PATIENCE = 5.seconds
private val LINEAGE_POLL = 50.milliseconds

internal val LineageSlotsKey = AttributeKey<LineageSlots>("LineageSlots")

/**
 * Who may read a picture of the lineage right now: [total] at once, and no more than [perAccount] of them for one account. An
 * ordinary read is over in a moment, so a request that finds no slot waits for [patience] instead of being turned away at once
 * (unlike `QuerySlots`). It polls, so that one that is cancelled holds nothing.
 */
internal class LineageSlots(
    private val total: Int = MAX_LINEAGE_READS,
    private val perAccount: Int = MAX_LINEAGE_READS_PER_ACCOUNT,
    private val patience: Duration = LINEAGE_PATIENCE,
) {
    private var running = 0
    private val taken = HashMap<UInt, Int>()

    /** Waits for a slot and then runs [block], so a request that waits has read nothing and holds no connection. */
    suspend fun <T> withSlot(userId: UInt, block: suspend () -> T): T {
        val until = TimeSource.Monotonic.markNow() + patience
        while (!take(userId)) {
            if (until.hasPassedNow()) throw refusal(userId)
            delay(LINEAGE_POLL)
        }
        try {
            return block()
        } finally {
            giveBack(userId)
        }
    }

    /** Takes a place in the total and one in the account's count, or neither. */
    @Synchronized
    private fun take(userId: UInt): Boolean {
        if (running >= total || (taken[userId] ?: 0) >= perAccount) return false
        running++
        taken.merge(userId, 1, Int::plus)
        return true
    }

    @Synchronized
    private fun giveBack(userId: UInt) {
        running--
        taken.computeIfPresent(userId) { _, count -> (count - 1).takeIf { it > 0 } }
    }

    @Synchronized
    private fun refusal(userId: UInt) = TooManyRequestsException(
        if ((taken[userId] ?: 0) >= perAccount) {
            "Your other pictures of the lineage are still being read: try again when they are done"
        } else {
            "Too many pictures of the lineage are being read: try again in a moment"
        },
    )
}
