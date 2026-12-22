package ch.nokillswit.sync

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.TableType
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.connectors.deriveTypeFacts
import ch.nokillswit.connectors.jsonTexts

/**
 * What an import brings into the catalog. [EVERYTHING] is for the callers that may enter it unreviewed: a connection, an
 * administrator's document and a `trusted` key. [STRUCTURE] leaves out what needs a person's approval when an agent enters it: the
 * comments (they read as descriptions) and the `derivedFrom` lineage. Whoever calls an import says which, with no default: a caller
 * that forgets must not get the one that brings more.
 */
enum class ImportContent { STRUCTURE, EVERYTHING }

/** What a [ImportContent.STRUCTURE] import did not bring, counted only where it differs from the catalog. */
data class LeftOut(val comments: Int = 0, val derivedFrom: Int = 0) {
    val any: Boolean get() = comments + derivedFrom > 0
}

/** The structural half of an `assets` row: what an import may write. Only a column has a [position]. */
internal data class Structure(
    val position: Int = 0,
    val externalId: String? = null,
    val comment: String? = null,
    val tableType: TableType? = null,
    val rowEstimate: Long? = null,
    val dataType: String? = null,
    val typeName: String? = null,
    val byteLength: Long? = null,
    val charLength: Int? = null,
    val precision: Int? = null,
    val scale: Int? = null,
    val nullable: Boolean? = null,
    val defaultExpression: String? = null,
    val generated: Boolean = false,
    val inPrimaryKey: Boolean = false,
    val inUnique: Boolean = false,
    val inForeignKey: Boolean = false,
    val inIndex: Boolean = false,
    /** A JSON array, the way it is stored (`TypeFacts.allowedValues`). */
    val allowedValues: String? = null,
)

/** An asset as the catalog has it. */
internal class StoredAsset(
    val id: UInt,
    val kind: AssetKind,
    val parentId: UInt?,
    val name: String,
    val state: AssetState,
    val stateChangedAt: Long,
    val structure: Structure,
    /** What a person or an agent wrote about it; loaded only for an import that compares comments with it. */
    val description: String? = null,
)

/** An asset as the import describes it. Matching gives it the [stored] asset it continues; a new one gets its [id] when written. */
internal class Node(
    val kind: AssetKind,
    val name: String,
    val parent: Node?,
    var structure: Structure,
    val keys: List<KeySnapshot> = emptyList(),
) {
    var stored: StoredAsset? = null
    var id: UInt? = null
    val children = ArrayList<Node>()

    private var byName: Map<String, Node>? = null

    /**
     * The children by name; only for when all of them are there. Made on the first ask, and by hand rather than with `by lazy`, which
     * costs two objects per node, hundreds of thousands of them for a database nobody asks it of but its tables.
     */
    val childByName: Map<String, Node> get() = byName ?: children.associateBy { it.name }.also { byName = it }

    /** The table this is or belongs to. */
    val table: Node get() = if (kind == AssetKind.COLUMN) checkNotNull(parent) else this

    fun names(): List<String> = generateSequence(this) { it.parent }.map { it.name }.toList().asReversed()
}

/** An imported link by the ends it joins, whether or not they have ids yet. */
internal class NodeLink(
    val kind: LinkKind,
    val source: Node,
    val target: Node,
    val constraintName: String = "",
    val position: Int = 0,
    val transformation: LinkTransformation? = null,
)

internal fun SchemaSnapshot.toNode(database: Node, engine: DatabaseEngine): Node {
    val node = Node(AssetKind.SCHEMA, name, database, Structure(externalId = externalId, comment = comment.orNullIfBlank()))
    tables.mapTo(node.children) { it.toNode(node, engine) }
    return node
}

private fun TableSnapshot.toNode(schema: Node, engine: DatabaseEngine): Node {
    val structure =
        Structure(
            externalId = externalId,
            comment = comment.orNullIfBlank(),
            tableType = type,
            rowEstimate = rowEstimate,
            dataType = dataType,
        )
    val node = Node(AssetKind.TABLE, name, schema, structure, keys)
    val roles = ColumnRoles(this)
    columns.mapIndexedTo(node.children) { index, column -> column.toNode(node, index, engine, roles) }
    return node
}

/** Which of a table's columns take part in which kind of key. */
private class ColumnRoles(table: TableSnapshot) {
    val primaryKey = table.columnsOf(KeyKind.PRIMARY_KEY)
    val unique = table.columnsOf(KeyKind.UNIQUE)
    val indexed = table.columnsOf(KeyKind.INDEX, KeyKind.PRIMARY_KEY, KeyKind.UNIQUE, KeyKind.SORTING_KEY)
    val foreignKey = table.references.flatMapTo(HashSet()) { it.columns } + table.columnsReferringOutside

    private fun TableSnapshot.columnsOf(vararg kinds: KeyKind): Set<String> =
        keys.filter { it.kind in kinds }.flatMapTo(HashSet()) { it.columns }
}

private fun ColumnSnapshot.toNode(table: Node, position: Int, engine: DatabaseEngine, roles: ColumnRoles): Node {
    val type = facts ?: deriveTypeFacts(engine, dataType)
    return Node(
        AssetKind.COLUMN, name, table,
        Structure(
            position = position,
            externalId = externalId,
            comment = comment.orNullIfBlank(),
            dataType = dataType,
            typeName = type.typeName,
            byteLength = byteLength ?: type.byteLength,
            charLength = type.charLength,
            precision = type.precision,
            scale = type.scale,
            nullable = nullable,
            defaultExpression = defaultExpression.orNullIfBlank(),
            generated = generated,
            inPrimaryKey = name in roles.primaryKey,
            inUnique = name in roles.unique,
            inForeignKey = name in roles.foreignKey,
            inIndex = name in roles.indexed,
            allowedValues = allowedValues?.takeIf { it.isNotEmpty() }?.let(::jsonTexts) ?: type.allowedValues,
        ),
    )
}

private fun String?.orNullIfBlank(): String? = this?.takeIf { it.isNotBlank() }
