package ch.nokillswit.sync

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetEvents
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetLinks
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.lockCrossDatabaseLinks
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.infra.StringPool
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.boolOrNull
import ch.nokillswit.infra.db.encodeParams
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.intOrNull
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.requiredEnum
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.r2dbc.spi.Row
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.core.Table

/*
 * The two database halves of an import: reading the stored picture of one database and writing a plan. Both run in the import's one
 * transaction, which holds the database's row FOR UPDATE (`MetadataWrites.kt`, shareDatabasesOf). Rows travel in bulk as one
 * JSON parameter per chunk, so a hundred thousand columns are some two hundred statements with one prepared text.
 */

private const val CHUNK = 2_000

/**
 * The assets of one statement. A statement holds its rows as a tree of JSON values, as the text of it, as the parameter and as the
 * bytes the driver sends: a few times its text in memory, at the moment the rest of the import is as big as it gets. A hundred
 * thousand columns are some two hundred statements with one prepared text.
 */
private const val RECORDS = 500

/** A chunk of assets ends earlier once it has this many characters: an enumeration is repeated for every column that has it. */
private const val RECORDS_TEXT = 500_000

private fun Structure.weight(): Int = (comment?.length ?: 0) + (defaultExpression?.length ?: 0) + (allowedValues?.length ?: 0)

internal fun List<Node>.chunks(): Sequence<List<Node>> = sequence {
    var from = 0
    var text = 0
    for ((index, node) in this@chunks.withIndex()) {
        val weight = node.structure.weight()
        if (index > from && (index - from == RECORDS || text + weight > RECORDS_TEXT)) {
            yield(subList(from, index))
            from = index
            text = 0
        }
        text += weight
    }
    if (from < size) yield(subList(from, size))
}

/**
 * A table that grew by more than one row in this many has the planner's statistics refreshed at once, instead of when autovacuum comes
 * by: it takes up to a minute, and for a table that was empty a moment ago the planner picks plans that take as long.
 */
private const val ANALYZE_GROWTH = 10

private object TableKeys : Table("table_keys") {
    val tableId = long("table_id")
    val kind = enumerationByName<KeyKind>("kind", 20)
    val name = varchar("name", 500)
    val columnNames = text("columns")
    val definition = text("definition").nullable()
}

/** Takes the database for this import; false when it left the catalog. */
internal suspend fun lockDatabase(databaseId: UInt): Boolean =
    SqlText("SELECT id FROM databases WHERE NOT marked_as_deleted AND id = ").bind(databaseId).sql(" FOR UPDATE")
        .rows { it.id("id") }.isNotEmpty()

/**
 * What an import compares with. Only an import that [brings][ImportContent] structure alone also reads the descriptions and the whole
 * lineage, to say what it left out; the others have no use for them, and a description can be long.
 */
internal suspend fun loadStoredCatalog(databaseId: UInt, brings: ImportContent): StoredCatalog {
    val texts = StringPool()
    val description = if (brings != ImportContent.EVERYTHING) "description" else "NULL::text AS description"
    val assets = SqlText(
        """SELECT id, kind, parent_id, name, state, state_changed_at, position, external_id, db_comment, table_type, row_estimate,
                  data_type, type_name, byte_length, char_length, numeric_precision, numeric_scale, nullable, default_expression,
                  generated, in_primary_key, in_unique, in_foreign_key, in_index, allowed_values, $description
             FROM assets WHERE state <> 'DELETED' AND database_id = """,
    ).bind(databaseId).sql(" ORDER BY id").rows { it.toStoredAsset(texts) }
    val keys = SqlText(
        "SELECT k.id, k.table_id, k.kind, k.name, k.columns, k.definition FROM table_keys k JOIN assets a ON a.id = k.table_id " +
            "WHERE a.database_id = ",
    ).bind(databaseId).sql(" ORDER BY k.id").rows { row ->
        // A key whose kind was damaged outside the app is not known to be there, so the import writes the table's keys again.
        val kind = row.requiredEnum<KeyKind>("kind", StoredRow("Table key", row.id("id"))) ?: return@rows null
        // The columns of a key are names of columns: the very strings the assets have, not one more of each for every key they are in.
        val columns = Json.decodeFromString<List<String>>(row.text("columns")).map(texts::shared)
        row.id("table_id") to KeySnapshot(kind, texts.shared(row.text("name")), columns, texts.shared(row.textOrNull("definition")))
    }.groupBy({ it.first }, { it.second })
    val links = SqlText(
        """SELECT l.id, l.kind, l.source_id, l.target_id, l.constraint_name, l.transformation, l.source_table_id
             FROM asset_links l JOIN assets a ON a.id = l.source_id WHERE l.provenance = 'DATABASE' AND a.database_id = """,
    ).bind(databaseId).rows { row ->
        StoredLink(
            id = row.id("id"),
            kind = LinkKind.valueOf(row.text("kind")),
            sourceId = row.id("source_id"),
            targetId = row.id("target_id"),
            constraintName = row.text("constraint_name"),
            transformation = row.optionalEnum<LinkTransformation>("transformation", StoredRow("Link", row.id("id"))),
            sourceTableId = row.id("source_table_id"),
        )
    }
    val lineage = if (brings == ImportContent.EVERYTHING) emptySet() else SqlText(
        """SELECT l.source_id, l.target_id
             FROM asset_links l JOIN assets a ON a.id = l.source_id WHERE l.kind = 'DERIVED_FROM' AND a.database_id = """,
    ).bind(databaseId).rows { it.id("source_id") to it.id("target_id") }.toSet()
    val (roots, others) = assets.partition { it.kind == AssetKind.DATABASE }
    return StoredCatalog(roots.single(), others, keys, links, lineage)
}

private fun Row.toStoredAsset(texts: StringPool) = StoredAsset(
    id = id("id"),
    kind = AssetKind.valueOf(text("kind")),
    parentId = idOrNull("parent_id"),
    name = texts.shared(text("name")),
    state = AssetState.valueOf(text("state")),
    stateChangedAt = long("state_changed_at"),
    structure = Structure(
        position = int("position"),
        externalId = texts.shared(textOrNull("external_id")),
        comment = textOrNull("db_comment"),
        tableType = optionalEnum<TableType>("table_type", StoredRow("Asset", id("id"))),
        rowEstimate = longOrNull("row_estimate"),
        dataType = texts.shared(textOrNull("data_type")),
        typeName = texts.shared(textOrNull("type_name")),
        byteLength = longOrNull("byte_length"),
        charLength = intOrNull("char_length"),
        precision = intOrNull("numeric_precision"),
        scale = intOrNull("numeric_scale"),
        nullable = boolOrNull("nullable"),
        defaultExpression = texts.shared(textOrNull("default_expression")),
        generated = bool("generated"),
        inPrimaryKey = bool("in_primary_key"),
        inUnique = bool("in_unique"),
        inForeignKey = bool("in_foreign_key"),
        inIndex = bool("in_index"),
        allowedValues = texts.shared(textOrNull("allowed_values")),
    ),
    description = textOrNull("description"),
)

/** Writes [plan] in the caller's transaction. */
internal class SyncWriter(private val databaseId: UInt, private val actingUserId: UInt) {
    private val now = System.currentTimeMillis()

    suspend fun write(plan: SyncPlan) {
        markRemoved(plan.removed)
        // Two columns can trade names: whatever is renamed or moved steps aside before anything takes its place.
        plan.renamed.mapNotNull { it.id }.chunked(CHUNK).forEach { ids ->
            SqlText("UPDATE assets SET name = '~' || id WHERE id = ").bindAnyId(ids).execute()
        }
        // New assets first: a table can move into a schema that is new as well.
        insert(plan.inserted)
        update(plan.updated)
        moveColumns(plan.renamed)
        replaceKeys(plan.rekeyed)
        writeLinks(plan)
        refreshLinkActivity()
        AssetEvents.insertRows(plan.events) {
            this[AssetEvents.ownerId] = it.assetId
            this[AssetEvents.userId] = actingUserId
            this[AssetEvents.timestamp] = now
            this[AssetEvents.eventType] = it.action.eventType().name
            this[AssetEvents.params] = encodeParams(it.params)
        }
        refreshStatistics(plan)
    }

    private suspend fun refreshStatistics(plan: SyncPlan) {
        // -1 in a table nobody has looked at yet.
        val known = SqlText(
            "SELECT relname, reltuples::bigint AS rows FROM pg_class WHERE oid IN ('assets'::regclass, 'asset_links'::regclass)",
        ).rows { it.text("relname") to it.long("rows") }.toMap()
        fun grew(table: String, by: Int) = by > 0 && by.toLong() * ANALYZE_GROWTH > known.getValue(table)
        if (grew("assets", plan.inserted.size) || grew("asset_links", plan.linksAdded.size)) {
            SqlText("ANALYZE assets, asset_links, table_keys").execute()
        }
    }

    private suspend fun markRemoved(assets: List<StoredAsset>) = assets.map { it.id }.chunked(CHUNK).forEach { ids ->
        SqlText("UPDATE assets SET state = 'REMOVED', state_changed_at = ").bind(now).sql(" WHERE id = ").bindAnyId(ids).execute()
    }

    private suspend fun update(nodes: List<Node>) = nodes.chunks().forEach { chunk ->
        SqlText(
            """UPDATE assets a SET name = r.name, parent_id = r.parent_id, schema_id = r.schema_id, state = 'ACTIVE',
                      state_changed_at = CASE WHEN a.state = 'ACTIVE' THEN a.state_changed_at ELSE """,
        ).bind(now).sql(" END, $SET_STRUCTURE FROM ").records(chunk).sql(" WHERE a.id = r.id").execute()
    }

    /** The columns a moved table lost earlier are in no plan, and they are in its new schema as well. */
    private suspend fun moveColumns(renamed: List<Node>) =
        renamed.filter { it.kind == AssetKind.TABLE }.mapNotNull { it.id }.chunked(CHUNK).forEach { ids ->
            SqlText(
                """UPDATE assets c SET schema_id = t.schema_id FROM assets t
                    WHERE t.id = c.table_id AND c.schema_id <> t.schema_id AND c.table_id = """,
            ).bindAnyId(ids).execute()
        }

    private suspend fun insert(nodes: List<Node>) {
        allocateIds(nodes)
        nodes.chunks().forEach { chunk ->
            SqlText(
                """INSERT INTO assets (id, kind, database_id, parent_id, schema_id, table_id, name, state, state_changed_at, created_at,
                                       $STRUCTURE_COLUMNS)
                   SELECT r.id, r.kind, """,
            ).bind(databaseId).sql(", r.parent_id, r.schema_id, r.table_id, r.name, 'ACTIVE', ").bind(now).sql(", ").bind(now)
                .sql(", $STRUCTURE_VALUES FROM ").records(chunk).execute()
        }
    }

    private suspend fun allocateIds(nodes: List<Node>) {
        if (nodes.isEmpty()) return
        val ids = SqlText("SELECT nextval(pg_get_serial_sequence('assets', 'id')) AS id FROM generate_series(1, ").bind(nodes.size.toLong())
            .sql(")").rows { it.id("id") }
        nodes.forEachIndexed { index, node -> node.id = ids[index] }
    }

    private fun SqlText.records(nodes: List<Node>): SqlText =
        sql("jsonb_to_recordset(CAST(").bind(buildJsonArray { nodes.forEach { add(it.record()) } }.toString())
            .sql(" AS jsonb)) AS r($RECORD_COLUMNS)")

    private fun Node.record(): JsonObject = buildJsonObject {
        val table = parent?.takeIf { kind == AssetKind.COLUMN }
        val schema = if (kind == AssetKind.TABLE) parent else table?.parent
        put("id", id?.toLong())
        put("kind", kind.name)
        put("parent_id", parent?.id?.toLong())
        put("schema_id", schema?.id?.toLong())
        put("table_id", table?.id?.toLong())
        put("name", name)
        put("position", structure.position)
        put("external_id", structure.externalId)
        put("db_comment", structure.comment)
        put("table_type", structure.tableType?.name)
        put("row_estimate", structure.rowEstimate)
        put("data_type", structure.dataType)
        put("type_name", structure.typeName)
        put("byte_length", structure.byteLength)
        put("char_length", structure.charLength)
        put("numeric_precision", structure.precision)
        put("numeric_scale", structure.scale)
        put("nullable", structure.nullable)
        put("default_expression", structure.defaultExpression)
        put("generated", structure.generated)
        put("in_primary_key", structure.inPrimaryKey)
        put("in_unique", structure.inUnique)
        put("in_foreign_key", structure.inForeignKey)
        put("in_index", structure.inIndex)
        put("allowed_values", structure.allowedValues)
    }

    private suspend fun replaceKeys(tables: List<Node>) {
        tables.mapNotNull { it.id }.chunked(CHUNK).forEach { ids ->
            SqlText("DELETE FROM table_keys WHERE table_id = ").bindAnyId(ids).execute()
        }
        TableKeys.insertRows(tables.flatMap { table -> table.keys.map { table to it } }) { (table, key) ->
            this[TableKeys.tableId] = checkNotNull(table.id).toLong()
            this[TableKeys.kind] = key.kind
            this[TableKeys.name] = key.name
            this[TableKeys.columnNames] = Json.encodeToString(key.columns)
            this[TableKeys.definition] = key.definition
        }
    }

    private suspend fun writeLinks(plan: SyncPlan) {
        plan.linksRemoved.chunked(CHUNK).forEach { ids ->
            SqlText("DELETE FROM asset_links WHERE id = ").bindAnyId(ids).execute()
        }
        AssetLinks.insertRows(plan.linksAdded) {
            this[AssetLinks.kind] = it.kind
            this[AssetLinks.sourceId] = checkNotNull(it.source.id)
            this[AssetLinks.targetId] = checkNotNull(it.target.id)
            this[AssetLinks.sourceTableId] = checkNotNull(it.source.table.id)
            this[AssetLinks.targetTableId] = checkNotNull(it.target.table.id)
            this[AssetLinks.provenance] = LinkProvenance.DATABASE
            this[AssetLinks.constraintName] = it.constraintName
            this[AssetLinks.position] = it.position
            this[AssetLinks.transformation] = it.transformation
            this[AssetLinks.createdAt] = now
        }
    }

    /**
     * A link is active while both of its ends are, whoever entered it and whichever databases they are in. An import holds only its own
     * database, so the two ends of a link can change at once: the lock makes the second one see what the first one did.
     */
    private suspend fun refreshLinkActivity() {
        lockCrossDatabaseLinks()
        // One end at a time: asked about either end at once, PostgreSQL would have to go through the links of every database.
        for (end in listOf("s", "t")) {
            SqlText(
                """UPDATE asset_links l SET active = NOT l.active
                     FROM assets s, assets t
                    WHERE s.id = l.source_id AND t.id = l.target_id
                      AND l.active <> (s.state = 'ACTIVE' AND t.state = 'ACTIVE') AND $end.database_id = """,
            ).bind(databaseId).execute()
        }
    }

    private companion object {
        /** The structural columns and their types in the JSON records; names are the same in `assets`. */
        val STRUCTURE = linkedMapOf(
            "position" to "integer",
            "external_id" to "text",
            "db_comment" to "text",
            "table_type" to "text",
            "row_estimate" to "bigint",
            "data_type" to "text",
            "type_name" to "text",
            "byte_length" to "bigint",
            "char_length" to "integer",
            "numeric_precision" to "integer",
            "numeric_scale" to "integer",
            "nullable" to "boolean",
            "default_expression" to "text",
            "generated" to "boolean",
            "in_primary_key" to "boolean",
            "in_unique" to "boolean",
            "in_foreign_key" to "boolean",
            "in_index" to "boolean",
            "allowed_values" to "text",
        )
        val STRUCTURE_COLUMNS = STRUCTURE.keys.joinToString(", ")
        val STRUCTURE_VALUES = STRUCTURE.keys.joinToString(", ") { "r.$it" }
        val SET_STRUCTURE = STRUCTURE.keys.joinToString(", ") { "$it = r.$it" }
        val RECORD_COLUMNS = "id bigint, kind text, parent_id bigint, schema_id bigint, table_id bigint, name text, " +
            STRUCTURE.entries.joinToString(", ") { (column, type) -> "$column $type" }
    }
}

private fun SyncAction.eventType(): AssetEventType = when (this) {
    SyncAction.REMOVED -> AssetEventType.REMOVED
    SyncAction.RESTORED -> AssetEventType.RESTORED
    SyncAction.RENAMED -> AssetEventType.RENAMED
    SyncAction.CHANGED -> AssetEventType.STRUCTURE_CHANGED
    SyncAction.ADDED -> error("A new asset has no history")
}
