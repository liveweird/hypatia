package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.known
import ch.nokillswit.infra.paging.PageRequest

/*
 * The decisions that say nothing now: those about a pair that the rule of the results to check would not find now
 * (`.claude/docs/catalog-model.md` "Results to check"). Which they are is the difference between the decisions and what the one
 * rule finds as decided; why, for the rows of a page, is read beside it and decides nothing.
 */

/**
 * The decisions that can be told and that the rule does not find as decided, narrowed as the rule is, so that each one is in exactly
 * one of the lists `EXEMPT` and `SILENT`. A decision with an end that no read tells (it left the catalog with its database, or its
 * database or classification is damaged) is in neither. [select] is what is read of each: `e` is the decision, `c` its
 * classification and `a` its result, with `d`, `s` and `t` above it.
 */
private fun silentStatement(select: String, classificationId: UInt?, databaseId: UInt?): SqlText {
    val query = SqlText("WITH speaking AS MATERIALIZED (SELECT f.exemption_id FROM (")
        .add(checksOfCatalog(classificationId, databaseId, LineageCheckState.EXEMPT))
        .sql(
            ") f) SELECT $select FROM $ASSET_WITH_PARENTS JOIN lineage_exemptions e ON e.to_id = a.id " +
                "JOIN assets src ON src.id = e.from_id JOIN classifications c ON c.id = e.classification_id " +
                "WHERE a.state <> 'DELETED' AND src.state <> 'DELETED' AND ${inSoundDatabase("src")} " +
                "AND NOT c.marked_as_deleted AND ${known<ClassificationCategory>("c.category")} " +
                "AND NOT EXISTS (SELECT 1 FROM speaking k WHERE k.exemption_id = e.id)",
        )
    classificationId?.let { query.sql(" AND e.classification_id = ").bind(it) }
    databaseId?.let { query.sql(" AND a.database_id = ").bind(it) }
    return query
}

/** How many rows [silentPageStatement] pages through. */
internal fun silentCountStatement(classificationId: UInt?, databaseId: UInt?): SqlText =
    silentStatement("count(*)", classificationId, databaseId)

/** One page of the silent decisions, in the order and with the columns of [checkPageStatement]. */
internal fun silentPageStatement(classificationId: UInt?, databaseId: UInt?, paging: PageRequest): SqlText =
    silentStatement("e.from_id, e.to_id, e.id AS exemption_id, c.id, c.key, c.name, c.category, c.color", classificationId, databaseId)
        .sql(" ORDER BY c.position, LOWER(c.name), c.id, $BY_PATH, e.from_id")
        .page(paging)

/** What a decision covers: the data flows from the column [fromId] to the column [toId]. */
internal data class DecidedFlow(val classificationId: UInt, val fromId: UInt, val toId: UInt)

/**
 * Why each of the silent [flows] says nothing, the first reason that holds; [ends] are their columns. It explains and decides
 * nothing: which decisions are silent is what [silentStatement] alone says. A flow for which no reason holds has no entry (its
 * decision applies again by now: every statement has its own snapshot). A change of the rule has to be followed here.
 */
internal suspend fun silences(flows: List<DecidedFlow>, ends: Map<UInt, AssetRef>): Map<DecidedFlow, LineageSilence> {
    if (flows.isEmpty()) return emptyMap()
    val flowing = flowingPairs(flows)
    val marks = classificationsOf(flows.flatMap { listOf(it.fromId, it.toId) }.distinct())
    fun carries(assetId: UInt, classificationId: UInt): Boolean {
        val held = marks[assetId] ?: return false
        return (held.own + held.inherited).any { it.id == classificationId }
    }
    return flows.mapNotNull { flow ->
        val silence = when {
            listOf(flow.fromId, flow.toId).any { ends[it]?.state != AssetState.ACTIVE } -> LineageSilence.COLUMN_REMOVED
            (flow.fromId to flow.toId) !in flowing -> LineageSilence.NO_FLOW
            carries(flow.toId, flow.classificationId) -> LineageSilence.RESULT_MARKED
            !carries(flow.fromId, flow.classificationId) -> LineageSilence.SOURCE_UNMARKED
            else -> return@mapNotNull null
        }
        flow to silence
    }.toMap()
}

/**
 * The pairs, from source to result, that a link in force which is not an aggregation joins, among the ends of [flows]. A link is
 * stored from the result to the source.
 */
private suspend fun flowingPairs(flows: List<DecidedFlow>): Set<Pair<UInt, UInt>> =
    SqlText("SELECT l.source_id, l.target_id FROM asset_links l WHERE ${lineageLink("l", probed = false)} AND l.source_id = ")
        .bindAnyId(flows.map { it.toId }.distinct()).sql(" AND l.target_id = ").bindAnyId(flows.map { it.fromId }.distinct())
        .sql(
            " GROUP BY l.source_id, l.target_id " +
                "HAVING bool_or(l.transformation IS DISTINCT FROM '${LinkTransformation.AGGREGATED.name}')",
        )
        .rows { it.id("target_id") to it.id("source_id") }
        .toSet()
