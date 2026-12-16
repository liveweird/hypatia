package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.MeteredSocketFactory
import ch.nokillswit.connectors.MySqlConnector
import ch.nokillswit.connectors.StrictTlsPlugin
import org.mariadb.jdbc.Configuration
import org.mariadb.jdbc.export.SslMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * What MariaDB's driver makes of the options [MySqlConnector] sets. It puts one it does not know aside and goes on with its default, so a
 * release that renames one would take a protection away (`.claude/docs/security.md`) with nothing else to show for it.
 */
class MySqlDriverOptionsTest {
    private fun configured(tls: TlsMode): Configuration {
        val target = ConnectionTarget("db.example.test", 3307, "shop", "reader", "secret", tls, emptyList())
        return MySqlConnector(DatabaseEngine.MARIADB).configuration(target, MAX_BYTES)
    }

    @Test
    fun `the driver knows every option but the one for our own socket`() {
        for (tls in TlsMode.entries) {
            assertEquals<Map<*, *>>(mapOf(MeteredSocketFactory.RECEIVE_LIMIT to "$MAX_BYTES"), configured(tls).nonMappedOptions(), "$tls")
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
    fun `each mode of TLS is the driver's own, and only a checked server may ask for the password as it is`() {
        val proofs = "mysql_native_password,caching_sha2_password,client_ed25519,parsec"
        val expected = mapOf(
            TlsMode.DISABLED to Triple(SslMode.DISABLE, null, proofs),
            TlsMode.REQUIRED to Triple(SslMode.TRUST, null, proofs),
            TlsMode.VERIFIED to Triple(SslMode.VERIFY_FULL, StrictTlsPlugin.TYPE, "$proofs,mysql_clear_password,dialog"),
        )
        assertEquals(
            expected,
            TlsMode.entries.associateWith { tls -> with(configured(tls)) { Triple(sslMode(), tlsSocketType(), restrictedAuth()) } },
        )
        for (tls in TlsMode.entries) assertEquals(false, configured(tls).deferCertificateValidation(), "$tls")
    }

    private companion object {
        const val MAX_BYTES = 4096L
    }
}
