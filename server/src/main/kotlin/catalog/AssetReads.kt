package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.boolOrNull
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.intOrNull
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.requiredEnum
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

private const val PARENTS = "LEFT JOIN assets s ON s.id = a.schema_id LEFT JOIN assets t ON t.id = a.table_id"

/**
 * An asset with the assets above it: `a` the asset, `d` its database, `s` its schema, `t` its table. An asset of a database that is
 * damaged ([soundDatabase]) has no row here: nothing that reads through this finds it.
 */
internal val ASSET_WITH_PARENTS = "assets a JOIN databases d ON d.id = a.database_id AND ${soundDatabase("d")} $PARENTS"

/** [ASSET_WITH_PARENTS] for who must name an asset of a damaged database too: the removal of that database, and a history line. */
private const val ASSET_WITH_PARENTS_OF_ANY_DATABASE = "assets a JOIN databases d ON d.id = a.database_id $PARENTS"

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

/** One page of the assets matching [filter] that [reach] sees, and how many match. */
internal suspend fun assetPage(filter: AssetFilter, paging: PageRequest, reach: Reach): Pair<List<AssetResponse>, Long> {
    noticeDamagedDatabases()
    val where = { filter.conditions("a", reach).joined(" AND ") }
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
    noticeDamagedDatabases()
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
    toadieOwner = owners.toadie,
    inheritedOwner = owners.inherited,
    ownerQuestion = owners.question,
)

internal fun Row.pathOf(): String = AssetPath.format(
    if (text("kind") == AssetKind.DATABASE.name) {
        listOf(text("database_name"))
    } else {
        listOfNotNull(text("database_name"), textOrNull("schema_name"), textOrNull("table_name"), text("name"))
    },
)

/**
 * The asset's own row; what hangs on it (classifications, owners) is read after it, see [assets]. Null for a row that cannot be told,
 * which is left out. An origin or a table type that is damaged is read as not set (`infra/db/DamagedRows.kt`).
 */
private fun Row.toAsset(): AssetResponse? {
    val id = id("id")
    val of = StoredRow("Asset", id)
    return AssetResponse(
        id = id,
        kind = requiredEnum<AssetKind>("kind", of) ?: return null,
        name = text("name"),
        path = pathOf(),
        state = requiredEnum<AssetState>("state", of) ?: return null,
        databaseId = id("database_id"),
        databaseName = text("database_name"),
        engine = requiredEnum<DatabaseEngine>("engine", StoredRow("Database", id("database_id"))) ?: return null,
        schemaId = idOrNull("schema_id"),
        schemaName = textOrNull("schema_name"),
        tableId = idOrNull("table_id"),
        tableName = textOrNull("table_name"),
        parentId = idOrNull("parent_id"),
        position = int("position"),
        childCount = int("child_count"),
        comment = textOrNull("db_comment"),
        tableType = optionalEnum<TableType>("table_type", of),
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
        origin = optionalEnum<DataOrigin>("origin", of),
        originNote = textOrNull("origin_note"),
        annotatedAt = longOrNull("annotated_at"),
        annotatedByName = textOrNull("annotated_by_name"),
        revision = long("revision"),
        classifications = emptyList(),
        inheritedClassifications = emptyList(),
        columnClassifications = emptyList(),
        owner = null,
        toadieOwner = null,
        inheritedOwner = null,
        ownerQuestion = null,
    )
}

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
    ).rows { row -> row.toClassificationRef()?.let { Triple(row.id("asset_id"), row.text("via"), it) } }
    return rows.groupBy { it.first }.mapValues { (_, own) ->
        fun via(name: String) = own.filter { it.second == name }.map { it.third }
        val carried = via("OWN")
        AssetClassificationRefs(carried, via("INHERITED") - carried.toSet(), via("COLUMNS") - carried.toSet())
    }
}

/** Null for a classification whose category was damaged outside the app: it cannot be told, so it is left out (`DamagedRows`). */
internal fun Row.toClassificationRef(): ClassificationRef? {
    val id = id("id")
    return ClassificationRef(
        id = id,
        key = text("key"),
        name = text("name"),
        category = requiredEnum<ClassificationCategory>("category", StoredRow("Classification", id)) ?: return null,
        color = text("color"),
    )
}

/**
 * The owners an asset has itself, set by hand and given by Toadie, the nearest one above it, and the [question] which of its own two
 * counts where they differ.
 */
internal class AssetOwners(
    val own: OwnerRef?,
    val toadie: ToadieOwner?,
    val inherited: InheritedOwner?,
    val question: OwnerQuestion?,
) {
    val inEffect: OwnerRef? get() = effectiveOwner(own, toadie, inherited)
}

internal val NO_OWNERS = AssetOwners(null, null, null, null)

/**
 * The owners of every asset in [ids] that has one or sits below one: its own, the one Toadie gives it, and the nearest above (table,
 * schema, database), where the hand-set one comes before Toadie's on the same asset; and its question ([ownerQuestionsAmong]). One
 * statement, so that all of it is of one moment, and [TOADIE_OWNED] is read once however many assets are asked about.
 */
internal suspend fun ownersOf(ids: List<UInt>): Map<UInt, AssetOwners> {
    if (ids.isEmpty()) return emptyMap()
    val rows = SqlText("WITH p AS (SELECT id, database_id, schema_id, table_id FROM assets WHERE id = ").bindAnyId(ids).sql(
        """),
           h AS (SELECT p.id AS asset_id, (a.id = p.id) AS own, a.id AS holder_id, a.kind AS holder_kind, a.name AS holder_name,
                        a.owner_id
                   FROM p JOIN assets r ON r.database_id = p.database_id AND r.kind = 'DATABASE'
                   JOIN assets a ON a.id IN (p.id, p.table_id, p.schema_id, r.id)),
           g AS MATERIALIZED ($TOADIE_OWNED),
           said AS (SELECT h.*, '${OwnerSource.HAND}' AS source, h.owner_id AS given, NULL AS team FROM h WHERE h.owner_id IS NOT NULL
                    UNION ALL
                    SELECT h.*, '${OwnerSource.TOADIE}', g.owner_id, g.team FROM h JOIN g ON g.asset_id = h.holder_id),
           picked AS (SELECT DISTINCT ON (asset_id, own, (own AND source = '${OwnerSource.TOADIE}')) * FROM said
                       ORDER BY asset_id, own, (own AND source = '${OwnerSource.TOADIE}'),
                                CASE holder_kind WHEN 'TABLE' THEN 1 WHEN 'SCHEMA' THEN 2 ELSE 3 END, source),
           q AS MATERIALIZED (${ownerQuestionsAmong("(SELECT * FROM g WHERE g.asset_id IN (SELECT p.id FROM p))")})
           SELECT x.asset_id, x.own, x.source, x.holder_id, x.holder_kind, x.holder_name, o.id, o.key, o.name, o.contact,
                  x.team, w.title AS team_title, q.asset_id IS NOT NULL AS asked, q.kept_at, u.name AS kept_by_name
             FROM picked x JOIN owners o ON o.id = x.given
             LEFT JOIN toadie_entities w ON x.source = '${OwnerSource.TOADIE}' AND w.id = o.toadie_team_id
             LEFT JOIN q ON q.asset_id = x.asset_id
             LEFT JOIN users u ON u.id = q.kept_by""",
    ).rows { row ->
        val owner = OwnerRef(row.id("id"), row.text("key"), row.text("name"), row.textOrNull("contact"))
        val holder = OwnerHolder(row.id("holder_id"), AssetKind.valueOf(row.text("holder_kind")), row.text("holder_name"))
        val team = row.textOrNull("team")?.let { ToadieOwnerTeam(it, row.textOrNull("team_title").orEmpty()) }
        val question = if (row.bool("asked")) row.toOwnerQuestion() else null
        OwnerRow(row.id("asset_id"), row.bool("own"), OwnerSource.valueOf(row.text("source")), owner, holder, team, question)
    }
    return rows.groupBy { it.assetId }.mapValues { (_, found) ->
        val (own, above) = found.partition { it.own }
        AssetOwners(
            own = own.firstOrNull { it.source == OwnerSource.HAND }?.owner,
            toadie = own.firstNotNullOfOrNull { row -> row.team?.let { ToadieOwner(row.owner, it) } },
            inherited = above.firstOrNull()?.let { InheritedOwner(it.owner, it.holder, it.source) },
            // Every row of an asset says it; an asset with a question has rows of its own.
            question = found.first().question,
        )
    }
}

/** [team] is there for a row of [OwnerSource.TOADIE] only; [question] is the asset's, the same on each of its rows. */
private class OwnerRow(
    val assetId: UInt,
    val own: Boolean,
    val source: OwnerSource,
    val owner: OwnerRef,
    val holder: OwnerHolder,
    val team: ToadieOwnerTeam?,
    val question: OwnerQuestion?,
)

/** The assets with [ids] by name and place; [ofDamagedDatabases] also those of a database that cannot be told (it is being removed). */
internal suspend fun assetRefs(ids: Collection<UInt>, ofDamagedDatabases: Boolean = false): Map<UInt, AssetRef> {
    if (ids.isEmpty()) return emptyMap()
    noticeDamagedDatabases()
    val from = if (ofDamagedDatabases) ASSET_WITH_PARENTS_OF_ANY_DATABASE else ASSET_WITH_PARENTS
    return SqlText(
        """SELECT a.id, a.kind, a.name, a.state, a.database_id, a.schema_id, a.table_id,
                  d.name AS database_name, s.name AS schema_name, t.name AS table_name
             FROM $from WHERE a.state <> 'DELETED' AND a.id = """,
    ).bindAnyId(ids).rows { it.toAssetRef() }.associateBy { it.id }
}

/**
 * The path of an asset whatever its state, also of one that left the catalog with its database: the history of another asset may still
 * have to name it.
 */
internal suspend fun pathOfAnyAsset(id: UInt): String =
    SqlText("SELECT a.kind, a.name, d.name AS database_name, s.name AS schema_name, t.name AS table_name ")
        .sql("FROM $ASSET_WITH_PARENTS_OF_ANY_DATABASE WHERE a.id = ").bind(id).rows { it.pathOf() }.single()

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

/**
 * The active asset at [names] (a path from the database down), exact first and ignoring case otherwise; null when there is none that
 * [reach] sees.
 */
internal suspend fun assetIdAt(names: List<String>, reach: Reach): UInt? =
    assetAtStatement("a.id", names, reach).rows { it.id("id") }.firstOrNull()

/** The database of the active asset at [names], seen or not: for the audit trail, never for an answer. */
internal suspend fun databaseIdAt(names: List<String>): UInt? =
    assetAtStatement("a.database_id", names, Reach.EVERYTHING).rows { it.id("database_id") }.firstOrNull()

/** The statement of both: [column] of the asset at [names]. */
internal fun assetAtStatement(column: String, names: List<String>, reach: Reach): SqlText {
    val query = SqlText("SELECT $column, (d.name = ").bind(names[0])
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
    reach.seen("a.database_id")?.let { query.sql(" AND ").add(it) }
    return query.sql(" ORDER BY exact DESC, a.id LIMIT 1")
}

/** The keys of the table; one whose kind was damaged outside the app is left out (`DamagedRows`). */
internal suspend fun tableKeys(tableId: UInt): List<TableKey> =
    SqlText("SELECT id, kind, name, columns, definition FROM table_keys WHERE table_id = ").bind(tableId).sql(" ORDER BY id")
        .rows { row ->
            TableKey(
                kind = row.requiredEnum<KeyKind>("kind", StoredRow("Table key", row.id("id"))) ?: return@rows null,
                name = row.text("name"),
                columns = Json.decodeFromString<List<String>>(row.text("columns")),
                definition = row.textOrNull("definition"),
            )
        }

/** The statement of [linkCounts]: per kind, the links of the asset [id] whose two ends [reach] sees. */
internal fun linkCountsStatement(id: UInt, kind: AssetKind, reach: Reach): SqlText {
    val end = if (kind == AssetKind.TABLE) "_table_id" else "_id"
    val statement = SqlText("SELECT kind, count(*) FILTER (WHERE source$end = ").bind(id)
        .sql(") AS outgoing, count(*) FILTER (WHERE target$end = ").bind(id)
        .sql(") AS incoming, count(*) AS links FROM asset_links WHERE (source$end = ").bind(id)
        .sql(" OR target$end = ").bind(id).sql(") AND ${linkEndsSound("asset_links")}")
    reach.seenLink("asset_links")?.let { statement.sql(" AND ").add(it) }
    return statement.sql(" GROUP BY kind")
}

internal suspend fun linkCounts(asset: AssetResponse, reach: Reach): LinkCounts {
    val rows = linkCountsStatement(asset.id, asset.kind, reach)
        .rows { LinkKind.valueOf(it.text("kind")) to Triple(it.int("outgoing"), it.int("incoming"), it.int("links")) }
        .toMap()
    val none = Triple(0, 0, 0)
    val references = rows[LinkKind.REFERENCES] ?: none
    val lineage = rows[LinkKind.DERIVED_FROM] ?: none
    val duplicates = rows[LinkKind.DUPLICATES] ?: none
    // A duplicate has no direction: one between two columns of this table is one link, not two.
    return LinkCounts(references.first, references.second, lineage.first, lineage.second, duplicates.third)
}
