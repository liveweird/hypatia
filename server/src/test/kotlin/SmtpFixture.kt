package ch.nokillswit

import ch.nokillswit.infra.mail.MailEncryption
import ch.nokillswit.infra.mail.Mailer
import ch.nokillswit.infra.mail.SmtpMailer
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred

/** A mailer whose server takes no connection (port 1 is closed): every send fails fast. */
internal fun unreachableMailer(): Mailer = SmtpMailer(
    host = "127.0.0.1",
    port = 1,
    user = "",
    password = "",
    from = "hypatia@localhost",
    encryption = MailEncryption.NONE,
)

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
    /**
     * The command whose answer never ends: `GREETING`, a command, or `.` for the end of the message. Line after line as fast as it
     * is read, or one byte every [bytePauseMillis], so that no single read waits long.
     */
    val endlessAt: String? = null,
    val bytePauseMillis: Long = 0,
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

    /** What each `AUTH PLAIN` signed in with, as username and password with a colon between them. */
    val signIns = CopyOnWriteArrayList<String>()

    /** Completed when the server has read a message to its end. */
    val read = CompletableDeferred<Unit>()

    /** Completed when the server has a command that it leaves waiting (`stallAt`) or starts an answer without an end. */
    val stalled = CompletableDeferred<Unit>()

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

        fun say(line: String) = write("$line\r\n".toByteArray())

        fun write(bytes: ByteArray) {
            output.write(bytes)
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
        var wire = greeted(client) ?: return
        while (true) {
            val line = wire.read() ?: return
            val command = line.uppercase()
            commands += command.substringBefore(' ').substringBefore(':') + if (wire.encrypted) "+TLS" else ""
            if (script.stallAt != null && command.startsWith(script.stallAt)) stall()
            if (script.dropAt != null && command.startsWith(script.dropAt)) {
                if (script.resetAtDrop) client.setSoLinger(true, 0)
                return
            }
            wire = answer(client, wire, line) ?: return
        }
    }

    /** The connection once the server has said who it is, or null when that never ends. */
    private fun greeted(client: Socket): Wire? {
        val wire = if (implicitTls) secured(client, checkNotNull(tls)) else Wire(client)
        Thread.sleep(script.greetingDelayMillis)
        if (answeredForEver("GREETING", wire, "220")) return null
        wire.say(script.greeting)
        return wire
    }

    private fun stall() {
        stalled.complete(Unit)
        Thread.sleep(script.stallMillis)
    }

    /** Answers one command; the connection as it goes on, or null when it is over. */
    private fun answer(client: Socket, wire: Wire, line: String): Wire? {
        val command = line.uppercase()
        if (answeredForEver(command, wire, "250")) return null
        when {
            command.startsWith("EHLO") || command.startsWith("HELO") -> greet(wire)
            command.startsWith("STARTTLS") -> {
                val answer = script.startTls ?: "502 not offered"
                wire.say(answer)
                if (answer.startsWith("220")) return secured(client, checkNotNull(tls))
            }
            command.startsWith("AUTH") -> authenticate(wire, line)
            command.startsWith("MAIL") -> wire.say(script.mailFrom)
            command.startsWith("RCPT") -> wire.say(script.rcpt)
            command.startsWith("DATA") -> if (!take(client, wire)) return null
            command.startsWith("QUIT") -> {
                if (script.resetAtQuit) client.setSoLinger(true, 0)
                script.quit?.let(wire::say)
                return null
            }
            else -> wire.say("250 ok")
        }
        return wire
    }

    /** An answer of [code] that has no last line, written until the other side is gone, where the script asks for one [at]. */
    private fun answeredForEver(at: String, wire: Wire, code: String): Boolean {
        if (script.endlessAt == null || !at.startsWith(script.endlessAt)) return false
        val line = "$code-${"x".repeat(ENDLESS_LINE)}\r\n".toByteArray()
        stalled.complete(Unit)
        try {
            while (!socket.isClosed) {
                if (script.bytePauseMillis == 0L) {
                    wire.write(line)
                } else {
                    for (byte in line) {
                        wire.write(byteArrayOf(byte))
                        Thread.sleep(script.bytePauseMillis)
                    }
                }
            }
        } catch (_: IOException) {
            // The client closed the connection, which is what it is for.
        }
        return true
    }

    /** `AUTH PLAIN` carries an empty identity, the username and the password with a zero byte between them. */
    private fun authenticate(wire: Wire, line: String) {
        line.split(' ').getOrNull(2)?.let { response ->
            signIns += String(Base64.getDecoder().decode(response)).split('\u0000').drop(1).joinToString(":")
        }
        wire.say(script.auth ?: "502 not offered")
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
        read.complete(Unit)
        if (answeredForEver(".", wire, "250")) return false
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
        const val ENDLESS_LINE = 1_000
    }
}
