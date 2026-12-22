package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.MAX_RULE
import ch.nokillswit.connectors.PostgresConnector
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A view's rule that is longer than the select would have sent never reaches the reader of stored queries, however the server sent it. */
class PostgresRuleSkipTest {
    /** The lengths of the rules that the connector handed to the reader of stored queries, for an import of one view with [rule]. */
    private fun parsed(rule: String, listed: Int? = null): List<Int> {
        val handed = CopyOnWriteArrayList<Int>()
        FakePostgresServer(at = Moment.NEVER).use { server ->
            server.answers = listed?.let { FakePostgresServer.importAnswers(rule, it) } ?: FakePostgresServer.importAnswers(rule)
            PostgresConnector {
                handed += it.length
                emptyMap()
            }.read(server.target(TlsMode.DISABLED))
        }
        return handed
    }

    @Test
    fun `a rule of the most characters the select sends is read`() = assertEquals(listOf(MAX_RULE), parsed("x".repeat(MAX_RULE)))

    @Test
    fun `a rule of one character more is not, and the import goes on`() = assertEquals(emptyList(), parsed("x".repeat(MAX_RULE + 1)))

    /** The select counts characters, not the halves of a pair that Java counts. */
    @Test
    fun `a rule is counted in characters as the select counts them`() {
        val rule = "\uD83D\uDE00".repeat(MAX_RULE / 2 + 1)

        assertEquals(listOf(rule.length), parsed(rule))
    }

    /** The select lists only what it lets by, and a server that lists more is not asked for it: its rule is never sent, let alone read. */
    @Test
    fun `a rule that the server itself lists as too long is not asked for`() {
        assertEquals(emptyList(), parsed("x", listed = MAX_RULE + 1))
    }

    @Test
    fun `a rule listed as shorter than it is sent is still read, and held to what a rule may be`() {
        assertEquals(emptyList(), parsed("x".repeat(MAX_RULE + 1), listed = 1))
        assertEquals(listOf(MAX_RULE), parsed("x".repeat(MAX_RULE), listed = 1))
    }

    @Test
    fun `a length that is no length is no PostgreSQL`() {
        val failure = assertFailsWith<ConnectorException> { parsed("x", listed = -1) }
        assertEquals(ConnectionProblem.UNEXPECTED_SERVER, failure.problem)
    }
}
