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
import kotlin.concurrent.thread

/**
 * Speaks as much of MySQL's protocol as signing in and a few statements take, and then whatever a test has it say: [answer] gets each
 * statement and returns true when it has answered it. One connection, without TLS.
 */
class FakeMySqlServer(private val answer: FakeMySqlServer.(statement: String) -> Boolean) : AutoCloseable {
    private val listener = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
    private lateinit var input: DataInputStream
    private lateinit var output: OutputStream
    private var sequence = 0

    @Volatile
    var sentBytes = 0L
        private set

    /** Everything the client sent, packet by packet. */
    val received: MutableList<String> = CopyOnWriteArrayList()

    init {
        thread(isDaemon = true) { runCatching { listener.accept().use(::serve) } }
    }

    fun target() = ConnectionTarget("127.0.0.1", listener.localPort, "x", "reader", PASSWORD, TlsMode.DISABLED, emptyList())

    override fun close() = listener.close()

    private fun serve(socket: Socket) {
        input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        output = BufferedOutputStream(socket.getOutputStream())
        send(greeting())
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
        write(byteArrayOf(CAPABILITIES.toByte(), (CAPABILITIES shr 8).toByte(), 45, 2, 0))
        write(byteArrayOf((CAPABILITIES shr 16).toByte(), (CAPABILITIES shr 24).toByte(), 21))
        write(ByteArray(10))
        write("123456789012\u0000mysql_native_password\u0000".toByteArray())
    }.toByteArray()

    companion object {
        const val PASSWORD = "fake-server-password"
        private const val VAR_STRING = 253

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
