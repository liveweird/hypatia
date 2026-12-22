package ch.nokillswit.infra.mail

import jakarta.mail.Authenticator
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.PasswordAuthentication
import jakarta.mail.SendFailedException
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.util.Properties
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/** Outbound email. One transactional message at a time — this app sends no bulk mail. */
interface Mailer {
    suspend fun send(to: String, subject: String, body: String)

    /**
     * [send] for a sender that must never send twice, and so must be told what a failure proves: it throws [MailNotSentException] only
     * when the server certainly did not take the message, and any other exception means it MAY have (a reply that never came, a
     * connection that broke after the message was handed over). A mailer that cannot tell, like this default, never claims the first.
     */
    suspend fun sendOnce(to: String, subject: String, body: String) = send(to, subject, body)
}

/**
 * The server certainly did not take the message: it could not be reached, refused the sign-in, or answered with an explicit refusal
 * (a `4xx` or `5xx` to the sender, a recipient or the end of the message) with nobody having received it. [cause] is the original
 * failure; only its class may be reported, never its text, which is the provider's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MailNotSentException(cause: Throwable) :
    Exception("The mail server did not take the message", cause),
    CopyableThrowable<MailNotSentException> {
    // Crossing a coroutine boundary must not wrap it in a copy of itself: the cause is the point of it.
    override fun createCopy(): MailNotSentException? = null
}

/**
 * Plain-SMTP transport (Jakarta Mail / Eclipse Angus). All parameters come from the `mail.smtp.*`
 * config block; auth is used only when [user] is non-blank. Blocking JavaMail I/O is confined to
 * [Dispatchers.IO].
 */
class SmtpMailer(
    private val host: String,
    private val port: Int,
    private val user: String,
    private val password: String,
    private val from: String,
    private val startTls: Boolean,
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
) : Mailer {
    private val session: Session by lazy {
        val props = Properties().apply {
            put("mail.smtp.host", host)
            put("mail.smtp.port", port.toString())
            put("mail.smtp.starttls.enable", startTls.toString())
            // Refuse to silently downgrade: when STARTTLS is on, require the server to support it.
            put("mail.smtp.starttls.required", startTls.toString())
            put("mail.smtp.auth", (user.isNotBlank()).toString())
            put("mail.smtp.connectiontimeout", timeoutMillis.toString())
            put("mail.smtp.timeout", timeoutMillis.toString())
            put("mail.smtp.writetimeout", timeoutMillis.toString())
        }
        if (user.isNotBlank()) {
            Session.getInstance(props, object : Authenticator() {
                override fun getPasswordAuthentication() = PasswordAuthentication(user, password)
            })
        } else {
            Session.getInstance(props)
        }
    }

    /** Throws what the transport threw, as it always did: whoever calls this cannot tell a refusal from an answer that never came. */
    @Suppress("SwallowedException") // The wrapper is only the classification; what the transport threw is what goes on.
    override suspend fun send(to: String, subject: String, body: String) {
        try {
            transmit(to, subject, body)
        } catch (e: MailNotSentException) {
            throw e.cause as Exception
        }
    }

    override suspend fun sendOnce(to: String, subject: String, body: String) = transmit(to, subject, body)

    /**
     * The message goes through the three steps of a transport itself, so that each failure can be told: before the message is
     * offered (it is made, connect, TLS, sign-in) it was not sent; a refusal that names no address that took it (`SendFailedException`:
     * the sender or the recipient refused, or the server answered the end of the message with an error) was not sent either. Anything
     * else after the offer, a timeout above all, may have been taken. Closing is the last step and never fails the send: the server
     * has answered by then, whether it still says goodbye or not.
     */
    private suspend fun transmit(to: String, subject: String, body: String) {
        withContext(Dispatchers.IO) {
            val message: MimeMessage
            val transport: Transport
            try {
                message = compose(to, subject, body)
                transport = session.getTransport("smtp")
            } catch (e: MessagingException) {
                // An address that cannot be parsed, a message that cannot be made: nothing was offered to anybody.
                throw MailNotSentException(e)
            }
            try {
                try {
                    transport.connect(host, port, user.ifBlank { null }, password.ifBlank { null })
                } catch (e: MessagingException) {
                    throw MailNotSentException(e)
                }
                try {
                    transport.sendMessage(message, message.allRecipients)
                } catch (e: SendFailedException) {
                    if (e.validSentAddresses.isNullOrEmpty()) throw MailNotSentException(e)
                    throw e
                }
            } finally {
                try {
                    transport.close()
                } catch (_: MessagingException) {
                    // Whatever the server did after its answer is of no interest to the answer.
                }
            }
        }
    }

    // No `apply {}` here: inside it, `from`/`subject` would resolve to MimeMessage's own (empty) properties instead of the parameters.
    private fun compose(to: String, subject: String, body: String): MimeMessage {
        val message = MimeMessage(session)
        message.setFrom(InternetAddress(from))
        message.setRecipient(Message.RecipientType.TO, InternetAddress(to))
        message.setSubject(subject, "UTF-8")
        message.setText(body, "UTF-8")
        message.saveChanges()
        return message
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 10_000
    }
}

/**
 * Development transport: writes the whole message to the `ch.nokillswit.mail` logger instead of
 * sending it (the Django console-backend idea). The body can contain reset-link credentials
 * and MFA codes, so production mode refuses this transport at startup (see configureMail).
 */
class LogMailer : Mailer {
    private val log = LoggerFactory.getLogger("ch.nokillswit.mail")

    override suspend fun send(to: String, subject: String, body: String) {
        log.info("Outbound email (log transport, not sent)\nTo: {}\nSubject: {}\n\n{}", to, subject, body)
    }
}
