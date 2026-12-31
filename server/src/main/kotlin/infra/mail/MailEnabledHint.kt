package ch.nokillswit.infra.mail

import ch.nokillswit.infra.concurrency.KeptHint
import io.ktor.util.AttributeKey
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger(MailEnabledHint::class.java)

internal val MailEnabledHintKey = AttributeKey<MailEnabledHint>("MailEnabledHint")

/** The test seam of the hint's clock, in nanoseconds; production never sets it. */
internal val MailHintClockKey = AttributeKey<() -> Long>("MailHintClock")

/**
 * Whether this deployment sends mail, for `GET /login/options` alone: a [KeptHint]. Nothing is decided by it: whoever sends or
 * refuses a message asks the [MailGate].
 */
internal class MailEnabledHint(nanos: () -> Long) {
    private val hint = KeptHint(nanos, unknown = false) { failure ->
        logger.warn("The mail settings could not be read for the sign-in page ({})", failure.javaClass.simpleName)
    }

    /** After a save in this instance. */
    fun forget() = hint.forget()

    /** A gate that cannot answer gives the last answer, or `false` where there is none. */
    suspend fun enabled(gate: MailGate): Boolean = hint.get { gate.now() != null }
}
