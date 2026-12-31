package ch.nokillswit.auth.sso

import ch.nokillswit.infra.concurrency.KeptHint
import io.ktor.util.AttributeKey
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger(SsoOptionHint::class.java)

internal val SsoHintKey = AttributeKey<SsoOptionHint>("SsoOptionHint")

/** The test seam of the hint's clock, in nanoseconds; production never sets it. */
internal val SsoHintClockKey = AttributeKey<() -> Long>("SsoHintClock")

/**
 * The single sign-on button of the sign-in page, for `GET /login/options` alone: a [KeptHint], cleared by a save and by a passed test
 * on this instance. Nothing is decided by it: start, callback, exchange and logout ask the [SsoGate].
 */
internal class SsoOptionHint(nanos: () -> Long) {
    private val hint = KeptHint<SsoOption?>(nanos, unknown = null) { failure ->
        logger.warn("The single sign-on settings could not be read for the sign-in page ({})", failure.javaClass.simpleName)
    }

    fun forget() = hint.forget()

    /** A gate that cannot answer gives the last answer, or no button where there is none. */
    suspend fun option(gate: SsoGate): SsoOption? = hint.get { gate.now()?.let { SsoOption(it.label) } }
}
