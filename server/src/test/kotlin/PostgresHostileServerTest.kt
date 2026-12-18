package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Companion.notice
import ch.nokillswit.FakePostgresServer.Companion.notification
import ch.nokillswit.FakePostgresServer.Companion.parameter
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.MAX_UNASKED_MESSAGES
import ch.nokillswit.connectors.PostgresConnector
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [PostgresConnector] against a server that sends notices, notifications and parameters without end. The driver keeps each of them in
 * memory, so the connection is cut after [MAX_UNASKED_MESSAGES] and the import ends as too large, in words of Hypatia's, never in the
 * server's: a notice can quote the data it was raised over. A message that declares more than the driver reads of it would hide what
 * follows from the count, and ends it as well.
 */
class PostgresHostileServerTest {
    private companion object {
        const val TOO_MANY = "The server sent more than 1000 notices, notifications, changed parameters and errors"
        const val TOO_BIG = "The server sent a message of more than 16 KiB that is not a row"
        const val TOO_MUCH = "The server sent more than 1 MiB of notices, notifications, changed parameters and errors"
        const val TOO_MANY_VALUES = "The server sent a row of more than 32 values"
        const val TOO_BIG_VALUE = "The server sent a value of more than 4 MiB"
        const val TOO_MANY_ROWS = "The server sent more than 16 MiB of rows at once"
        const val NOT_POSTGRESQL = "The server sent a message that a PostgreSQL server does not send"
    }

    private val connector = PostgresConnector()
    private val canary = "canary-value-of-a-row"

    private fun refused(
        server: FakePostgresServer,
        tls: TlsMode = TlsMode.DISABLED,
        read: Boolean = false,
        problem: ConnectionProblem = ConnectionProblem.TOO_LARGE,
        detail: String = TOO_MANY,
    ) {
        val target = server.target(tls)
        val failure = assertFailsWith<ConnectorException> { if (read) connector.read(target) else connector.test(target) }
        assertEquals(problem, failure.problem, "${failure.cause}")
        assertEquals(detail, failure.detail)
        val said = generateSequence<Throwable>(failure) { it.cause }.flatMap { listOfNotNull(it.message, it.toString()) }.joinToString()
        assertFalse(canary in said, "the server's words are in the failure")
        assertFalse(FakePostgresServer.PASSWORD in said, "the password is in the failure")
        // Not the bytes the server could send, which the machine's network holds: that it did not go on for ever.
        assertTrue(server.sentBytes < 64L * 1024 * 1024, "the server could send ${server.sentBytes} bytes")
    }

    /** [first] and then notices without end: the first is a message that declares more than the driver will read of it. */
    private fun hidingBehind(
        first: ByteArray,
        problem: ConnectionProblem = ConnectionProblem.FAILED,
        detail: String = NOT_POSTGRESQL,
    ) {
        val said = AtomicBoolean()
        FakePostgresServer { if (said.getAndSet(true)) notice(canary) else first }.use { refused(it, problem = problem, detail = detail) }
    }

    @Test
    fun `endless notices in the answer to a statement end the import as too large, with TLS disabled`() =
        FakePostgresServer { notice(canary) }.use { refused(it) }

    @Test
    fun `endless notices of the smallest size end it too, which a limit of bytes would not`() =
        FakePostgresServer { FakePostgresServer.frame('N', ByteArray(1)) }.use { refused(it) }

    @Test
    fun `endless notices while the client signs in end it`() =
        FakePostgresServer(at = Moment.SIGN_IN) { notice(canary + "x".repeat(2_000)) }.use { refused(it, detail = TOO_MUCH) }

    /** What the driver keeps of a notice is more than the notice, so a count of them and the size of each would multiply. */
    @Test
    fun `a hundred and fifty notices of sixteen kibibytes do not make two and a half mebibytes in the driver`() =
        FakePostgresServer { notice(canary + "x".repeat(16_000)) }.use { refused(it, detail = TOO_MUCH) }

    @Test
    fun `a notice of more than sixteen kibibytes is refused unread`() =
        FakePostgresServer { notice(canary + "x".repeat(17_000)) }.use { refused(it, detail = TOO_BIG) }

    /** A row of 65,535 values that are no bytes is 262,140 declared bytes and some 1.3 MiB of objects, and the next row is the same. */
    @Test
    fun `rows of values without a byte are refused by their number of values`() {
        val values = 65_535
        val row = frame('D', byteArrayOf(-1, -1) + ByteArray(4 * values))
        FakePostgresServer { row }.use { refused(it, detail = TOO_MANY_VALUES) }
    }

    /** The driver decodes a value of text into some six times its bytes: one of the most a fetch may be would kill a heap of 256 MiB. */
    @Test
    fun `a value of more than four mebibytes is refused, though the row is no more than a fetch may be`() {
        val value = canary.toByteArray() + ByteArray((4 shl 20) + 1 - canary.length) { 'x'.code.toByte() }
        val size = byteArrayOf((value.size shr 24).toByte(), (value.size shr 16).toByte(), (value.size shr 8).toByte(), value.size.toByte())
        val row = frame('D', byteArrayOf(0, 1) + size + value)
        FakePostgresServer { row }.use { refused(it, detail = TOO_BIG_VALUE) }
    }

    @Test
    fun `endless notices end a read as they end a test`() = FakePostgresServer { notice(canary) }.use { refused(it, read = true) }

    @Test
    fun `endless notifications are not kept either`() = FakePostgresServer { notification("channel", canary) }.use { refused(it) }

    @Test
    fun `endless reports of changed parameters are not kept either`() {
        var next = 0
        FakePostgresServer { parameter("name-${next++}", canary) }.use { refused(it) }
    }

    @Test
    fun `endless errors are not kept either`() =
        FakePostgresServer { frame('E', "SERROR\u0000M$canary\u0000\u0000".toByteArray()) }.use { refused(it) }

    /** The driver reads a parameter as two strings, whatever length it was declared: what follows is then not the payload it seems. */
    @Test
    fun `a parameter that declares more than it has does not hide the notices that follow`() =
        hidingBehind(byteArrayOf('S'.code.toByte(), 0, 0, 1, 0) + "x\u0000y\u0000".toByteArray())

    @Test
    fun `a message that has no payload and declares more than it has does not hide them either`() {
        for (type in "123nsI") hidingBehind(byteArrayOf(type.code.toByte(), 0, 0, 1, 0))
    }

    @Test
    fun `a row that declares more than it has and has one short value does not hide them`() =
        hidingBehind(byteArrayOf('D'.code.toByte(), 0, 0, 1, 0, 0, 1, 0, 0, 0, 1, 'x'.code.toByte()))

    @Test
    fun `a notification that declares more than it has and has two strings does not hide them`() =
        hidingBehind(byteArrayOf('A'.code.toByte(), 0, 0, 1, 0, 0, 0, 0, 7) + "a\u0000b\u0000".toByteArray())

    @Test
    fun `a row of two gigabytes that is consistent as far as it goes is refused unread, and the driver does not go on from its middle`() =
        hidingBehind(
            byteArrayOf('D'.code.toByte(), 0x7F, -1, -1, -1, 0, 2, 'N'.code.toByte(), 0, 0, 5),
            ConnectionProblem.TOO_LARGE,
            TOO_MANY_ROWS,
        )

    @Test
    fun `an error of two gigabytes and a parameter of three hundred megabytes are refused unread`() {
        val error = byteArrayOf('E'.code.toByte(), 0x7F, -1, -1, -1) + "SERROR\u0000\u0000".toByteArray()
        val parameter = byteArrayOf('S'.code.toByte(), 0x12, -1, -1, -1) + "x\u0000y\u0000".toByteArray()
        hidingBehind(error, ConnectionProblem.TOO_LARGE, TOO_BIG)
        hidingBehind(parameter, ConnectionProblem.TOO_LARGE, TOO_BIG)
    }

    /** What the connector sets in a session, which an honest server then has no notice to send into. */
    @Test
    fun `a session asks to hear no notice`() = FakePostgresServer(at = Moment.NEVER).use { server ->
        runCatching { connector.test(server.target(TlsMode.DISABLED)) }

        assertTrue(server.statements.any { it.startsWith("SET LOCAL statement_timeout") }, "${server.statements}")
        assertContains(server.statements, "SET LOCAL client_min_messages = warning")
    }

    @Test
    fun `endless notices end the import inside TLS that nobody checked, which is REQUIRED`() {
        val context = TestCertificates.serving(TestCertificates.server("127.0.0.1"))
        FakePostgresServer(context) { notice(canary) }.use { refused(it, TlsMode.REQUIRED) }
    }

    @Test
    fun `endless notices end the import inside TLS that was checked, which is VERIFIED`() {
        val root = TestCertificates.authority()
        val context = TestCertificates.serving(TestCertificates.server("127.0.0.1", issuer = root))
        withJvmTrust(root.certificate) {
            FakePostgresServer(context) { notice(canary) }.use { refused(it, TlsMode.VERIFIED) }
        }
    }
}
