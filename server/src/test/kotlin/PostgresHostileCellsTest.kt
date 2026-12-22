package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.Field
import ch.nokillswit.FakePostgresServer.Companion.described
import ch.nokillswit.FakePostgresServer.Companion.row
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.PostgresConnector
import org.postgresql.core.Oid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Every cell that [PostgresConnector] reads, one at a time, as something PostgreSQL does not write there: a number that is none (an
 * exponent the driver would expand, full-width digits, too many of them), a boolean that is neither `t` nor `f`, a text that is null
 * where PostgreSQL has none. The server is honest in all the others, so what ends the read is that cell alone, as a server that is
 * not PostgreSQL: never a `NullPointerException`, never the driver's own conversion.
 */
class PostgresHostileCellsTest {
    private companion object {
        const val NOT_POSTGRESQL = "The server sent a message that a PostgreSQL server does not send"

        /** Where a cell is: the statement (what it contains), and the column. */
        data class Cell(val statement: String, val column: String)

        class Statement(val matches: String, val fields: List<Field>, val rows: List<List<String?>>)

        private fun f(name: String, type: Int = Oid.TEXT) = Field(name, type)

        const val SCHEMAS = "n.nspname !~"
        const val TABLES = "c.relkind::text AS relkind"
        const val COLUMNS = "a.atttypid AS type_oid"
        const val ENUMERATIONS = "pg_enum e"
        const val CONSTRAINTS = "con.conparentid"
        const val INDEXES = "pg_index i"
        const val VIEW_SOURCES = "SELECT DISTINCT r.ev_class"
        const val RULE_LENGTHS = "AS rule_length"
        const val RULES = "r.ev_action::text AS rule"

        /** A database that has everything one is read for: a schema, a table with a column of an enumeration, keys, a view and its rule. */
        val HONEST = listOf(
            Statement(
                SCHEMAS, listOf(f("oid", Oid.OID), f("name", Oid.NAME), f("comment")),
                listOf(listOf("1", "a", null)),
            ),
            Statement(
                TABLES,
                listOf(
                    f("oid", Oid.OID), f("schema_oid", Oid.OID), f("name", Oid.NAME), f("relkind"), f("comment"),
                    f("row_estimate", Oid.INT8),
                ),
                listOf(listOf("2", "1", "t", "r", null, "10")),
            ),
            Statement(
                COLUMNS,
                listOf(
                    f("table_oid", Oid.OID), f("position", Oid.INT2), f("name", Oid.NAME), f("type_oid", Oid.OID), f("data_type"),
                    f("type_name"), f("base_name", Oid.NAME), f("fixed_length", Oid.INT2), f("modifier", Oid.INT4), f("not_null", Oid.BOOL),
                    f("generated"), f("identity"), f("default_expression"), f("comment"), f("bytes_per_char", Oid.INT4),
                ),
                listOf(listOf("2", "1", "id", "23", "integer", "integer", "int4", "4", "-1", "t", "", "", null, null, "4")),
            ),
            Statement(ENUMERATIONS, listOf(f("type_oid", Oid.OID), f("value")), listOf(listOf("23", "x"))),
            Statement(
                CONSTRAINTS,
                listOf(
                    f("table_oid", Oid.OID), f("name", Oid.NAME), f("type"), f("target_oid", Oid.OID), f("definition"),
                    f("columns", Oid.TEXT_ARRAY), f("target_columns", Oid.TEXT_ARRAY),
                ),
                listOf(
                    listOf("2", "pk", "p", "0", null, "{id}", "{}"),
                    listOf("2", "fk", "f", "2", null, "{id}", "{id}"),
                ),
            ),
            Statement(
                INDEXES,
                listOf(
                    f("table_oid", Oid.OID), f("name", Oid.NAME), f("is_unique", Oid.BOOL), f("definition"), f("columns", Oid.TEXT_ARRAY),
                ),
                listOf(listOf("2", "ix", "t", "btree (id)", "{id}")),
            ),
            Statement(VIEW_SOURCES, listOf(f("view_oid", Oid.OID), f("source_oid", Oid.OID)), listOf(listOf("2", "2"))),
            Statement(RULE_LENGTHS, listOf(f("view_oid", Oid.OID), f("rule_length", Oid.INT4)), listOf(listOf("2", "6"))),
            Statement(RULES, listOf(f("view_oid", Oid.OID), f("rule")), listOf(listOf("2", "a rule"))),
        )

        val NUMBERS = listOf(
            Cell(SCHEMAS, "oid"),
            Cell(TABLES, "oid"), Cell(TABLES, "schema_oid"), Cell(TABLES, "row_estimate"),
            Cell(COLUMNS, "table_oid"), Cell(COLUMNS, "position"), Cell(COLUMNS, "type_oid"), Cell(COLUMNS, "fixed_length"),
            Cell(COLUMNS, "modifier"), Cell(COLUMNS, "bytes_per_char"),
            Cell(ENUMERATIONS, "type_oid"),
            Cell(CONSTRAINTS, "table_oid"), Cell(CONSTRAINTS, "target_oid"),
            Cell(INDEXES, "table_oid"),
            Cell(VIEW_SOURCES, "view_oid"), Cell(VIEW_SOURCES, "source_oid"),
            Cell(RULE_LENGTHS, "view_oid"), Cell(RULE_LENGTHS, "rule_length"),
            Cell(RULES, "view_oid"),
        )
        val BOOLEANS = listOf(Cell(COLUMNS, "not_null"), Cell(INDEXES, "is_unique"))

        /** Cells of text that PostgreSQL never leaves null: a name, a kind, the elements of a list that a subselect makes. */
        val NAMES = listOf(
            Cell(SCHEMAS, "name"),
            Cell(TABLES, "name"), Cell(TABLES, "relkind"),
            Cell(COLUMNS, "name"), Cell(COLUMNS, "data_type"), Cell(COLUMNS, "type_name"), Cell(COLUMNS, "base_name"),
            Cell(ENUMERATIONS, "value"),
            Cell(CONSTRAINTS, "name"), Cell(CONSTRAINTS, "type"), Cell(CONSTRAINTS, "columns"), Cell(CONSTRAINTS, "target_columns"),
            Cell(INDEXES, "name"), Cell(INDEXES, "columns"),
            Cell(RULES, "rule"),
        )

        val NOT_NUMBERS = listOf("1e400000000", "٣", "１２", "12345678901234567890", "x", "", " 1", "1.0", "0x1", null)
        val NOT_BOOLEANS = listOf("true", "1", "T", "yes", "", "٣", null)
    }

    /** The statements of [HONEST] with [value] in [cell] of every row. */
    private fun answers(cell: Cell? = null, value: String? = null): List<FakePostgresServer.Answer> = HONEST.map { statement ->
        val rows = statement.rows.map { values ->
            val changed = statement.fields.mapIndexed { index, field ->
                if (cell != null && statement.matches == cell.statement && field.name == cell.column) value else values[index]
            }
            row(*changed.toTypedArray())
        }
        FakePostgresServer.Answer(statement.matches, described(*statement.fields.toTypedArray()), rows.asSequence())
    }

    private val connector = PostgresConnector { emptyMap() }

    private fun read(answers: List<FakePostgresServer.Answer>) = FakePostgresServer(at = Moment.NEVER).use { server ->
        server.answers = answers
        connector.read(server.target(TlsMode.DISABLED))
    }

    private fun refused(cell: Cell, value: String?) {
        val failure = assertFailsWith<ConnectorException>("$cell is '$value'") { read(answers(cell, value)) }
        assertEquals(ConnectionProblem.UNEXPECTED_SERVER, failure.problem, "$cell is '$value': ${failure.cause}")
        assertEquals(NOT_POSTGRESQL, failure.detail, "$cell is '$value'")
    }

    @Test
    fun `an honest database is read, with the cells that may be null null`() {
        val schemas = read(answers())

        val table = schemas.single().tables.single()
        assertEquals("t", table.name)
        assertEquals(listOf("id"), table.columns.map { it.name })
        assertEquals(listOf("1"), table.columns.map { it.externalId })
        assertEquals(listOf("pk", "ix"), table.keys.map { it.name })
    }

    @Test
    fun `every cell that is a number is refused, one at a time, when it is no number PostgreSQL writes`() {
        for (cell in NUMBERS) for (value in NOT_NUMBERS) {
            // The size of a table is null for what has none (a view), and nothing else of these is.
            if (cell == Cell(TABLES, "row_estimate") && value == null) continue
            refused(cell, value)
        }
    }

    @Test
    fun `every cell that is a boolean is refused when it is neither t nor f`() {
        for (cell in BOOLEANS) for (value in NOT_BOOLEANS) refused(cell, value)
    }

    @Test
    fun `every cell of text that PostgreSQL never leaves null is refused when it is`() {
        for (cell in NAMES) refused(cell, null)
    }

    @Test
    fun `every cell that is read by hand is in a list that is checked, so that a new one cannot be forgotten`() {
        val columns = HONEST.flatMap { statement -> statement.fields.map { Cell(statement.matches, it.name) } }
        val read = NUMBERS + BOOLEANS + NAMES

        assertTrue(read.all { it in columns }, "${read.filter { it !in columns }}")
        // What is left is read as it comes and may be null (comments, expressions, definitions), or is a flag of one letter.
        val others = columns.filter { it !in read }.map { it.column }.toSet()
        assertEquals(setOf("comment", "definition", "default_expression", "generated", "identity"), others)
    }
}
