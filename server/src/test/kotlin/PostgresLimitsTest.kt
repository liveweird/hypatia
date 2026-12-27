package ch.nokillswit

import ch.nokillswit.connectors.FETCH_ROWS
import ch.nokillswit.connectors.MAX_FETCH_BYTES
import ch.nokillswit.connectors.MAX_FETCH_ROWS
import ch.nokillswit.connectors.MAX_ROW_COLUMNS
import ch.nokillswit.connectors.MAX_RULE
import ch.nokillswit.connectors.MAX_VALUE_BYTES
import ch.nokillswit.connectors.RULE_CHARACTERS_AT_ONCE
import ch.nokillswit.connectors.RULE_ROWS_AT_ONCE
import ch.nokillswit.connectors.SchemaLimits
import ch.nokillswit.connectors.postgresSelects
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * What the connector asks of a server stays inside what `ServerMessageGuard` lets a server send, with a quarter to spare: an honest
 * server that is refused is an import that fails for no reason, and a limit that is raised to make room is a hole.
 */
class PostgresLimitsTest {
    /** The bytes of a character of the widest encoding a server may use for it. */
    private val bytesPerCharacter = 4L

    private val quarterSpare = MAX_FETCH_BYTES * 3 / 4

    @Test
    fun `the longest honest value fits in what a value may be, and a value may not be much more`() {
        assertTrue(MAX_RULE * bytesPerCharacter <= MAX_VALUE_BYTES, "a rule of $MAX_RULE characters, of $MAX_VALUE_BYTES bytes")
        assertTrue((SchemaLimits.MAX_COMMENT + 1) * bytesPerCharacter <= MAX_VALUE_BYTES)
        // Not a value more than a quarter above the longest: what is allowed more is what a hostile server may use of the heap.
        assertTrue(MAX_VALUE_BYTES <= MAX_RULE * bytesPerCharacter * 5 / 4, "a value may be $MAX_VALUE_BYTES bytes")
    }

    /**
     * What one connection holds at the most: the fetch the driver has and the one it is reading (it lets go of the first only when the
     * second is complete), and the value it decodes at that moment, six times its bytes. The service opens one connection at a time
     * (`SyncService.turn`); two of them staying under half of the 256 MiB is room to spare. `PostgresHeapTest` measures two in a JVM of
     * that size.
     */
    @Test
    fun `two connections at the most the guard lets by hold less than half of the heap of the server`() {
        val decodedAtOnce = 6 * MAX_VALUE_BYTES
        val perConnection = 2 * MAX_FETCH_BYTES + decodedAtOnce

        assertTrue(2 * perConnection <= 128L shl 20, "${2 * perConnection} bytes")
    }

    @Test
    fun `the view rules of one batch fit in what a fetch may carry, and no more than three of the longest`() {
        // What a row adds to its value: the message's type and length, the count and the length of each of its two values, and the
        // oid, written in the most digits an oid has.
        val rowOverhead = 5L + 2 + 4 + 4 + 10
        val bytes = RULE_CHARACTERS_AT_ONCE.toLong() * bytesPerCharacter + RULE_ROWS_AT_ONCE * rowOverhead

        assertTrue(bytes <= quarterSpare, "$bytes bytes of rules in a fetch, of $MAX_FETCH_BYTES")
        assertTrue(RULE_CHARACTERS_AT_ONCE <= 3 * MAX_RULE, "more characters of rules at once than three of the longest")
        assertTrue(RULE_ROWS_AT_ONCE * 10 <= MAX_FETCH_ROWS, "$RULE_ROWS_AT_ONCE rows in a batch, of $MAX_FETCH_ROWS")
    }

    @Test
    fun `the comments and expressions of one fetch fit in what a fetch may carry`() {
        val row = (SchemaLimits.MAX_COMMENT + 1 + SchemaLimits.MAX_EXPRESSION + 1) * bytesPerCharacter

        assertTrue(FETCH_ROWS * row <= quarterSpare, "${FETCH_ROWS * row} bytes of texts in a fetch, of $MAX_FETCH_BYTES")
    }

    @Test
    fun `an honest fetch is at most a tenth of the rows a fetch may have`() {
        assertTrue(FETCH_ROWS * 10 <= MAX_FETCH_ROWS, "$FETCH_ROWS rows in a fetch, of $MAX_FETCH_ROWS")
    }

    @Test
    fun `no select of the connector has more columns than half of what a row may have`() {
        val source = PostgresSource.create()
        try {
            source.admin().use { connection ->
                for (sql in postgresSelects()) {
                    val columns = connection.prepareStatement(sql).use { it.metaData.columnCount }
                    assertTrue(columns * 2 <= MAX_ROW_COLUMNS, "$columns columns, of $MAX_ROW_COLUMNS: $sql")
                }
            }
        } finally {
            source.close()
        }
    }
}
