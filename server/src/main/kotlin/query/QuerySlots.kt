package ch.nokillswit.query

import ch.nokillswit.authz.TooManyRequestsException
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Semaphore

/** Who may query right now: [total] at once, and no more than [perAccount] of them for one person or one agent. Nobody waits. */
internal class QuerySlots(total: Int, private val perAccount: Int) {
    private val free = Semaphore(total)
    private val taken = ConcurrentHashMap<UInt, Int>()

    suspend fun <T> withSlot(userId: UInt, block: suspend () -> T): T {
        val own = checkNotNull(taken.merge(userId, 1, Int::plus))
        try {
            if (own > perAccount) throw TooManyRequestsException("Your other queries are still running: try again when they finish")
            if (!free.tryAcquire()) throw TooManyRequestsException("Too many queries are running: try again in a moment")
            try {
                return block()
            } finally {
                free.release()
            }
        } finally {
            taken.computeIfPresent(userId) { _, count -> (count - 1).takeIf { it > 0 } }
        }
    }
}
