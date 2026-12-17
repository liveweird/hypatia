package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate

/**
 * Speaks as much of MySQL's protocol as signing in and a few statements take, and then whatever a test has it say: [answer] gets each
 * statement and returns true when it has answered it. One connection. With [secure] it offers TLS, with a certificate of its own that
 * nobody vouches for, and goes on inside it; a client that does not ask for TLS gets nothing sensible from such a server. [plugin] is
 * the sign-in plugin it greets with (the greeting's scramble is 20 bytes, as every plugin but the clear ones wants). With [instead] the
 * first packet is that one, and not a greeting at all.
 */
class FakeMySqlServer(
    private val secure: Boolean = false,
    private val plugin: String = "mysql_native_password",
    private val instead: ByteArray? = null,
    /** What the server shows when it offers TLS: by default [ownCertificate], for 127.0.0.1 and nobody's else. */
    private val certificate: HeldCertificate = ownCertificate,
    private val answer: FakeMySqlServer.(statement: String) -> Boolean,
) : AutoCloseable {
    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private var sequence = 0

    /** Whether the client went on to TLS: a test of a secure server says so, or it proves nothing. */
    @Volatile
    var encrypted = false
        private set

    @Volatile
    var sentBytes = 0L
        private set

    /** What the client sent before TLS: its request for it, which says what the client can do and not who it is. Empty without TLS. */
    @Volatile
    var beforeTls = ByteArray(0)
        private set

    /** Everything the client sent, packet by packet. */
    val received: MutableList<String> = CopyOnWriteArrayList()

    init {
        thread(isDaemon = true) { runCatching { listener.accept().use(::serve) } }
    }

    val port: Int get() = listener.localPort

    fun target(tls: TlsMode = if (secure) TlsMode.REQUIRED else TlsMode.DISABLED, permitted: Boolean = false) =
        ConnectionTarget("127.0.0.1", listener.localPort, "x", "reader", PASSWORD, tls, emptyList(), permitted)

    override fun close() = listener.close()

    private fun serve(socket: Socket) {
        output = BufferedOutputStream(socket.getOutputStream())
        send(instead ?: greeting())
        if (secure) {
            output.flush()
            // Straight from the socket: the client starts the TLS handshake right behind its request, and a buffer would swallow it.
            beforeTls = ByteArray(SSL_REQUEST_BYTES).also { DataInputStream(socket.getInputStream()).readFully(it) }
            val context = HandshakeCertificates.Builder().heldCertificate(certificate).build().sslContext()
            val tls = context.socketFactory.createSocket(socket, null, socket.port, true) as SSLSocket
            tls.useClientMode = false
            tls.startHandshake()
            encrypted = true
            input = DataInputStream(BufferedInputStream(tls.inputStream))
            output = BufferedOutputStream(tls.outputStream)
        } else {
            input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        }
        receive()
        if (!answer("")) ok()
        while (true) {
            val statement = receive().drop(1)
            if (answer(statement)) continue
            when {
                "version()" in statement -> result("v", "8.4.0")
                statement.startsWith("SELECT") -> result("name")
                else -> ok()
            }
        }
    }

    /** Waits for the next packet, with everything said so far on its way. */
    fun receive(): String {
        output.flush()
        val length = input.readUnsignedByte() or (input.readUnsignedByte() shl 8) or (input.readUnsignedByte() shl 16)
        sequence = input.readUnsignedByte() + 1
        return ByteArray(length).also(input::readFully).toString(Charsets.ISO_8859_1).also { received += it }
    }

    fun send(vararg bytes: Int) = send(ByteArray(bytes.size) { bytes[it].toByte() })

    fun send(packet: ByteArray) {
        output.write(byteArrayOf(packet.size.toByte(), (packet.size shr 8).toByte(), (packet.size shr 16).toByte(), sequence++.toByte()))
        output.write(packet)
        sentBytes += packet.size + 4
    }

    fun ok() = send(0, 0, 0, 2, 0, 0, 0)

    /** What a server answers with when it refuses: the code, the five characters of the state and its own words. */
    fun error(code: Int, state: String, text: String) =
        send(byteArrayOf(0xFF.toByte(), code.toByte(), (code shr 8).toByte(), '#'.code.toByte()) + state.toByteArray() + text.toByteArray())

    /** Takes the client in and tells it to go on to [url] instead, the way MariaDB does. */
    fun redirect(url: String) {
        fun sized(bytes: ByteArray) = byteArrayOf(bytes.size.toByte()) + bytes
        val variable = sized("redirect_url".toByteArray()) + sized(url.toByteArray())
        send(byteArrayOf(0, 0, 0, 2, STATE_CHANGED, 0, 0, 0) + sized(byteArrayOf(0) + sized(variable)))
    }

    fun end(more: Boolean = false) = send(0xFE, 0, 0, if (more) 2 or 8 else 2, 0, 0, 0)

    fun column(name: String) = send(
        ByteArrayOutputStream().apply {
            write(ByteArray(4))
            write(name.length)
            write(name.toByteArray())
            write(byteArrayOf(0, 0x0C, 45, 0, 0, 0, 0, 0, VAR_STRING.toByte(), 0, 0, 0, 0, 0))
        }.toByteArray(),
    )

    fun row(value: String) = send(byteArrayOf(value.length.toByte()) + value.toByteArray())

    fun result(column: String, vararg rows: String) {
        send(1)
        column(column)
        rows.forEach(::row)
        end()
    }

    private fun greeting() = ByteArrayOutputStream().apply {
        write(10)
        write("8.4.0\u0000".toByteArray())
        write(byteArrayOf(1, 0, 0, 0))
        write("12345678\u0000".toByteArray())
        val capabilities = if (secure) CAPABILITIES or SSL else CAPABILITIES
        write(byteArrayOf(capabilities.toByte(), (capabilities shr 8).toByte(), 45, 2, 0))
        write(byteArrayOf((capabilities shr 16).toByte(), (capabilities shr 24).toByte(), 21))
        write(ByteArray(10))
        write("123456789012\u0000$plugin\u0000".toByteArray())
    }.toByteArray()

    companion object {
        const val PASSWORD = "fake-server-password"
        private const val VAR_STRING = 253

        /** The client's request for TLS: a packet's header and the 32 bytes of what the client can do. */
        private const val SSL_REQUEST_BYTES = 36
        private const val SSL = 1 shl 11

        /** A certificate of its own, as a server in a company has; the client is told to trust it or it is not. */
        val ownCertificate: HeldCertificate by lazy {
            HeldCertificate.Builder().commonName("127.0.0.1").addSubjectAlternativeName("127.0.0.1").build()
        }

        /** In the upper half of the status: what follows says how the session changed. */
        private const val STATE_CHANGED: Byte = 0x40

        /**
         * Long password, transactions, protocol 4.1, secure sign-in, several results, sign-in plugins, changes of the session,
         * no EOF packets, local files.
         */
        private const val CAPABILITIES =
            1 or (1 shl 7) or (1 shl 9) or (1 shl 13) or (1 shl 15) or (1 shl 17) or (1 shl 19) or (1 shl 23) or (1 shl 24)
    }
}
