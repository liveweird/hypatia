package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ClickHouseConnector
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.MySqlConnector
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.PresentedChain
import ch.nokillswit.connectors.RedisConnector
import ch.nokillswit.connectors.sha256
import java.security.cert.X509Certificate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okhttp3.tls.HeldCertificate

/**
 * What a connection test learns of the certificate a server presented: every connector, for both modes that use TLS, whatever the
 * handshake came to. The chain is only looked at, never judged or sent: what each mode decides is tested where it always was
 * (`ServerTrustTest`, `TrustedCertificatesConnectionTest`).
 */
class PresentedChainTest {
    /** What [block] makes the server present, however it ends: the handshake is all that matters here. */
    private fun presentedBy(block: () -> Unit): List<String> {
        val chain = PresentedChain()
        PresentedChain.listeningTo(chain) { runCatching(block) }
        return chain.certificates().map(X509Certificate::sha256)
    }

    private fun postgres(port: Int, tls: TlsMode, trusted: List<X509Certificate> = emptyList()) =
        ConnectionTarget("127.0.0.1", port, "x", "reader", "pg-secret", tls, emptyList(), false, trusted)

    @Test
    fun `PostgreSQL's chain is seen in both modes, the server's own certificate first, and is the same one that is refused`() {
        val root = TestCertificates.authority("root")
        val intermediate = TestCertificates.authority("intermediate", issuer = root)
        val leaf = TestCertificates.server("127.0.0.1", issuer = intermediate)
        val shown = listOf(leaf, intermediate).map { it.certificate.sha256() }
        for (tls in listOf(TlsMode.REQUIRED, TlsMode.VERIFIED)) {
            FakeTlsServer(TestCertificates.serving(leaf, intermediate), speaksPostgres = true).use { server ->
                assertEquals(shown, presentedBy { PostgresConnector().test(postgres(server.port, tls)) }, "$tls")
            }
        }
        // Where the connection trusts the authority, it is the same chain: a server that is let in shows it too.
        FakeTlsServer(TestCertificates.serving(leaf, intermediate), speaksPostgres = true).use { server ->
            val given = listOf(root.certificate)
            assertEquals(shown, presentedBy { PostgresConnector().test(postgres(server.port, TlsMode.VERIFIED, given)) })
        }
    }

    @Test
    fun `ClickHouse's certificate is seen in both modes, and where it is refused`() {
        ClickHouseStub(secure = true).use { stub ->
            val own = stub.certificate.certificate.sha256()
            for (tls in listOf(TlsMode.REQUIRED, TlsMode.VERIFIED)) {
                val target = ConnectionTarget("127.0.0.1", stub.port, "shop", "reader", "ch-secret", tls, emptyList(), true)
                assertEquals(listOf(own), presentedBy { ClickHouseConnector().test(target) }, "$tls")
            }
            val stranger = TestCertificates.server("127.0.0.1", subject = "stranger").certificate
            val refused = ConnectionTarget(
                "127.0.0.1", stub.port, "shop", "reader", "ch-secret", TlsMode.VERIFIED, emptyList(), false, listOf(stranger),
            )
            assertEquals(listOf(own), presentedBy { ClickHouseConnector().test(refused) }, "a chain nobody given vouches for")
        }
    }

    @Test
    fun `MySQL's and MariaDB's certificate is seen in both modes, inside the handshake that starts after the greeting`() {
        for (engine in listOf(DatabaseEngine.MYSQL, DatabaseEngine.MARIADB)) {
            for (tls in listOf(TlsMode.REQUIRED, TlsMode.VERIFIED)) {
                FakeMySqlServer(secure = true) { false }.use { server ->
                    val seen = presentedBy { MySqlConnector(engine).test(server.target(tls)) }
                    assertEquals(listOf(FakeMySqlServer.ownCertificate.certificate.sha256()), seen, "$engine $tls")
                }
            }
        }
    }

    @Test
    fun `Redis' certificate is seen in both modes, before AUTH goes anywhere`() {
        val own = TestCertificates.server("127.0.0.1")
        for (tls in listOf(TlsMode.REQUIRED, TlsMode.VERIFIED)) {
            FakeRedisServer(own).use { server ->
                val seen = presentedBy { RedisConnector().test(server.target(tls = tls, permitted = true)) }
                assertEquals(listOf(own.certificate.sha256()), seen, "$tls")
                // The server that nobody vouches for (VERIFIED) is never given the password.
                if (tls == TlsMode.VERIFIED) assertTrue(server.received.none { it.firstOrNull() == "AUTH" })
            }
        }
    }

    @Test
    fun `nobody listening records nothing, and a listener is gone with its block`() {
        assertNull(PresentedChain.current())
        val outer = PresentedChain()
        val inner = PresentedChain()
        PresentedChain.listeningTo(outer) {
            PresentedChain.listeningTo(inner) { assertEquals(inner, PresentedChain.current()) }
            assertEquals(outer, PresentedChain.current(), "the one that listened before listens again")
        }
        assertNull(PresentedChain.current())
        FakeTlsServer(TestCertificates.serving(TestCertificates.server("127.0.0.1")), speaksPostgres = true).use { server ->
            // An import has no listener: the handshake goes as before, and there is nobody to tell. One that listened and left (a
            // ThreadLocal that was not cleared would keep it) is told nothing either.
            val gone = PresentedChain()
            PresentedChain.listeningTo(gone) {}
            assertTrue(runCatching { PostgresConnector().test(postgres(server.port, TlsMode.REQUIRED)) }.isFailure)
            assertNull(PresentedChain.current())
            assertEquals(emptyList(), gone.certificates())
            assertFalse(gone.leftOut())
        }
    }

    @Test
    fun `a chain is kept as far as the JDK itself would read it, and the last handshake wins`() {
        val chain = PresentedChain()
        val many: List<HeldCertificate> = (1..12).map { TestCertificates.server("host$it.internal") }
        chain.record(many.map { it.certificate }.toTypedArray())
        assertEquals(many.take(10).map { it.certificate.sha256() }, chain.certificates().map(X509Certificate::sha256))
        val last = TestCertificates.server("last.internal").certificate
        chain.record(arrayOf(last))
        assertEquals(listOf(last.sha256()), chain.certificates().map(X509Certificate::sha256))
        chain.record(emptyArray())
        assertEquals(listOf(last.sha256()), chain.certificates().map(X509Certificate::sha256), "an empty chain says nothing")
    }

    /** A certificate of more than 8 KiB: a long list of names makes one, and Hypatia would not keep it as a trusted certificate. */
    private fun oversized(): HeldCertificate = TestCertificates.server(*Array(400) { "a-very-long-name-for-a-host-number-$it.internal" })

    @Test
    fun `a certificate too large to be trusted is left out and said to be, and the server's own leaves nothing behind it`() {
        val big = oversized()
        assertTrue(big.certificate.encoded.size > 8 * 1024, "the fixture has to be too large")
        val small = TestCertificates.server("small.internal").certificate
        val other = TestCertificates.server("other.internal").certificate

        val ownTooLarge = PresentedChain()
        ownTooLarge.record(arrayOf(big.certificate, small))
        assertEquals(emptyList(), ownTooLarge.certificates(), "the intermediate would look like the server's own")
        assertTrue(ownTooLarge.leftOut())

        val behindTooLarge = PresentedChain()
        behindTooLarge.record(arrayOf(small, big.certificate, other))
        assertEquals(listOf(small.sha256(), other.sha256()), behindTooLarge.certificates().map(X509Certificate::sha256))
        assertTrue(behindTooLarge.leftOut())

        val whole = PresentedChain()
        whole.record(arrayOf(small, other))
        assertFalse(whole.leftOut())

        val tooMany = PresentedChain()
        tooMany.record(Array(11) { TestCertificates.server("host$it.internal").certificate })
        assertEquals(10, tooMany.certificates().size)
        assertTrue(tooMany.leftOut())
    }

    @Test
    fun `a test of a server whose own certificate is too large shows no certificate and says so`() {
        val big = oversized()
        FakeTlsServer(TestCertificates.serving(big), speaksPostgres = true).use { server ->
            val chain = PresentedChain()
            PresentedChain.listeningTo(chain) {
                runCatching { PostgresConnector().test(postgres(server.port, TlsMode.REQUIRED)) }.isFailure
            }
            assertEquals(emptyList(), chain.certificates())
            assertTrue(chain.leftOut())
        }
    }
}
