package ch.nokillswit.infra.mail

import ch.nokillswit.infra.catchingFailures
import io.ktor.util.AttributeKey
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

/** How long an answer of the hint counts. */
private const val KEPT_NANOS = 5_000_000_000L

private val logger = LoggerFactory.getLogger(MailEnabledHint::class.java)

internal val MailEnabledHintKey = AttributeKey<MailEnabledHint>("MailEnabledHint")

/** The test seam of the hint's clock, in nanoseconds; production never sets it. */
internal val MailHintClockKey = AttributeKey<() -> Long>("MailHintClock")

/**
 * Whether this deployment sends mail, for the public and unthrottled `GET /login/options` alone: a hint, kept at most 5 s in this
 * instance, so that however many ask, the database is read once in that time (those who ask while it is read wait for that one
 * read). Nothing is decided by it: whoever sends or refuses a message asks the [MailGate].
 */
internal class MailEnabledHint(private val nanos: () -> Long) {
    private class Kept(val enabled: Boolean, val readAt: Long, val savesBefore: Int)

    private val saves = AtomicInteger()
    private val reading = Mutex()

    @Volatile
    private var kept: Kept? = null

    /** After a save in this instance: the next question reads anew, also where a read that began before it is still running. */
    fun forget() {
        saves.incrementAndGet()
    }

    /** A gate that cannot answer gives the last answer, or `false` where there is none: the sign-in page never fails over this. */
    suspend fun enabled(gate: MailGate): Boolean = (fresh() ?: reading.withLock { fresh() ?: read(gate) }).enabled

    private fun fresh(): Kept? = kept?.takeIf { it.savesBefore == saves.get() && nanos() - it.readAt < KEPT_NANOS }

    private suspend fun read(gate: MailGate): Kept {
        val savesBefore = saves.get()
        val enabled = catchingFailures({ gate.now() != null }) { failure ->
            logger.warn("The mail settings could not be read for the sign-in page ({})", failure.javaClass.simpleName)
            kept?.enabled ?: false
        }
        return Kept(enabled, nanos(), savesBefore).also { kept = it }
    }
}
