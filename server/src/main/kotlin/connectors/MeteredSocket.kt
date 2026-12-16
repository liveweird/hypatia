package ch.nokillswit.connectors

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.util.ConfigurableSocketFactory

/** The server sent more than it was asked for, or than a schema can take. */
internal class TooMuchReceivedException(message: String) : IOException(message)

/** Connects where it is told, never through the JVM's SOCKS proxy, and stops reading after [limit] bytes over the whole connection. */
internal class MeteredSocket(private val limit: Long) : Socket(Proxy.NO_PROXY) {
    private var received = 0L

    override fun getInputStream(): InputStream = object : FilterInputStream(super.getInputStream()) {
        override fun read(): Int = super.read().also { if (it >= 0) count(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) count(it) }
    }

    private fun count(bytes: Int) {
        received += bytes
        if (received > limit) throw TooMuchReceivedException("More than $limit bytes")
    }
}

/** MariaDB's driver takes the name of a class and creates it itself; the limit comes to it as the option [RECEIVE_LIMIT]. */
class MeteredSocketFactory : ConfigurableSocketFactory() {
    private var limit = 0L

    override fun setConfiguration(conf: Configuration, host: String?) {
        limit = conf.nonMappedOptions().getProperty(RECEIVE_LIMIT).toLong()
    }

    override fun createSocket(): Socket = MeteredSocket(limit)

    override fun createSocket(host: String, port: Int): Socket = unsupported()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Socket = throw IOException("connected socket creation is disabled")

    internal companion object {
        const val RECEIVE_LIMIT = "hypatiaReceiveLimit"
    }
}
