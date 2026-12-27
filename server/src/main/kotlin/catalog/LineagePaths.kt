package ch.nokillswit.catalog

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.plugins.safeForLog
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import java.util.concurrent.Semaphore
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory

/*
 * The paths data takes, as a list: from a source to a result over one `DERIVED_FROM` link after another. This file reads the pairs
 * and names what was found; the search itself is `LineagePathSearch.kt`.
 */

val LineagePathServiceKey = AttributeKey<LineagePathService>("LineagePathService")

/** More rows than this nobody reads. */
const val MAX_LINEAGE_PATHS = 500

/** The most the picture walks, so that it can always show a listed path. */
const val MAX_LINEAGE_PATH_STEPS = MAX_LINEAGE_DEPTH

/** The pairs of one search: what it holds of them in the heap (`LineagePathMemoryTest`). */
const val MAX_LINEAGE_PATH_PAIRS = 50_000

/** The links one search follows to find its rows, and as many again to count their ways. */
const val MAX_LINEAGE_PATH_WORK = 2_000_000

/** The links followed to count the ways of the rows of one start. */
const val MAX_LINEAGE_WAYS_WORK = 200_000

/** Searches at once: the bound is on the heap, so it is for the process and not for an account. */
const val MAX_LINEAGE_PATH_SEARCHES = 2

/** For one statement; a search has one a step at most, a few to name what it lists and two for what is to check. */
private const val PATH_STATEMENT_SECONDS = 5

/** How much one search reads, does and answers; a parameter of the service so that each cap is tested with small numbers. */
internal class LineagePathLimits(
    val paths: Int = MAX_LINEAGE_PATHS,
    val steps: Int = MAX_LINEAGE_PATH_STEPS,
    val pairs: Int = MAX_LINEAGE_PATH_PAIRS,
    val work: Int = MAX_LINEAGE_PATH_WORK,
    val waysWork: Int = MAX_LINEAGE_WAYS_WORK,
    val searches: Int = MAX_LINEAGE_PATH_SEARCHES,
    val checks: Int = MAX_LINEAGE_CHECKS,
)

/** What a node of a path is: a table, or a column. */
enum class LineagePathLevel { TABLE, COLUMN }

@Serializable
data class LineagePathStep(
    val fromId: UInt,
    val toId: UInt,
    val tableLinks: Int,
    val columnLinks: Int,
    val transformations: List<LinkTransformation>,
    val unstated: Boolean,
    val provenances: List<LinkProvenance>,
    val toCheck: List<UInt>,
)

@Serializable
data class LineagePath(
    val nodeIds: List<UInt>,
    val ways: Int,
    val waysCut: Boolean,
    val moreUpstream: Boolean,
    val moreDownstream: Boolean,
)

@Serializable
data class LineagePathsResponse(
    val level: LineagePathLevel,
    val fromId: UInt?,
    val toId: UInt?,
    val tables: List<LineageTable>,
    val steps: List<LineagePathStep>,
    val paths: List<LineagePath>,
    val truncated: Boolean,
    val classifications: List<ClassificationRef>,
    val checksLeftOut: Boolean,
)

/** The columns of `asset_links` that hold the two nodes of a link at a level, and which links are steps there. */
private class LinkEnds(val from: String, val to: String, val condition: String)

private fun LineagePathLevel.linkEnds(): LinkEnds = when (this) {
    // Two different tables, whichever of their links is behind it.
    LineagePathLevel.TABLE -> LinkEnds("target_table_id", "source_table_id", "l.target_table_id <> l.source_table_id")
    // Links between columns only: one between two tables says nothing of columns.
    LineagePathLevel.COLUMN -> LinkEnds("target_id", "source_id", "l.source_id <> l.source_table_id")
}

/** The bits of [PairFacts.transformations]: one for each transformation in the order of the enumeration, then one for "not stated". */
private val TRANSFORMATION_BIT = LinkTransformation.entries.joinToString(
    separator = " ",
    prefix = "CASE l.transformation ",
    postfix = " ELSE ${1 shl LinkTransformation.entries.size} END",
) { "WHEN '${it.name}' THEN ${1 shl it.ordinal}" }

private val PROVENANCE_BIT = LinkProvenance.entries.joinToString(separator = " ", prefix = "CASE l.provenance ", postfix = " END") {
    "WHEN '${it.name}' THEN ${1 shl it.ordinal}"
}

/** By database, schema, table and column, as the lists sort places; the ids tell apart what only differs in case. */
private val BY_PLACE: Comparator<Place> = compareBy<Place> { it.table.databaseName.lowercase() }
    .thenBy { it.table.databaseId }
    .thenBy(nullsFirst<String>()) { it.table.schemaName?.lowercase() }
    .thenBy(nullsFirst<UInt>()) { it.table.schemaId }
    .thenBy { it.table.name.lowercase() }
    .thenBy { it.table.id }
    .thenBy(nullsFirst<String>()) { it.column?.name?.lowercase() }
    .thenBy(nullsFirst<UInt>()) { it.column?.id }

/** A node as it is named: its table, and the column when the node is one. */
private class Place(val table: LineageTable, val column: LineageColumn?) {
    val derivedFrom: Int get() = column?.derivedFrom ?: table.derivedFrom
    val feeds: Int get() = column?.feeds ?: table.feeds
}

/** The paths data takes, over at most [LineagePathLimits.pairs] pairs of the level asked for. */
class LineagePathService internal constructor(
    private val database: R2dbcDatabase,
    private val lineage: LineageService,
    private val limits: LineagePathLimits = LineagePathLimits(),
) {
    private val logger = LoggerFactory.getLogger(javaClass)

    /** Nobody waits for one: a waiting search would only hold its request. */
    private val running = Semaphore(limits.searches)

    /**
     * An end that was asked for: [node] is what the level reads it as, [roots] the nodes it stands for (the columns of a table at
     * column level), [tableId] its table and [columnId] the column that was asked for, if it was one.
     */
    private class End(val node: UInt, val roots: List<UInt>, val tableId: UInt, val columnId: UInt?)

    /** [truncated]: the read stopped at its cap, so some pairs of the question are missing. */
    private class Rows(val rows: List<PairRow>, val truncated: Boolean)

    private class Asked(val from: End?, val to: End?, val pairs: PathPairs, val truncated: Boolean)

    suspend fun paths(level: LineagePathLevel, fromId: UInt?, toId: UInt?, databaseId: UInt?): LineagePathsResponse {
        if (!running.tryAcquire()) throw TooManyRequestsException("Too many path searches are running: try again in a moment")
        try {
            return search(level, fromId, toId, databaseId)
        } finally {
            running.release()
        }
    }

    private suspend fun search(level: LineagePathLevel, fromId: UInt?, toId: UInt?, databaseId: UInt?): LineagePathsResponse {
        val asked = reading {
            noticeDamagedDatabases()
            val from = fromId?.let { end("fromId", it, level) }
            val to = toId?.let { end("toId", it, level) }
            // The rows of the driver are let go of here: the search runs over the arrays alone.
            val read = read(level, from, to, databaseId)
            Asked(from, to, packPairs(read.rows), read.truncated)
        }
        // No transaction, and so no connection, while the search runs.
        val graph = PathGraph(asked.pairs.from, asked.pairs.to)
        val found = findPaths(graph, question(asked.from, asked.to), limits)
        val listed = reading { answer(level, asked, graph, found) }
        return withChecks(listed)
    }

    /**
     * [listed], each step with the classifications it is to check for. It is read in a transaction of its own, so that nothing that
     * goes wrong with it (its time-out is one such) costs the paths: then, and with more rows than [LineagePathLimits.checks], no
     * step says anything and `checksLeftOut` does.
     */
    private suspend fun withChecks(listed: LineagePathsResponse): LineagePathsResponse {
        // A step that no link between columns is behind has nothing to check.
        val judged = listed.steps.filter { it.columnLinks > 0 }
        if (judged.isEmpty()) return listed
        return catchingFailures({ reading { checked(listed, judged) } }) { failure ->
            logger.warn("The results to check of a list of paths were left out", failure.safeForLog())
            listed.copy(checksLeftOut = true)
        }
    }

    private suspend fun checked(listed: LineagePathsResponse, judged: List<LineagePathStep>): LineagePathsResponse {
        val rows = checksOfSteps(listed.level, judged.map { it.fromId to it.toId }, limits.checks)
        if (rows.size > limits.checks) return listed.copy(checksLeftOut = true)
        if (rows.isEmpty()) return listed
        val classifications = classificationsInOrder(rows.mapTo(HashSet()) { it.classificationId })
        val byStep = rows.groupBy({ it.fromId to it.toId }, { it.classificationId })
        val steps = listed.steps.map { step ->
            val found = byStep[step.fromId to step.toId]?.toHashSet() ?: return@map step
            step.copy(toCheck = classifications.map { it.id }.filter { it in found })
        }
        return listed.copy(steps = steps, classifications = classifications)
    }

    private suspend fun <T> reading(block: suspend () -> T): T = suspendTransaction(database, readOnly = true) {
        queryTimeout = PATH_STATEMENT_SECONDS
        block()
    }

    private suspend fun end(name: String, assetId: UInt, level: LineagePathLevel): End {
        val (kind, tableId) = SqlText("SELECT a.id, a.kind, a.table_id FROM assets a WHERE a.state = 'ACTIVE' AND ")
            .sql("${inSoundDatabase("a")} AND a.id = ").bind(assetId)
            .rows { it.text("kind") to (it.idOrNull("table_id") ?: it.id("id")) }
            .singleOrNull() ?: throw NotFoundException("Asset not found")
        if (kind != AssetKind.TABLE.name && kind != AssetKind.COLUMN.name) {
            throw BadRequestException("$name must be a table or a column")
        }
        val columnId = assetId.takeIf { kind == AssetKind.COLUMN.name }
        return when (level) {
            LineagePathLevel.TABLE -> End(tableId, listOf(tableId), tableId, columnId)
            LineagePathLevel.COLUMN -> End(assetId, columnId?.let(::listOf) ?: columnsOf(tableId), tableId, columnId)
        }
    }

    private suspend fun columnsOf(tableId: UInt): List<UInt> =
        SqlText("SELECT c.id FROM assets c WHERE c.kind = 'COLUMN' AND c.state = 'ACTIVE' AND c.table_id = ").bind(tableId)
            .sql(" ORDER BY c.position, c.id").rows { it.id("id") }

    private fun question(from: End?, to: End?): PathQuestion = when {
        from != null && to != null -> PathQuestion.Between(from.roots, to.roots)
        from != null -> PathQuestion.From(from.roots)
        to != null -> PathQuestion.To(to.roots)
        else -> PathQuestion.Everything
    }

    /** The pairs the question needs: all of the scope, or those a walk from its end or ends meets. */
    private suspend fun read(level: LineagePathLevel, from: End?, to: End?, databaseId: UInt?): Rows = when {
        from == null && to == null -> overview(level, databaseId)
        to == null -> walk(level, checkNotNull(from).roots, downstream = true, limits.steps, limits.pairs)
        from == null -> walk(level, to.roots, downstream = false, limits.steps, limits.pairs)
        // The same table or column on both ends has no path.
        from.node == to.node -> Rows(emptyList(), truncated = false)
        else -> {
            // Every link of every path of up to the most steps is within half of them of one end or the other.
            val half = limits.pairs / 2
            val down = walk(level, from.roots, downstream = true, (limits.steps + 1) / 2, half)
            val up = walk(level, to.roots, downstream = false, limits.steps / 2, half)
            Rows(down.rows + up.rows, down.truncated || up.truncated)
        }
    }

    /** All pairs of the scope, or none when there are more than a search may read: half a graph would show wrong starting points. */
    private suspend fun overview(level: LineagePathLevel, databaseId: UInt?): Rows {
        val scope = SqlText()
        if (databaseId != null) {
            fun tablesOfIt() = SqlText("(SELECT x.id FROM assets x WHERE x.database_id = ").bind(databaseId).sql(" AND x.kind = 'TABLE')")
            scope.sql(" AND (l.source_table_id IN ").add(tablesOfIt()).sql(" OR l.target_table_id IN ").add(tablesOfIt()).sql(")")
        }
        val rows = pairs(level, scope, limits.pairs + 1)
        return if (rows.size > limits.pairs) Rows(emptyList(), truncated = true) else Rows(rows, truncated = false)
    }

    /** Level by level from [roots], at most [steps] of them; a level that would take the pairs past [budget] is left out whole. */
    private suspend fun walk(level: LineagePathLevel, roots: List<UInt>, downstream: Boolean, steps: Int, budget: Int): Rows {
        val ends = level.linkEnds()
        val near = if (downstream) ends.from else ends.to
        val rows = ArrayList<PairRow>()
        val walked = roots.toHashSet()
        var frontier = roots
        var step = 0
        while (step < steps && frontier.isNotEmpty()) {
            val left = budget - rows.size
            val next = pairs(level, SqlText(" AND l.$near = ").bindAnyId(frontier), left + 1)
            if (next.size > left) return Rows(rows, truncated = true)
            rows += next
            frontier = next.map { (if (downstream) it.to else it.from).toUInt() }.filter(walked::add)
            step++
        }
        return Rows(rows, truncated = false)
    }

    /** The pairs of the level that [narrow] leaves, each once with what its links say: the facts of a step ride with it. */
    private suspend fun pairs(level: LineagePathLevel, narrow: SqlText, limit: Int): List<PairRow> {
        val ends = level.linkEnds()
        return SqlText(
            "SELECT l.${ends.from} AS f, l.${ends.to} AS t, " +
                "count(*) FILTER (WHERE l.source_id = l.source_table_id) AS table_links, " +
                "count(*) FILTER (WHERE l.source_id <> l.source_table_id) AS column_links, " +
                "CAST(bit_or($TRANSFORMATION_BIT) AS bigint) AS transformations, " +
                "CAST(bit_or($PROVENANCE_BIT) AS bigint) AS provenances " +
                "FROM asset_links l WHERE ${lineageLink("l", probed = false)} AND ${ends.condition}",
        ).add(narrow).sql(" GROUP BY 1, 2 LIMIT ").bind(limit.toLong()).rows {
            val facts = PairFacts.of(it.int("table_links"), it.int("column_links"), it.int("transformations"), it.int("provenances"))
            PairRow(it.long("f").toInt(), it.long("t").toInt(), facts)
        }
    }

    /** Names what was found, in a transaction of its own: a path with a node that cannot be read by now is left out. */
    private suspend fun answer(level: LineagePathLevel, asked: Asked, graph: PathGraph, found: FoundPaths): LineagePathsResponse {
        val ends = listOfNotNull(asked.from, asked.to)
        val askedColumns = ends.mapNotNull { it.columnId }
        val nodes = found.paths.flatMapTo(HashSet()) { it.nodes }
        val columns = lineage.columns(if (level == LineagePathLevel.COLUMN) nodes + askedColumns else askedColumns.toSet())
        val tableIds = if (level == LineagePathLevel.COLUMN) columns.map { it.first } else nodes
        val tables = lineage.tables((tableIds + ends.map { it.tableId }).distinct().sorted())
        val places = places(level, nodes, tables, columns)

        val byNames = compareBy<FoundPath, Place>(BY_PLACE) { places.getValue(it.nodes.first()) }
            .thenBy(BY_PLACE) { places.getValue(it.nodes.last()) }
            .thenBy { it.nodes.size }
        // Between two chosen ends the shortest way comes first, also when an end is a table that stands for its columns.
        val order = if (ends.size == 2) compareBy<FoundPath> { it.nodes.size }.then(byNames) else byNames
        val readable = found.paths.filter { path -> path.nodes.all { it in places } }.sortedWith(order)
        val shown = readable.flatMapTo(HashSet()) { it.nodes }
        val shownTables = shown.mapTo(HashSet()) { places.getValue(it).table.id }.apply { addAll(ends.map { it.tableId }) }
        val shownColumns = columns.filter { it.second.id in shown || it.second.id in askedColumns }
            .groupBy({ it.first }, { it.second })

        // An end that was asked for is where the question begins: only the one the list chose says whether the flow goes on.
        val againstTheFlow = asked.from == null && asked.to != null
        val paths = readable.map { path ->
            val first = path.nodes.first()
            val last = path.nodes.last()
            LineagePath(
                nodeIds = path.nodes,
                ways = path.ways,
                // Ways over pairs that were not read are not counted; between two chosen ends every way is a row of its own.
                waysCut = path.waysCut || (asked.truncated && (asked.from == null || asked.to == null)),
                moreUpstream = asked.from == null &&
                    ((againstTheFlow && path.open) || places.getValue(first).derivedFrom > graph.linksIn(first)),
                moreDownstream = asked.to == null &&
                    ((!againstTheFlow && path.open) || places.getValue(last).feeds > graph.linksOut(last)),
            )
        }
        return LineagePathsResponse(
            level = level,
            fromId = asked.from?.node,
            toId = asked.to?.node,
            tables = tables.filter { it.id in shownTables }.map { it.copy(columns = shownColumns[it.id].orEmpty()) },
            steps = steps(asked.pairs, readable),
            paths = paths,
            truncated = asked.truncated || found.truncated,
            classifications = emptyList(),
            checksLeftOut = false,
        )
    }

    /** Where each of the [nodes] is; one that cannot be read any more has no place. */
    private fun places(
        level: LineagePathLevel,
        nodes: Set<UInt>,
        tables: List<LineageTable>,
        columns: List<Pair<UInt, LineageColumn>>,
    ): Map<UInt, Place> {
        val byTable = tables.associateBy { it.id }
        val byColumn = columns.associateBy { it.second.id }
        return nodes.mapNotNull { node ->
            val place = when (level) {
                LineagePathLevel.TABLE -> byTable[node]?.let { Place(it, null) }
                LineagePathLevel.COLUMN -> byColumn[node]?.let { (tableId, column) -> byTable[tableId]?.let { Place(it, column) } }
            }
            place?.let { node to it }
        }.toMap()
    }

    /** One step for each pair of neighbours on [paths], with the facts that came with the pair. */
    private fun steps(pairs: PathPairs, paths: List<FoundPath>): List<LineagePathStep> {
        val wanted = paths.flatMapTo(HashSet()) { it.nodes.zipWithNext() }
        return pairs.from.indices.mapNotNull { place ->
            val pair = pairs.from[place].toUInt() to pairs.to[place].toUInt()
            // Removed once told: a walk from each end may have read a pair twice.
            if (wanted.remove(pair)) step(pair.first, pair.second, PairFacts(pairs.facts[place])) else null
        }.sortedWith(compareBy<LineagePathStep> { it.fromId }.thenBy { it.toId })
    }

    private fun step(fromId: UInt, toId: UInt, facts: PairFacts) = LineagePathStep(
        fromId = fromId,
        toId = toId,
        tableLinks = facts.tableLinks,
        columnLinks = facts.columnLinks,
        transformations = LinkTransformation.entries.filter { facts.transformations and (1 shl it.ordinal) != 0 },
        unstated = facts.transformations and (1 shl LinkTransformation.entries.size) != 0,
        provenances = LinkProvenance.entries.filter { facts.provenances and (1 shl it.ordinal) != 0 },
        toCheck = emptyList(),
    )
}
