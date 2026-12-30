package ch.nokillswit

import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.mail.LogMailer
import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.infra.mail.MailNow
import ch.nokillswit.infra.mail.SmtpMailer
import ch.nokillswit.infra.mail.mail
import ch.nokillswit.mail.MailSettingsRequest
import ch.nokillswit.mail.MailSettingsService
import ch.nokillswit.mail.MailTransport
import ch.nokillswit.mail.mailSettingsGate
import ch.nokillswit.mail.removedMailVariablesWarning
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import jakarta.mail.MessagingException
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

private const val PUBLIC_URL = "https://hypatia.mail.test"
private const val FROM = "hypatia@mail.test"

/**
 * How mail leaves according to the mail settings (`mail/MailSettingsGate.kt`): the row is read at every use, what was never chosen is
 * the log in development and nothing in production, the log is never honoured outside development, and the variables that mail was
 * once set with are only named. The settings here are those of a database of their own ([MailSettingsDatabase]).
 */
class MailTransportTest {
    private val cipher = FieldCipher(strongEncryptionKey())

    private fun settings(development: Boolean = true) = MailSettingsService(MailSettingsDatabase.database, cipher, development)

    private fun gate(development: Boolean = true) = mailSettingsGate(settings(development))

    @BeforeTest
    fun emptySettings() {
        MailSettingsDatabase.emptySettings()
    }

    private suspend fun MailSettingsService.saveMail(
        transport: MailTransport,
        port: Int = 587,
        encryption: MailEncryption = MailEncryption.STARTTLS,
    ) = save(
        MailSettingsRequest(transport, "localhost", port, encryption, null, null, FROM, PUBLIC_URL, state().revision),
        actingUserId = null,
    )

    private suspend fun MailNow.sendTest() = mailer.send("someone@hypatia.test", "Subject", "Body")

    @Test
    fun `what was never chosen is the log in development and nothing in production`() = runBlocking {
        assertIs<LogMailer>(assertNotNull(gate().now()).mailer)
        assertNull(gate(development = false).now())
    }

    @Test
    fun `a stored log transport is not honoured in production`() = runBlocking {
        MailSettingsDatabase.sql("UPDATE mail_settings SET transport = 'LOG', public_url = '$PUBLIC_URL'")
        assertNull(gate(development = false).now())
        val now = assertNotNull(gate().now())
        assertIs<LogMailer>(now.mailer)
        assertEquals(PUBLIC_URL, now.publicUrl)
    }

    @Test
    fun `a save reaches another gate over the same database at its next use`() = runBlocking {
        val other = gate(development = false)
        assertNull(other.now())
        val saved = settings(development = false)
        saved.saveMail(MailTransport.SMTP)
        val now = assertNotNull(other.now())
        assertIs<SmtpMailer>(now.mailer)
        assertEquals(PUBLIC_URL, now.publicUrl)
        saved.saveMail(MailTransport.OFF)
        assertNull(other.now())
    }

    @Test
    fun `a row that cannot be used sends nothing`() = runBlocking {
        settings().saveMail(MailTransport.SMTP)
        assertNotNull(gate().now())
        MailSettingsDatabase.sql("UPDATE mail_settings SET host = 'smtp.elsewhere.test'")
        assertNull(gate().now())
    }

    @Test
    fun `the stored encryption chooses between a required STARTTLS and no encryption`() = runBlocking {
        for (encryption in listOf(MailEncryption.STARTTLS, MailEncryption.NONE)) {
            SmtpServer().use { server ->
                settings().saveMail(MailTransport.SMTP, server.port, encryption)
                val now = assertNotNull(gate().now())
                // The scripted server offers no STARTTLS, so only the mailer that does without it gets through.
                if (encryption == MailEncryption.STARTTLS) {
                    assertFailsWith<MessagingException> { now.sendTest() }
                } else {
                    now.sendTest()
                }
                assertEquals(if (encryption == MailEncryption.STARTTLS) 0 else 1, server.received.size)
            }
        }
    }

    @Test
    fun `the running application asks the stored settings at every use`() = testApplication {
        configureApp(
            "postgres.jdbcUrl" to MailSettingsDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to MailSettingsDatabase.r2dbcUrl,
        )
        storedMail()
        var application: Application? = null
        application { application = this }
        startApplication()
        val app = assertNotNull(application)
        assertIs<LogMailer>(assertNotNull(app.mail().now()).mailer)
        MailSettingsDatabase.sql("UPDATE mail_settings SET transport = 'OFF'")
        assertNull(app.mail().now())
    }

    @Test
    fun `an application in production mode never sends to the log, whatever is stored`() = testApplication {
        configureApp(
            "jwt.secret" to strongJwtSecret(),
            "security.encryption.key" to strongEncryptionKey(),
            "bootstrap.adminInitialPassword" to "chosen-for-this-test",
            "postgres.jdbcUrl" to MailSettingsDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to MailSettingsDatabase.r2dbcUrl,
        )
        serverConfig { developmentMode = false }
        storedMail()
        var application: Application? = null
        application { application = this }
        startApplication()
        val app = assertNotNull(application)
        assertNull(app.mail().now())
        MailSettingsDatabase.sql("UPDATE mail_settings SET transport = 'LOG', public_url = '$PUBLIC_URL'")
        assertNull(app.mail().now())
    }

    @Test
    fun `the log transport delivers to the mail logger`() = runBlocking {
        val mailer = assertNotNull(gate().now()).mailer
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
    fun `smtp delivery failure surfaces as a MessagingException`() = runBlocking<Unit> {
        // Port 1 is closed: the send path (message building + transport) runs and fails fast —
        // consumers own their handling (the password-reset port audits and keeps the old hash).
        assertFailsWith<MessagingException> {
            unreachableMailer().send("nobody@hypatia.test", "Will not arrive", "Body")
        }
    }

    @Test
    fun `variables that mail was once set with are named at a start, never their values`() {
        assertNull(removedMailVariablesWarning(mapOf("POSTGRES_USER" to "hypatia", "SUGGESTION_MAIL_TICK_SECONDS" to "0")))
        val old = listOf(
            "MAIL_TRANSPORT", "SMTP_HOST", "SMTP_PORT", "SMTP_USER", "SMTP_PASSWORD", "SMTP_STARTTLS", "MAIL_FROM", "MAIL_APP_URL",
        )
        val warning = assertNotNull(removedMailVariablesWarning(old.associateWith { "secret-value-of-$it" }))
        old.forEach { assertContains(warning, it) }
        assertFalse("secret-value" in warning, warning)
        // One that is set to nothing is still set.
        val blank = assertNotNull(removedMailVariablesWarning(mapOf("SMTP_USER" to "")))
        assertContains(blank, "SMTP_USER")
        assertFalse("SMTP_HOST" in blank, blank)
    }
}
