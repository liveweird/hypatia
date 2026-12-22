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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.measureTimeMillis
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

        /** What the driver does not limit and the guard does: descriptions, commands, closings and requests for a password. */
        val FLOODS = listOf(
            FakePostgresServer.fields("a"),
            FakePostgresServer.complete("SET"),
            frame('3', ByteArray(0)),
            frame('R', byteArrayOf(0, 0, 0, 5, 1, 2, 3, 4)),
        )
        const val CLOSING_MILLIS = 8_000L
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
        problem: ConnectionProblem = ConnectionProblem.UNEXPECTED_SERVER,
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

    /**
     * What the driver does not limit: results that are described and completed with no ready after them, which a hostile server sends
     * as an answer to the driver's own `BEGIN READ ONLY` or `SET`. Each pair is kept by the driver (6,468 of them were 90 MiB and a heap
     * of 256 gone in four seconds) and walked over again by the next, so the guard lets by what an exchange of ours has and no more.
     */
    @Test
    fun `endless descriptions and commands with no ready end the import as a server that is not PostgreSQL`() {
        val pair = FakePostgresServer.fields("a", "b") + FakePostgresServer.complete("SET")
        FakePostgresServer { pair }.use { refused(it, problem = ConnectionProblem.UNEXPECTED_SERVER, detail = NOT_POSTGRESQL) }
        FakePostgresServer { pair }.use { refused(it, read = true, problem = ConnectionProblem.UNEXPECTED_SERVER, detail = NOT_POSTGRESQL) }
    }

    @Test
    fun `endless descriptions, endless commands and endless closings each end it as well, while signing in and after`() {
        val kinds = FLOODS
        val problem = ConnectionProblem.UNEXPECTED_SERVER
        for (flood in kinds) {
            FakePostgresServer { flood }.use { refused(it, problem = problem, detail = NOT_POSTGRESQL) }
            FakePostgresServer(at = Moment.SIGN_IN) { flood }.use { refused(it, problem = problem, detail = NOT_POSTGRESQL) }
        }
    }

    /**
     * A cancelled import stops reading, whatever the server sends next: its thread is interrupted (`FutureTask.cancel(true)`), and the
     * guard throws at the next read. A server that keeps the driver supplied would otherwise keep it reading to the end of the import.
     */
    @Test
    fun `an import whose thread is interrupted stops at its next read and ends as interrupted`() {
        for (read in listOf(false, true)) {
            FakePostgresServer(at = Moment.NEVER).use { server ->
                var failure: Throwable? = null
                val reader = Thread {
                    Thread.currentThread().interrupt()
                    val target = server.target(TlsMode.DISABLED)
                    failure = runCatching { if (read) connector.read(target) else connector.test(target) }.exceptionOrNull()
                }
                reader.start()
                reader.join(30_000)

                val problem = (failure as? ConnectorException)?.problem
                assertEquals(ConnectionProblem.INTERRUPTED, problem, "$failure ${(failure)?.cause}")
            }
        }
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

    @Test
    fun `endless descriptions, commands, closings and requests for a password end it inside TLS as well`() {
        val context = TestCertificates.serving(TestCertificates.server("127.0.0.1"))
        for (flood in FLOODS) for (at in listOf(Moment.SIGN_IN, Moment.STATEMENT)) {
            val problem = ConnectionProblem.UNEXPECTED_SERVER
            FakePostgresServer(context, at) { flood }.use { refused(it, TlsMode.REQUIRED, problem = problem, detail = NOT_POSTGRESQL) }
        }
    }

    /**
     * TLS 1.3 closes by waiting for the server's own close_notify, for as long as the read timeout (15 seconds while signing in, 75
     * after): a server that goes mute after the message that was refused would hold the thread that long. The socket is given a second.
     */
    @Test
    fun `a server that goes mute after what was refused does not hold the thread while TLS is closed`() {
        val context = TestCertificates.serving(TestCertificates.server("127.0.0.1"))
        for (at in listOf(Moment.SIGN_IN, Moment.STATEMENT)) {
            val release = CountDownLatch(1)
            val sent = AtomicBoolean()
            // A type that no server sends, in more bytes than the server's buffer holds, so that it leaves; and then nothing at all.
            val refusal = ByteArray(10_000) { 'x'.code.toByte() }
            FakePostgresServer(context, at) {
                if (sent.getAndSet(true)) ByteArray(0).also { release.await(30, TimeUnit.SECONDS) } else refusal
            }.use { server ->
                try {
                    val took = measureTimeMillis {
                        refused(server, TlsMode.REQUIRED, problem = ConnectionProblem.UNEXPECTED_SERVER, detail = NOT_POSTGRESQL)
                    }
                    assertTrue(took < CLOSING_MILLIS, "$at: took $took ms")
                } finally {
                    release.countDown()
                }
            }
        }
    }

    /**
     * Production runs an import on a virtual thread (`SyncService`), where interrupting a thread that waits for a read closes the socket
     * under it. A server that keeps sending, a notice at a time and within every limit, is then read by a thread that is cancelled
     * while it reads: it ends as interrupted if the guard sees the flag first and as unreachable if the closed socket does, and does
     * neither as too large nor late.
     */
    @Test
    fun `an import on a virtual thread that is cancelled while the server keeps sending ends at once`() {
        FakePostgresServer(at = Moment.STATEMENT) { Thread.sleep(5).let { notice("x".repeat(2_000)) } }.use { server ->
            val outcome = CompletableFuture<Throwable?>()
            val reader = Thread.ofVirtual().start {
                outcome.complete(runCatching { connector.read(server.target(TlsMode.DISABLED)) }.exceptionOrNull())
            }
            Thread.sleep(500)
            val took = measureTimeMillis {
                reader.interrupt()
                outcome.get(10, TimeUnit.SECONDS)
            }

            val problem = (outcome.get() as? ConnectorException)?.problem
            assertTrue(problem in setOf(ConnectionProblem.INTERRUPTED, ConnectionProblem.UNREACHABLE), "$problem ${outcome.get()}")
            assertTrue(took < 2_000, "ended after $took ms")
        }
    }
}
