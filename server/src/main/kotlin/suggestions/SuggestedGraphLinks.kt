package ch.nokillswit.suggestions

import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.MAX_GRAPH_NODES
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.text
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/*
 * The second place where a person may read what is only suggested outside the Suggestions list (the first is the badge of the lists,
 * `SuggestionCounts.kt`): the graph can lay the link suggestions that wait over the nodes it shows. It is a read of its own, not part
 * of `GET /api/v1/graph`, whose answer and statements do not change: the graph asks for these lines of the nodes it has drawn, and
 * draws them in a style that says "suggested", never as links. What it is told is where a line runs, which kind of link it is,
 * whether it proposes to add or to remove, and how many suggestions stand behind it: never a text, a note, a key or a person. The
 * count is the `total` of the list a click on the line leads to (`SuggestedLinkScope`, `GET /api/v1/suggestions?linkFromId=&linkToId=`).
 * Only people reach it; no key's tool, no query and no saved query has it (`SuggestionSeparationTest`).
 */

/** At most this many lines in one answer: the most suggested ones first; more is said by `truncated`. */
const val MAX_SUGGESTED_GRAPH_LINES = 1_000

/** The question: the nodes of one level that the graph shows (at most as many as it ever shows). */
@Serializable
data class SuggestedGraphLinksRequest(val level: GraphLevel, val nodeIds: List<UInt>)

/**
 * A line between two nodes: the kind of link, whether the suggestions propose to add or to remove it, and how many do. A directed kind
 * runs as the confirmed edge does (`GraphEdge`): from the source of the link to its target. DUPLICATES has no direction and says
 * the smaller id first.
 */
@Serializable
data class SuggestedGraphLine(
    val sourceId: UInt,
    val targetId: UInt,
    val kind: LinkKind,
    val action: SuggestedLinkAction,
    val count: Int,
)

@Serializable
data class SuggestedGraphLinks(val level: GraphLevel, val lines: List<SuggestedGraphLine>, val truncated: Boolean)

/** SQL: the actions a line can stand for, as a list of literals. */
private val LINE_ACTIONS = SuggestedLinkAction.entries.joinToString { "'${it.action.name}'" }

/** The ids of the request: one to [MAX_GRAPH_NODES], each once. */
internal fun SuggestedGraphLinksRequest.distinctNodeIds(): List<UInt> {
    if (nodeIds.isEmpty()) throw BadRequestException("nodeIds is required: at least one, at most $MAX_GRAPH_NODES")
    if (nodeIds.size > MAX_GRAPH_NODES) throw BadRequestException("nodeIds may name at most $MAX_GRAPH_NODES nodes")
    return nodeIds.distinct()
}

/**
 * The lines the waiting link suggestions make between [nodeIds] at [level], as the graph rolls up the confirmed links: a schema stands
 * for its tables' and columns' links, a table for its columns', and inside one node there is nothing to draw. Waiting is the list's
 * own notion (`SuggestionFilter().conditions(Reach.EVERYTHING)`, which the counts use too): no DELETED asset, no damaged database or row.
 * Of those only what a line can say ([SuggestedLinkAction]): a correction of a link neither adds nor removes one, and draws none.
 */
internal suspend fun suggestedGraphLinks(
    level: GraphLevel,
    nodeIds: List<UInt>,
    limit: Int = MAX_SUGGESTED_GRAPH_LINES,
): SuggestedGraphLinks {
    noticeDamagedSuggestions()
    val waiting = SuggestionFilter(link = SuggestedLinkScope()).conditions(Reach.EVERYTHING).joined(" AND ")
    val ends = SqlText(
        "SELECT ${liftedEnds(level, "a")} AS s, ${liftedEnds(level, "ta")} AS t, sg.link_kind AS kind, sg.action AS action " +
            "FROM assets a $SUGGESTION_JOINS WHERE ",
    ).add(waiting).sql(" AND sg.action IN ($LINE_ACTIONS)")
    // The nodes are a relation to join, not an array to test every row against: `x = ANY(CAST($1 AS bigint[]))` parses the array again
    // for every row it is asked of (1.5 s for 500 nodes and 9,000 waiting suggestions, against 35 ms joined). And the plan is made for
    // THESE nodes: after five executions PostgreSQL may keep one plan for any parameter, which takes `unnest($1)` for ten rows, joins
    // by a nested loop over the 500 that are there and costs 1.4 s. Only for this transaction: `plan_cache_mode` is session state.
    SqlText("SET LOCAL plan_cache_mode = force_custom_plan").execute()
    val lines = SqlText("WITH nodes AS MATERIALIZED (SELECT unnest(CAST(").bind(nodeIds.joinToString(",", "{", "}"))
        .sql(" AS bigint[])) AS id), ends AS (").add(ends).sql(") ")
        .sql("SELECT CASE WHEN e.kind = 'DUPLICATES' THEN LEAST(e.s, e.t) ELSE e.s END AS s, ")
        .sql("CASE WHEN e.kind = 'DUPLICATES' THEN GREATEST(e.s, e.t) ELSE e.t END AS t, e.kind, e.action, count(*) AS number ")
        .sql("FROM ends e JOIN nodes ns ON ns.id = e.s JOIN nodes nt ON nt.id = e.t WHERE e.s <> e.t ")
        .sql("GROUP BY 1, 2, 3, 4 ORDER BY number DESC, 1, 2, 3, 4 LIMIT ${limit + 1}")
        .rows {
            SuggestedGraphLine(
                sourceId = it.id("s"),
                targetId = it.id("t"),
                kind = LinkKind.valueOf(it.text("kind")),
                action = SuggestedLinkAction.valueOf(it.text("action")),
                count = it.int("number"),
            )
        }
    return SuggestedGraphLinks(level, lines.take(limit), lines.size > limit)
}
