package ch.nokillswit

import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.driverHost
import ch.nokillswit.connectors.refusedItsHostName
import java.util.concurrent.CopyOnWriteArrayList
import java.util.logging.Handler
import java.util.logging.LogRecord
import java.util.logging.Logger
import org.postgresql.util.PSQLException
import org.postgresql.util.PSQLState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `TlsMode.VERIFIED` of [PostgresConnector] against a server that speaks PostgreSQL's way into TLS and shows a certificate of a chosen
 * kind, and records what arrives. A refused certificate gets nothing of the account, and the failure says what is wrong with it.
 */
class PostgresVerifiedTlsTest {
    private val connector = PostgresConnector()
    private val password = "pg-secret-that-must-not-leave"

    private fun target(server: FakeTlsServer, host: String = "127.0.0.1") =
        ConnectionTarget(host, server.port, "x", "reader", password, TlsMode.VERIFIED, emptyList(), false)

    /** What the driver writes through `java.util.logging`, which nothing here bridges: it ends up on stderr. */
    private inline fun <T> recordingDriverLog(block: (List<String>) -> T): T {
        val records = CopyOnWriteArrayList<String>()
        val handler = object : Handler() {
            override fun publish(record: LogRecord) {
                records += "${record.loggerName}: ${record.level} ${record.message}"
            }

            override fun flush() = Unit

            override fun close() = Unit
        }
        val root = Logger.getLogger("")
        root.addHandler(handler)
        try {
            return block(records)
        } finally {
            root.removeHandler(handler)
        }
    }

    private fun refusedWith(server: FakeTlsServer, host: String = "127.0.0.1"): ConnectorException =
        assertFailsWith<ConnectorException> { connector.test(target(server, host)) }

    /**
     * What a server that is let through by `ServerTrust` and refused by the driver's own check of the name is. The JDK takes `localhost.`
     * for `localhost` and the driver compares the two as they are: the second check of the name is the only one that sees it. The host
     * is one that [TestNameResolver] knows, because not every resolver does.
     */
    private fun <T> behindADot(block: (FakeTlsServer) -> T): T {
        val root = TestCertificates.authority()
        val forLocalhost = TestCertificates.server("localhost", issuer = root)
        return withJvmTrust(root.certificate) {
            FakeTlsServer(TestCertificates.serving(forLocalhost), speaksPostgres = true).use(block)
        }
    }

    private fun FakeTlsServer.assertNothingCame(): FakeTlsServer.Outcome = next().also {
        assertEquals(8, it.beforeTls.size, "what the driver sent before TLS: its request for it")
        assertEquals(0, it.insideTls.size, "something came inside TLS to a server that was refused")
    }

    @Test
    fun `a certificate of a trusted authority for another name is another host and nothing is sent after it`() {
        val root = TestCertificates.authority()
        val elsewhere = TestCertificates.server("other.internal", issuer = root)
        withJvmTrust(root.certificate) {
            FakeTlsServer(TestCertificates.serving(elsewhere), speaksPostgres = true).use { server ->
                val failure = refusedWith(server)
                assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, failure.problem)
                server.assertNothingCame()
                assertFalse(password in failure.message.orEmpty() + failure.detail.orEmpty())
            }
        }
    }

    /** The driver words its refusal of a name through `java.util.logging`, which nothing here reads: the host name ends up on stderr. */
    @Test
    fun `the driver writes no log of a name it refused`() {
        recordingDriverLog { log ->
            behindADot { server ->
                assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, refusedWith(server, TestNameResolver.TRAILING_DOT).problem)
                server.next()
            }
            assertEquals(emptyList(), log, "the driver wrote its refusal, with the name of the host, where nothing reads it")
        }
    }

    @Test
    fun `a certificate nobody vouches for is not trusted and nothing is sent after it`() {
        val stranger = TestCertificates.server("127.0.0.1", issuer = TestCertificates.authority("stranger"))
        FakeTlsServer(TestCertificates.serving(stranger), speaksPostgres = true).use { server ->
            assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, refusedWith(server).problem)
            server.assertNothingCame()
        }
    }

    @Test
    fun `an expired certificate is expired and nothing is sent after it`() {
        val root = TestCertificates.authority()
        val expired = TestCertificates.server("127.0.0.1", issuer = root, dates = TestCertificates.expired())
        withJvmTrust(root.certificate) {
            FakeTlsServer(TestCertificates.serving(expired), speaksPostgres = true).use { server ->
                assertEquals(ConnectionProblem.CERTIFICATE_EXPIRED, refusedWith(server).problem)
                server.assertNothingCame()
            }
        }
    }

    /** The canary: a certificate that is right goes on to the startup message, so that the tests above can see what would have left. */
    @Test
    fun `a certificate of a trusted authority for the host is gone on from, and the account is named inside TLS`() {
        val root = TestCertificates.authority()
        val right = TestCertificates.server("127.0.0.1", issuer = root)
        withJvmTrust(root.certificate) {
            FakeTlsServer(TestCertificates.serving(right), speaksPostgres = true).use { server ->
                // What it says next is not PostgreSQL's, so this fails, after the account was named.
                runCatching { connector.test(target(server)) }
                val outcome = server.next()
                assertTrue(outcome.handshaken)
                assertTrue("reader" in outcome.insideTls.decodeToString(), "the client did not go on")
            }
        }
    }

    /**
     * The driver's own check of the name, after the handshake: where ServerTrust let a certificate through and the driver did not. It is
     * also the proof that the connection asks for `verify-full` and not only `verify-ca`, which checks the certificate and no name.
     */
    @Test
    fun `the driver's own refusal of a host name is another host, and nothing is sent after it`() {
        behindADot { server ->
            val failure = refusedWith(server, TestNameResolver.TRAILING_DOT)
            assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, failure.problem)
            server.assertNothingCame()
            assertFalse(password in failure.message.orEmpty() + failure.detail.orEmpty())
            // The sentence as the driver wrote it, and then what is not that sentence.
            val driver = failure.cause as PSQLException
            val host = TestNameResolver.TRAILING_DOT
            assertTrue(driver.refusedItsHostName(host), "${driver.message}")
            assertFalse(driver.refusedItsHostName("other.internal"))
            assertFalse(PSQLException(driver.message, PSQLState.CONNECTION_REJECTED).refusedItsHostName(host))
            assertFalse(PSQLException(driver.message, PSQLState.CONNECTION_FAILURE, java.io.IOException("x")).refusedItsHostName(host))
            assertFalse(PSQLException("${driver.message} And more.", PSQLState.CONNECTION_FAILURE).refusedItsHostName(host))
            assertFalse(PSQLException(driver.message?.dropLast(1), PSQLState.CONNECTION_FAILURE).refusedItsHostName(host))
        }
    }

    /** A name the JDK calls illegal, which the host syntax allows and worked before: the path is proven, and then the name is read. */
    @Test
    fun `a host with an underscore is gone on to when the certificate carries it, and not when it does not`() {
        val root = TestCertificates.authority()
        withJvmTrust(root.certificate) {
            for ((host, names) in listOf(
                TestNameResolver.UNDERSCORE to listOf("my_db"),
                TestNameResolver.UNDERSCORE_DOMAIN to listOf("my_db.internal"),
                TestNameResolver.UNDERSCORE_SUB to listOf("*.db.internal"),
            )) {
                val right = TestCertificates.server(*names.toTypedArray(), issuer = root)
                FakeTlsServer(TestCertificates.serving(right), speaksPostgres = true).use { server ->
                    runCatching { connector.test(target(server, host)) }
                    val outcome = server.next()
                    assertTrue(outcome.handshaken, host)
                    assertTrue("reader" in outcome.insideTls.decodeToString(), "the client did not go on to $host")
                }
            }
            val refused = mapOf(
                "other_db" to TestCertificates.server("other_db", issuer = root),
                "only a common name" to TestCertificates.server(issuer = root, subject = "my_db"),
                "a wildcard of one label" to TestCertificates.server("*.internal", issuer = root),
            )
            for ((way, certificate) in refused) {
                FakeTlsServer(TestCertificates.serving(certificate), speaksPostgres = true).use { server ->
                    assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, refusedWith(server, "my_db.internal").problem, way)
                    server.assertNothingCame()
                }
            }
        }
    }

    @Test
    fun `an address that the certificate has only as its common name is another host, and nothing is sent after it`() {
        val root = TestCertificates.authority()
        val onlyCommonName = TestCertificates.server(issuer = root, subject = "127.0.0.1")
        withJvmTrust(root.certificate) {
            FakeTlsServer(TestCertificates.serving(onlyCommonName), speaksPostgres = true).use { server ->
                assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, refusedWith(server).problem)
                server.assertNothingCame()
            }
        }
    }

    @Test
    fun `an IPv6 address is the certificate's in whatever form it is written, and another one is another host`() {
        assertEquals(listOf("0:0:0:0:0:0:0:1", "db.internal", "10.0.0.1"), listOf("::1", "db.internal", "10.0.0.1").map(::driverHost))
        val root = TestCertificates.authority()
        withJvmTrust(root.certificate) {
            val right = TestCertificates.serving(TestCertificates.server("::1", issuer = root))
            FakeTlsServer(right, speaksPostgres = true, address = "::1").use { server ->
                runCatching { connector.test(target(server, "::1")) }
                assertTrue(server.next().insideTls.isNotEmpty(), "the right certificate was not gone on from")
            }
            val elsewhere = TestCertificates.serving(TestCertificates.server("::2", issuer = root))
            FakeTlsServer(elsewhere, speaksPostgres = true, address = "::1").use { server ->
                assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, refusedWith(server, "::1").problem)
                server.assertNothingCame()
            }
        }
    }
}
