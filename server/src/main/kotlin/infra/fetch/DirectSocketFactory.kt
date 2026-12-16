package ch.nokillswit.infra.fetch

import java.net.InetAddress
import java.net.Proxy
import java.net.Socket
import java.net.SocketException
import javax.net.SocketFactory

/** Unconnected sockets that never consult the JVM's SOCKS proxy selector, so an outbound client connects where it says it does. */
internal object DirectSocketFactory : SocketFactory() {
    override fun createSocket(): Socket = Socket(Proxy.NO_PROXY)

    override fun createSocket(host: String, port: Int): Socket = unsupported()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int): Socket = unsupported()

    override fun createSocket(host: InetAddress, port: Int, localHost: InetAddress, localPort: Int): Socket = unsupported()

    private fun unsupported(): Socket = throw SocketException("connected socket creation is disabled")
}
