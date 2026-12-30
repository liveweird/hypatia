package ch.nokillswit.suggestions

import ch.nokillswit.audit.audit
import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.infra.mail.CountedText
import ch.nokillswit.infra.mail.LocalizedText
import ch.nokillswit.infra.mail.MailGate
import ch.nokillswit.infra.mail.MailNotSentException
import ch.nokillswit.infra.mail.MailNow
import ch.nokillswit.infra.mail.mail
import ch.nokillswit.infra.mail.withoutControls
import ch.nokillswit.plugins.safeForLog
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.log
import io.ktor.util.AttributeKey
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

internal val SuggestionMailKey = AttributeKey<SuggestionMail>("SuggestionMail")

/** A mail that could not leave is tried again after this, not on every tick. */
private val RETRY_AFTER = 1.hours

private val GREETING = LocalizedText(en = "Hi", pl = "Cześć")
private val WAITING = CountedText(
    enOne = "%d suggestion waits for a decision",
    enOther = "%d suggestions wait for a decision",
    plOne = "na decyzję czeka %d propozycja",
    plFew = "na decyzję czekają %d propozycje",
    plMany = "na decyzję czeka %d propozycji",
)
private const val SUBJECT_PREFIX = "Hypatia: "
private val MORE = CountedText(
    enOne = "and %d more database",
    enOther = "and %d more databases",
    plOne = "i jeszcze %d baza",
    plFew = "i jeszcze %d bazy",
    plMany = "i jeszcze %d baz",
)
private val WHY = LocalizedText(
    en = "You get this message because you switched on the mail about suggestions on the Suggestions page of Hypatia. It comes at " +
        "most once a day, and only when something new waits. You can switch it off there.",
    pl = "Piszemy do Ciebie, bo ta wiadomość jest włączona na stronie Propozycje w Hypatii. Przychodzi najwyżej raz na dobę " +
        "i tylko wtedy, gdy czeka coś nowego. Możesz ją tam wyłączyć.",
)

/** The subject says how many wait in all, and nothing else. */
internal fun suggestionMailSubject(total: Long, language: String) = SUBJECT_PREFIX + WAITING.of(language, total)

/**
 * The text of the mail: how many wait in all and in each of the databases with the most (at most [MAIL_DATABASES]; the rest counted),
 * a link to the page when the deployment has an address, and why the person gets it. Numbers, names of databases and the address:
 * never the text of a suggestion, the name of an asset or of a key. A database's name is somebody's own text, so it loses its control
 * characters.
 */
internal fun suggestionMailBody(name: String, waiting: WaitingNow, appUrl: String?, language: String) = buildString {
    appendLine("${GREETING.of(language)} ${name.withoutControls()},")
    appendLine()
    appendLine(WAITING.of(language, waiting.total).replaceFirstChar { it.uppercase() } + ".")
    appendLine()
    waiting.largest.forEach { appendLine("- ${it.name.withoutControls()}: ${it.count}") }
    val more = waiting.databases - waiting.largest.size
    if (more > 0) appendLine(MORE.of(language, more))
    if (appUrl != null) {
        appendLine()
        appendLine("${appUrl.trimEnd('/')}/suggestions")
    }
    appendLine()
    appendLine(WHY.of(language))
}

/**
 * Writes to the people who asked for it that suggestions wait (`PUT /api/v1/users/{id}/suggestion-mail`). To each person at most one mail
 * in 24 hours, and only when something is NEWS: a pending suggestion first made (`created_at`, which a correction keeps) after the last
 * mail, that has waited at least an hour, so that a run that is still bringing them does not trigger a mail. What waits when the choice
 * is turned on counts as new, and the 24 hours are not got around by turning it off and on again (`UserService.setSuggestionMail`).
 *
 * A person is CLAIMED with one statement (`SuggestionMailStore.claimNext`) before anything is sent, so that instances that share the
 * work never write twice; a crash between the claim and the mail loses that mail. A mail that PROVABLY did not leave (the server could not
 * be reached or refused it: `MailNotSentException`) gives the claim back and is tried again after [RETRY_AFTER]; a failure that leaves it
 * open whether the server took the message keeps the claim, because a lost mail is better than a second one.
 */
internal class SuggestionMail(
    private val store: SuggestionMailStore,
    private val mail: MailGate,
    /** Read for each claim and for the time of a retry, so that the day and the time told of count from the person's own mail. */
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Writes to everybody due now and returns how many mails left. One person that fails never stops the others. The gate is asked
     * before EACH claim, so that a correction or a switch-off in the middle of a round counts at once: where mail is off, nobody
     * (more) is claimed.
     */
    suspend fun runDue(): Int {
        var sent = 0
        var after = 0u
        while (true) {
            val now = mail.now() ?: return sent
            val claim = store.claimNext(clock(), after) ?: return sent
            after = claim.userId
            if (tell(claim, now)) sent++
        }
    }

    /** What is to be sent, or null when nothing waits any more. */
    private class Composed(val waiting: WaitingNow, val subject: String, val body: String)

    // Mail-send boundary: one person that cannot be written to must not stop the round, and a provider's text is never logged
    // (security.md): the class of the failure is all that is said.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun tell(claim: MailClaim, now: MailNow): Boolean {
        val composed = try {
            compose(claim, now.publicUrl)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return notSent(claim, e)
        }
        if (composed == null) {
            // Decided meanwhile: nothing to tell, and the claim goes back as it was.
            giveBack(claim, claim.previousNextAt)
            return false
        }
        try {
            now.mailer.sendOnce(claim.email, composed.subject, composed.body)
        } catch (e: CancellationException) {
            throw e
        } catch (e: MailNotSentException) {
            return notSent(claim, e.cause ?: e)
        } catch (e: Exception) {
            return uncertain(claim, e)
        }
        audit(
            "suggestion_mail.sent",
            "userId" to claim.userId.toLong(),
            "suggestions" to composed.waiting.total,
            "databases" to composed.waiting.databases,
        )
        return true
    }

    private suspend fun compose(claim: MailClaim, appUrl: String?): Composed? {
        val waiting = store.waitingNow()
        if (waiting.total == 0L) return null
        return Composed(
            waiting,
            suggestionMailSubject(waiting.total, claim.language),
            suggestionMailBody(claim.name, waiting, appUrl, claim.language),
        )
    }

    /** The server certainly did not take the message (or none was made): the claim goes back and the mail is tried again in an hour. */
    private suspend fun notSent(claim: MailClaim, cause: Throwable): Boolean {
        audit("suggestion_mail.send_failed", "userId" to claim.userId.toLong(), "errorType" to cause.javaClass.simpleName)
        logger.error("The mail about waiting suggestions to user {} was not sent ({})", claim.userId, cause.javaClass.simpleName)
        giveBack(claim, clock() + RETRY_AFTER.inWholeMilliseconds)
        return false
    }

    /**
     * The message may have been taken (a reply that never came, a connection that broke after it was handed over): the claim STAYS,
     * so that the person is not written to again every hour. A mail that is lost is better than one that comes twice.
     */
    private fun uncertain(claim: MailClaim, cause: Throwable): Boolean {
        audit("suggestion_mail.send_uncertain", "userId" to claim.userId.toLong(), "errorType" to cause.javaClass.simpleName)
        logger.error("The mail about waiting suggestions to user {} may have been sent ({})", claim.userId, cause.javaClass.simpleName)
        return false
    }

    @Suppress("TooGenericExceptionCaught") // A claim that cannot be given back stays: that mail is lost, which is the safe side.
    private suspend fun giveBack(claim: MailClaim, nextAt: Long) {
        try {
            store.release(claim, nextAt)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("The claim of user {} could not be given back ({})", claim.userId, e.javaClass.simpleName)
        }
    }
}

/**
 * Starts the clock of the mail about waiting suggestions; `suggestions.mailTickSeconds: 0` leaves it to another instance. Where mail is
 * off, the clock runs and each round does nothing (`SuggestionMail.runDue`).
 */
fun Application.configureSuggestionMail() {
    val tick = environment.config.property("suggestions.mailTickSeconds").getString().toInt()
    require(tick >= 0) { "suggestions.mailTickSeconds must not be negative" }
    val schedule = SuggestionMail(SuggestionMailStore(attributes[DatabaseKey]), { mail().now() })
    attributes.put(SuggestionMailKey, schedule)
    if (tick == 0) return
    val clock = launch {
        while (isActive) {
            delay(tick.seconds)
            tickOf(schedule)
        }
    }
    monitor.subscribe(ApplicationStopping) { clock.cancel() }
}

/** A round that fails, because our own database is away for a moment, must not be the last one. */
@Suppress("TooGenericExceptionCaught")
private suspend fun Application.tickOf(schedule: SuggestionMail) {
    try {
        schedule.runDue()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log.error("The mail about waiting suggestions could not run", e.safeForLog())
    }
}
