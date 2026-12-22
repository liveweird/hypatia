package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.row
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.PostgresConnector
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the server lists of the rules (which views, how long) and what it sends back is held to what the import asked, and a server that
 * lists or sends otherwise is read on from without more than it was asked for.
 */
class PostgresRuleListedTest {
    private val asked = "r.ev_action::text AS rule"
    private val lengths = "AS rule_length"

    /** An import of two views (oids 2 and 3), with the server's [listed] rows for their lengths and [sent] for their rules. */
    private fun import(listed: List<ByteArray>, sent: List<ByteArray>): Pair<List<String>, List<String>> {
        val handed = CopyOnWriteArrayList<String>()
        FakePostgresServer(at = Moment.NEVER).use { server ->
            server.answers = FakePostgresServer.importAnswers("unused").map { answer ->
                when (answer.matches) {
                    lengths -> FakePostgresServer.Answer(answer.matches, answer.description, listed.asSequence())
                    asked -> FakePostgresServer.Answer(answer.matches, answer.description, sent.asSequence())
                    "c.relkind::text AS relkind" -> FakePostgresServer.Answer(
                        answer.matches, answer.description,
                        sequenceOf(row("2", "1", "v", "v", null, null), row("3", "1", "w", "v", null, null)),
                    )
                    else -> answer
                }
            }
            PostgresConnector {
                handed += it
                emptyMap()
            }.read(server.target(TlsMode.DISABLED))
            return handed to server.statements.filter { asked in it }
        }
    }

    @Test
    fun `a view that is listed twice, or is not one of the views, is asked for once and not at all`() {
        val (_, statements) = import(
            listed = listOf(row("2", "5"), row("2", "5"), row("99", "5"), row("3", "5"), row("-4", "5")),
            sent = listOf(row("2", "r2"), row("3", "r3")),
        )

        assertEquals(1, statements.size, "$statements")
        assertTrue("IN (2, 3)" in statements.single(), statements.single())
    }

    @Test
    fun `no rule is asked for when no view is listed`() {
        val (handed, statements) = import(listed = emptyList(), sent = listOf(row("2", "r2")))

        assertEquals(emptyList(), statements)
        assertEquals(emptyList(), handed)
    }

    @Test
    fun `rules for views that were not asked for are ignored, and the others read as they come, repeated or not in order`() {
        val (handed, _) = import(
            listed = listOf(row("2", "2"), row("3", "2")),
            sent = listOf(row("3", "r3"), row("99", "rx"), row("2", "r2"), row("2", "r2")),
        )

        // The view that is not ours is not read, and the others are, each as often as it was sent: applying a rule twice changes nothing.
        assertEquals(listOf("r3", "r2", "r2"), handed)
    }
}
