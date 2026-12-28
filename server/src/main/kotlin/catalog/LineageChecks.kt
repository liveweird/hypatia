package ch.nokillswit.catalog

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.known
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.translatingFailures
import ch.nokillswit.plugins.isOutOfTemporarySpace
import ch.nokillswit.plugins.isQueryCanceled
import ch.nokillswit.plugins.safeForLog
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import java.util.concurrent.Semaphore
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory

/*
 * The results to check: which result of a flow between two columns lacks a classification that its source carries. The rule is in
 * `.claude/docs/catalog-model.md` "Results to check"; here it is said once, in SQL, for whoever reads it.
 */

val LineageCheckServiceKey = AttributeKey<LineageCheckService>("LineageCheckService")

/** Lists read at once: each may hold a database connection for two statements of the whole catalog, so nobody waits for one. */
const val MAX_LINEAGE_CHECK_READS = 2

/** For one statement; the list has a count and a page, and a few small reads around them. */
private const val CHECK_STATEMENT_SECONDS = 5

/** Rows of one column's page; past it the answer says that there are more. */
const val MAX_ASSET_LINEAGE_CHECKS = 200

private const val TOO_MANY_CHECK_READS = "Too many lists of results to check are being read: try again in a moment"
private const val CHECKS_TOO_SLOW = "A database query of the list of results to check took longer than $CHECK_STATEMENT_SECONDS " +
    "seconds: a classification or a database with fewer results may be listed"
private const val CHECKS_TOO_LARGE = "The list of results to check needs more temporary disk space than a read may use: " +
    "a classification or a database with fewer results may be listed"

private val logger = LoggerFactory.getLogger(LineageCheckService::class.java)

/**
 * What the list sets for its own transaction before it reads; `LOCAL` ends with the transaction. PostgreSQL can expect a few hundred
 * times fewer rows of the rule's joins than there are (with a database filter, and in the generic plan of a prepared statement), and
 * then merges the side of the result on the classification alone and throws away rows by the hundred million; without merge joins it
 * hashes on the classification and the asset, whatever it expects (measured: 13 s to 1 s, 401,000 links). And compiling a statement
 * of this length costs more than it saves (measured: 2.7 s of 10 s at 2.5 million links). Figures: `persistence.md`.
 */
internal val CHECK_PLAN_SETTINGS = listOf("SET LOCAL enable_mergejoin = off", "SET LOCAL jit = off")

/**
 * What the list holds: the results to check, the decisions that a result does not need the classification, or those of the
 * decisions that say nothing now (`LineageSilentDecisions.kt`).
 */
enum class LineageCheckState { TO_CHECK, EXEMPT, SILENT }

/**
 * Which end of a flow the column of a page is: the `RESULT`, so what it is to check for itself, or the `SOURCE`, so the results that
 * are to check because of it.
 */
enum class LineageCheckRole { RESULT, SOURCE }

/** Why a decision says nothing now; of several that hold, the first here is told. */
enum class LineageSilence { COLUMN_REMOVED, NO_FLOW, RESULT_MARKED, SOURCE_UNMARKED }

/** [classification] is a key; [databaseId] is the database of the result. */
data class LineageCheckFilter(val classification: String?, val databaseId: UInt?, val state: LineageCheckState)

/**
 * One row of the list: a source [from], its result [to] and one [classification]. In the list of what is to check, the result lacks
 * what the source carries. The four fields from [exemptionId] are the decision that the result does not need it, null in that list;
 * [silentBecause] says why a decision says nothing now, and is null for a result to check and for a decision that applies.
 */
@Serializable
data class LineageCheck(
    val classification: ClassificationRef,
    val from: AssetRef,
    val to: AssetRef,
    val exemptionId: UInt?,
    val note: String?,
    val exemptedAt: Long?,
    val exemptedByName: String?,
    val silentBecause: LineageSilence?,
)

typealias LineageCheckPage = PageResponse<LineageCheck>

/** What one column is to check for and what was decided about it; [truncated] says that there are more rows than [items]. */
@Serializable
data class AssetLineageChecks(val items: List<LineageCheck>, val truncated: Boolean)

/**
 * One pair of columns that the rule finds for one classification, as the data flows from the source to the result: to check, or, when
 * [exemptionId] names a decision that the result does not need it, settled by that.
 */
internal data class CheckRow(val classificationId: UInt, val fromId: UInt, val toId: UInt, val exemptionId: UInt?)

/**
 * The results to check among the links between two columns that [narrow] holds for (one condition over `asset_links l`), for the
 * classification marks that [marks] holds for (one condition over `asset_classifications m`; either may name both): one row for
 * each classification and pair of columns, with `classification_id`, `from_id`, `to_id`, `from_table_id`, `to_table_id` and
 * `exemption_id`. A pair with an `exemption_id` is one a person has decided about: the rule still finds it, and whoever reads
 * keeps it apart from those to check.
 *
 * The source carries a mark through one of four equality joins (itself, its table, its schema, its database) and the result lacks it
 * through four `NOT EXISTS` of their own, never one `OR` or `IN` over the levels: so PostgreSQL can start from the marks or from the
 * links, whichever is fewer, and can join the result's side instead of asking about every row.
 */
internal fun lineageCheckRule(narrow: () -> SqlText, marks: () -> SqlText = { SqlText("TRUE") }): SqlText {
    /** The column links a source carries its mark `m` to; [joins] leads from the mark to the link `l`. */
    fun carried(joins: String) = SqlText(
        "SELECT m.classification_id, l.target_id AS from_id, l.source_id AS to_id, l.target_table_id AS from_table_id, " +
            "l.source_table_id AS to_table_id, l.transformation FROM asset_classifications m $joins " +
            "WHERE ${lineageLink("l", probed = false)} AND l.source_id <> l.source_table_id AND (",
    ).add(narrow()).sql(") AND (").add(marks()).sql(")")

    return SqlText("WITH carried AS (")
        // On the source column, on its table, on its schema and on its database.
        .add(carried("JOIN asset_links l ON l.target_id = m.asset_id"))
        .sql(" UNION ALL ")
        .add(carried("JOIN asset_links l ON l.target_table_id = m.asset_id"))
        .sql(" UNION ALL ")
        .add(carried("JOIN assets t ON t.schema_id = m.asset_id AND t.kind = 'TABLE' JOIN asset_links l ON l.target_table_id = t.id"))
        .sql(" UNION ALL ")
        .add(
            carried(
                "JOIN assets r ON r.id = m.asset_id AND r.kind = 'DATABASE' " +
                    "JOIN assets t ON t.database_id = r.database_id AND t.kind = 'TABLE' JOIN asset_links l ON l.target_table_id = t.id",
            ),
        )
        .sql(
            ") SELECT c.classification_id, c.from_id, c.to_id, c.from_table_id, c.to_table_id, e.id AS exemption_id " +
                "FROM carried c JOIN assets rt ON rt.id = c.to_table_id " +
                "LEFT JOIN lineage_exemptions e " +
                "ON e.to_id = c.to_id AND e.from_id = c.from_id AND e.classification_id = c.classification_id WHERE " +
                "NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = c.to_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = c.to_table_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "WHERE x.asset_id = rt.schema_id AND x.classification_id = c.classification_id) " +
                "AND NOT EXISTS (SELECT 1 FROM asset_classifications x " +
                "JOIN assets rr ON rr.id = x.asset_id AND rr.kind = 'DATABASE' " +
                "WHERE rr.database_id = rt.database_id AND x.classification_id = c.classification_id) " +
                "GROUP BY c.classification_id, c.from_id, c.to_id, c.from_table_id, c.to_table_id, e.id " +
                "HAVING bool_or(c.transformation IS DISTINCT FROM '${LinkTransformation.AGGREGATED.name}')",
        )
}

/**
 * The rule over the links [linkIds] alone and the classifications [classificationIds], at most one row past [limit], so that it is
 * known whether any was left out. A link that is not named is not judged, not even beside a named one of the same pair.
 */
internal fun checksOfLinksStatement(linkIds: Collection<UInt>, classificationIds: Collection<UInt>, limit: Int): SqlText =
    lineageCheckRule(
        narrow = { SqlText("l.id = ").bindAnyId(linkIds) },
        marks = { SqlText("m.classification_id = ").bindAnyId(classificationIds) },
    ).sql(" LIMIT ").bind(limit + 1L)

/** The rows of [checksOfLinksStatement], in the caller's transaction and in no particular order. */
internal suspend fun checksOfLinks(linkIds: Collection<UInt>, classificationIds: Collection<UInt>, limit: Int): List<CheckRow> =
    checksOfLinksStatement(linkIds, classificationIds, limit).rows { it.toCheckRow() }

/**
 * What the rule says of the flow from the column [fromId] to the column [toId] for one classification, in the caller's transaction;
 * null when there is nothing to check. A link is stored from the result to the source, so the result is its `source_id`.
 */
internal suspend fun checkOfFlow(fromId: UInt, toId: UInt, classificationId: UInt): CheckRow? =
    lineageCheckRule(
        narrow = { SqlText("l.source_id = ").bind(toId).sql(" AND l.target_id = ").bind(fromId) },
        marks = { SqlText("m.classification_id = ").bind(classificationId) },
    ).rows { it.toCheckRow() }.singleOrNull()

private fun Row.toCheckRow() = CheckRow(id("classification_id"), id("from_id"), id("to_id"), idOrNull("exemption_id"))

/**
 * The rows of the rule for the column [columnId] as the end [role] of a flow, for every classification that can be told, at most one
 * past [limit]. It is the narrowing of [checkOfFlow] to one of its two ends, so it starts from the links of the column. A link is
 * stored from the result to the source.
 */
internal fun checksOfColumnStatement(columnId: UInt, role: LineageCheckRole, limit: Int): SqlText {
    val end = when (role) {
        LineageCheckRole.RESULT -> "l.source_id"
        LineageCheckRole.SOURCE -> "l.target_id"
    }
    val rule = lineageCheckRule(narrow = { SqlText("$end = ").bind(columnId) }, marks = ::marksThatCanBeTold)
    return SqlText("SELECT f.classification_id, f.from_id, f.to_id, f.exemption_id FROM (").add(rule)
        .sql(") f LIMIT ").bind(limit + 1L)
}

/** One step of a listed path that is to check for one classification: two tables or two columns, as the level of the paths reads them. */
internal data class StepCheck(val classificationId: UInt, val fromId: UInt, val toId: UInt)

/**
 * The ids as one array, cast from its text. Use it only where the cast is evaluated once, as in a sub-select: in a condition that
 * filters rows it is evaluated again for every row (measured: 14.6 s for 1,250 ids over 400,000 rows, 0.7 s read once).
 */
private fun SqlText.bindArray(ids: List<UInt>): SqlText = sql("CAST(").bind(ids.joinToString(",", "{", "}")).sql(" AS bigint[])")

/**
 * The pairs to check under the [steps] of listed paths (each from a source to a result: tables or columns, as [level] says), for
 * every classification, at most one row past [limit]. At `COLUMN` a row is the rule's own; at `TABLE` a step is one row for a
 * classification, whatever number of the column pairs under it is to check. A flow that a person has decided about is not one,
 * which is said inside the rule's narrowing for the reason [checksOfCatalog] gives.
 *
 * The narrowing names the source ends twice: as an array that an index can be asked for, and, with the result ends, as the pairs
 * themselves, so that only the flows of the steps are judged and counted. `IS TRUE` keeps the second a filter over a hashed set,
 * whatever PostgreSQL expects of it. The settings of the list ([CHECK_PLAN_SETTINGS]) are not needed here (`persistence.md`).
 */
internal fun stepChecksStatement(level: LineagePathLevel, steps: List<Pair<UInt, UInt>>, limit: Int): SqlText {
    val tables = level == LineagePathLevel.TABLE
    val from = if (tables) "l.target_table_id" else "l.target_id"
    val to = if (tables) "l.source_table_id" else "l.source_id"
    val rule = lineageCheckRule(
        narrow = {
            SqlText("$from = ANY(CAST((SELECT ").bindArray(steps.map { it.first }.distinct()).sql(") AS bigint[]))")
                .sql(" AND (($from, $to) IN (SELECT * FROM unnest(").bindArray(steps.map { it.first }).sql(", ")
                .bindArray(steps.map { it.second }).sql("))) IS TRUE AND NOT $DECIDED")
        },
    )
    val select = if (tables) {
        "SELECT DISTINCT f.classification_id, f.from_table_id AS from_node, f.to_table_id AS to_node"
    } else {
        "SELECT f.classification_id, f.from_id AS from_node, f.to_id AS to_node"
    }
    return SqlText("$select FROM (").add(rule).sql(") f LIMIT ").bind(limit + 1L)
}

/** The rows of [stepChecksStatement], in the caller's transaction and in no particular order. */
internal suspend fun checksOfSteps(level: LineagePathLevel, steps: List<Pair<UInt, UInt>>, limit: Int): List<StepCheck> =
    stepChecksStatement(level, steps, limit).rows { StepCheck(it.id("classification_id"), it.id("from_node"), it.id("to_node")) }

/** The classifications [ids] in the order of the registry; one that is deleted or damaged is left out. */
internal suspend fun classificationsInOrder(ids: Collection<UInt>): List<ClassificationRef> =
    SqlText("SELECT c.id, c.key, c.name, c.category, c.color FROM classifications c WHERE NOT c.marked_as_deleted AND c.id = ")
        .bindAnyId(ids).sql(" ORDER BY c.position, LOWER(c.name), c.id").rows { it.toClassificationRef() }

/** The marks of the classifications that can be told: a deleted or damaged one is left out. */
private fun marksThatCanBeTold(): SqlText =
    SqlText("m.classification_id NOT IN (SELECT x.id FROM classifications x WHERE x.marked_as_deleted OR NOT ")
        .sql("${known<ClassificationCategory>("x.category")})")

/** A decision about the flow of the link `l` for the mark `m`: the data goes from the link's target to its source. */
private const val DECIDED = "EXISTS (SELECT 1 FROM lineage_exemptions d " +
    "WHERE d.to_id = l.source_id AND d.from_id = l.target_id AND d.classification_id = m.classification_id)"

/**
 * The rule over the whole catalog, or over the results in the database [databaseId], for one classification or for every one that
 * can be told (a deleted or damaged one is left out here, so that the count and the pages agree), and for the pairs of one [state].
 *
 * The state is said inside the rule's own narrowing, not by a filter on `exemption_id` around it: PostgreSQL takes such a filter
 * into the rule's `LEFT JOIN`, expects next to no row to pass it and joins the pages to the assets row by row (measured: seconds
 * for a page that takes tenths). So every row of the list to check has no `exemption_id`, and every row of the other has one.
 */
internal fun checksOfCatalog(classificationId: UInt?, databaseId: UInt?, state: LineageCheckState): SqlText {
    check(state != LineageCheckState.SILENT) { "The silent decisions are not rows of the rule" }
    return lineageCheckRule(
        narrow = {
            val decided = SqlText(if (state == LineageCheckState.EXEMPT) DECIDED else "NOT $DECIDED")
            if (databaseId == null) {
                decided
            } else {
                decided.sql(" AND l.source_table_id IN (SELECT x.id FROM assets x WHERE x.database_id = ").bind(databaseId)
                    .sql(" AND x.kind = 'TABLE')")
            }
        },
        marks = {
            if (classificationId == null) {
                marksThatCanBeTold()
            } else {
                SqlText("m.classification_id = ").bind(classificationId)
            }
        },
    )
}

/** How many rows [checkPageStatement] pages through. */
internal fun checkCountStatement(classificationId: UInt?, databaseId: UInt?, state: LineageCheckState): SqlText =
    SqlText("SELECT count(*) FROM (").add(checksOfCatalog(classificationId, databaseId, state)).sql(") f")

/**
 * One page of the rows: by classification in the order of the registry, then by the place of the result, then by the source, which
 * is total (a pair of columns is found once for a classification). The decisions themselves are read afterwards, by their ids
 * ([decisionsStatement]): joined here, beside a rule that PostgreSQL expects one row of, every row scanned the whole table of them
 * (measured: 26 s for a page of 20,000 decisions).
 */
internal fun checkPageStatement(classificationId: UInt?, databaseId: UInt?, state: LineageCheckState, paging: PageRequest): SqlText =
    SqlText(
        "SELECT f.from_id, f.to_id, f.exemption_id, c.id, c.key, c.name, c.category, c.color FROM $ASSET_WITH_PARENTS JOIN (",
    ).add(checksOfCatalog(classificationId, databaseId, state)).sql(
        ") f ON f.to_id = a.id JOIN classifications c ON c.id = f.classification_id " +
            "ORDER BY c.position, LOWER(c.name), c.id, $BY_PATH, f.from_id",
    ).page(paging)

/** What the decisions [ids] say: their notes, when they were made and by whom. */
private fun decisionsStatement(ids: Collection<UInt>): SqlText = SqlText(
    "SELECT e.id, e.note, e.created_at, u.name AS created_by_name FROM lineage_exemptions e " +
        "JOIN users u ON u.id = e.created_by WHERE e.id = ",
).bindAnyId(ids)

/** A row of the page before its two columns and its decision are read. */
private class ListedCheck(val classification: ClassificationRef, val fromId: UInt, val toId: UInt, val exemptionId: UInt?) {
    val flow get() = DecidedFlow(classification.id, fromId, toId)
}

private fun Row.toListedCheck(): ListedCheck? =
    toClassificationRef()?.let { ListedCheck(it, id("from_id"), id("to_id"), idOrNull("exemption_id")) }

private class Decision(val note: String?, val at: Long, val byName: String)

/**
 * The list of the results to check across the catalog. It reads by the one rule, so it names the pairs that the lineage read names;
 * the silent decisions are those that the rule does not find. The read of one column ([ofColumn]) is by the same rule, capped at
 * [maxOfColumn] rows.
 * At most [MAX_LINEAGE_CHECK_READS] are read at once (`429`), and each statement has [CHECK_STATEMENT_SECONDS] seconds: past that,
 * or past the temporary space it may have, the answer is a `400` that says a narrower list may be read. [beforeReading] runs in the
 * read's transaction once that is set up, where a test looks at what it was set up with.
 */
class LineageCheckService(
    private val database: R2dbcDatabase,
    private val maxOfColumn: Int = MAX_ASSET_LINEAGE_CHECKS,
    private val beforeReading: suspend () -> Unit = {},
) {
    private val running = Semaphore(MAX_LINEAGE_CHECK_READS)

    suspend fun list(filter: LineageCheckFilter, paging: PageRequest): LineageCheckPage {
        if (!running.tryAcquire()) throw TooManyRequestsException(TOO_MANY_CHECK_READS)
        try {
            return translatingFailures(::overBudget) {
                suspendTransaction(database, readOnly = true) {
                    queryTimeout = CHECK_STATEMENT_SECONDS
                    CHECK_PLAN_SETTINGS.forEach { exec(it) }
                    beforeReading()
                    read(filter, paging)
                }
            }
        } finally {
            running.release()
        }
    }

    private fun overBudget(failure: Exception): BadRequestException? = when {
        failure.isQueryCanceled() -> BadRequestException(CHECKS_TOO_SLOW)
        failure.isOutOfTemporarySpace() -> {
            logger.warn("A list of results to check ran out of temporary space", failure.safeForLog())
            BadRequestException(CHECKS_TOO_LARGE)
        }
        else -> null
    }

    /**
     * The column [columnId] as the end [role] of its flows: what is to check, what is decided and what such a decision no longer
     * says, about the column itself or about the results made from it. Null when no read tells such an asset. It takes none of the
     * places of [list], whose statements are of the whole catalog: these start from the links and the decisions of one column.
     */
    suspend fun ofColumn(columnId: UInt, role: LineageCheckRole): AssetLineageChecks? =
        suspendTransaction(database, readOnly = true) {
            val asset = assetRefs(listOf(columnId))[columnId] ?: return@suspendTransaction null
            if (asset.kind != AssetKind.COLUMN) return@suspendTransaction AssetLineageChecks(emptyList(), false)
            val found = checksOfColumnStatement(columnId, role, maxOfColumn).rows { it.toCheckRow() }
            val decided = decisionsOfColumnStatement(columnId, role, maxOfColumn).rows { it.toCheckRow() }
            // A decision that the rule did not answer says nothing now.
            val speaking = found.mapNotNullTo(HashSet()) { it.exemptionId }
            val silent = decided.filterNot { it.exemptionId in speaking }
            val silentIds = silent.mapNotNullTo(HashSet()) { it.exemptionId }
            val kept = (found + silent).take(maxOfColumn)
            val classifications = classificationsInOrder(kept.map { it.classificationId }.distinct())
            val order = classifications.withIndex().associate { it.value.id to it.index }
            val byId = classifications.associateBy { it.id }
            val listed = kept.mapNotNull { row ->
                byId[row.classificationId]?.let { ListedCheck(it, row.fromId, row.toId, row.exemptionId) }
            }
            // Within a classification, by the column at the other end of the flow: every row has the asked one at its own.
            val otherEnd: (LineageCheck) -> AssetRef = when (role) {
                LineageCheckRole.RESULT -> LineageCheck::from
                LineageCheckRole.SOURCE -> LineageCheck::to
            }
            val items = answered(listed) { it.exemptionId in silentIds }.sortedWith(
                compareBy({ order.getValue(it.classification.id) }, { otherEnd(it).path.lowercase() }, { otherEnd(it).id }),
            )
            val more = found.size > maxOfColumn || decided.size > maxOfColumn || found.size + silent.size > maxOfColumn
            AssetLineageChecks(items, more)
        }

    private suspend fun read(filter: LineageCheckFilter, paging: PageRequest): LineageCheckPage {
        noticeDamagedDatabases()
        // A key that names no classification finds nothing, as in the lists of assets.
        val classificationId = filter.classification?.let { classificationId(it) ?: return paging.toPage(emptyList(), 0) }
        if (filter.state == LineageCheckState.SILENT) return readSilent(classificationId, filter.databaseId, paging)
        val total = checkCountStatement(classificationId, filter.databaseId, filter.state).long()
        if (total == 0L) return paging.toPage(emptyList(), 0)
        val rows = checkPageStatement(classificationId, filter.databaseId, filter.state, paging).rows { it.toListedCheck() }
        return paging.toPage(answered(rows) { false }, total)
    }

    private suspend fun readSilent(classificationId: UInt?, databaseId: UInt?, paging: PageRequest): LineageCheckPage {
        val total = silentCountStatement(classificationId, databaseId).long()
        if (total == 0L) return paging.toPage(emptyList(), 0)
        val rows = silentPageStatement(classificationId, databaseId, paging).rows { it.toListedCheck() }
        return paging.toPage(answered(rows) { true }, total)
    }

    /** The [rows] with their columns and decisions, and for those that [isSilent] holds for why each decision says nothing. */
    private suspend fun answered(rows: List<ListedCheck>, isSilent: (ListedCheck) -> Boolean): List<LineageCheck> {
        val ends = assetRefs(rows.flatMapTo(HashSet()) { listOf(it.fromId, it.toId) })
        val decisions = decisions(rows.mapNotNull { it.exemptionId })
        val reasons = silences(rows.filter(isSilent).map { it.flow }, ends)
        // Every statement has its own snapshot: a row whose column, decision or reason is gone by now is left out.
        return rows.mapNotNull { row ->
            val from = ends[row.fromId] ?: return@mapNotNull null
            val to = ends[row.toId] ?: return@mapNotNull null
            val decision = row.exemptionId?.let { decisions[it] ?: return@mapNotNull null }
            val reason = if (isSilent(row)) reasons[row.flow] ?: return@mapNotNull null else null
            LineageCheck(row.classification, from, to, row.exemptionId, decision?.note, decision?.at, decision?.byName, reason)
        }
    }

    private suspend fun decisions(ids: List<UInt>): Map<UInt, Decision> {
        if (ids.isEmpty()) return emptyMap()
        return decisionsStatement(ids)
            .rows { it.id("id") to Decision(it.textOrNull("note"), it.long("created_at"), it.text("created_by_name")) }
            .toMap()
    }

    private suspend fun classificationId(key: String): UInt? =
        SqlText("SELECT id FROM classifications WHERE NOT marked_as_deleted AND ")
            .sql("${known<ClassificationCategory>("category")} AND key = ").bind(key)
            .rows { it.id("id") }.singleOrNull()
}
