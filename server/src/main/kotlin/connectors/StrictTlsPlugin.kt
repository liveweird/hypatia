package ch.nokillswit.connectors

import java.security.KeyStore
import javax.net.ssl.KeyManager
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.HostAddress
import org.mariadb.jdbc.export.ExceptionFactory
import org.mariadb.jdbc.plugin.tls.main.DefaultTlsSocketPlugin

/**
 * What `TlsMode.VERIFIED` means to MariaDB's driver: the certificate has to lead to one the JVM trusts, or there is no connection. The
 * driver's default is to go on with any certificate and let the server prove later that it knows the password, which it would be sent
 * a proof of by then. `deferCertificateValidation` turns that off too; this class does not depend on it. Found by the driver through
 * `META-INF/services`.
 */
class StrictTlsPlugin : DefaultTlsSocketPlugin() {
    override fun type(): String = TYPE

    override fun getTrustManager(conf: Configuration, exceptionFactory: ExceptionFactory, hostAddress: HostAddress): Array<TrustManager> =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(null as KeyStore?) }.trustManagers

    /** Hypatia signs in with a password, never with a certificate this JVM happens to have. */
    override fun getKeyManager(conf: Configuration, exceptionFactory: ExceptionFactory): Array<KeyManager> = emptyArray()

    companion object {
        const val TYPE = "hypatia-strict"
    }
}
