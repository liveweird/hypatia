package ch.nokillswit.connectors

import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.TableType
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/*
 * The engine-neutral description of a database's schema: what every connector produces and what a schema document is
 * (`POST /api/v1/databases/{id}/schema-document`, the MCP tool `import_schema`). Structure only: it has no place for a row, a
 * value or a statistic about values. The `@Transient` members are what only a live connector knows.
 */

@Serializable
data class SchemaSnapshot(val name: String, val comment: String? = null, val tables: List<TableSnapshot> = emptyList()) {
    @Transient
    var externalId: String? = null
}

@Serializable
data class TableSnapshot(
    val name: String,
    val type: TableType = TableType.TABLE,
    val comment: String? = null,
    val rowEstimate: Long? = null,
    val columns: List<ColumnSnapshot> = emptyList(),
    val keys: List<KeySnapshot> = emptyList(),
    val references: List<ReferenceSnapshot> = emptyList(),
    val derivedFrom: List<TableName> = emptyList(),
) {
    @Transient
    var externalId: String? = null

    /** What a connector says of the table as a whole (a Redis key pattern's type and expiry); a document brings none. */
    @Transient
    var dataType: String? = null

    /** The columns of foreign keys into tables that are not part of the import: keys all the same, though there is no link to draw. */
    @Transient
    var columnsReferringOutside: Set<String> = emptySet()
}

@Serializable
data class ColumnSnapshot(
    val name: String,
    val dataType: String,
    val comment: String? = null,
    val nullable: Boolean = true,
    val defaultExpression: String? = null,
    val generated: Boolean = false,
    val byteLength: Long? = null,
    /** What an enumeration allows. Absent, it is taken from a [dataType] that lists its values, as ClickHouse's and MySQL's do. */
    val allowedValues: List<String>? = null,
    /** The columns this one is copied or computed from, as a view's are. */
    val derivedFrom: List<ColumnSource> = emptyList(),
) {
    @Transient
    var externalId: String? = null

    /** What the connector read from the engine's catalog; null = derive it from [dataType] (`TypeFacts.kt`). */
    @Transient
    var facts: TypeFacts? = null

    fun withSources(sources: List<ColumnSource>): ColumnSnapshot = copy(derivedFrom = sources).also {
        it.externalId = externalId
        it.facts = facts
    }
}

@Serializable
data class KeySnapshot(
    val kind: KeyKind,
    val name: String,
    val columns: List<String>,
    val definition: String? = null,
)

@Serializable
data class ReferenceSnapshot(
    val name: String? = null,
    val columns: List<String>,
    val targetSchema: String? = null,
    val targetTable: String,
    val targetColumns: List<String>,
)

@Serializable
data class TableName(val schema: String? = null, val table: String)

@Serializable
data class ColumnSource(
    val schema: String? = null,
    val table: String,
    val column: String,
    val transformation: LinkTransformation? = null,
)
