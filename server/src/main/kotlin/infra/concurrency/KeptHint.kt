package ch.nokillswit.infra.concurrency

import ch.nokillswit.infra.catchingFailures
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** How long a kept answer counts. */
private const val KEPT_NANOS = 5_000_000_000L

/**
 * One answer of the public and unthrottled `GET /api/v1/login/options`, kept at most 5 s in this instance: however many ask, what it
 * is made of is read once in that time (those who ask while it is read wait for that one read). A hint: nothing is decided by it.
 */
internal class KeptHint<T>(
    private val nanos: () -> Long,
    /** The answer while no read has succeeded. */
    private val unknown: T,
    private val onFailure: (Exception) -> Unit,
) {
    private class Kept<T>(val value: T, val readAt: Long, val savesBefore: Int)

    private val saves = AtomicInteger()
    private val reading = Mutex()

    @Volatile
    private var kept: Kept<T>? = null

    /** After a change made in this instance: the next question reads anew, also where a read that began before it is still running. */
    fun forget() {
        saves.incrementAndGet()
    }

    /** A read that fails gives the last answer, or [unknown] where there is none: the sign-in page never fails over this. */
    suspend fun get(read: suspend () -> T): T = (fresh() ?: reading.withLock { fresh() ?: load(read) }).value

    private fun fresh(): Kept<T>? = kept?.takeIf { it.savesBefore == saves.get() && nanos() - it.readAt < KEPT_NANOS }

    private suspend fun load(read: suspend () -> T): Kept<T> {
        val savesBefore = saves.get()
        val value = catchingFailures({ read() }) { failure ->
            onFailure(failure)
            val last = kept
            if (last == null) unknown else last.value
        }
        return Kept(value, nanos(), savesBefore).also { kept = it }
    }
}
