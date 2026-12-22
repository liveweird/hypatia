package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.complete
import ch.nokillswit.FakePostgresServer.Companion.fields
import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Companion.row
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.PostgresConnector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Messages that PostgreSQL does send, but not where or how many times a server sends them here: every kind the driver reads while it
 * signs in or runs one of its statements (the guard lets all of them by, each is one the driver understands), sent without end at
 * the moment of signing in and in the answer to a statement. The driver does not always notice that it is being lied to: it stumbles
 * over a field it has not set (a `NullPointerException`, a `NoSuchElementException`) or fails the way a broken network does. Each of
 * these is a server that is not PostgreSQL, and is told so ([ConnectionProblem.UNEXPECTED_SERVER]), never as unreachable or failed.
 */
class PostgresWrongMomentTest {
    private companion object {
        const val SELECTS = 6
        const val TEST_REQUESTS = 3
        const val NOT_POSTGRESQL = "The server sent a message that a PostgreSQL server does not send"
        val KINDS: Map<String, ByteArray> = mapOf(
            "ParseComplete" to frame('1', ByteArray(0)),
            "BindComplete" to frame('2', ByteArray(0)),
            "CloseComplete" to frame('3', ByteArray(0)),
            "NoData" to frame('n', ByteArray(0)),
            "PortalSuspended" to frame('s', ByteArray(0)),
            "EmptyQuery" to frame('I', ByteArray(0)),
            "ParameterDescription" to frame('t', byteArrayOf(0, 0)),
            "RowDescription" to fields("a", "b"),
            "CommandComplete" to complete("SET"),
            "DataRow" to row("a", "b"),
            "ReadyForQuery" to frame('Z', byteArrayOf('I'.code.toByte())),
            "ReadyForQueryInTransaction" to frame('Z', byteArrayOf('T'.code.toByte())),
            "BackendKeyData" to frame('K', byteArrayOf(0, 0, 0, 1, 0, 0, 0, 2)),
            "AuthenticationOk" to frame('R', byteArrayOf(0, 0, 0, 0)),
            "AuthenticationCleartext" to frame('R', byteArrayOf(0, 0, 0, 3)),
            "AuthenticationMd5" to frame('R', byteArrayOf(0, 0, 0, 5, 1, 2, 3, 4)),
        )
    }

    private val connector = PostgresConnector()

    private fun refused(server: FakePostgresServer, tls: TlsMode, what: String, read: Boolean, tooLarge: Boolean = false) {
        val target = server.target(tls)
        val failure = assertFailsWith<ConnectorException>(what) { if (read) connector.read(target) else connector.test(target) }
        val expected = if (tooLarge) ConnectionProblem.TOO_LARGE else ConnectionProblem.UNEXPECTED_SERVER
        assertEquals(expected, failure.problem, "$what: ${generateSequence<Throwable>(failure) { it.cause }.toList()}")
        if (!tooLarge) assertEquals(NOT_POSTGRESQL, failure.detail, what)
        val said = generateSequence<Throwable>(failure) { it.cause }.flatMap { listOfNotNull(it.message, it.toString()) }.joinToString()
        assertFalse(FakePostgresServer.PASSWORD in said, what)
        assertTrue(server.sentBytes < 64L * 1024 * 1024, "$what: the server could send ${server.sentBytes} bytes")
    }

    @Test
    fun `every kind of message of the driver's, sent without end while signing in, ends it as a server that is not PostgreSQL`() {
        for ((what, bytes) in KINDS) FakePostgresServer(at = Moment.SIGN_IN) { bytes }.use { refused(it, TlsMode.DISABLED, what, false) }
    }

    @Test
    fun `every kind of message of the driver's, sent without end in the answer to a statement, ends it the same way`() {
        // Rows have a limit of their own, and a flood of them is told as too large. The driver's first statements are its own `SET`s
        // and the connector's, the selects come after: a test reads the schemas, an import everything.
        for (from in 1..SELECTS) for ((what, bytes) in KINDS) for (read in listOf(false, true)) {
            if (!read && from > TEST_REQUESTS) continue
            FakePostgresServer(at = Moment.STATEMENT, from = from) { bytes }.use {
                refused(it, TlsMode.DISABLED, what, read, tooLarge = what == "DataRow")
            }
        }
    }
}
