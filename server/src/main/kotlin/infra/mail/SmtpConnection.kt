package ch.nokillswit.infra.mail

import jakarta.mail.MessagingException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.nio.channels.SocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import javax.net.ssl.SSLSocketFactory

/** What is read from a mail server over one connection, far more than an honest one sends. */
private const val MAX_SERVER_BYTES = 256L * 1024

/**
 * What one connection to a mail server may cost: the time until [expire] and [MAX_SERVER_BYTES] read from it. The socket timeouts
 * are for one read or write each, so a server that goes on sending, however slowly, never runs into them, and Angus reads the lines
 * of an answer until the last one into one buffer. So the sockets are made here: they count what is read from them, under TLS, and
 * can be closed from another thread, which `Transport.close` cannot do (it waits for `connect` and `sendMessage`).
 */
internal class SmtpConnection {
    @Volatile
    private var timeUp = false

    @Volatile
    private var tooMuch = false
    private val read = AtomicLong()
    private val sockets = CopyOnWriteArrayList<Socket>()

    /** Why this side ended the connection, or null where it did not. It takes the place of what the library made of it. */
    fun ended(): MessagingException? = when {
        tooMuch -> MessagingException("The mail server sent more than is read from it")
        timeUp -> MessagingException("The time for sending the mail ran out", SocketTimeoutException())
        else -> null
    }

    /** Closes the connection, and whatever is opened for it afterwards. */
    fun expire() {
        timeUp = true
        close()
    }

    private fun close() = sockets.forEach {
        try {
            it.close()
        } catch (_: IOException) {
            // Whoever reads or writes it learns of it there.
        }
    }

    private fun count(bytes: Long) {
        if (bytes > 0 && read.addAndGet(bytes) > MAX_SERVER_BYTES) {
            tooMuch = true
            close()
            throw IOException("The mail server sent more than is read from it")
        }
    }

    private fun metered(socket: Socket): Socket {
        sockets += socket
        if (timeUp) close()
        return MeteredSocket(socket)
    }

    /** For a connection that starts in the clear (`mail.smtp.socketFactory`): Angus asks it for an unconnected socket. */
    val plain: SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket = metered(Socket())

        override fun createSocket(host: String?, port: Int): Socket = notAsked()

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = notAsked()

        override fun createSocket(host: InetAddress?, port: Int): Socket = notAsked()

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = notAsked()
    }

    /**
     * For TLS (`mail.smtp.ssl.socketFactory`), which [delegate] does, layered over a connected socket. With TLS from the start
     * ([implicit]) Angus makes that socket itself, so it is metered here; after `STARTTLS` it is one that [plain] made.
     */
    fun tls(delegate: SSLSocketFactory, implicit: Boolean): SSLSocketFactory = object : SSLSocketFactory() {
        override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
            delegate.createSocket(if (implicit) metered(socket) else socket, host, port, autoClose)

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites

        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites

        override fun createSocket(host: String?, port: Int): Socket = notAsked()

        override fun createSocket(host: String?, port: Int, localHost: InetAddress?, localPort: Int): Socket = notAsked()

        override fun createSocket(host: InetAddress?, port: Int): Socket = notAsked()

        override fun createSocket(address: InetAddress?, port: Int, localAddress: InetAddress?, localPort: Int): Socket = notAsked()
    }

    /** The sockets that would connect by themselves, and so would not be metered: the library asks for none of them. */
    private fun notAsked(): Nothing = throw UnsupportedOperationException("A mail server is connected to by the mail library only")

    private inner class Counting(input: InputStream) : FilterInputStream(input) {
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
            super.read(buffer, offset, length).also { count(it.toLong()) }

        override fun skip(n: Long): Long = super.skip(n).also { count(it) }
    }

    /** [under] with what is read from it counted: every use of a socket by the library and by TLS goes to it. */
    private inner class MeteredSocket(private val under: Socket) : Socket() {
        override fun getInputStream(): InputStream = Counting(under.getInputStream())
        override fun getOutputStream(): OutputStream = under.getOutputStream()
        override fun connect(endpoint: SocketAddress?) = under.connect(endpoint)
        override fun connect(endpoint: SocketAddress?, timeout: Int) = under.connect(endpoint, timeout)
        override fun bind(bindpoint: SocketAddress?) = under.bind(bindpoint)
        override fun close() = under.close()
        override fun shutdownInput() = under.shutdownInput()
        override fun shutdownOutput() = under.shutdownOutput()
        override fun isConnected(): Boolean = under.isConnected
        override fun isBound(): Boolean = under.isBound
        override fun isClosed(): Boolean = under.isClosed
        override fun isInputShutdown(): Boolean = under.isInputShutdown
        override fun isOutputShutdown(): Boolean = under.isOutputShutdown
        override fun getInetAddress(): InetAddress? = under.inetAddress
        override fun getLocalAddress(): InetAddress = under.localAddress
        override fun getPort(): Int = under.port
        override fun getLocalPort(): Int = under.localPort
        override fun getRemoteSocketAddress(): SocketAddress? = under.remoteSocketAddress
        override fun getLocalSocketAddress(): SocketAddress? = under.localSocketAddress
        override fun getChannel(): SocketChannel? = under.channel
        override fun setSoTimeout(timeout: Int) = under.setSoTimeout(timeout)
        override fun getSoTimeout(): Int = under.soTimeout
        override fun setSoLinger(on: Boolean, linger: Int) = under.setSoLinger(on, linger)
        override fun getSoLinger(): Int = under.soLinger
        override fun setTcpNoDelay(on: Boolean) = under.setTcpNoDelay(on)
        override fun getTcpNoDelay(): Boolean = under.tcpNoDelay
    }
}
