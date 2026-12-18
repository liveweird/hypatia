package ch.nokillswit.connectors

import javax.net.ssl.KeyManager
import javax.net.ssl.TrustManager
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.HostAddress
import org.mariadb.jdbc.export.ExceptionFactory
import org.mariadb.jdbc.plugin.tls.main.DefaultTlsSocketPlugin

/**
 * What `TlsMode.REQUIRED` means to MariaDB's driver: encrypt and check nothing, as its `sslMode=trust` does, but through
 * [UncheckedCertificates], which hands the chain to a connection test ([PresentedChain]). Found by the driver through
 * `META-INF/services`, with the `sslMode=trust` it is used with; it judges nothing, so it is never used for `VERIFIED`.
 */
class UncheckedTlsPlugin : DefaultTlsSocketPlugin() {
    override fun type(): String = TYPE

    override fun getTrustManager(conf: Configuration, exceptionFactory: ExceptionFactory, hostAddress: HostAddress): Array<TrustManager> =
        arrayOf(UncheckedCertificates())

    /** Hypatia signs in with a password, never with a certificate this JVM happens to have. */
    override fun getKeyManager(conf: Configuration, exceptionFactory: ExceptionFactory): Array<KeyManager> = emptyArray()

    companion object {
        const val TYPE = "hypatia-unchecked"
    }
}
