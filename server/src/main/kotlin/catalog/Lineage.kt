package ch.nokillswit.catalog

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.requiredEnum
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * The flow of data between tables: the `DERIVED_FROM` links that are in force, told as the data flows, which is from the `target`
 * of a link (the source of the data) to its `source` (the result).
 */

val LineageServiceKey = AttributeKey<LineageService>("LineageService")

/** More than this no browser lays out and nobody reads. */
const val MAX_LINEAGE_TABLES = 500
const val MAX_LINEAGE_FLOWS = 2_000
const val MAX_LINEAGE_LINKS = 5_000

/** Classification marks read for one answer: about two for every column it can list. */
const val MAX_LINEAGE_MARKS = 20_000
const val MAX_LINEAGE_DEPTH = 10
const val DEFAULT_LINEAGE_DEPTH = 3

@Serializable
data class LineageColumn(val id: UInt, val name: String, val dataType: String?, val derivedFrom: Int, val feeds: Int)

@Serializable
data class LineageTable(
    val id: UInt,
    val name: String,
    val tableType: TableType?,
    val databaseId: UInt,
    val databaseName: String,
    val engine: DatabaseEngine,
    val schemaId: UInt?,
    val schemaName: String?,
    val derivedFrom: Int,
    val feeds: Int,
    val columns: List<LineageColumn>,
)

@Serializable
data class LineageFlow(val fromId: UInt, val toId: UInt, val tableLinks: Int, val columnLinks: Int)

@Serializable
data class LineageLink(
    val id: UInt,
    val fromId: UInt,
    val toId: UInt,
    val fromTableId: UInt,
    val toTableId: UInt,
    val transformation: LinkTransformation?,
    val provenance: LinkProvenance,
)

/** An owner in effect and the tables of the answer it answers for. */
@Serializable
data class LineageOwnership(val owner: OwnerRef, val tableIds: List<UInt>)

/** A classification the answer carries: [tableIds] in effect (own, schema, database), [columnIds] by their own mark only. */
@Serializable
data class LineageClassified(val classification: ClassificationRef, val tableIds: List<UInt>, val columnIds: List<UInt>)

@Serializable
data class LineageResponse(
    val focusId: UInt?,
    val tables: List<LineageTable>,
    val flows: List<LineageFlow>,
    val links: List<LineageLink>,
    val total: Int,
    val truncated: Boolean,
    val linksTruncated: Boolean,
    val owners: List<LineageOwnership>,
    val classifications: List<LineageClassified>,
    val classificationsTruncated: Boolean,
)

/** Which flows are asked for: all of them (or those that touch one database), or those around one table. */
sealed interface LineageSelection {
    data class Everything(val databaseId: UInt?) : LineageSelection

    data class Around(val assetId: UInt, val upstream: Int, val downstream: Int) : LineageSelection
}

/** How much one answer holds at most; a parameter of the service so that the caps of flows and links are tested with small numbers. */
internal class LineageLimits(
    val tables: Int = MAX_LINEAGE_TABLES,
    val flows: Int = MAX_LINEAGE_FLOWS,
    val links: Int = MAX_LINEAGE_LINKS,
    val marks: Int = MAX_LINEAGE_MARKS,
)

/** A link of lineage that is in force. [probed] as in [linkEndsSound]: for the statements that look links up one table at a time. */
internal fun lineageLink(l: String, probed: Boolean) =
    "$l.kind = '${LinkKind.DERIVED_FROM.name}' AND $l.active AND ${linkEndsSound(l, probed)}"

/**
 * The tables within [upstream] steps towards what [start] is derived from and [downstream] steps towards what it feeds, the nearest
 * first, at most [limit] of them, each with the number found. `UNION` drops a `(table, depth)` that is there already, so a cycle
 * ends at the last step.
 */
internal fun lineageWalk(start: UInt, upstream: Int, downstream: Int, limit: Int): SqlText {
    // [near] is the column of a link that names the table stood on, [far] the one that names the table the step leads to.
    fun side(name: String, near: String, far: String, steps: Int) =
        SqlText("$name(id, depth) AS (SELECT a.id, 0 FROM assets a WHERE a.id = ").bind(start).sql(
            " UNION SELECT e.b, w.depth + 1 FROM $name w CROSS JOIN LATERAL (SELECT l.$far AS b FROM asset_links l " +
                "WHERE l.$near = w.id AND ${lineageLink("l", probed = true)} AND l.$far <> l.$near) e WHERE w.depth < ",
        ).bind(steps.toLong()).sql(")")
    return SqlText("WITH RECURSIVE ").add(side("up", "source_table_id", "target_table_id", upstream)).sql(", ")
        .add(side("down", "target_table_id", "source_table_id", downstream))
        .sql(
            " SELECT r.id, min(r.depth) AS depth, count(*) OVER () AS total " +
                "FROM (SELECT * FROM up UNION ALL SELECT * FROM down) r GROUP BY r.id ORDER BY depth, r.id LIMIT ",
        ).bind(limit.toLong())
}

/** The flows of the catalog, or those around one table, with the links and the columns behind them. */
class LineageService internal constructor(
    private val database: R2dbcDatabase,
    private val limits: LineageLimits = LineageLimits(),
) {
    /** The tables to show, in their order, and how many there were before the cap. */
    private class Found(val ids: List<UInt>, val total: Int)

    /** The classifications of an answer, or none of them and [truncated] when it carries more marks than are read. */
    private class Classified(val classifications: List<LineageClassified>, val truncated: Boolean)

    /** One classification on one table (in effect) or on one column (its own). */
    private class Mark(val onTable: Boolean, val assetId: UInt, val classificationId: UInt)

    suspend fun lineage(selection: LineageSelection): LineageResponse = suspendTransaction(database, readOnly = true) {
        noticeDamagedDatabases()
        when (selection) {
            is LineageSelection.Everything -> respond(null, everything(selection.databaseId))
            is LineageSelection.Around -> {
                val focus = focusTable(selection.assetId)
                respond(focus, around(focus, selection))
            }
        }
    }

    /** The table in the middle: the asset itself, or the table of a column. */
    private suspend fun focusTable(assetId: UInt): UInt {
        val (kind, tableId) = SqlText("SELECT a.id, a.kind, a.table_id FROM assets a WHERE a.state = 'ACTIVE' AND ")
            .sql("${inSoundDatabase("a")} AND a.id = ").bind(assetId)
            .rows { it.text("kind") to (it.idOrNull("table_id") ?: it.id("id")) }
            .singleOrNull() ?: throw NotFoundException("Asset not found")
        if (kind != AssetKind.TABLE.name && kind != AssetKind.COLUMN.name) {
            throw BadRequestException("focusId must be a table or a column")
        }
        return tableId
    }

    private suspend fun around(focus: UInt, selection: LineageSelection.Around): Found =
        found(lineageWalk(focus, selection.upstream, selection.downstream, limits.tables))

    /** Every table that takes part in a flow, those with the most flows first. */
    private suspend fun everything(databaseId: UInt?): Found {
        val statement = SqlText(
            "WITH pairs AS MATERIALIZED (SELECT DISTINCT l.target_table_id AS f, l.source_table_id AS t FROM asset_links l " +
                "WHERE ${lineageLink("l", probed = false)}",
        )
        if (databaseId != null) {
            fun tablesOfIt() = SqlText("(SELECT x.id FROM assets x WHERE x.database_id = ").bind(databaseId).sql(" AND x.kind = 'TABLE')")
            statement.sql(" AND (l.source_table_id IN ").add(tablesOfIt()).sql(" OR l.target_table_id IN ").add(tablesOfIt()).sql(")")
        }
        statement.sql(
            """), ends AS (SELECT f AS id, t AS other FROM pairs UNION ALL SELECT t, f FROM pairs),
               found AS (SELECT id, count(*) FILTER (WHERE other <> id) AS degree FROM ends GROUP BY id)
               SELECT id, count(*) OVER () AS total FROM found ORDER BY degree DESC, id LIMIT """,
        ).bind(limits.tables.toLong())
        return found(statement)
    }

    private suspend fun found(statement: SqlText): Found {
        val rows = statement.rows { it.id("id") to it.int("total") }
        return Found(rows.map { it.first }, rows.firstOrNull()?.second ?: 0)
    }

    private suspend fun respond(focusId: UInt?, found: Found): LineageResponse {
        val tables = tables(found.ids)
        val ids = tables.map { it.id }
        val allFlows = if (ids.isEmpty()) emptyList() else flows(ids, focusId)
        val flows = allFlows.take(limits.flows)
        val pairs = flows.mapTo(HashSet()) { it.fromId to it.toId }
        val stored = if (ids.isEmpty()) emptyList() else links(ids, focusId)
        val kept = stored.filter { (it.fromTableId to it.toTableId) in pairs }
        val columns = columns(kept.flatMapTo(HashSet()) { it.columnEnds() })
        // Every statement has its own snapshot: a link whose column is gone by now is left out, and with it a column nothing else ends at.
        val readable = columns.mapTo(HashSet()) { it.second.id }
        val links = kept.filter { readable.containsAll(it.columnEnds()) }
        val ends = links.flatMapTo(HashSet()) { it.columnEnds() }
        val columnsOfTables = columns.filter { it.second.id in ends }.groupBy({ it.first }, { it.second })
        val linksOfPairs = links.groupingBy { it.fromTableId to it.toTableId }.eachCount()
        val classified = classified(ids, ends)
        return LineageResponse(
            focusId = focusId,
            tables = tables.map { it.copy(columns = columnsOfTables[it.id].orEmpty()) },
            flows = flows,
            links = links,
            total = found.total,
            truncated = found.total > tables.size || allFlows.size > limits.flows,
            linksTruncated = flows.any { it.tableLinks + it.columnLinks > (linksOfPairs[it.fromId to it.toId] ?: 0) },
            owners = owners(ids),
            classifications = classified.classifications,
            classificationsTruncated = classified.truncated,
        )
    }

    /** The owners in effect of the tables [tableIds], as the graph tells them: a table's own, else the nearest above it. */
    private suspend fun owners(tableIds: List<UInt>): List<LineageOwnership> =
        ownersOf(tableIds).entries
            .mapNotNull { (tableId, owners) -> (owners.own ?: owners.inherited?.owner)?.let { it to tableId } }
            .groupBy({ it.first }, { it.second })
            .map { (owner, tables) -> LineageOwnership(owner, tables.sorted()) }
            .sortedWith(compareBy({ it.owner.name.lowercase() }, { it.owner.id }))

    /**
     * The confirmed classifications of the tables [tableIds] and the columns [columnIds]. The three table branches spell the own and
     * inherited ones of [classificationsOf] again: that read also joins over every column of a table and answers a whole registry row,
     * with its description, for every mark. Three equality joins, so that each is a probe of the primary key.
     */
    private suspend fun classified(tableIds: List<UInt>, columnIds: Set<UInt>): Classified {
        if (tableIds.isEmpty()) return Classified(emptyList(), truncated = false)
        val statement = SqlText(
            "WITH t AS (SELECT a.id, a.schema_id, r.id AS root FROM assets a " +
                "JOIN assets r ON r.database_id = a.database_id AND r.kind = 'DATABASE' WHERE a.id = ",
        ).bindAnyId(tableIds).sql(
            ") SELECT 'T' AS level, t.id AS asset_id, ac.classification_id FROM t JOIN asset_classifications ac ON ac.asset_id = t.id " +
                "UNION SELECT 'T', t.id, ac.classification_id FROM t JOIN asset_classifications ac ON ac.asset_id = t.schema_id " +
                "UNION SELECT 'T', t.id, ac.classification_id FROM t JOIN asset_classifications ac ON ac.asset_id = t.root",
        )
        if (columnIds.isNotEmpty()) {
            statement.sql(
                " UNION ALL SELECT 'C', ac.asset_id, ac.classification_id FROM asset_classifications ac WHERE ac.asset_id = ",
            ).bindAnyId(columnIds)
        }
        val marks = statement.sql(" LIMIT ").bind(limits.marks + 1L)
            .rows { Mark(it.text("level") == "T", it.id("asset_id"), it.id("classification_id")) }
        if (marks.size > limits.marks) return Classified(emptyList(), truncated = true)
        return Classified(named(marks), truncated = false)
    }

    /** [marks] under their classifications, in the order of the registry; one that cannot be told is left out with its marks. */
    private suspend fun named(marks: List<Mark>): List<LineageClassified> {
        if (marks.isEmpty()) return emptyList()
        val byClassification = marks.groupBy { it.classificationId }
        return SqlText("SELECT c.id, c.key, c.name, c.category, c.color FROM classifications c WHERE c.id = ")
            .bindAnyId(byClassification.keys).sql(" ORDER BY c.position, LOWER(c.name)")
            .rows { it.toClassificationRef() }
            .map { classification ->
                val (tables, columns) = byClassification.getValue(classification.id).partition { it.onTable }
                LineageClassified(classification, tables.map { it.assetId }.sorted(), columns.map { it.assetId }.sorted())
            }
    }

    private fun LineageLink.columnEnds(): List<UInt> = listOfNotNull(fromId.takeIf { it != fromTableId }, toId.takeIf { it != toTableId })

    /** The tables with [ids], in that order and without their columns; how much flows in and out is counted over the whole catalog. */
    internal suspend fun tables(ids: List<UInt>): List<LineageTable> {
        if (ids.isEmpty()) return emptyList()
        fun others(end: String, other: String) =
            "(SELECT count(DISTINCT l.$other) FROM asset_links l WHERE l.$end = a.id AND ${lineageLink("l", probed = true)} " +
                "AND l.$other <> l.$end)"
        val rows = SqlText(
            "SELECT a.id, a.name, a.table_type, a.database_id, d.name AS database_name, d.engine, a.schema_id, " +
                "s.name AS schema_name, ${others("source_table_id", "target_table_id")} AS derived_from, " +
                "${others("target_table_id", "source_table_id")} AS feeds " +
                "FROM $ASSET_WITH_PARENTS WHERE a.kind = 'TABLE' AND a.state = 'ACTIVE' AND a.id = ",
        ).bindAnyId(ids).rows { it.toLineageTable() }.associateBy { it.id }
        return ids.mapNotNull { rows[it] }
    }

    /** The links of lineage with both ends among the tables [ids]. */
    private fun among(ids: List<UInt>): SqlText =
        SqlText("${lineageLink("l", probed = false)} AND l.source_table_id = ").bindAnyId(ids)
            .sql(" AND l.target_table_id = ").bindAnyId(ids)

    /** The start of an `ORDER BY` of links or flows: with a focus, those that touch it come first. */
    private fun focusFirst(focusId: UInt?): SqlText =
        if (focusId == null) {
            SqlText()
        } else {
            SqlText("(l.target_table_id = ").bind(focusId).sql(" OR l.source_table_id = ").bind(focusId).sql(") DESC, ")
        }

    /** One more than the limit, so that it is known whether any was left out. */
    private suspend fun flows(ids: List<UInt>, focusId: UInt?): List<LineageFlow> =
        SqlText(
            "SELECT l.target_table_id AS from_id, l.source_table_id AS to_id, " +
                "count(*) FILTER (WHERE l.source_id = l.source_table_id) AS table_links, " +
                "count(*) FILTER (WHERE l.source_id <> l.source_table_id) AS column_links FROM asset_links l WHERE ",
        ).add(among(ids)).sql(" GROUP BY l.target_table_id, l.source_table_id ORDER BY ").add(focusFirst(focusId))
            .sql("l.target_table_id, l.source_table_id LIMIT ").bind(limits.flows + 1L)
            .rows { LineageFlow(it.id("from_id"), it.id("to_id"), it.int("table_links"), it.int("column_links")) }

    /** In the order of [flows], so that the limit keeps whole pairs of tables but the last. */
    private suspend fun links(ids: List<UInt>, focusId: UInt?): List<LineageLink> =
        SqlText(
            "SELECT l.id, l.target_id AS from_id, l.source_id AS to_id, l.target_table_id AS from_table_id, " +
                "l.source_table_id AS to_table_id, l.transformation, l.provenance FROM asset_links l WHERE ",
        ).add(among(ids)).sql(" ORDER BY ").add(focusFirst(focusId))
            .sql("l.target_table_id, l.source_table_id, l.position, l.id LIMIT ").bind(limits.links.toLong())
            .rows { it.toLineageLink() }

    /** The columns with [ids], each with the id of its table, in the order of the table. */
    internal suspend fun columns(ids: Set<UInt>): List<Pair<UInt, LineageColumn>> {
        if (ids.isEmpty()) return emptyList()
        fun others(end: String, other: String) =
            "(SELECT count(DISTINCT l.$other) FROM asset_links l WHERE l.$end = c.id AND ${lineageLink("l", probed = true)})"
        return SqlText(
            "SELECT c.id, c.table_id, c.name, c.data_type, ${others("source_id", "target_id")} AS derived_from, " +
                "${others("target_id", "source_id")} AS feeds " +
                "FROM assets c WHERE c.kind = 'COLUMN' AND c.state = 'ACTIVE' AND c.id = ",
        ).bindAnyId(ids).sql(" ORDER BY c.table_id, c.position, c.id").rows {
            it.id("table_id") to
                LineageColumn(it.id("id"), it.text("name"), it.textOrNull("data_type"), it.int("derived_from"), it.int("feeds"))
        }
    }
}

private fun Row.toLineageTable(): LineageTable? {
    val id = id("id")
    return LineageTable(
        id = id,
        name = text("name"),
        tableType = optionalEnum<TableType>("table_type", StoredRow("Asset", id)),
        databaseId = id("database_id"),
        databaseName = text("database_name"),
        engine = requiredEnum<DatabaseEngine>("engine", StoredRow("Database", id("database_id"))) ?: return null,
        schemaId = idOrNull("schema_id"),
        schemaName = textOrNull("schema_name"),
        derivedFrom = int("derived_from"),
        feeds = int("feeds"),
        columns = emptyList(),
    )
}

private fun Row.toLineageLink() = LineageLink(
    id = id("id"),
    fromId = id("from_id"),
    toId = id("to_id"),
    fromTableId = id("from_table_id"),
    toTableId = id("to_table_id"),
    transformation = optionalEnum<LinkTransformation>("transformation", StoredRow("Link", id("id"))),
    provenance = LinkProvenance.valueOf(text("provenance")),
)
