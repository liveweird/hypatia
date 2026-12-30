package ch.nokillswit.catalog

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.text
import ch.nokillswit.query.QueryService
import ch.nokillswit.query.idsOf
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val GraphServiceKey = AttributeKey<GraphService>("GraphService")

/** More than this no browser lays out and nobody reads. */
const val MAX_GRAPH_NODES = 500
const val MAX_GRAPH_DEPTH = 5
private const val MAX_EDGE_LABELS = 5

enum class GraphLevel(val kind: AssetKind) { SCHEMA(AssetKind.SCHEMA), TABLE(AssetKind.TABLE), COLUMN(AssetKind.COLUMN) }

@Serializable
data class GraphNode(
    val id: UInt,
    val kind: AssetKind,
    val name: String,
    val databaseId: UInt,
    val databaseName: String,
    val engine: DatabaseEngine,
    val schemaId: UInt?,
    val schemaName: String?,
    val tableId: UInt?,
    val tableName: String?,
    val tableType: TableType?,
    val dataType: String?,
    val childCount: Int,
    val classifications: List<ClassificationRef>,
    /** The owner in effect. */
    val owner: OwnerRef?,
)

@Serializable
data class GraphEdge(val sourceId: UInt, val targetId: UInt, val kind: LinkKind, val count: Int, val labels: List<String>)

@Serializable
data class GraphResponse(
    val level: GraphLevel,
    val nodes: List<GraphNode>,
    val edges: List<GraphEdge>,
    val total: Int,
    val truncated: Boolean,
)

/** Which assets the graph shows: everything the filter and the query let through, or the surroundings of one asset. */
sealed interface GraphSelection {
    data class Matching(val filter: AssetFilter, val query: String?) : GraphSelection

    data class Around(val assetId: UInt, val depth: Int) : GraphSelection
}

/** The catalog as a graph: assets of one level and the links between them, a table (or schema) standing for what is inside it. */
class GraphService(private val database: R2dbcDatabase, private val queries: QueryService) {

    suspend fun graph(
        level: GraphLevel,
        kinds: Set<LinkKind>,
        linkedOnly: Boolean,
        selection: GraphSelection,
        userId: UInt,
    ): GraphResponse {
        val links = linksBetween(level, kinds, probed = selection is GraphSelection.Around)
        return when (selection) {
            is GraphSelection.Around -> suspendTransaction(database, readOnly = true) {
                respond(level, links, around(level, links, selection))
            }
            is GraphSelection.Matching -> if (selection.query == null) {
                suspendTransaction(database, readOnly = true) {
                    respond(level, links, matching(links, selection.filter.conditions("a", Reach.EVERYTHING), linkedOnly))
                }
            } else {
                queries.evaluate(selection.query, userId, Reach.EVERYTHING, teams = true) { query ->
                    val conditions = selection.filter.conditions("a", Reach.EVERYTHING) + standsFor(level, idsOf(query, Reach.EVERYTHING))
                    respond(level, links, matching(links, conditions, linkedOnly))
                }
            }
        }
    }

    /** Whether the node `a` is one of [found], or holds one of them. */
    private fun standsFor(level: GraphLevel, found: SqlText): SqlText {
        val ids = when (level) {
            GraphLevel.SCHEMA -> "COALESCE(x.schema_id, x.id)"
            GraphLevel.TABLE -> "COALESCE(x.table_id, x.id)"
            GraphLevel.COLUMN -> "x.id"
        }
        return SqlText("a.id IN (SELECT $ids FROM assets x WHERE x.id IN (").add(found).sql("))")
    }

    /** Active links as (`s`, `t`) pairs of nodes. Inside one schema there is nothing to draw between schemas. */
    private fun linksBetween(level: GraphLevel, kinds: Set<LinkKind>, probed: Boolean): String {
        val chosen = "l.active AND ${linkEndsSound("l", probed)} AND l.kind IN (${kinds.joinToString { "'$it'" }})"
        return when (level) {
            GraphLevel.SCHEMA ->
                "SELECT l.*, b.schema_id AS s, c.schema_id AS t FROM asset_links l JOIN assets b ON b.id = l.source_table_id " +
                    "JOIN assets c ON c.id = l.target_table_id WHERE $chosen AND b.schema_id <> c.schema_id"
            GraphLevel.TABLE -> "SELECT l.*, l.source_table_id AS s, l.target_table_id AS t FROM asset_links l WHERE $chosen"
            GraphLevel.COLUMN -> "SELECT l.*, l.source_id AS s, l.target_id AS t FROM asset_links l WHERE $chosen"
        }
    }

    private class Nodes(val ids: List<UInt>, val total: Int)

    private suspend fun matching(links: String, conditions: List<SqlText>, linkedOnly: Boolean): Nodes {
        val rows = SqlText("WITH nodes AS MATERIALIZED (SELECT a.id FROM assets a WHERE ").add(conditions.joined(" AND ")).sql(
            """), shown AS MATERIALIZED (
                 SELECT p.s, p.t FROM ($links) p WHERE p.s <> p.t AND p.s IN (SELECT id FROM nodes) AND p.t IN (SELECT id FROM nodes)
               ), degrees AS (SELECT e.id, count(*) AS degree FROM (SELECT s AS id FROM shown UNION ALL SELECT t FROM shown) e GROUP BY e.id)
               SELECT n.id, count(*) OVER () AS total FROM nodes n ${if (linkedOnly) "JOIN" else "LEFT JOIN"} degrees d ON d.id = n.id
                ORDER BY d.degree DESC NULLS LAST, n.id LIMIT $MAX_GRAPH_NODES""",
        ).rows { it.id("id") to it.int("total") }
        return Nodes(rows.map { it.first }, rows.firstOrNull()?.second ?: 0)
    }

    /** Walks out from the asset, its nearest nodes first when there are too many. */
    private suspend fun around(level: GraphLevel, links: String, selection: GraphSelection.Around): Nodes {
        val start = startOf(level, selection.assetId)
        // Between schemas a pair is the join of the links with their tables: it cannot be looked up by an index, so it is made once a
        // round. Between tables and between columns the pair is a column of the link itself, and each round looks up only its own
        // nodes by the indexes on `asset_links`.
        val step = if (level == GraphLevel.SCHEMA) {
            "JOIN (SELECT p.s AS a, p.t AS b FROM ($links) p UNION ALL SELECT p.t, p.s FROM ($links) p) e ON e.a = w.id"
        } else {
            "CROSS JOIN LATERAL (SELECT p.t AS b FROM ($links) p WHERE p.s = w.id UNION ALL SELECT p.s FROM ($links) p WHERE p.t = w.id) e"
        }
        val rows = SqlText("WITH RECURSIVE walk(id, depth) AS (SELECT a.id, 0 FROM assets a WHERE a.id = ").bindAnyId(start).sql(
            " UNION SELECT e.b, w.depth + 1 FROM walk w $step WHERE w.depth < ",
        ).bind(selection.depth.toLong()).sql(
            """) SELECT w.id, min(w.depth) AS depth, count(*) OVER () AS total FROM walk w GROUP BY w.id
                 ORDER BY depth, w.id LIMIT $MAX_GRAPH_NODES""",
        ).rows { it.id("id") to it.int("total") }
        return Nodes(rows.map { it.first }, rows.firstOrNull()?.second ?: 0)
    }

    /** The nodes of [level] that stand for the asset: itself, what holds it, or what it holds. */
    private suspend fun startOf(level: GraphLevel, assetId: UInt): List<UInt> {
        val found = SqlText("SELECT id FROM assets WHERE state = 'ACTIVE' AND ${inSoundDatabase("assets")} AND id = ").bind(assetId)
            .rows { it.id("id") }
        if (found.isEmpty()) throw NotFoundException("Asset not found")
        val related = "a.id IN (f.id, f.table_id, f.schema_id) OR f.id IN (a.table_id, a.schema_id)"
        return SqlText("SELECT a.id FROM assets f JOIN assets a ON $related ")
            .sql("OR (f.kind = 'DATABASE' AND a.database_id = f.database_id) WHERE a.state = 'ACTIVE' AND ${inSoundDatabase("a")} ")
            .sql("AND a.kind = ").bind(level.kind.name)
            .sql(" AND f.id = ").bind(assetId).rows { it.id("id") }
    }

    private suspend fun respond(level: GraphLevel, links: String, nodes: Nodes): GraphResponse {
        // The edges are between nodes that are shown: an asset that could not be read (it was damaged since the ids were found) is not.
        val shown = assets(nodes.ids).map { it.toNode() }
        val ids = shown.map { it.id }
        return GraphResponse(
            level = level,
            nodes = shown,
            edges = if (ids.isEmpty()) emptyList() else edges(level, links, ids),
            total = nodes.total,
            truncated = nodes.total > nodes.ids.size,
        )
    }

    private suspend fun edges(level: GraphLevel, links: String, ids: List<UInt>): List<GraphEdge> {
        // Two tables can duplicate each other's columns both ways round; that is still one relationship.
        fun end(function: String, side: String) = "CASE WHEN p.kind = 'DUPLICATES' THEN $function(p.s, p.t) ELSE p.$side END"
        val labels = if (level == GraphLevel.SCHEMA) {
            "'[]'"
        } else {
            "COALESCE(jsonb_path_query_array(jsonb_agg(b.name || ' → ' || c.name ORDER BY p.position, p.id) " +
                "FILTER (WHERE b.kind = 'COLUMN' AND c.kind = 'COLUMN'), '$[0 to ${MAX_EDGE_LABELS - 1}]'), '[]')::text"
        }
        return SqlText("SELECT ${end("LEAST", "s")} AS s, ${end("GREATEST", "t")} AS t, p.kind, count(*) AS number, $labels AS labels ")
            .sql("FROM ($links) p JOIN assets b ON b.id = p.source_id JOIN assets c ON c.id = p.target_id WHERE p.s = ").bindAnyId(ids)
            .sql(" AND p.t = ").bindAnyId(ids).sql(" GROUP BY 1, 2, 3 ORDER BY 1, 2, 3")
            .rows {
                val names = Json.decodeFromString<List<String>>(it.text("labels"))
                GraphEdge(it.id("s"), it.id("t"), LinkKind.valueOf(it.text("kind")), it.int("number"), names)
            }
    }
}

private fun AssetResponse.toNode() = GraphNode(
    id = id,
    kind = kind,
    name = name,
    databaseId = databaseId,
    databaseName = databaseName,
    engine = engine,
    schemaId = schemaId,
    schemaName = schemaName,
    tableId = tableId,
    tableName = tableName,
    tableType = tableType,
    dataType = dataType,
    childCount = childCount,
    classifications = (classifications + inheritedClassifications + columnClassifications).distinctBy { it.id },
    owner = effectiveOwner(owner, toadieOwner, inheritedOwner),
)
