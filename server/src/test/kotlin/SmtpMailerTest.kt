package ch.nokillswit

import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.infra.mail.MailHostNotAllowedException
import ch.nokillswit.infra.mail.MailNotSentException
import ch.nokillswit.infra.mail.MailProblem
import ch.nokillswit.infra.mail.SmtpMailer
import ch.nokillswit.infra.mail.mailProblemOf
import jakarta.mail.AuthenticationFailedException
import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import jakarta.mail.internet.AddressException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.UnknownHostException
import javax.net.ssl.SSLSocketFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import okhttp3.tls.HandshakeCertificates

/**
 * What a failure of the SMTP transport proves, how its connection is protected, where it may lead and what is said of a failure.
 * `sendOnce` throws [MailNotSentException] only when the server certainly did not take the message; a timeout while waiting for the
 * answer to the end of the message, or a connection that breaks or closes there, leaves it open (the server may have it), and a
 * server that does not say goodbye changes nothing about a message it took. The server is a scripted one on a local socket
 * (`SmtpFixture.kt`), so each case is the real protocol.
 */
class SmtpMailerTest {
    private val authority = TestCertificates.authority()
    private val trusting: SSLSocketFactory =
        HandshakeCertificates.Builder().addTrustedCertificate(authority.certificate).build().sslSocketFactory()

    private fun certificateFor(name: String) = TestCertificates.serving(TestCertificates.server(name, issuer = authority))

    private fun mailer(
        port: Int,
        encryption: MailEncryption = MailEncryption.NONE,
        timeoutMillis: Int = 5_000,
        host: String = "localhost",
        user: String = "",
        trust: SSLSocketFactory? = trusting,
        lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
        from: String = "hypatia@localhost",
    ) = SmtpMailer(host, port, user, if (user.isEmpty()) "" else "a password", from, encryption, timeoutMillis, lookup, trust)

    private fun sendOnce(mailer: SmtpMailer) = runBlocking { mailer.sendOnce("someone@example.com", "Subject", "Body") }

    private fun send(mailer: SmtpMailer) = runBlocking { mailer.send("someone@example.com", "Subject", "Body") }

    private fun notSent(mailer: SmtpMailer) = assertFailsWith<MailNotSentException> { sendOnce(mailer) }

    private fun closedPort() = ServerSocket(0).use { it.localPort }

    private fun resolvingTo(address: String): (String) -> Array<InetAddress> = { _ -> arrayOf(InetAddress.getByName(address)) }

    @Test
    fun `a refused connection is proven not sent`() {
        val closed = closedPort()
        val failure = notSent(mailer(closed))
        assertIs<MessagingException>(failure.cause)
        assertEquals(MailProblem.UNREACHABLE, mailProblemOf(failure))
        // The plain send keeps throwing what the transport threw, as it always did.
        assertFailsWith<MessagingException> { send(mailer(closed)) }
    }

    @Test
    fun `a recipient that cannot be parsed is proven not sent, and nothing reaches a server`() {
        SmtpServer().use { server ->
            val bad = "two words@@example.com"
            val failure = assertFailsWith<MailNotSentException> { runBlocking { mailer(server.port).sendOnce(bad, "Subject", "Body") } }
            assertIs<AddressException>(failure.cause)
            assertEquals(MailProblem.RECIPIENT_REFUSED, mailProblemOf(failure))
            assertEquals(emptyList(), server.received)
            // The plain send keeps throwing what the transport threw.
            assertFailsWith<AddressException> { runBlocking { mailer(server.port).send(bad, "Subject", "Body") } }
        }
    }

    @Test
    fun `a server that refuses the recipient is proven not sent`() {
        for (answer in listOf("550 no such user", "450 try again later")) {
            SmtpServer(SmtpScript(rcpt = answer)).use { server ->
                val failure = notSent(mailer(server.port))
                assertIs<SendFailedException>(failure.cause)
                assertEquals(MailProblem.RECIPIENT_REFUSED, mailProblemOf(failure))
                assertEquals(emptyList(), server.received)
                assertFailsWith<SendFailedException> { send(mailer(server.port)) }
            }
        }
    }

    @Test
    fun `an explicit refusal of the message itself is proven not sent`() {
        for (answer in listOf("451 try again later", "554 not wanted")) {
            SmtpServer(SmtpScript(endOfMessage = answer)).use { server ->
                assertEquals(MailProblem.MESSAGE_REFUSED, mailProblemOf(notSent(mailer(server.port))))
                assertEquals(1, server.received.size, "the server read it and said no")
            }
        }
    }

    @Test
    fun `no answer to the end of the message is not proof, whether it is late, broken off or closed`() {
        val cases = listOf(
            SmtpScript(endOfMessageDelayMillis = 800) to 300,
            SmtpScript(resetAtEndOfMessage = true) to 5_000,
            SmtpScript(closeAtEndOfMessage = true) to 5_000,
        )
        for ((script, timeoutMillis) in cases) {
            SmtpServer(script).use { server ->
                val failure = assertFailsWith<MessagingException> { sendOnce(mailer(server.port, timeoutMillis = timeoutMillis)) }
                assertEquals(1, server.received.size, "the server read the message and may have queued it")
                assertEquals(MailProblem.NOT_CONFIRMED, mailProblemOf(failure))
            }
        }
    }

    @Test
    fun `a connection that fails before a byte of the message is written is proven not sent`() {
        for (command in listOf("MAIL", "RCPT", "DATA")) {
            val cases = listOf(
                Triple(SmtpScript(stallAt = command, stallMillis = 800), 300, MailProblem.TIMEOUT),
                Triple(SmtpScript(dropAt = command), 5_000, MailProblem.UNREACHABLE),
                Triple(SmtpScript(dropAt = command, resetAtDrop = true), 5_000, MailProblem.UNREACHABLE),
            )
            for ((script, timeoutMillis, problem) in cases) {
                SmtpServer(script).use { server ->
                    val failure = notSent(mailer(server.port, timeoutMillis = timeoutMillis))
                    assertEquals(problem, mailProblemOf(failure), command)
                    assertTrue(command in server.commands, "$command ${server.commands}")
                    assertEquals(emptyList(), server.received)
                }
            }
        }
    }

    @Test
    fun `an answer to the recipient that is no answer of the protocol refuses nobody`() {
        SmtpServer(SmtpScript(rcpt = "100 what")).use { server ->
            assertEquals(MailProblem.UNREACHABLE, mailProblemOf(notSent(mailer(server.port))))
        }
    }

    @Test
    fun `a sender that cannot be parsed is not taken for a recipient, and nothing reaches a server`() {
        SmtpServer().use { server ->
            val mailer = mailer(server.port, from = "two words@@example.com")
            val failure = notSent(mailer)
            assertEquals(MailProblem.SENDER_REFUSED, mailProblemOf(failure))
            assertFailsWith<AddressException> { send(mailer) }
            assertEquals(0, server.connections.size)
        }
    }

    @Test
    fun `a server that does not say goodbye changes nothing about a message it took`() {
        val scripts = listOf(SmtpScript(quit = null), SmtpScript(quit = "421 closing"), SmtpScript(quit = null, resetAtQuit = true))
        for (script in scripts) {
            SmtpServer(script).use { server ->
                sendOnce(mailer(server.port))
                send(mailer(server.port))
                assertEquals(2, server.received.size)
            }
        }
    }

    @Test
    fun `a server that takes the message is simply taken at its word`() {
        SmtpServer(SmtpScript(auth = "235 welcome")).use { server ->
            sendOnce(mailer(server.port, user = "mailer"))
            assertEquals(1, server.received.size)
            assertTrue(server.received.single().isNotBlank())
            assertTrue("AUTH" in server.commands)
        }
    }

    @Test
    fun `TLS from the start and STARTTLS deliver to a server whose certificate is trusted and for its name`() {
        for (encryption in listOf(MailEncryption.TLS, MailEncryption.STARTTLS)) {
            val implicit = encryption == MailEncryption.TLS
            SmtpServer(SmtpScript(auth = "235 welcome"), certificateFor("localhost"), implicit).use { server ->
                sendOnce(mailer(server.port, encryption, user = "mailer"))
                assertEquals(1, server.received.size)
                // The sign-in and the message go only over TLS.
                for (command in listOf("AUTH", "MAIL", "DATA")) assertTrue("$command+TLS" in server.commands, "$encryption $command")
                assertFalse(server.commands.any { it == "AUTH" || it == "MAIL" }, "$encryption ${server.commands}")
            }
        }
    }

    @Test
    fun `a STARTTLS that is not offered or is refused ends the connection before anything is sent`() {
        val certificate = certificateFor("localhost")
        val servers = listOf(
            SmtpServer(SmtpScript(auth = "235 welcome")),
            SmtpServer(SmtpScript(auth = "235 welcome", startTls = "454 not now"), certificate),
        )
        for (server in servers) {
            server.use {
                val failure = notSent(mailer(server.port, MailEncryption.STARTTLS, user = "mailer"))
                assertEquals(MailProblem.TLS_FAILED, mailProblemOf(failure))
                assertEquals(emptyList(), server.commands.filter { it.startsWith("AUTH") || it.startsWith("MAIL") })
                assertEquals(emptyList(), server.received)
            }
        }
    }

    @Test
    fun `a certificate for another name is refused in both modes, and so is one that nobody vouches for`() {
        for (encryption in listOf(MailEncryption.TLS, MailEncryption.STARTTLS)) {
            val implicit = encryption == MailEncryption.TLS
            SmtpServer(SmtpScript(), certificateFor("other.example.test"), implicit).use { server ->
                val failure = notSent(mailer(server.port, encryption))
                assertEquals(MailProblem.TLS_FAILED, mailProblemOf(failure), "$encryption")
                val causes = generateSequence<Throwable>(failure) { it.cause }.mapNotNull { it.message }.toList()
                assertTrue(causes.any { "matching localhost" in it }, "refused for the name, not for something else: $causes")
                assertEquals(emptyList(), server.received)
                assertEquals(1, server.connections.size, "not tried again with another factory")
            }
            // As in production: the JVM's trust store, which does not know the authority of the tests.
            SmtpServer(SmtpScript(), certificateFor("localhost"), implicit).use { server ->
                assertEquals(MailProblem.TLS_FAILED, mailProblemOf(notSent(mailer(server.port, encryption, trust = null))))
                assertEquals(emptyList(), server.received)
            }
        }
    }

    @Test
    fun `a host that is never connected to is refused without connecting, and is not taken for a name that does not resolve`() {
        SmtpServer().use { server ->
            // A name whose address is refused, with a server that the name would have led to.
            val named = mailer(server.port, lookup = resolvingTo("169.254.169.254"))
            val literal = mailer(server.port, host = "169.254.10.10")
            for (mailer in listOf(named, literal)) {
                val failure = notSent(mailer)
                assertIs<MailHostNotAllowedException>(failure.cause)
                assertEquals(MailProblem.HOST_NOT_ALLOWED, mailProblemOf(failure))
                assertFailsWith<MailHostNotAllowedException> { send(mailer) }
            }
            assertEquals(0, server.connections.size)
        }
        val unknown = notSent(mailer(25, lookup = { throw UnknownHostException(it) }))
        assertFalse(unknown.cause is MailHostNotAllowedException)
        assertEquals(MailProblem.UNREACHABLE, mailProblemOf(unknown))
    }

    @Test
    fun `a server that stays silent is a timeout, during the sign-in too`() {
        SmtpServer(SmtpScript(greetingDelayMillis = 800)).use { server ->
            assertEquals(MailProblem.TIMEOUT, mailProblemOf(notSent(mailer(server.port, timeoutMillis = 300))))
        }
        // TLS from the start against a server that waits for the first word in the clear.
        SmtpServer(SmtpScript(greetingDelayMillis = 800)).use { server ->
            val failure = notSent(mailer(server.port, MailEncryption.TLS, timeoutMillis = 300))
            assertEquals(MailProblem.TIMEOUT, mailProblemOf(failure))
        }
        // The library reports this one as a refused sign-in. The greeting has to come in time, so the limit is wider.
        SmtpServer(SmtpScript(auth = "235 welcome", stallAt = "AUTH", stallMillis = 2_000)).use { server ->
            val failure = notSent(mailer(server.port, timeoutMillis = 1_000, user = "mailer"))
            assertIs<AuthenticationFailedException>(failure.cause)
            assertEquals(MailProblem.TIMEOUT, mailProblemOf(failure))
        }
    }

    @Test
    fun `a refused sign-in is not tried again`() {
        SmtpServer(SmtpScript(auth = "535 refused")).use { server ->
            assertEquals(MailProblem.SIGN_IN_REFUSED, mailProblemOf(notSent(mailer(server.port, user = "mailer"))))
            assertEquals(1, server.commands.count { it == "AUTH" })
        }
    }

    @Test
    fun `each refusal has its code and none of them the words of the server`() {
        val secret = "canary-7f3a"
        val cases = listOf(
            SmtpScript(auth = "535 $secret") to MailProblem.SIGN_IN_REFUSED,
            SmtpScript(auth = "235 welcome", mailFrom = "530 $secret") to MailProblem.SIGN_IN_REFUSED,
            SmtpScript(auth = "235 welcome", mailFrom = "550 $secret") to MailProblem.SENDER_REFUSED,
            SmtpScript(auth = "235 welcome", mailFrom = "451 $secret") to MailProblem.SENDER_REFUSED,
            SmtpScript(auth = "235 welcome", rcpt = "550 $secret") to MailProblem.RECIPIENT_REFUSED,
            SmtpScript(auth = "235 welcome", endOfMessage = "554 $secret") to MailProblem.MESSAGE_REFUSED,
            SmtpScript(greeting = "554 $secret") to MailProblem.UNREACHABLE,
        )
        for ((script, problem) in cases) {
            SmtpServer(script).use { server ->
                val failure = notSent(mailer(server.port, user = "mailer"))
                assertEquals(problem, mailProblemOf(failure))
                assertFalse(secret in failure.message.orEmpty())
            }
        }
    }

    @Test
    fun `what is no failure of the mail is an internal one`() {
        assertEquals(MailProblem.INTERNAL_FAILURE, mailProblemOf(IllegalStateException("of ours")))
        assertEquals(MailProblem.INTERNAL_FAILURE, mailProblemOf(MailNotSentException(IllegalStateException("of ours"))))
    }
}
