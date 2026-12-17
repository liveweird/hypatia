package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.MySqlConnector
import ch.nokillswit.connectors.StrictTlsPlugin
import java.sql.DriverManager
import java.sql.SQLException
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okhttp3.tls.HeldCertificate

/**
 * `TlsMode.VERIFIED` of [MySqlConnector] (MariaDB's driver) against a server that shows a certificate of a chosen kind. A refused one
 * gets nothing of the account, neither before TLS (the request for it names nobody) nor inside it.
 */
class MySqlVerifiedTlsTest {
    private val connector = MySqlConnector(DatabaseEngine.MYSQL)

    /** [certificate] is what the server shows; [trusted] is what the JVM trusts while [block] runs. */
    private fun <T> shown(certificate: HeldCertificate, vararg trusted: HeldCertificate, block: (FakeMySqlServer) -> T): T =
        withJvmTrust(*trusted.map { it.certificate }.toTypedArray()) {
            FakeMySqlServer(secure = true, certificate = certificate) { statement ->
                "SCHEMATA" in statement && run { result("name", "shop"); true }
            }.use(block)
        }

    private fun FakeMySqlServer.assertRefused(failure: ConnectorException, problem: ConnectionProblem) {
        assertEquals(problem, failure.problem, "${failure.cause}")
        assertEquals(36, beforeTls.size, "what the driver sent before TLS: its request for it")
        assertFalse("reader" in beforeTls.toString(Charsets.ISO_8859_1), "the user's name went before TLS")
        assertFalse(FakeMySqlServer.PASSWORD in beforeTls.toString(Charsets.ISO_8859_1))
        assertEquals(emptyList(), received, "something was sent inside TLS to a server that was refused")
        assertFalse(encrypted)
    }

    private fun FakeMySqlServer.test() = assertFailsWith<ConnectorException> { connector.test(target(tls = TlsMode.VERIFIED)) }

    @Test
    fun `a certificate nobody vouches for is not trusted and the account is not named`() {
        val stranger = TestCertificates.server("127.0.0.1", issuer = TestCertificates.authority("stranger"))
        val somebodyElse = TestCertificates.authority("somebody else")
        shown(stranger, somebodyElse) { server -> server.assertRefused(server.test(), ConnectionProblem.CERTIFICATE_NOT_TRUSTED) }
        // The certificate the fake has of its own is nobody's either.
        shown(FakeMySqlServer.ownCertificate, somebodyElse) { server ->
            server.assertRefused(server.test(), ConnectionProblem.CERTIFICATE_NOT_TRUSTED)
        }
    }

    @Test
    fun `a certificate of a trusted authority for another name is another host and the account is not named`() {
        val root = TestCertificates.authority()
        shown(TestCertificates.server("other.internal", issuer = root), root) { server ->
            server.assertRefused(server.test(), ConnectionProblem.CERTIFICATE_OTHER_HOST)
        }
    }

    @Test
    fun `an expired certificate is expired and the account is not named`() {
        val root = TestCertificates.authority()
        val expired = TestCertificates.server("127.0.0.1", issuer = root, dates = TestCertificates.expired())
        shown(expired, root) { server -> server.assertRefused(server.test(), ConnectionProblem.CERTIFICATE_EXPIRED) }
    }

    /** The canary: a certificate that is right goes on, and then the account is named inside TLS, which the tests above would have seen. */
    @Test
    fun `a certificate of a trusted authority for the host is gone on from`() {
        val root = TestCertificates.authority()
        val right = TestCertificates.server("127.0.0.1", issuer = root)
        shown(right, root) { server ->
            assertEquals(listOf("shop"), connector.test(server.target(tls = TlsMode.VERIFIED)).schemas)
            assertTrue(server.encrypted)
            assertTrue(server.received.any { "reader" in it }, "the client did not name itself")
        }
    }

    /** Text that did not arrive is no reason to fall back to what the JVM trusts: here it trusts the server, and still nobody is let in. */
    @Test
    fun `a connection that was not told what to trust is refused, though the JVM trusts the server`() {
        val root = TestCertificates.authority()
        val right = TestCertificates.server("127.0.0.1", issuer = root)
        // One server for each, because a fake takes one connection.
        fun attempt(trusted: String?): Pair<Result<*>, List<String>> = shown(right, root) { server ->
            val properties = Properties().apply {
                setProperty("user", "reader")
                setProperty("password", FakeMySqlServer.PASSWORD)
                setProperty("sslMode", "verify-full")
                setProperty("tlsSocketType", StrictTlsPlugin.TYPE)
                setProperty("deferCertificateValidation", "false")
                setProperty("connectTimeout", "10000")
                setProperty("socketTimeout", "10000")
                trusted?.let { setProperty(StrictTlsPlugin.TRUSTED, it) }
            }
            val result = runCatching { DriverManager.getConnection("jdbc:mariadb://127.0.0.1:${server.port}/", properties).close() }
            result to server.received.toList()
        }
        for (trusted in listOf(null, "", "garbage", "file:///etc/passwd")) {
            val (result, received) = attempt(trusted)
            assertTrue(result.exceptionOrNull() is SQLException, "let in with $trusted")
            assertEquals(emptyList(), received, "something was sent to a server that was never told whom to trust: $trusted")
        }
        // The control: told to trust the JVM's, the same server is let in.
        val (result, received) = attempt("jvm")
        assertTrue(result.isSuccess, "${result.exceptionOrNull()}")
        assertTrue(received.any { "reader" in it })
    }

    /**
     * MariaDB's driver names the server in the handshake with `SNIHostName`, which refuses an underscore, and throws before TLS starts:
     * no certificate is ever looked at, and what it throws is not even an `SQLException` (BACKLOG.md, "MySQL hosts with an underscore over
     * TLS"). When the driver learns to name such a host, this fails, and the item goes with it. Nothing is sent inside TLS meanwhile.
     */
    @Test
    fun `a host with an underscore ends before the driver starts TLS`() {
        val root = TestCertificates.authority()
        val right = TestCertificates.server("my_db", issuer = root)
        shown(right, root) { server ->
            val target = ConnectionTarget(
                TestNameResolver.UNDERSCORE, server.port, "x", "reader", FakeMySqlServer.PASSWORD, TlsMode.VERIFIED, emptyList(), false,
            )
            assertFailsWith<IllegalArgumentException> { connector.test(target) }
            assertEquals(emptyList(), server.received.toList(), "something was sent to a host the driver cannot name")
            assertFalse(server.encrypted)
        }
    }
}
