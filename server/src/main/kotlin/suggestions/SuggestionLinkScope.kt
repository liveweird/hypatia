package ch.nokillswit.suggestions

import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.optionalId
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.paging.optionalEnum
import io.ktor.http.Parameters

/*
 * The suggested links that one line of the graph stands for, and the list that leads to them. Both read the definitions in this
 * file: [SuggestedLinkScope] narrows the list of suggestions (`GET /api/v1/suggestions`), and [liftedEnds] says which node of a
 * level an asset is, which the answer for the graph (`SuggestedGraphLinks.kt`) groups by. So the number on a line is the `total` of
 * the list it leads to, whatever its level (`SuggestedGraphLinksTest` pins it for every level, kind and action).
 */

/** Whether a link suggestion proposes to add the link or to remove it. Only these two are things a graph line can say. */
enum class SuggestedLinkAction(val action: SuggestionAction) { ADD(SuggestionAction.ADD), REMOVE(SuggestionAction.REMOVE) }

/**
 * The link suggestions between two places of the catalog. [from] and [to] are each an asset and what lies within it (a schema:
 * its tables and their columns; a table: its columns; a column: itself), and the link starts within [from] and ends within [to].
 * A DUPLICATES link has no direction, so it is found either way round. A scope with no end says only what kind of link and what
 * action; any scope finds link suggestions and no other kind.
 */
data class SuggestedLinkScope(
    val kind: LinkKind? = null,
    val action: SuggestedLinkAction? = null,
    val from: UInt? = null,
    val to: UInt? = null,
)

/** The scope the list's parameters ask for (`linkKind`, `linkAction`, `linkFromId`, `linkToId`), none when it asks for nothing of links. */
fun Parameters.suggestedLinkScope(): SuggestedLinkScope? {
    val scope = SuggestedLinkScope(
        kind = optionalEnum<LinkKind>("linkKind"),
        action = optionalEnum<SuggestedLinkAction>("linkAction"),
        from = optionalId("linkFromId"),
        to = optionalId("linkToId"),
    )
    return scope.takeIf { it != SuggestedLinkScope() }
}

/** SQL: the asset [x] is [id] or lies within it. */
private fun within(x: String, id: UInt) =
    SqlText("($x.id = ").bind(id).sql(" OR $x.table_id = ").bind(id).sql(" OR $x.schema_id = ").bind(id).sql(")")

/**
 * SQL over the joins of `SUGGESTION_JOINS`: `a` the source of the link, `ta` its target. The two ends as the scope asks,
 * either way for DUPLICATES.
 */
private fun SuggestedLinkScope.ends(): SqlText? {
    if (from == null && to == null) return null
    fun both(source: UInt?, target: UInt?) = SqlText("(")
        .add(source?.let { within("a", it) } ?: SqlText("TRUE"))
        .sql(" AND ")
        .add(target?.let { within("ta", it) } ?: SqlText("TRUE"))
        .sql(")")
    val forwards = both(from, to)
    val backwards = both(to, from)
    return SqlText("(").add(forwards).sql(" OR (sg.link_kind = 'DUPLICATES' AND ").add(backwards).sql("))")
}

/** The conditions of a [SuggestedLinkScope], to be put beside those of `SuggestionFilter`. */
internal fun SuggestedLinkScope.conditions(): List<SqlText> = buildList {
    add(SqlText("sg.kind = 'LINK'"))
    kind?.let { add(SqlText("sg.link_kind = ").bind(it.name)) }
    action?.let { add(SqlText("sg.action = ").bind(it.action.name)) }
    ends()?.let { add(it) }
}

/**
 * SQL: the node of [level] that the asset [x] (a table or a column) stands for. A schema stands for its tables and their columns, a
 * table for itself and its columns, a column for itself: what `within` finds in the other direction.
 */
internal fun liftedEnds(level: GraphLevel, x: String): String = when (level) {
    GraphLevel.SCHEMA -> "$x.schema_id"
    GraphLevel.TABLE -> "COALESCE($x.table_id, $x.id)"
    GraphLevel.COLUMN -> "$x.id"
}
