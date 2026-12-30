package ch.nokillswit

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/** How the scripted server answers; every command that is not named here is answered as a happy server would. */
class SmtpScript(
    val greeting: String = "220 localhost ready",
    val greetingDelayMillis: Long = 0,
    /** The answer to `STARTTLS`, which is offered when there is one and a certificate to do it with. */
    val startTls: String? = "220 ready",
    /** The command before whose answer the server waits for [stallMillis]. */
    val stallAt: String? = null,
    val stallMillis: Long = 0,
    /** The command at which the server drops the connection without an answer: closed, or reset with [resetAtDrop]. */
    val dropAt: String? = null,
    val resetAtDrop: Boolean = false,
    /** The answer to `AUTH PLAIN`, which is offered when there is one. */
    val auth: String? = null,
    val mailFrom: String = "250 ok",
    val rcpt: String = "250 ok",
    val endOfMessage: String = "250 queued",
    val endOfMessageDelayMillis: Long = 0,
    val resetAtEndOfMessage: Boolean = false,
    val closeAtEndOfMessage: Boolean = false,
    val quit: String? = "221 bye",
    val resetAtQuit: Boolean = false,
)

/**
 * A scripted SMTP server on a local socket, so that a test is the real protocol. With a [tls] context it has a certificate: TLS
 * from the start when [implicitTls], otherwise by `STARTTLS`. A thread for each connection, since the library connects a second time
 * after a refused sign-in while the first connection may still be stalling.
 */
class SmtpServer(
    private val script: SmtpScript = SmtpScript(),
    private val tls: SSLContext? = null,
    private val implicitTls: Boolean = false,
) : AutoCloseable {
    private val socket = ServerSocket(0)
    val port: Int get() = socket.localPort

    /** The message bodies the server had read to the end, whatever it answered. */
    val received = CopyOnWriteArrayList<String>()

    /** The first word of each command line, `+TLS` after it when it came over TLS. */
    val commands = CopyOnWriteArrayList<String>()

    /** How many connections were accepted. */
    val connections = CopyOnWriteArrayList<Int>()

    private val worker = thread(isDaemon = true) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                return@thread
            }
            connections += client.port
            thread(isDaemon = true) {
                try {
                    client.use(::serve)
                } catch (_: IOException) {
                    // A client that gave up, a refused certificate above all, is no concern of a script.
                }
            }
        }
    }

    /** The streams of a connection, which TLS replaces. */
    private class Wire(val socket: Socket) {
        private val input = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
        private val output = socket.getOutputStream()
        val encrypted = socket is SSLSocket

        fun read(): String? = input.readLine()

        fun say(line: String) {
            output.write("$line\r\n".toByteArray())
            output.flush()
        }
    }

    private fun secured(client: Socket, context: SSLContext): Wire {
        val secure = context.socketFactory.createSocket(client, null, client.port, true) as SSLSocket
        secure.useClientMode = false
        secure.startHandshake()
        return Wire(secure)
    }

    private fun serve(client: Socket) {
        client.soTimeout = READ_MILLIS
        var wire = if (implicitTls) secured(client, checkNotNull(tls)) else Wire(client)
        Thread.sleep(script.greetingDelayMillis)
        wire.say(script.greeting)
        while (true) {
            val line = wire.read() ?: return
            val command = line.uppercase()
            commands += command.substringBefore(' ').substringBefore(':') + if (wire.encrypted) "+TLS" else ""
            if (script.stallAt != null && command.startsWith(script.stallAt)) Thread.sleep(script.stallMillis)
            if (script.dropAt != null && command.startsWith(script.dropAt)) {
                if (script.resetAtDrop) client.setSoLinger(true, 0)
                return
            }
            when {
                command.startsWith("EHLO") || command.startsWith("HELO") -> greet(wire)
                command.startsWith("STARTTLS") -> {
                    val answer = script.startTls ?: "502 not offered"
                    wire.say(answer)
                    if (answer.startsWith("220")) wire = secured(client, checkNotNull(tls))
                }
                command.startsWith("AUTH") -> wire.say(script.auth ?: "502 not offered")
                command.startsWith("MAIL") -> wire.say(script.mailFrom)
                command.startsWith("RCPT") -> wire.say(script.rcpt)
                command.startsWith("DATA") -> if (!take(client, wire)) return
                command.startsWith("QUIT") -> {
                    if (script.resetAtQuit) client.setSoLinger(true, 0)
                    script.quit?.let(wire::say)
                    return
                }
                else -> wire.say("250 ok")
            }
        }
    }

    private fun greet(wire: Wire) {
        val offered = listOfNotNull(
            "STARTTLS".takeIf { tls != null && script.startTls != null && !wire.encrypted },
            "AUTH PLAIN".takeIf { script.auth != null },
        )
        val lines = listOf("localhost") + offered
        lines.forEachIndexed { index, line -> wire.say((if (index == lines.lastIndex) "250 " else "250-") + line) }
    }

    /** Reads the message and answers its end; false when the connection is over. */
    private fun take(client: Socket, wire: Wire): Boolean {
        wire.say("354 go ahead")
        val text = StringBuilder()
        while (true) {
            val row = wire.read() ?: return false
            if (row == ".") break
            text.appendLine(row)
        }
        received += text.toString()
        if (script.resetAtEndOfMessage) client.setSoLinger(true, 0)
        if (script.resetAtEndOfMessage || script.closeAtEndOfMessage) return false
        Thread.sleep(script.endOfMessageDelayMillis)
        wire.say(script.endOfMessage)
        return true
    }

    override fun close() {
        socket.close()
        worker.join(JOIN_MILLIS)
    }

    private companion object {
        const val READ_MILLIS = 10_000
        const val JOIN_MILLIS = 2_000L
    }
}
