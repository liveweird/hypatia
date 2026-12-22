package ch.nokillswit

import ch.nokillswit.infra.mail.MailNotSentException
import ch.nokillswit.infra.mail.SmtpMailer
import jakarta.mail.MessagingException
import jakarta.mail.SendFailedException
import jakarta.mail.internet.AddressException
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * What a failure of the SMTP transport proves. `sendOnce` throws [MailNotSentException] only when the server certainly did not take
 * the message; a timeout while waiting for the answer to the end of the message, or a connection that breaks afterwards, leaves it
 * open (the server may have it), and a server that does not say goodbye changes nothing about a message it took. The server is a
 * scripted one on a local socket, so each case is the real protocol.
 */
class SmtpMailerTest {
    /** How the scripted server answers; every command that is not named here is answered as a happy server would. */
    private class Script(
        val rcpt: String = "250 ok",
        val endOfMessage: String = "250 queued",
        val endOfMessageDelayMillis: Long = 0,
        val resetAtEndOfMessage: Boolean = false,
        val quit: String? = "221 bye",
        val resetAtQuit: Boolean = false,
    )

    private class Server(private val script: Script) : AutoCloseable {
        private val socket = ServerSocket(0)
        val port: Int get() = socket.localPort

        /** The message bodies the server had read to the end, whatever it answered. */
        val received = CopyOnWriteArrayList<String>()
        private val worker = thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: java.io.IOException) {
                    return@thread
                }
                try {
                    talk(client)
                } catch (_: java.io.IOException) {
                    // A client that gave up is no concern of a script.
                }
            }
        }

        private fun talk(client: Socket) = client.use { serve(it) }

        private fun serve(client: Socket) {
            val input = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.ISO_8859_1))
            val out = client.getOutputStream()
            fun say(line: String) = out.apply { write("$line\r\n".toByteArray()); flush() }
            say("220 localhost ready")
            while (true) {
                val line = input.readLine() ?: return
                val command = line.uppercase()
                when {
                    command.startsWith("EHLO") || command.startsWith("HELO") -> say("250 localhost")
                    command.startsWith("RCPT") -> say(script.rcpt)
                    command.startsWith("DATA") -> {
                        say("354 go ahead")
                        val text = StringBuilder()
                        while (true) {
                            val row = input.readLine() ?: return
                            if (row == ".") break
                            text.appendLine(row)
                        }
                        received += text.toString()
                        if (script.resetAtEndOfMessage) {
                            client.setSoLinger(true, 0)
                            return
                        }
                        Thread.sleep(script.endOfMessageDelayMillis)
                        say(script.endOfMessage)
                    }
                    command.startsWith("QUIT") -> {
                        if (script.resetAtQuit) client.setSoLinger(true, 0)
                        script.quit?.let(::say)
                        return
                    }
                    else -> say("250 ok")
                }
            }
        }

        override fun close() {
            socket.close()
            worker.join(2_000)
        }
    }

    private fun mailer(port: Int, timeoutMillis: Int = 5_000) =
        SmtpMailer("127.0.0.1", port, "", "", "hypatia@localhost", startTls = false, timeoutMillis = timeoutMillis)

    private fun sendOnce(mailer: SmtpMailer) = runBlocking { mailer.sendOnce("someone@example.com", "Subject", "Body") }

    private fun send(mailer: SmtpMailer) = runBlocking { mailer.send("someone@example.com", "Subject", "Body") }

    @Test
    fun `a refused connection is proven not sent`() {
        val closedPort = ServerSocket(0).use { it.localPort }
        val failure = assertFailsWith<MailNotSentException> { sendOnce(mailer(closedPort)) }
        assertIs<MessagingException>(failure.cause)
        // The plain send keeps throwing what the transport threw, as it always did.
        assertFailsWith<MessagingException> { send(mailer(closedPort)) }
    }

    @Test
    fun `a recipient that cannot be parsed is proven not sent, and nothing reaches a server`() {
        Server(Script()).use { server ->
            val bad = "two words@@example.com"
            val failure = assertFailsWith<MailNotSentException> { runBlocking { mailer(server.port).sendOnce(bad, "Subject", "Body") } }
            assertIs<AddressException>(failure.cause)
            assertEquals(emptyList(), server.received)
            // The plain send keeps throwing what the transport threw.
            assertFailsWith<AddressException> { runBlocking { mailer(server.port).send(bad, "Subject", "Body") } }
        }
    }

    @Test
    fun `a server that refuses the recipient is proven not sent`() {
        Server(Script(rcpt = "550 no such user")).use { server ->
            val failure = assertFailsWith<MailNotSentException> { sendOnce(mailer(server.port)) }
            assertIs<SendFailedException>(failure.cause)
            assertEquals(emptyList(), server.received)
            assertFailsWith<SendFailedException> { send(mailer(server.port)) }
        }
    }

    @Test
    fun `an explicit refusal of the message itself is proven not sent`() {
        Server(Script(endOfMessage = "451 try again later")).use { server ->
            assertFailsWith<MailNotSentException> { sendOnce(mailer(server.port)) }
            assertEquals(1, server.received.size, "the server read it and said no")
        }
    }

    @Test
    fun `an answer to the end of the message that comes after the timeout is not proven`() {
        Server(Script(endOfMessageDelayMillis = 1_500)).use { server ->
            val failure = assertFailsWith<MessagingException> { sendOnce(mailer(server.port, timeoutMillis = 300)) }
            assertTrue(failure.javaClass != MailNotSentException::class.java, "the server read the message and may have queued it")
            assertEquals(1, server.received.size)
        }
    }

    @Test
    fun `a connection that breaks after the message was handed over is not proven`() {
        Server(Script(resetAtEndOfMessage = true)).use { server ->
            val failure = assertFailsWith<MessagingException> { sendOnce(mailer(server.port)) }
            assertTrue(failure.javaClass != MailNotSentException::class.java)
            assertEquals(1, server.received.size)
        }
    }

    @Test
    fun `a server that does not say goodbye changes nothing about a message it took`() {
        for (script in listOf(Script(quit = null), Script(quit = "421 closing"), Script(quit = null, resetAtQuit = true))) {
            Server(script).use { server ->
                sendOnce(mailer(server.port))
                send(mailer(server.port))
                assertEquals(2, server.received.size)
            }
        }
    }

    @Test
    fun `a server that takes the message is simply taken at its word`() {
        Server(Script()).use { server ->
            sendOnce(mailer(server.port))
            assertEquals(1, server.received.size)
            assertTrue(server.received.single().isNotBlank())
        }
    }
}
