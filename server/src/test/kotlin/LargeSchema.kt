package ch.nokillswit

import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.ReferenceSnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot

/**
 * Large databases as a connector reads them, for the tests of the heap (`PostgresServiceHeapTest`, `security.md` "Heap layout"). Every
 * name and comment is made fresh by each call, so that the stored catalog and the import that is compared with it share no text, as
 * the rows of the database and the answer of a server do not; no two names are alike (a name that is read twice is kept once). The
 * comments are `€` and plain letters: text that is not Latin-1 takes two bytes a character in the heap, the form that takes the most.
 */
internal object LargeSchema {
    /**
     * Fifty schemas of [tablesPerSchema] tables of five columns each, a comment of [commentCharacters] characters on every column, and
     * with [keys] on every table five keys (a primary key, three indexes, a unique key: nine key columns) and two foreign keys.
     */
    enum class Shape(val tablesPerSchema: Int, val commentCharacters: Int, val keys: Boolean) {
        /** What the first measurement of `security.md` used: 96,000 columns, 7.5 million characters of names and comments, nothing else. */
        REFERENCE(tablesPerSchema = 384, commentCharacters = 66, keys = false),

        /** The most `SchemaLimits` allows of tables, columns and keys, and nearly all the text it allows. */
        MAXIMUM(tablesPerSchema = 400, commentCharacters = 48, keys = true),
    }

    private const val SCHEMAS = 50
    private const val COLUMNS = 5

    fun columns(shape: Shape) = SCHEMAS * shape.tablesPerSchema * COLUMNS

    /** [variant] changes every comment, so that a database stored from one variant is changed throughout by an import of another. */
    fun snapshot(shape: Shape, variant: Int): List<SchemaSnapshot> = List(SCHEMAS) { schema ->
        SchemaSnapshot("schema_$schema", tables = List(shape.tablesPerSchema) { table(shape, schema, it, variant) })
    }

    private fun table(shape: Shape, schema: Int, number: Int, variant: Int): TableSnapshot {
        val name = "t_${schema}_$number"
        val names = List(COLUMNS) { "${name}_c$it" }
        return TableSnapshot(
            name,
            columns = names.mapIndexed { i, column ->
                ColumnSnapshot(column, "text", comment(shape, "$variant/$schema/$number/$i"))
            },
            keys = if (!shape.keys) emptyList() else listOf(
                KeySnapshot(KeyKind.PRIMARY_KEY, "${name}_pk", listOf(names[0])),
                KeySnapshot(KeyKind.INDEX, "${name}_i1", listOf(names[0], names[1])),
                KeySnapshot(KeyKind.INDEX, "${name}_i2", listOf(names[1], names[2])),
                KeySnapshot(KeyKind.INDEX, "${name}_i3", listOf(names[2], names[3], names[4])),
                KeySnapshot(KeyKind.UNIQUE, "${name}_u1", listOf(names[3])),
            ),
            references = if (!shape.keys || number == 0) emptyList() else List(2) {
                val target = "t_${schema}_${number - 1}"
                ReferenceSnapshot("${name}_fk$it", listOf(names[it + 1]), null, target, listOf("${target}_c0"))
            },
        )
    }

    private fun comment(shape: Shape, identity: String): String {
        val head = "€ $identity "
        return head + "x".repeat(shape.commentCharacters - head.length)
    }

    /** What the connector would count against `SchemaLimits.MAX_TEXT`: names and comments, each name once. */
    fun characters(snapshot: List<SchemaSnapshot>): Long = snapshot.sumOf { schema ->
        schema.name.length.toLong() + schema.tables.sumOf { table ->
            table.name.length.toLong() + table.columns.sumOf { it.name.length + (it.comment?.length ?: 0).toLong() } +
                table.keys.sumOf { it.name.length.toLong() } + table.references.sumOf { (it.name?.length ?: 0).toLong() }
        }
    }
}
