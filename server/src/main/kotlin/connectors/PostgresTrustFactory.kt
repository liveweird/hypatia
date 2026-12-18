package ch.nokillswit.connectors

import java.net.InetAddress
import java.net.Socket
import java.security.SecureRandom
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory

/**
 * What PostgreSQL's driver is given as `sslfactory` for `TlsMode.VERIFIED`: it makes the factory itself, from this class's name and
 * the one text of `sslfactoryarg` ([ServerTrust.handOver]), and judges the server's certificate by [ServerTrust].
 *
 * **One constructor, and it takes one `String`.** The driver prefers a constructor that takes `Properties` over one that takes a
 * `String`, and would hand it every property of the connection, the password included; with none of those here it cannot. Nothing a
 * person typed reaches the driver as a path or a URL either: the driver's own factories open `file:`, `classpath:`, `env:` and `sys:`.
 * An argument that is not what [ServerTrust.handOver] writes is refused, never read as "the JVM's trust".
 *
 * What comes in through a socket it made is guarded ([ServerMessageGuard]), as with every factory of [PostgresTlsSocketFactory].
 *
 * Found by the driver by name, so the class has to stay public and in this package.
 */
class PostgresTrustFactory(argument: String?) : PostgresTlsSocketFactory(ServerTrust.fromHandOver(argument).socketFactory())

/**
 * What PostgreSQL's driver is given as `sslfactory` for `TlsMode.REQUIRED`: encrypt and check nothing, as the driver's own
 * `sslmode=require` does, but looking at the chain so that a connection test can show it ([UncheckedCertificates]). **No constructor
 * but the one without arguments**, for the reason [PostgresTrustFactory] gives. Found by the driver by name.
 */
class PostgresUncheckedFactory :
    PostgresTlsSocketFactory(
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(UncheckedCertificates()), SecureRandom()) }.socketFactory,
    )

/**
 * A socket factory that makes what [inner] makes and installs the PostgreSQL guard on each socket ([guarded], `ServerMessageGuard`):
 * the one place where `VERIFIED` and `REQUIRED` are. Public because a driver finds its subclasses by name.
 */
abstract class PostgresTlsSocketFactory(private val inner: SSLSocketFactory) : SSLSocketFactory() {
    override fun createSocket(socket: Socket, host: String?, port: Int, autoClose: Boolean): Socket =
        inner.createSocket(socket, host, port, autoClose).guarded()

    override fun getDefaultCipherSuites(): Array<String> = inner.defaultCipherSuites

    override fun getSupportedCipherSuites(): Array<String> = inner.supportedCipherSuites

    override fun createSocket(host: String, port: Int): Socket = inner.createSocket(host, port).guarded()

    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        inner.createSocket(host, port, localHost, localPort).guarded()

    override fun createSocket(host: InetAddress, port: Int): Socket = inner.createSocket(host, port).guarded()

    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        inner.createSocket(address, port, localAddress, localPort).guarded()
}
