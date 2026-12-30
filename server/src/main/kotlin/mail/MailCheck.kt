package ch.nokillswit.mail

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.mail.LocalizedText
import ch.nokillswit.infra.mail.MailProblem
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.infra.mail.SmtpMailer
import ch.nokillswit.infra.mail.mailProblemOf
import ch.nokillswit.users.User
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger(MailCheck::class.java)

/** Each test makes the server connect somewhere and send a mail, so there are only so many a minute. */
internal const val MAIL_TESTS_A_MINUTE = 10

/**
 * How long the send of a test may take, whatever the mail server does. Shorter than the 30 s after which the browser gives a request
 * up, so that the answer still finds the administrator.
 */
private const val TEST_LIMIT_MILLIS = 25_000L

private const val TEST_WINDOW_MILLIS = 60_000L
private const val BUSY_RETRY_SECONDS = 5
private const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_SECOND = 1_000L

private val TEST_SUBJECT = LocalizedText(en = "Hypatia: test mail", pl = "Hypatia: wiadomość testowa")
private val TEST_BODY = LocalizedText(
    en = "This is a test of the mail settings of Hypatia. You are reading it, so a mail sent with these settings arrives. " +
        "There is nothing you need to do.",
    pl = "To jest test ustawień poczty aplikacji Hypatia. Skoro to czytasz, wiadomość wysłana z tymi ustawieniami dochodzi. " +
        "Nie musisz nic robić.",
)

/** What a test found, and what the audit trail is told of where it called: the [host] alone. */
class MailTested(val result: MailSettingsTestResponse, val host: String, val storedServer: Boolean)

private fun smtpMailer(target: MailTestTarget): Mailer = SmtpMailer(
    host = target.server.host,
    port = target.server.port,
    user = target.server.username.orEmpty(),
    password = target.server.password,
    from = target.from,
    encryption = target.server.encryption,
    timeUp = { delay(TEST_LIMIT_MILLIS) },
)

/**
 * "Send a test mail": one mail with the settings as they were typed, which are not saved, to the administrator who asks. In an
 * instance one test runs at a time, and [MAIL_TESTS_A_MINUTE] at most in a minute. A send ends by itself within its limit
 * ([SmtpMailer]), so a mail server cannot hold the turn.
 */
class MailCheck(
    private val settings: MailSettingsService,
    private val mailer: (MailTestTarget) -> Mailer = ::smtpMailer,
    private val now: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val running = Mutex()

    /** When the tests of the last minute began, the oldest first. Under [running]. */
    private val recent = ArrayDeque<Long>()

    /** [recipient] is the account of whoever asks, as the database has it: nothing of the request says where the mail goes. */
    suspend fun test(request: MailSettingsTestRequest, recipient: User): MailTested {
        val target = settings.target(request)
        if (!running.tryLock()) {
            throw TooManyRequestsException("A test of the mail settings is running; try again shortly", BUSY_RETRY_SECONDS)
        }
        return try {
            countTest()
            val problem = send(target, recipient)
            MailTested(MailSettingsTestResponse(ok = problem == null, problem = problem), target.server.host, target.storedServer)
        } finally {
            running.unlock()
        }
    }

    /** Under [running]. */
    private fun countTest() {
        val at = now()
        while (recent.firstOrNull()?.let { it <= at - TEST_WINDOW_MILLIS } == true) recent.removeFirst()
        if (recent.size >= MAIL_TESTS_A_MINUTE) {
            val seconds = ((recent.first() + TEST_WINDOW_MILLIS - at + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
            throw TooManyRequestsException("Mail was tested often a moment ago; try again in $seconds s", seconds)
        }
        recent.addLast(at)
    }

    /** Why the mail did not go, or null where the server took it. */
    private suspend fun send(target: MailTestTarget, recipient: User): MailProblem? = catchingFailures<MailProblem?>({
        mailer(target).sendOnce(recipient.email, TEST_SUBJECT.of(recipient.language), TEST_BODY.of(recipient.language))
        null
    }) { failure -> problemOf(failure) }

    private fun problemOf(failure: Exception): MailProblem {
        val problem = mailProblemOf(failure)
        if (problem == MailProblem.INTERNAL_FAILURE) {
            // The class only: a message could hold what the mail server said, or the settings.
            logger.error("A test of the mail settings failed ({})", (failure.cause ?: failure).javaClass.name)
        }
        return problem
    }
}
