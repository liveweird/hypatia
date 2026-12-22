package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.RedisScan
import ch.nokillswit.connectors.RedisSettings
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.security.cert.X509Certificate
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/** What a Redis writes, as bytes: a test that plays a server that is not one writes its own. */
object Reply {
    fun simple(text: String) = "+$text\r\n".toByteArray()

    fun failure(text: String) = "-$text\r\n".toByteArray()

    fun number(value: Long) = ":$value\r\n".toByteArray()

    fun bulk(text: String) = bulk(text.toByteArray())

    fun bulk(bytes: ByteArray) = "$${bytes.size}\r\n".toByteArray() + bytes + "\r\n".toByteArray()

    fun array(vararg items: ByteArray) = "*${items.size}\r\n".toByteArray() + items.fold(ByteArray(0)) { all, item -> all + item }

    val NIL = "$-1\r\n".toByteArray()
}

/**
 * Speaks as much of Redis as an import takes, and then whatever a test has it say: [answer] gets each command (the name in capitals
 * first) and returns what to write, or null for what an honest server would say. One connection. With a [certificate] it does TLS with
 * it. `received` holds every command the client sent, passwords included (it is a test): a test that says that something never went
 * to a server looks there.
 */
class FakeRedisServer(
    private val certificate: HeldCertificate? = null,
    private val answer: FakeRedisServer.(List<String>) -> ByteArray? = { null },
) : AutoCloseable {
    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private lateinit var output: OutputStream

    @Volatile
    var sentBytes = 0L
        private set

    /** Whether a client got through TLS. */
    @Volatile
    var encrypted = false
        private set

    @Volatile
    var connections = 0
        private set

    val received: MutableList<List<String>> = CopyOnWriteArrayList()

    init {
        thread(isDaemon = true) {
            while (!listener.isClosed) {
                val socket = runCatching { listener.accept() }.getOrNull() ?: break
                connections++
                thread(isDaemon = true) { runCatching { socket.use { serve(it) } } }
            }
        }
    }

    val port: Int get() = listener.localPort

    fun target(
        tls: TlsMode = if (certificate == null) TlsMode.DISABLED else TlsMode.REQUIRED,
        permitted: Boolean = true,
        host: String = "127.0.0.1",
        username: String = "default",
        password: String = PASSWORD,
        trusted: List<X509Certificate> = emptyList(),
        scanMaxKeys: Int = RedisScan.DEFAULT_KEYS,
        scanMaxSeconds: Int = RedisScan.DEFAULT_SECONDS,
        schemas: List<String> = emptyList(),
        known: Map<String, Set<String>> = emptyMap(),
    ) = ConnectionTarget(
        host, listener.localPort, "0", username, password, tls, schemas, permitted, trusted,
        RedisSettings(scanMaxKeys, scanMaxSeconds, known),
    )

    override fun close() = listener.close()

    private fun serve(socket: java.net.Socket) {
        val input: DataInputStream
        if (certificate == null) {
            input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            output = BufferedOutputStream(socket.getOutputStream())
        } else {
            val context = HandshakeCertificates.Builder().heldCertificate(certificate).build().sslContext()
            val tls = context.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket
            tls.useClientMode = false
            tls.startHandshake()
            encrypted = true
            input = DataInputStream(BufferedInputStream(tls.inputStream))
            output = BufferedOutputStream(tls.outputStream)
        }
        while (true) {
            val command = readCommand(input)
            received += command
            write(answer(command) ?: honest(command))
        }
    }

    /** Writes [bytes] and sends them on their way; a client that has gone away ends the connection. */
    fun write(bytes: ByteArray) {
        output.write(bytes)
        output.flush()
        sentBytes += bytes.size
    }

    private fun readCommand(input: DataInputStream): List<String> {
        check(input.read() == '*'.code)
        val count = readLine(input).toInt()
        return List(count) {
            check(input.read() == '$'.code)
            val length = readLine(input).toInt()
            ByteArray(length).also(input::readFully).also { readLine(input) }.toString(Charsets.UTF_8)
        }
    }

    private fun readLine(input: DataInputStream): String {
        val text = StringBuilder()
        while (true) {
            val next = input.read()
            check(next >= 0)
            if (next == '\r'.code) break
            text.append(next.toChar())
        }
        input.read()
        return text.toString()
    }

    private fun honest(command: List<String>): ByteArray = when (command.first().uppercase()) {
        "AUTH" -> Reply.simple("OK")
        "PING" -> Reply.simple("PONG")
        "INFO" -> Reply.bulk(
            if (command.getOrNull(1) == "keyspace") "# Keyspace\r\ndb0:keys=3,expires=0,avg_ttl=0\r\n"
            else "# Server\r\nredis_version:7.2.4\r\nredis_mode:standalone\r\n",
        )
        "SELECT" -> Reply.simple("OK")
        "SCAN" -> Reply.array(Reply.bulk("0"), Reply.array(Reply.bulk("a:1"), Reply.bulk("a:2"), Reply.bulk("a:3")))
        "TYPE" -> Reply.simple("string")
        "PTTL" -> Reply.number(-1)
        "HRANDFIELD" -> Reply.array()
        else -> Reply.failure("ERR unknown command")
    }

    companion object {
        const val PASSWORD = "redis-secret; ok?&="

        /** A certificate of its own, as a server in a company has; the client is told to trust it or it is not. */
        val ownCertificate: HeldCertificate by lazy {
            HeldCertificate.Builder().commonName("127.0.0.1").addSubjectAlternativeName("127.0.0.1").build()
        }
    }
}
