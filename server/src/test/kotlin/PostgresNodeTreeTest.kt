package ch.nokillswit

import ch.nokillswit.connectors.MAX_RULE
import ch.nokillswit.connectors.UnreadableQueryException
import ch.nokillswit.connectors.parsePostgresNodes
import ch.nokillswit.connectors.postgresColumnOrigins
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** What the reader of a stored query keeps is bounded by what a rule of the longest length a connector reads can hold. */
class PostgresNodeTreeTest {
    /** A list of [count] nodes with no field, three characters each: the most nodes a text can have. */
    private fun nodes(count: Int) = "(" + "{A}".repeat(count) + ")"

    @Test
    fun `a rule of the longest length the connector reads is read, whatever it holds`() {
        val rule = nodes((MAX_RULE - 2) / 3)

        assertTrue(rule.length <= MAX_RULE)
        assertEquals((MAX_RULE - 2) / 3, parsePostgresNodes(rule).size)
    }

    @Test
    fun `a rule of four mebibytes of nodes is refused, as the heap of a server could not hold it`() {
        val rule = nodes((4 shl 20) / 3)

        assertFailsWith<UnreadableQueryException> { parsePostgresNodes(rule) }
        assertEquals(emptyMap(), postgresColumnOrigins(rule))
    }

    /** `(1)` is two items in three characters: the most a text can have. */
    @Test
    fun `a rule of the most items a text of the longest length can have is read`() {
        val rule = "(" + "(1)".repeat(333_332) + ")"

        assertTrue(rule.length <= MAX_RULE)
        assertEquals(0, parsePostgresNodes(rule).size)
    }

    @Test
    fun `a rule of more items in lists than a text of the longest length can have is refused`() {
        val rule = "(" + "(1)".repeat(MAX_RULE) + ")"

        assertFailsWith<UnreadableQueryException> { parsePostgresNodes(rule) }
    }
}
