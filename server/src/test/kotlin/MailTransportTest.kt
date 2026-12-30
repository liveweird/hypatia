package ch.nokillswit

import ch.nokillswit.infra.mail.LogMailer
import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.infra.mail.SmtpMailer
import ch.nokillswit.infra.mail.mail
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import jakarta.mail.MessagingException
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The outbound-email transport selection (infra/mail/Mail.kt): the
 * `log`/`smtp`/`disabled` matrix, the production refusal of the log transport (the
 * fail-closed family), and the blank-SMTP-host refusal in any mode. No consumer endpoint
 * exists yet — password reset / MFA arrive with their own ports — so delivery is exercised
 * at the Mailer level.
 */
class MailTransportTest {

    private fun io.ktor.server.testing.ApplicationTestBuilder.captureApplication(): () -> Application {
        var app: Application? = null
        application { app = this }
        return { assertNotNull(app, "application must have started") }
    }

    /** What the gate of the configuration answers to send with. */
    private suspend fun Application.configuredMailer() = mail().now()?.mailer

    @Test
    fun `production mode refuses to start with the log transport`() = testApplication {
        // Strong JWT secret so the earlier configureSecurity check passes; configureMail runs
        // at the top of the infrastructure group, before Flyway/Bootstrap.
        configureApp("jwt.secret" to "strong-${UUID.randomUUID()}")
        serverConfig { developmentMode = false }
        assertStartupFails("mail.transport") { startApplication() }
    }

    @Test
    fun `smtp transport without a host refuses to start in any mode`() = testApplication {
        configureApp("mail.transport" to "smtp", "mail.smtp.host" to "")
        assertStartupFails("SMTP_HOST") { startApplication() }
    }

    @Test
    fun `an unknown transport refuses to start`() = testApplication {
        configureApp("mail.transport" to "carrier-pigeon")
        assertStartupFails("Unknown mail.transport") { startApplication() }
    }

    @Test
    fun `disabled transport makes the gate answer null`() = testApplication {
        configureApp("mail.transport" to "disabled")
        val app = captureApplication()
        startApplication()
        assertNull(app().mail().now(), "disabled must answer no mail")
    }

    @Test
    fun `the dev-default log transport delivers to the mail logger`() = testApplication {
        configureApp() // mail.transport defaults to `log`; tests run in development mode
        val app = captureApplication()
        startApplication()
        val mailer = assertIs<LogMailer>(app().configuredMailer())
        val capture = LogCapture("ch.nokillswit.mail")
        try {
            mailer.send("someone@hypatia.test", "Test subject", "Body line one")
            val message = capture.events.firstOrNull {
                "To: someone@hypatia.test" in it.formattedMessage
            }?.formattedMessage
            assertNotNull(message, "the log transport should have logged the message")
            assertTrue("Subject: Test subject" in message)
            assertTrue("Body line one" in message)
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `smtp transport answers with an SmtpMailer`() = testApplication {
        configureApp(
            "mail.transport" to "smtp",
            "mail.smtp.host" to "localhost",
            "mail.smtp.port" to "1",
            "mail.smtp.startTls" to "false",
        )
        val app = captureApplication()
        startApplication()
        assertIs<SmtpMailer>(app().configuredMailer())
    }

    @Test
    fun `SMTP_STARTTLS chooses between a required STARTTLS and no encryption`() {
        for (startTls in listOf(true, false)) {
            SmtpServer().use { server ->
                testApplication {
                    configureApp(
                        "mail.transport" to "smtp",
                        "mail.smtp.host" to "localhost",
                        "mail.smtp.port" to server.port.toString(),
                        "mail.smtp.startTls" to startTls.toString(),
                    )
                    val app = captureApplication()
                    startApplication()
                    val mailer = assertNotNull(app().configuredMailer())
                    // The scripted server offers no STARTTLS, so only the mailer that does without it gets through.
                    if (startTls) {
                        assertFailsWith<MessagingException> { mailer.send("someone@hypatia.test", "Subject", "Body") }
                    } else {
                        mailer.send("someone@hypatia.test", "Subject", "Body")
                    }
                }
                assertEquals(if (startTls) 0 else 1, server.received.size)
            }
        }
    }

    @Test
    fun `smtp delivery failure surfaces as a MessagingException`() = testApplication {
        // Port 1 is closed: the send path (message building + transport) runs and fails fast —
        // consumers own their handling (the password-reset port audits and keeps the old hash).
        val mailer = SmtpMailer(
            host = "127.0.0.1",
            port = 1,
            user = "",
            password = "",
            from = "hypatia@localhost",
            encryption = MailEncryption.NONE,
        )
        assertFailsWith<MessagingException> {
            mailer.send("nobody@hypatia.test", "Will not arrive", "Body")
        }
    }
}
