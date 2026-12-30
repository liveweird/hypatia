package ch.nokillswit.infra.mail

import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.requireConnectableHost
import ch.nokillswit.infra.catchingFailures
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.Message
import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import jakarta.mail.Session
import jakarta.mail.Transport
import jakarta.mail.internet.AddressException
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import java.io.OutputStream
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.Properties
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.CopyableThrowable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import org.eclipse.angus.mail.smtp.SMTPSendFailedException
import org.eclipse.angus.mail.smtp.SMTPTransport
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
 * The server certainly did not take the message: it could not be reached, refused the sign-in, the connection failed before a byte
 * of the message was written, or it answered with an explicit refusal (a `4xx` or `5xx` to the sender, a recipient or the message)
 * with nobody having received it. [cause] is the original
 * failure; only its class may be reported, never its text, which is the provider's.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MailNotSentException(cause: Throwable) :
    Exception("The mail server did not take the message", cause),
    CopyableThrowable<MailNotSentException> {
    // Crossing a coroutine boundary must not wrap it in a copy of itself: the cause is the point of it.
    override fun createCopy(): MailNotSentException? = null
}

/** How the connection to the mail server is protected: not at all, by `STARTTLS`, which is then required, or by TLS from the start. */
enum class MailEncryption { NONE, STARTTLS, TLS }

/** The host of the mail server is an address that is never connected to (`requireConnectableHost`). It names no host. */
class MailHostNotAllowedException : MessagingException("The host of the mail server is an address that is not connected to")

/** `STARTTLS`, which is required, was not offered or was refused: nothing went over the connection in the clear after it. */
class MailStartTlsException(cause: MessagingException) : MessagingException("STARTTLS was not offered or was refused", cause)

/** The sender the mailer was given is not an address, told apart from a recipient that is not one. */
class MailSenderAddressException(failure: AddressException) : AddressException("The sender of the mail is not an address") {
    init {
        setNextException(failure)
    }
}

/** Records that writing the message to the connection began, which the transport does only once the server asked for it. */
private class OfferedMessage(session: Session) : MimeMessage(session) {
    var offered = false
        private set

    override fun writeTo(os: OutputStream, ignoreList: Array<String>?) {
        offered = true
        super.writeTo(os, ignoreList)
    }
}

/** The `4xx` and `5xx` answers, the only ones that refuse something. */
internal val SMTP_REFUSALS = 400..599

/** How long one send may take, from the lookup of the host to the server's goodbye. */
private const val SEND_LIMIT_MILLIS = 60_000L

/** What has to happen beside a send, and may outlast it: its time limit and a lookup that cannot be interrupted. */
private val beside = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/**
 * SMTP transport (Jakarta Mail / Eclipse Angus). Sign-in is used only when [user] is non-blank. Over TLS, from the start or by
 * `STARTTLS`, the certificate has to be trusted and be for [host]. Before every connection [host] is judged as the host of a database
 * is ([requireConnectableHost], with [lookup]), in a lookup of its own, so it is not pinned against DNS rebinding. [trust] is for
 * tests: null, as in production, is the JVM's trust store. Blocking JavaMail I/O is confined to [Dispatchers.IO].
 *
 * [timeoutMillis] is for one read or write. A whole send has a limit too: when [timeUp] returns, its connection is closed
 * whatever it is doing, and no more than a set number of bytes is read from the server ([SmtpConnection]). Before the message
 * is offered the first reads as a timeout and the second as a server that cannot be reached; afterwards neither proves anything.
 */
class SmtpMailer(
    private val host: String,
    private val port: Int,
    private val user: String,
    private val password: String,
    private val from: String,
    private val encryption: MailEncryption,
    private val timeoutMillis: Int = DEFAULT_TIMEOUT_MILLIS,
    private val lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    private val trust: SSLSocketFactory? = null,
    private val timeUp: suspend () -> Unit = { delay(SEND_LIMIT_MILLIS) },
) : Mailer {
    private fun session(connection: SmtpConnection): Session {
        val props = Properties().apply {
            put("mail.smtp.host", host)
            put("mail.smtp.port", port.toString())
            val startTls = (encryption == MailEncryption.STARTTLS).toString()
            put("mail.smtp.starttls.enable", startTls)
            // Refuse to silently downgrade: when STARTTLS is on, require the server to support it.
            put("mail.smtp.starttls.required", startTls)
            val implicit = encryption == MailEncryption.TLS
            put("mail.smtp.ssl.enable", implicit.toString())
            // Said here rather than left to the library's default: a trusted certificate for another name is not the server's.
            put("mail.smtp.ssl.checkserveridentity", "true")
            // The sockets of the connection, which count and can be closed; TLS is layered over one by the second factory.
            put("mail.smtp.socketFactory", connection.plain)
            put("mail.smtp.ssl.socketFactory", connection.tls(trust ?: SSLSocketFactory.getDefault() as SSLSocketFactory, implicit))
            // A connection that a given socket factory could not make is not tried again with another one.
            put("mail.smtp.socketFactory.fallback", "false")
            put("mail.smtp.auth", (user.isNotBlank()).toString())
            put("mail.smtp.connectiontimeout", timeoutMillis.toString())
            put("mail.smtp.timeout", timeoutMillis.toString())
            put("mail.smtp.writetimeout", timeoutMillis.toString())
        }
        // No Authenticator: the sign-in is given to `connect`, and with one a refused sign-in would be tried a second time.
        return Session.getInstance(props)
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
     * offered (it is made, the host is judged, connect, TLS, sign-in, and the commands up to the first byte of the message) it was not
     * sent; a refusal that names no address that took it (`SendFailedException`: the sender or the recipient refused, or the server
     * answered the end of the message with an error) was not sent either. Anything else once the message was being written, a
     * timeout or a connection closed without an answer above all, may have been taken. Closing is the last step and never fails the
     * send: the server has answered by then, whether it still says goodbye or not.
     */
    private suspend fun transmit(to: String, subject: String, body: String) {
        val connection = SmtpConnection()
        // Not a child of the caller: a send goes on when the caller gives up on it, and has to end all the same.
        val limit = beside.launch {
            timeUp()
            connection.expire()
        }
        try {
            withContext(Dispatchers.IO) { deliver(to, subject, body, connection, limit) }
        } finally {
            limit.cancel()
        }
    }

    private suspend fun deliver(to: String, subject: String, body: String, connection: SmtpConnection, limit: Job) {
        val message: OfferedMessage
        val transport: Transport
        try {
            val session = session(connection)
            message = compose(session, to, subject, body)
            transport = session.getTransport("smtp")
        } catch (e: MessagingException) {
            // An address that cannot be parsed, a message that cannot be made: nothing was offered to anybody.
            throw MailNotSentException(e)
        }
        try {
            catchingFailures({
                judgeHost(limit)
                connect(transport)
            }) { failure -> throw notSent(failure, connection) }
            offer(transport, message, connection)
        } finally {
            try {
                transport.close()
            } catch (_: MessagingException) {
                // Whatever the server did after its answer is of no interest to the answer.
            }
        }
    }

    /** What a failure before the message was offered is thrown as; one that is not of the mail stays what it is. */
    private fun notSent(failure: Exception, connection: SmtpConnection): Exception {
        val cause = connection.ended() ?: failure as? MessagingException ?: return failure
        return MailNotSentException(cause)
    }

    private fun connect(transport: Transport) {
        try {
            transport.connect(host, port, user.ifBlank { null }, password.ifBlank { null })
        } catch (e: MessagingException) {
            throw if (startTlsFailed(transport, e)) MailStartTlsException(e) else e
        }
    }

    private fun offer(transport: Transport, message: OfferedMessage, connection: SmtpConnection) {
        catchingFailures({ transport.sendMessage(message, message.allRecipients) }) { failure ->
            throw when {
                !message.offered -> notSent(failure, connection)
                failure is MessagingException && refused(failure) -> MailNotSentException(failure)
                // The server may have taken the message.
                else -> connection.ended() ?: failure
            }
        }
    }

    private fun refused(failure: MessagingException): Boolean =
        failure is SendFailedException && failure.validSentAddresses.isNullOrEmpty() && !unanswered(failure)

    /**
     * A name that does not resolve stays what it was, a server that cannot be reached; an address that is refused is told apart.
     * The system's resolver cannot be interrupted, so a lookup that outlasts the [limit] of the send is left behind.
     */
    private suspend fun judgeHost(limit: Job) {
        val judged = beside.async<Exception?>(Dispatchers.IO) {
            catchingFailures({
                requireConnectableHost(host, lookup)
                null
            }) { it }
        }
        val failure = select<Exception?> {
            judged.onAwait { it }
            limit.onJoin { MessagingException("The host name of the mail server was not looked up in time") }
        } ?: return
        if (failure !is ConnectorException) throw failure
        val unknown = failure.cause as? UnknownHostException ?: throw MailHostNotAllowedException()
        throw MessagingException("The host name of the mail server does not resolve", unknown)
    }

    /**
     * Whether a connection failed at `STARTTLS`, which the library says in words alone: the server answered `EHLO` and did not offer
     * it (the last answer is that `250`), or offered it and answered the command with a refusal. A handshake that fails says so itself.
     */
    private fun startTlsFailed(transport: Transport, failure: MessagingException): Boolean {
        if (encryption != MailEncryption.STARTTLS || failure is AuthenticationFailedException || transport !is SMTPTransport) return false
        val answer = transport.lastReturnCode
        return if (transport.supportsExtension("STARTTLS")) answer in SMTP_REFUSALS else answer == SMTP_OK
    }

    /**
     * The end of the message got no answer that refuses it: a server that closed the connection there (the library reports that as a
     * failed send with the code `-1`) may well have taken it.
     */
    private fun unanswered(failure: SendFailedException): Boolean =
        failure is SMTPSendFailedException && failure.command == END_OF_MESSAGE && failure.returnCode !in SMTP_REFUSALS

    // No `apply {}` here: inside it, `from`/`subject` would resolve to MimeMessage's own (empty) properties instead of the parameters.
    private fun compose(session: Session, to: String, subject: String, body: String): OfferedMessage {
        val message = OfferedMessage(session)
        message.setFrom(sender())
        message.setRecipient(Message.RecipientType.TO, InternetAddress(to))
        message.setSubject(subject, "UTF-8")
        message.setText(body, "UTF-8")
        message.saveChanges()
        return message
    }

    private fun sender(): InternetAddress = try {
        InternetAddress(from, true)
    } catch (e: AddressException) {
        throw MailSenderAddressException(e)
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MILLIS = 10_000
        const val SMTP_OK = 250
        const val END_OF_MESSAGE = "."
    }
}

/**
 * Development transport: writes the whole message to the `ch.nokillswit.mail` logger instead of
 * sending it (the Django console-backend idea). The body can contain reset-link credentials
 * and MFA codes, so the mail settings offer and honour it in development mode only (`MailSettingsService`).
 */
class LogMailer : Mailer {
    private val log = LoggerFactory.getLogger("ch.nokillswit.mail")

    override suspend fun send(to: String, subject: String, body: String) {
        log.info("Outbound email (log transport, not sent)\nTo: {}\nSubject: {}\n\n{}", to, subject, body)
    }
}
