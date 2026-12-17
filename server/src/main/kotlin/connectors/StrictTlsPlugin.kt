package ch.nokillswit.connectors

import java.sql.SQLException
import javax.net.ssl.KeyManager
import javax.net.ssl.TrustManager
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.HostAddress
import org.mariadb.jdbc.export.ExceptionFactory
import org.mariadb.jdbc.plugin.tls.main.DefaultTlsSocketPlugin

/**
 * What `TlsMode.VERIFIED` means to MariaDB's driver: [ServerTrust] judges the certificate, or there is no connection. The driver's
 * default is to go on with any certificate and let the server prove later that it knows the password, which it would be sent a proof
 * of by then. `deferCertificateValidation` turns that off too; this class does not depend on it. Found by the driver through
 * `META-INF/services`.
 *
 * What [ServerTrust] is told to trust comes in an option the driver does not know (it keeps those in `nonMappedOptions`), as the one
 * text [ServerTrust.handOver] writes: never a path or a URL, which the driver's own `serverSslCert` would open. A connection without
 * that option gets no connection at all, not the JVM's trust.
 */
class StrictTlsPlugin : DefaultTlsSocketPlugin() {
    override fun type(): String = TYPE

    override fun getTrustManager(conf: Configuration, exceptionFactory: ExceptionFactory, hostAddress: HostAddress): Array<TrustManager> {
        val trust = try {
            ServerTrust.fromHandOver(conf.nonMappedOptions().getProperty(TRUSTED))
        } catch (_: IllegalArgumentException) {
            // No connection, rather than the JVM's trust for a connection that was meant to have its own.
            throw SQLException("The certificates to trust did not arrive")
        }
        return arrayOf(trust.manager)
    }

    /** Hypatia signs in with a password, never with a certificate this JVM happens to have. */
    override fun getKeyManager(conf: Configuration, exceptionFactory: ExceptionFactory): Array<KeyManager> = emptyArray()

    companion object {
        const val TYPE = "hypatia-strict"

        /** The option that carries [ServerTrust.handOver]. The driver ignores an option it does not know and keeps it as given. */
        const val TRUSTED = "hypatiaTrusted"
    }
}
