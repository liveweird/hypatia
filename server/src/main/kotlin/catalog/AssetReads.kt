package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.boolOrNull
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.intOrNull
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import io.r2dbc.spi.Row
import kotlinx.serialization.json.Json

/*
 * The catalog's reads, all in the caller's transaction. A list first picks the ids of its page and then [assets] reads those rows with
 * everything the response needs, so the expensive parts (child counts, inherited classifications) are paid for one page only.
 */

/** An asset with the assets above it: `a` the asset, `d` its database, `s` its schema, `t` its table. */
internal const val ASSET_WITH_PARENTS =
    "assets a JOIN databases d ON d.id = a.database_id " +
        "LEFT JOIN assets s ON s.id = a.schema_id LEFT JOIN assets t ON t.id = a.table_id"

private const val PATH_ORDER =
    "LOWER(d.name), d.id, LOWER(s.name) NULLS FIRST, s.id NULLS FIRST, LOWER(t.name) NULLS FIRST, t.id NULLS FIRST"

/** Sorts by place: database, schema, table, then a column by its position and anything else by name. */
internal const val BY_PATH = "$PATH_ORDER, CASE WHEN a.kind = 'COLUMN' THEN a.position END, LOWER(a.name), a.id"

/** [BY_PATH] backwards. */
internal const val BY_PATH_DESC =
    "LOWER(d.name) DESC, d.id DESC, LOWER(s.name) DESC NULLS LAST, s.id DESC NULLS LAST, " +
        "LOWER(t.name) DESC NULLS LAST, t.id DESC NULLS LAST, " +
        "CASE WHEN a.kind = 'COLUMN' THEN a.position END DESC, LOWER(a.name) DESC"

private val SORT_EXPRESSIONS = mapOf(
    "id" to "a.id",
    "name" to "LOWER(a.name)",
    "position" to "a.position",
    "rowEstimate" to "a.row_estimate",
    "dataType" to "LOWER(a.data_type)",
    "byteLength" to "a.byte_length",
    "annotatedAt" to "a.annotated_at",
)
private const val PATH_SORT = "path"
val ASSET_SORT_FIELDS: Set<String> = SORT_EXPRESSIONS.keys + PATH_SORT
val ASSET_DEFAULT_SORT: List<SortField> = listOf(SortField(PATH_SORT, descending = false))

private fun orderBy(sort: List<SortField>): String {
    val keys = sort.map { field ->
        val direction = if (field.descending) "DESC NULLS LAST" else "ASC NULLS LAST"
        if (field.name == PATH_SORT) {
            if (field.descending) BY_PATH_DESC else BY_PATH
        } else {
            "${SORT_EXPRESSIONS.getValue(field.name)} $direction"
        }
    }
    return (keys + "a.id").joinToString(", ")
}

/** One page of the assets matching [filter], and how many match. */
internal suspend fun assetPage(filter: AssetFilter, paging: PageRequest): Pair<List<AssetResponse>, Long> {
    val where = { filter.conditions("a").joined(" AND ") }
    val total = SqlText("SELECT count(*) FROM assets a WHERE ").add(where()).long()
    if (total == 0L) return emptyList<AssetResponse>() to 0L
    val ids = SqlText("SELECT a.id FROM $ASSET_WITH_PARENTS WHERE ").add(where())
        .sql(" ORDER BY ${orderBy(paging.sort)}").page(paging).rows { it.id("id") }
    return assets(ids) to total
}

internal fun SqlText.page(paging: PageRequest): SqlText =
    sql(" LIMIT ").bind(paging.pageSize.toLong()).sql(" OFFSET ").bind((paging.page - 1L) * paging.pageSize)

/**
 * The assets with [ids], in that order; ids of assets that left the catalog are skipped. The rows are read FIRST and what hangs on
 * them after: every statement has its own snapshot, so a revision read after the owner could pair a new revision with an older
 * owner, and an edit based on it would pass the revision check; read this way the worst is an older revision with newer metadata,
 * which ends in a harmless `409`.
 */
internal suspend fun assets(ids: List<UInt>): List<AssetResponse> {
    if (ids.isEmpty()) return emptyList()
    val rows = SqlText(
        """SELECT a.*, d.name AS database_name, d.engine, s.name AS schema_name, t.name AS table_name, u.name AS annotated_by_name,
                  (SELECT count(*) FROM assets k WHERE k.parent_id = a.id AND k.state = 'ACTIVE') AS child_count
             FROM $ASSET_WITH_PARENTS LEFT JOIN users u ON u.id = a.annotated_by
            WHERE a.state <> 'DELETED' AND a.id = """,
    ).bindAnyId(ids).rows { it.toAsset() }.associateBy { it.id }
    val classifications = classificationsOf(rows.keys.toList())
    val owners = ownersOf(rows.keys.toList())
    return ids.mapNotNull { id ->
        rows[id]?.withMetadata(classifications[id] ?: NO_CLASSIFICATIONS, owners[id] ?: NO_OWNERS)
    }
}

private fun AssetResponse.withMetadata(classifications: AssetClassificationRefs, owners: AssetOwners) = copy(
    classifications = classifications.own,
    inheritedClassifications = classifications.inherited,
    columnClassifications = classifications.ofColumns,
    owner = owners.own,
    inheritedOwner = owners.inherited,
)

internal fun Row.pathOf(): String = AssetPath.format(
    if (text("kind") == AssetKind.DATABASE.name) {
        listOf(text("database_name"))
    } else {
        listOfNotNull(text("database_name"), textOrNull("schema_name"), textOrNull("table_name"), text("name"))
    },
)

/** The asset's own row; what hangs on it (classifications, owners) is read after it, see [assets]. */
private fun Row.toAsset() = AssetResponse(
    id = id("id"),
    kind = AssetKind.valueOf(text("kind")),
    name = text("name"),
    path = pathOf(),
    state = AssetState.valueOf(text("state")),
    databaseId = id("database_id"),
    databaseName = text("database_name"),
    engine = DatabaseEngine.valueOf(text("engine")),
    schemaId = idOrNull("schema_id"),
    schemaName = textOrNull("schema_name"),
    tableId = idOrNull("table_id"),
    tableName = textOrNull("table_name"),
    parentId = idOrNull("parent_id"),
    position = int("position"),
    childCount = int("child_count"),
    comment = textOrNull("db_comment"),
    tableType = textOrNull("table_type")?.let(TableType::valueOf),
    rowEstimate = longOrNull("row_estimate"),
    dataType = textOrNull("data_type"),
    typeName = textOrNull("type_name"),
    byteLength = longOrNull("byte_length"),
    charLength = intOrNull("char_length"),
    numericPrecision = intOrNull("numeric_precision"),
    numericScale = intOrNull("numeric_scale"),
    nullable = boolOrNull("nullable"),
    defaultExpression = textOrNull("default_expression"),
    generated = bool("generated"),
    inPrimaryKey = bool("in_primary_key"),
    inUnique = bool("in_unique"),
    inForeignKey = bool("in_foreign_key"),
    inIndex = bool("in_index"),
    allowedValues = textOrNull("allowed_values")?.let { Json.decodeFromString<List<String>>(it) },
    description = textOrNull("description"),
    origin = textOrNull("origin")?.let(DataOrigin::valueOf),
    originNote = textOrNull("origin_note"),
    annotatedAt = longOrNull("annotated_at"),
    annotatedByName = textOrNull("annotated_by_name"),
    revision = long("revision"),
    classifications = emptyList(),
    inheritedClassifications = emptyList(),
    columnClassifications = emptyList(),
    owner = null,
    inheritedOwner = null,
)

/** The classifications that bear on one asset. [inherited] and [ofColumns] leave out what the asset already carries itself. */
internal class AssetClassificationRefs(
    val own: List<ClassificationRef>,
    val inherited: List<ClassificationRef>,
    val ofColumns: List<ClassificationRef>,
) {
    fun all(): List<ClassificationRef> = (own + inherited + ofColumns).distinctBy { it.id }
}

internal val NO_CLASSIFICATIONS = AssetClassificationRefs(emptyList(), emptyList(), emptyList())

/** The classifications of every asset in [ids] that has any. */
internal suspend fun classificationsOf(ids: List<UInt>): Map<UInt, AssetClassificationRefs> {
    if (ids.isEmpty()) return emptyMap()
    val rows = SqlText("WITH p AS (SELECT id, kind, database_id, schema_id, table_id FROM assets WHERE id = ").bindAnyId(ids).sql(
        """), x AS (
             SELECT p.id, 'OWN' AS via, ac.classification_id FROM p JOIN asset_classifications ac ON ac.asset_id = p.id
             UNION
             SELECT p.id, 'INHERITED', ac.classification_id
               FROM p JOIN assets r ON r.database_id = p.database_id AND r.kind = 'DATABASE'
               JOIN asset_classifications ac ON ac.asset_id IN (p.table_id, p.schema_id, r.id) AND ac.asset_id <> p.id
             UNION
             SELECT p.id, 'COLUMNS', ac.classification_id
               FROM p JOIN assets k ON k.table_id = p.id AND k.state = 'ACTIVE'
               JOIN asset_classifications ac ON ac.asset_id = k.id
              WHERE p.kind = 'TABLE')
           SELECT x.id AS asset_id, x.via, c.* FROM x JOIN classifications c ON c.id = x.classification_id
            ORDER BY c.position, LOWER(c.name)""",
    ).rows { Triple(it.id("asset_id"), it.text("via"), it.toClassificationRef()) }
    return rows.groupBy { it.first }.mapValues { (_, own) ->
        fun via(name: String) = own.filter { it.second == name }.map { it.third }
        val carried = via("OWN")
        AssetClassificationRefs(carried, via("INHERITED") - carried.toSet(), via("COLUMNS") - carried.toSet())
    }
}

internal fun Row.toClassificationRef() = ClassificationRef(
    id = id("id"),
    key = text("key"),
    name = text("name"),
    category = ClassificationCategory.valueOf(text("category")),
    color = text("color"),
)

/** The owner an asset has itself and the nearest one above it. */
internal class AssetOwners(val own: OwnerRef?, val inherited: InheritedOwner?)

internal val NO_OWNERS = AssetOwners(null, null)

/** The owners of every asset in [ids] that has one or sits below one: its own, and the nearest above (table, schema, database). */
internal suspend fun ownersOf(ids: List<UInt>): Map<UInt, AssetOwners> {
    if (ids.isEmpty()) return emptyMap()
    val rows = SqlText("WITH p AS (SELECT id, database_id, schema_id, table_id FROM assets WHERE id = ").bindAnyId(ids).sql(
        """)
           SELECT DISTINCT ON (p.id, (h.id = p.id)) p.id AS asset_id, (h.id = p.id) AS own,
                  h.id AS holder_id, h.kind AS holder_kind, h.name AS holder_name, o.id, o.key, o.name, o.contact
             FROM p JOIN assets r ON r.database_id = p.database_id AND r.kind = 'DATABASE'
             JOIN assets h ON h.id IN (p.id, p.table_id, p.schema_id, r.id) AND h.owner_id IS NOT NULL
             JOIN owners o ON o.id = h.owner_id
            ORDER BY p.id, (h.id = p.id), CASE h.kind WHEN 'TABLE' THEN 1 WHEN 'SCHEMA' THEN 2 ELSE 3 END""",
    ).rows { row ->
        val owner = OwnerRef(row.id("id"), row.text("key"), row.text("name"), row.textOrNull("contact"))
        val holder = OwnerHolder(row.id("holder_id"), AssetKind.valueOf(row.text("holder_kind")), row.text("holder_name"))
        OwnerRow(row.id("asset_id"), row.bool("own"), owner, holder)
    }
    return rows.groupBy { it.assetId }.mapValues { (_, found) ->
        AssetOwners(
            own = found.firstOrNull { it.own }?.owner,
            inherited = found.firstOrNull { !it.own }?.let { InheritedOwner(it.owner, it.holder) },
        )
    }
}

private class OwnerRow(val assetId: UInt, val own: Boolean, val owner: OwnerRef, val holder: OwnerHolder)

/** The assets with [ids] by name and place. */
internal suspend fun assetRefs(ids: Collection<UInt>): Map<UInt, AssetRef> {
    if (ids.isEmpty()) return emptyMap()
    return SqlText(
        """SELECT a.id, a.kind, a.name, a.state, a.database_id, a.schema_id, a.table_id,
                  d.name AS database_name, s.name AS schema_name, t.name AS table_name
             FROM $ASSET_WITH_PARENTS WHERE a.state <> 'DELETED' AND a.id = """,
    ).bindAnyId(ids).rows { it.toAssetRef() }.associateBy { it.id }
}

internal fun Row.toAssetRef() = AssetRef(
    id = id("id"),
    kind = AssetKind.valueOf(text("kind")),
    name = text("name"),
    path = pathOf(),
    state = AssetState.valueOf(text("state")),
    databaseId = id("database_id"),
    schemaId = idOrNull("schema_id"),
    tableId = idOrNull("table_id"),
)

/** The active asset at [names] (a path from the database down), exact first and ignoring case otherwise; null when there is none. */
internal suspend fun assetIdAt(names: List<String>): UInt? {
    val query = SqlText("SELECT a.id, (d.name = ").bind(names[0])
    names.getOrNull(1)?.let { query.sql(" AND COALESCE(s.name, a.name) = ").bind(it) }
    names.getOrNull(2)?.let { query.sql(" AND COALESCE(t.name, a.name) = ").bind(it) }
    query.sql(" AND a.name = ").bind(names.last())
    query.sql(") AS exact FROM $ASSET_WITH_PARENTS WHERE a.state = 'ACTIVE' AND NOT d.marked_as_deleted AND a.kind = ")
        .bind(AssetKind.entries[names.size - 1].name)
        .sql(" AND LOWER(d.name) = LOWER(").bind(names[0]).sql(")")
    val parents = listOf("s", "t")
    names.drop(1).forEachIndexed { index, name ->
        val alias = if (index == names.size - 2) "a" else parents[index]
        query.sql(" AND LOWER($alias.name) = LOWER(").bind(name).sql(")")
    }
    return query.sql(" ORDER BY exact DESC, a.id LIMIT 1").rows { it.id("id") }.firstOrNull()
}

internal suspend fun tableKeys(tableId: UInt): List<TableKey> =
    SqlText("SELECT kind, name, columns, definition FROM table_keys WHERE table_id = ").bind(tableId).sql(" ORDER BY id")
        .rows { row ->
            TableKey(
                kind = KeyKind.valueOf(row.text("kind")),
                name = row.text("name"),
                columns = Json.decodeFromString<List<String>>(row.text("columns")),
                definition = row.textOrNull("definition"),
            )
        }

internal suspend fun linkCounts(asset: AssetResponse): LinkCounts {
    val end = if (asset.kind == AssetKind.TABLE) "_table_id" else "_id"
    val rows = SqlText("SELECT kind, count(*) FILTER (WHERE source$end = ").bind(asset.id)
        .sql(") AS outgoing, count(*) FILTER (WHERE target$end = ").bind(asset.id)
        .sql(") AS incoming, count(*) AS links FROM asset_links WHERE source$end = ").bind(asset.id).sql(" OR target$end = ").bind(asset.id)
        .sql(" GROUP BY kind").rows { LinkKind.valueOf(it.text("kind")) to Triple(it.int("outgoing"), it.int("incoming"), it.int("links")) }
        .toMap()
    val none = Triple(0, 0, 0)
    val references = rows[LinkKind.REFERENCES] ?: none
    val lineage = rows[LinkKind.DERIVED_FROM] ?: none
    val duplicates = rows[LinkKind.DUPLICATES] ?: none
    // A duplicate has no direction: one between two columns of this table is one link, not two.
    return LinkCounts(references.first, references.second, lineage.first, lineage.second, duplicates.third)
}
