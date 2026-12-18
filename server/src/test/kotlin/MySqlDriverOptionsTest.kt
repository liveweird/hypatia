package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.MeteredSocketFactory
import ch.nokillswit.connectors.MySqlConnector
import ch.nokillswit.connectors.NativeFirstCredentialPlugin
import ch.nokillswit.connectors.ServerTrust
import ch.nokillswit.connectors.StrictTlsPlugin
import ch.nokillswit.connectors.UncheckedTlsPlugin
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.export.SslMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What MariaDB's driver makes of the options [MySqlConnector] sets. It puts one it does not know aside and goes on with its default, so a
 * release that renames one would take a protection away (`.claude/docs/security.md`) with nothing else to show for it.
 */
class MySqlDriverOptionsTest {
    private fun configured(tls: TlsMode, permitted: Boolean = false): Configuration {
        val target = ConnectionTarget("db.example.test", 3307, "shop", "reader", "secret", tls, emptyList(), permitted)
        return MySqlConnector(DatabaseEngine.MARIADB).configuration(target, MAX_BYTES)
    }

    /** Each is an option the driver keeps as given and ours reads: the limit of the socket, and, with a checked certificate, the trust. */
    @Test
    fun `the driver knows every option but the two that are ours`() {
        for (tls in TlsMode.entries) {
            val ours = mutableMapOf<String, String>(MeteredSocketFactory.RECEIVE_LIMIT to "$MAX_BYTES")
            if (tls == TlsMode.VERIFIED) ours[StrictTlsPlugin.TRUSTED] = "jvm"
            assertEquals<Map<*, *>>(ours, configured(tls).nonMappedOptions(), "$tls")
        }
    }

    @Test
    fun `the trust is the one text of ours and nothing a driver would open as a path or a URL`() {
        val text = configured(TlsMode.VERIFIED).nonMappedOptions().getProperty(StrictTlsPlugin.TRUSTED)
        assertEquals(ServerTrust.handOver(emptyList()), text)
        assertTrue(Regex("[A-Za-z0-9_.-]+").matches(text))
        // The driver's own way of being given a certificate is not used.
        with(configured(TlsMode.VERIFIED)) {
            assertNull(serverSslCert())
            assertNull(keyStore())
            assertNull(trustStore())
        }
    }

    @Test
    fun `whatever the mode, a server gets no file, sends nobody elsewhere and hands out no key`() {
        for (tls in TlsMode.entries) {
            with(configured(tls)) {
                assertEquals(false, allowLocalInfile(), "$tls")
                assertEquals(false, permitRedirect(), "$tls")
                assertEquals(false, allowPublicKeyRetrieval(), "$tls")
                assertEquals(false, fallbackToSystemKeyStore(), "$tls")
                assertEquals(false, permitNoResults(), "$tls")
            }
        }
    }

    @Test
    fun `the connection goes through our socket to one host, with limits on time and size`() = with(configured(TlsMode.DISABLED)) {
        assertEquals(listOf("db.example.test" to 3307), addresses().map { it.host to it.port })
        assertEquals("reader" to "secret", user() to password())
        assertEquals(MeteredSocketFactory::class.java.name, socketFactory())
        assertNull(pipe())
        assertNull(localSocket())
        assertEquals(10_000 to 15_000, connectTimeout() to socketTimeout())
        assertEquals(1024 * 1024 to 20, maxAllowedPacket() to maxAllowedColumns())
    }

    @Test
    fun `each mode of TLS is the driver's own, and only a checked server, or one allowed, may ask for the password as it is`() {
        val proofs = "mysql_native_password,client_ed25519,parsec"
        // Without TLS the driver itself stops what would send it, and MySQL's default way can only prove the password there.
        val withoutTls = "mysql_native_password,caching_sha2_password,client_ed25519,parsec"
        val handingOver = "mysql_native_password,caching_sha2_password,client_ed25519,parsec,mysql_clear_password,dialog"
        val expected = mapOf(
            (TlsMode.DISABLED to false) to Triple(SslMode.DISABLE, null, withoutTls),
            (TlsMode.DISABLED to true) to Triple(SslMode.DISABLE, null, withoutTls),
            (TlsMode.REQUIRED to false) to Triple(SslMode.TRUST, UncheckedTlsPlugin.TYPE, proofs),
            (TlsMode.REQUIRED to true) to Triple(SslMode.TRUST, UncheckedTlsPlugin.TYPE, handingOver),
            (TlsMode.VERIFIED to false) to Triple(SslMode.VERIFY_FULL, StrictTlsPlugin.TYPE, handingOver),
            (TlsMode.VERIFIED to true) to Triple(SslMode.VERIFY_FULL, StrictTlsPlugin.TYPE, handingOver),
        )
        assertEquals(
            expected,
            expected.keys.associateWith { (tls, permitted) ->
                with(configured(tls, permitted)) { Triple(sslMode(), tlsSocketType(), restrictedAuth()) }
            },
        )
        for (tls in TlsMode.entries) assertEquals(false, configured(tls).deferCertificateValidation(), "$tls")
    }

    /** What a server's greeting is answered with is ours only where nothing may be handed over: the driver would refuse MySQL 8's. */
    @Test
    fun `the greeting is answered with a proof of the native kind only where the password may not be handed over`() {
        for (tls in TlsMode.entries) for (permitted in listOf(false, true)) {
            val plugin = configured(tls, permitted).credentialPlugin()
            val expected = if (tls == TlsMode.REQUIRED && !permitted) NativeFirstCredentialPlugin.TYPE else null
            assertEquals(expected, plugin?.type(), "$tls $permitted")
            if (plugin != null) assertEquals("mysql_native_password", plugin.defaultAuthenticationPluginType())
        }
        with(configured(TlsMode.REQUIRED).credentialPlugin()!!.initialize(configured(TlsMode.REQUIRED), "reader", null).get()) {
            assertEquals("reader" to "secret", user() to password())
        }
    }

    private companion object {
        const val MAX_BYTES = 4096L
    }
}
