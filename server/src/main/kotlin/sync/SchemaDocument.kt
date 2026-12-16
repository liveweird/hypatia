package ch.nokillswit.sync

import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.ReadCounter
import ch.nokillswit.connectors.SchemaLimits
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot

private const val MAX_SHOWN_NAME = 100

/**
 * Checks a hand-written or generated schema document where a live connector can be trusted: names, sizes, duplicates and the
 * columns its keys and references name. Whether a reference's TARGET exists is up to the plan, which also knows the stored catalog.
 */
internal fun validateSchemaDocument(schemas: List<SchemaSnapshot>) {
    val counter = ReadCounter()
    requireUnique(schemas.map { it.name }, "schema")
    for (schema in schemas) {
        counter.count("schemas", SchemaLimits.MAX_SCHEMAS)
        requireName(schema.name, "schema")
        requireText(schema.comment, SchemaLimits.MAX_COMMENT, "The comment of schema ${shown(schema.name)}")
        requireUnique(schema.tables.map { it.name }, "table in schema ${shown(schema.name)}")
        for (table in schema.tables) {
            counter.count("tables", SchemaLimits.MAX_TABLES)
            TableDocumentCheck("${shown(schema.name)}.${shown(table.name)}", table, counter).run()
        }
    }
}

private class TableDocumentCheck(private val place: String, private val table: TableSnapshot, private val counter: ReadCounter) {
    private val columns = table.columns.mapTo(HashSet()) { it.name }

    fun run() {
        requireName(table.name, "table")
        requireText(table.comment, SchemaLimits.MAX_COMMENT, "The comment of $place")
        if ((table.rowEstimate ?: 0) < 0) invalid("rowEstimate of $place is negative")
        requireUnique(table.columns.map { it.name }, "column in $place")
        table.columns.forEach(::column)
        table.keys.forEach { key ->
            counter.count("keys and indexes", SchemaLimits.MAX_KEYS)
            requireName(key.name, "key")
            requireText(key.definition, SchemaLimits.MAX_EXPRESSION, "The definition of ${shown(key.name)} in $place")
            requireColumns(key.columns, "Key ${shown(key.name)}")
        }
        table.references.forEach { reference ->
            val name = "Reference to ${shown(reference.targetTable)}"
            reference.name?.let { requireName(it, "reference") }
            if (reference.columns.isEmpty() || reference.columns.size != reference.targetColumns.size) {
                invalid("$name in $place needs as many columns as targetColumns, and at least one")
            }
            reference.columns.forEach { _ -> counter.count("foreign key columns and view dependencies", SchemaLimits.MAX_LINKS) }
            requireColumns(reference.columns, name)
        }
        table.derivedFrom.forEach { _ -> counter.count("foreign key columns and view dependencies", SchemaLimits.MAX_LINKS) }
    }

    private fun column(column: ColumnSnapshot) {
        counter.count("columns", SchemaLimits.MAX_COLUMNS)
        requireName(column.name, "column")
        val name = "$place.${shown(column.name)}"
        if (column.dataType.isBlank()) invalid("dataType of $name is blank")
        requireText(column.dataType, SchemaLimits.MAX_NAME, "dataType of $name")
        requireText(column.comment, SchemaLimits.MAX_COMMENT, "The comment of $name")
        requireText(column.defaultExpression, SchemaLimits.MAX_EXPRESSION, "defaultExpression of $name")
        column.allowedValues?.let { values ->
            val limit = SchemaLimits.MAX_ALLOWED_VALUES
            if (values.size > limit) invalid("allowedValues of $name are more than $limit")
            requireUnique(values, "value in allowedValues of $name")
            values.forEach { requireText(it, SchemaLimits.MAX_ALLOWED_VALUE, "A value in allowedValues of $name") }
        }
        if ((column.byteLength ?: 0) < 0) invalid("byteLength of $name is negative")
        column.derivedFrom.forEach { _ -> counter.count("sources of columns", SchemaLimits.MAX_COLUMN_SOURCES) }
    }

    private fun requireColumns(names: List<String>, what: String) {
        names.firstOrNull { it !in columns }?.let { invalid("$what in $place names an unknown column: ${shown(it)}") }
    }
}

private fun requireName(name: String, what: String) {
    if (name.isBlank()) invalid("A $what has a blank name")
    requireText(name, SchemaLimits.MAX_NAME, "The name of $what ${shown(name)}")
    if (name.any { it.isISOControl() }) invalid("The name of a $what contains control characters")
}

private fun requireText(text: String?, limit: Int, what: String) {
    if (text == null) return
    if (text.length > limit) invalid("$what is longer than $limit characters")
    if ('\u0000' in text) invalid("$what contains the NUL character")
}

private fun requireUnique(names: List<String>, what: String) {
    val seen = HashSet<String>()
    names.firstOrNull { !seen.add(it) }?.let { invalid("Duplicate $what: ${shown(it)}") }
}

private fun shown(name: String): String = if (name.length > MAX_SHOWN_NAME) name.take(MAX_SHOWN_NAME) + "…" else name

internal fun invalid(detail: String): Nothing = throw ConnectorException(ConnectionProblem.INVALID_DOCUMENT, detail)
