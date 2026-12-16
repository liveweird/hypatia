package ch.nokillswit

import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.ReferenceSnapshot
import ch.nokillswit.connectors.SchemaLimits
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.sync.validateSchemaDocument
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** What a hand-written or generated schema document must satisfy before the plan sees it (`sync/SchemaDocument.kt`). */
class SchemaDocumentTest {
    private fun table(name: String = "t", vararg columns: String = arrayOf("a")) =
        TableSnapshot(name, columns = columns.map { columnOf(it, "integer") })

    private fun refusal(vararg schemas: SchemaSnapshot): ConnectorException {
        val failure = assertFailsWith<ConnectorException> { validateSchemaDocument(schemas.toList()) }
        assertEquals(ConnectionProblem.INVALID_DOCUMENT, failure.problem, failure.detail)
        return failure
    }

    private fun refusal(vararg tables: TableSnapshot, schema: String = "s") = refusal(SchemaSnapshot(schema, tables = tables.toList()))

    private fun TableSnapshot.describedBy(detail: String) = assertContains(refusal(this).detail.orEmpty(), detail)

    @Test
    fun `a sound document passes, even an empty one`() {
        validateSchemaDocument(emptyList())
        validateSchemaDocument(listOf(shopSchema(), SchemaSnapshot("empty")))
    }

    @Test
    fun `names must be present, short and free of control characters`() {
        assertContains(refusal(SchemaSnapshot(" ")).detail.orEmpty(), "blank name")
        assertContains(refusal(SchemaSnapshot("x".repeat(SchemaLimits.MAX_NAME + 1))).detail.orEmpty(), "longer than")
        assertContains(refusal(SchemaSnapshot("a\u0001b")).detail.orEmpty(), "control characters")
        assertContains(refusal(table(" ")).detail.orEmpty(), "blank name")
        assertContains(refusal(table("t", "x\nx")).detail.orEmpty(), "control characters")
        val shown = refusal(SchemaSnapshot("x".repeat(SchemaLimits.MAX_NAME + 1))).detail.orEmpty()
        assertEquals(true, shown.length < 400, "a long name is shortened in the message")
    }

    @Test
    fun `names repeat nowhere in their level`() {
        assertContains(refusal(SchemaSnapshot("s"), SchemaSnapshot("s")).detail.orEmpty(), "Duplicate schema: s")
        assertContains(refusal(table("t"), table("t")).detail.orEmpty(), "Duplicate table in schema s: t")
        assertContains(refusal(table("t", "a", "a")).detail.orEmpty(), "Duplicate column in s.t: a")
    }

    @Test
    fun `free text is bounded and cannot hold NUL`() {
        val long = "x".repeat(SchemaLimits.MAX_COMMENT + 1)
        val tooLongExpression = "x".repeat(SchemaLimits.MAX_EXPRESSION + 1)
        assertContains(refusal(SchemaSnapshot("s", comment = long)).detail.orEmpty(), "comment of schema s")
        assertContains(refusal(table().copy(comment = long)).detail.orEmpty(), "comment of s.t")
        assertContains(refusal(table().copy(comment = "a\u0000b")).detail.orEmpty(), "NUL")
        assertContains(
            refusal(table().copy(columns = listOf(columnOf("a", "integer", comment = long)))).detail.orEmpty(),
            "comment of s.t.a",
        )
        assertContains(
            refusal(table().copy(columns = listOf(columnOf("a", "integer", defaultExpression = tooLongExpression)))).detail.orEmpty(),
            "defaultExpression",
        )
        assertContains(
            refusal(table().copy(columns = listOf(columnOf("a", "x".repeat(SchemaLimits.MAX_NAME + 1))))).detail.orEmpty(),
            "dataType of s.t.a",
        )
        assertContains(
            refusal(table().copy(keys = listOf(KeySnapshot(KeyKind.CHECK, "k", listOf("a"), tooLongExpression)))).detail.orEmpty(),
            "definition of k",
        )
    }

    @Test
    fun `a column needs a data type, and sizes cannot be negative`() {
        assertContains(refusal(table().copy(columns = listOf(columnOf("a", " ")))).detail.orEmpty(), "dataType of s.t.a is blank")
        assertContains(refusal(table().copy(rowEstimate = -1)).detail.orEmpty(), "rowEstimate of s.t is negative")
        assertContains(refusal(table().copy(columns = listOf(columnOf("a", "int").copy(byteLength = -5)))).detail.orEmpty(), "byteLength")
        validateSchemaDocument(listOf(SchemaSnapshot("s", tables = listOf(table().copy(rowEstimate = 0)))))
    }

    @Test
    fun `keys and references name columns of their own table`() {
        assertContains(
            refusal(table().copy(keys = listOf(KeySnapshot(KeyKind.INDEX, "i", listOf("zzz"))))).detail.orEmpty(),
            "unknown column: zzz",
        )
        assertContains(refusal(table().copy(keys = listOf(KeySnapshot(KeyKind.INDEX, " ", listOf("a"))))).detail.orEmpty(), "blank name")
        val unknown = table().copy(references = listOf(ReferenceSnapshot("r", listOf("zzz"), null, "t", listOf("a"))))
        assertContains(refusal(unknown).detail.orEmpty(), "unknown column: zzz")
    }

    @Test
    fun `a reference needs as many target columns as columns and at least one`() {
        for (reference in listOf(
            ReferenceSnapshot("r", emptyList(), null, "t", emptyList()),
            ReferenceSnapshot("r", listOf("a"), null, "t", emptyList()),
            ReferenceSnapshot("r", listOf("a"), null, "t", listOf("a", "a")),
        )) {
            table().copy(references = listOf(reference)).describedBy("needs as many columns as targetColumns")
        }
        assertContains(
            refusal(table().copy(references = listOf(ReferenceSnapshot(" ", listOf("a"), null, "t", listOf("a"))))).detail.orEmpty(),
            "blank name",
        )
    }

    @Test
    fun `a document past a limit is refused whole, as too large`() {
        fun tooLarge(what: String, schemas: List<SchemaSnapshot>) {
            val failure = assertFailsWith<ConnectorException>(what) { validateSchemaDocument(schemas) }
            assertEquals(ConnectionProblem.TOO_LARGE, failure.problem, what)
            assertContains(failure.detail.orEmpty(), what)
        }
        tooLarge("schemas", (0..SchemaLimits.MAX_SCHEMAS).map { SchemaSnapshot("s$it") })
        tooLarge("tables", listOf(SchemaSnapshot("s", tables = (0..SchemaLimits.MAX_TABLES).map { TableSnapshot("t$it") })))
        val manyColumns = (0..SchemaLimits.MAX_COLUMNS).map { columnOf("c$it", "int") }
        tooLarge("columns", listOf(SchemaSnapshot("s", tables = listOf(TableSnapshot("t", columns = manyColumns)))))
        val manyKeys = (0..SchemaLimits.MAX_KEYS).map { KeySnapshot(KeyKind.CHECK, "k$it", emptyList()) }
        tooLarge("keys and indexes", listOf(SchemaSnapshot("s", tables = listOf(TableSnapshot("t", keys = manyKeys)))))
        val manySources = (0..SchemaLimits.MAX_LINKS).map { TableName(null, "x$it") }
        tooLarge(
            "foreign key columns and view dependencies",
            listOf(SchemaSnapshot("s", tables = listOf(TableSnapshot("t", derivedFrom = manySources)))),
        )
        val column = columnOf("c", "int").copy(derivedFrom = (0..SchemaLimits.MAX_COLUMN_SOURCES).map { ColumnSource(null, "x", "c$it") })
        tooLarge("sources of columns", listOf(SchemaSnapshot("s", tables = listOf(TableSnapshot("t", columns = listOf(column))))))
    }
}
