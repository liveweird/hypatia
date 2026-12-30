package ch.nokillswit.infra.mail

import jakarta.mail.AuthenticationFailedException
import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import jakarta.mail.internet.AddressException
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLException
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException
import org.eclipse.angus.mail.smtp.SMTPSendFailedException

/** Why a mail did not go, as much as may be said of it: one of these and never a word of the server's. */
enum class MailProblem {
    HOST_NOT_ALLOWED,
    UNREACHABLE,
    TIMEOUT,
    TLS_FAILED,
    SIGN_IN_REFUSED,
    SENDER_REFUSED,
    RECIPIENT_REFUSED,
    MESSAGE_REFUSED,

    /** The message was offered and nothing refused it: the server may have taken it. */
    NOT_CONFIRMED,
    INTERNAL_FAILURE,
}

private const val AUTHENTICATION_REQUIRED = 530

/** A chain of causes is followed no further than this, so that one that leads back to itself ends. */
private const val MAX_CAUSES = 10

/**
 * What [failure], as [Mailer.sendOnce] of an [SmtpMailer] threw it, comes to. Only that one says whether the message was offered:
 * [Mailer.send] takes the [MailNotSentException] off. A cancellation is the caller's to rethrow before it asks.
 */
fun mailProblemOf(failure: Throwable): MailProblem = when (failure) {
    is MailNotSentException -> notSent(failure.cause)
    is MessagingException, is IOException -> MailProblem.NOT_CONFIRMED
    else -> MailProblem.INTERNAL_FAILURE
}

private fun notSent(failure: Throwable?): MailProblem {
    val causes = generateSequence(failure) { it.cause }.take(MAX_CAUSES).toList()
    return when {
        causes.any { it is MailHostNotAllowedException } -> MailProblem.HOST_NOT_ALLOWED
        // Before the sign-in: a server that goes silent during it is reported by the library as a refused sign-in.
        causes.any { it is SocketTimeoutException } -> MailProblem.TIMEOUT
        causes.any { it is SSLException || it is MailStartTlsException } -> MailProblem.TLS_FAILED
        failure is AuthenticationFailedException -> MailProblem.SIGN_IN_REFUSED
        failure is MailSenderAddressException -> MailProblem.SENDER_REFUSED
        // An answer to the recipient that is outside the protocol, or none at all, refuses nobody.
        failure is SMTPAddressFailedException && failure.returnCode !in SMTP_REFUSALS -> MailProblem.UNREACHABLE
        failure is AddressException -> MailProblem.RECIPIENT_REFUSED
        failure is SMTPSendFailedException -> answered(failure)
        failure is SendFailedException -> MailProblem.RECIPIENT_REFUSED
        failure is MessagingException -> MailProblem.UNREACHABLE
        else -> MailProblem.INTERNAL_FAILURE
    }
}

/** A command of the message that was not answered as it should be: by its code and by which command it was, not by the text. */
private fun answered(failure: SMTPSendFailedException): MailProblem {
    val command = failure.command.orEmpty()
    return when {
        failure.returnCode !in SMTP_REFUSALS -> MailProblem.UNREACHABLE
        failure.returnCode == AUTHENTICATION_REQUIRED -> MailProblem.SIGN_IN_REFUSED
        command.startsWith("MAIL") -> MailProblem.SENDER_REFUSED
        command.startsWith("RCPT") -> MailProblem.RECIPIENT_REFUSED
        else -> MailProblem.MESSAGE_REFUSED
    }
}
