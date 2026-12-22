package ch.nokillswit

import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.connectors.PostgresConnector
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What the connector refuses of a list of key columns (`PostgresRowsTest`) must never be what an honest PostgreSQL writes for a name,
 * however awkward: a real server whose columns are named with every character that its array output has to quote or escape, in a
 * primary key, a unique key, an index and a foreign key. What the connector reads is exactly those names.
 */
class PostgresAwkwardNamesTest {
    private fun quoted(name: String) = "\"" + name.replace("\"", "\"\"") + "\""

    private val names = listOf(
        "plain", "NULL", "null", "Null", "a,b", "a b", " lead", "trail ", "a\"b", "a\\b", "{x}", "}", "{", "za\u017c\u00f3\u0142\u0107",
        "\ud83d\ude00", "tab\there", "new\nline", "'single'", "a\\\"b", "\\", "\"", ",", " ", "x".repeat(63), "\u00a0nbsp", "UPPER", "a;b",
        "[1:2]={a}",
    )

    @Test
    fun `columns with every awkward name are read as they are named, in every kind of key`() {
        val source = PostgresSource.create()
        try {
            val columns = names.joinToString { quoted(it) + " integer NOT NULL" }
            val all = names.joinToString { quoted(it) }
            source.execute(
                "CREATE SCHEMA odd",
                "CREATE TABLE odd.target ($columns, CONSTRAINT target_pk PRIMARY KEY ($all))",
                "CREATE TABLE odd.source ($columns, CONSTRAINT source_uq UNIQUE ($all), " +
                    "CONSTRAINT source_fk FOREIGN KEY ($all) REFERENCES odd.target ($all))",
                "CREATE INDEX source_ix ON odd.source (${names.reversed().joinToString { quoted(it) }})",
                "CREATE INDEX source_expr_ix ON odd.source ((${quoted("plain")} + 1), ${quoted("NULL")})",
            )

            val schemas = PostgresConnector().read(source.target(schemas = listOf("odd")))

            val tables = schemas.single { it.name == "odd" }.tables.associateBy { it.name }
            val target = tables.getValue("target")
            val read = tables.getValue("source")
            assertEquals(names, target.columns.map { it.name }, "the columns")
            assertEquals(names, target.keys.single { it.kind == KeyKind.PRIMARY_KEY }.columns, "the primary key")
            assertEquals(names, read.keys.single { it.name == "source_uq" }.columns, "the unique key")
            assertEquals(names.reversed(), read.keys.single { it.name == "source_ix" }.columns, "the index")
            assertEquals(listOf("NULL"), read.keys.single { it.name == "source_expr_ix" }.columns, "the index over an expression")
            val reference = read.references.single()
            assertEquals(names, reference.columns, "the foreign key")
            assertEquals(names, reference.targetColumns, "what the foreign key points at")
        } finally {
            source.close()
        }
    }
}
