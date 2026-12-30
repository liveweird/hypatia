package ch.nokillswit.integration

import ch.nokillswit.authz.TooManyRequestsException
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Which requests of the integration API run right now: [total] at once, and no more than [perKey] of them for one key. A request that
 * finds no place waits for [patience], because an agent often makes several short calls at once, and is then a `429`.
 *
 * A place that is free goes to the waiting key with the fewest requests running, of several such to the one whose last turn is
 * longest ago, and within a key to the request that came first. So a key that asks all the time takes turns with the others,
 * however many of its requests wait. A key that has nothing here is forgotten, and counts as one whose turn was just before the
 * latest when it comes back: so one that makes call after call never keeps overtaking a key that goes on waiting.
 *
 * A request that waits holds its connection only: its body is not read and nothing of the database is held for it. How many may wait
 * is bounded by what lets a request come here, the allowance of its key.
 */
internal class FairAdmission(private val total: Int, private val perKey: Int, private val patience: Duration) {
    /** What one key has here; kept for as long as something of it runs or waits. */
    private class Share(var lastTurn: Long) {
        var running = 0
        var waiting = 0
    }

    private class Waiter(val clientId: UInt, val share: Share) {
        val admitted = CompletableDeferred<Unit>()
    }

    private val shares = HashMap<UInt, Share>()

    /** In the order they came. */
    private val waiting = LinkedHashSet<Waiter>()
    private var running = 0
    private var turns = 0L
    private val refused = AtomicLong()

    /** Requests turned away since the process started. */
    val refusals: Long get() = refused.get()

    @Synchronized
    fun inUse(): Int = running

    /** How many keys something is kept for. */
    @Synchronized
    internal fun keyCount(): Int = shares.size

    suspend fun <T> withPlace(clientId: UInt, block: suspend () -> T): T {
        val waiter = enter(clientId)
        try {
            withTimeoutOrNull(patience) { waiter.admitted.await() }
            // Asked under the lock and not of the time-out: a place may be given in the moment the patience ends.
            refusalOf(waiter)?.let {
                refused.incrementAndGet()
                throw it
            }
            return block()
        } finally {
            leave(waiter)
        }
    }

    private fun enter(clientId: UInt): Waiter {
        val waiter: Waiter
        val next = synchronized(this) {
            waiter = Waiter(clientId, shares.getOrPut(clientId) { Share(lastTurn = turns - 1) })
            waiter.share.waiting++
            waiting += waiter
            admitWaiting()
        }
        next.wake()
        return waiter
    }

    /** Null for a request that has its place; why it is turned away for one that has none. */
    @Synchronized
    private fun refusalOf(waiter: Waiter): TooManyRequestsException? = when {
        waiter !in waiting -> null
        waiter.share.running >= perKey ->
            TooManyRequestsException("This key's other requests are still running — retry when they finish")
        else -> TooManyRequestsException("Too many integration requests — retry shortly")
    }

    /** Gives back the place of [waiter], or its place in the queue when it never had one. */
    private fun leave(waiter: Waiter) {
        val next = synchronized(this) {
            val share = waiter.share
            if (waiting.remove(waiter)) {
                share.waiting--
            } else {
                share.running--
                running--
            }
            if (share.running == 0 && share.waiting == 0) shares.remove(waiter.clientId)
            admitWaiting()
        }
        next.wake()
    }

    /** Never under the lock: a request may go on in the thread that wakes it. */
    private fun List<Waiter>.wake() = forEach { it.admitted.complete(Unit) }

    /** Hands out every place that may be handed out, and returns whom to [wake]. The caller holds the lock. */
    private fun admitWaiting(): List<Waiter> {
        val admitted = mutableListOf<Waiter>()
        while (running < total) {
            // Of equals `minWithOrNull` takes the first, which came first.
            val next = waiting.filter { it.share.running < perKey }.minWithOrNull(FAIREST) ?: break
            waiting.remove(next)
            next.share.waiting--
            next.share.running++
            next.share.lastTurn = ++turns
            running++
            admitted += next
        }
        return admitted
    }

    private companion object {
        val FAIREST: Comparator<Waiter> = compareBy({ it.share.running }, { it.share.lastTurn })
    }
}
