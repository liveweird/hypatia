package ch.nokillswit.suggestions

import ch.nokillswit.catalog.ASSET_WITH_PARENTS
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.BY_PATH
import ch.nokillswit.catalog.BY_PATH_DESC
import ch.nokillswit.catalog.ClassificationRef
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.assetRefs
import ch.nokillswit.catalog.page
import ch.nokillswit.catalog.toClassificationRef
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import io.r2dbc.spi.Row

/*
 * The reads of the suggestions table, all in the caller's transaction. A list first picks the ids of its page, then reads those rows
 * with everything the response needs, so what costs something per row (the condition, the references) is paid for one page only.
 */

/**
 * What a suggestion is read with, appended to a FROM that starts at `assets a` (a plain `FROM assets a` or [ASSET_WITH_PARENTS]):
 * `sg` the suggestion about `a`, `ta` the other end of a link, `c` the classification. [SUGGESTION_CONDITION] needs exactly these.
 */
internal const val SUGGESTION_JOINS =
    "JOIN suggestions sg ON sg.asset_id = a.id " +
        "LEFT JOIN assets ta ON ta.id = sg.target_id " +
        "LEFT JOIN classifications c ON c.id = sg.classification_id"

/**
 * Whether the catalog already says what the suggestion `sg` would make it say. A classification is judged by the asset's OWN marks,
 * never by those it inherits. A link is judged by the step that suggests links.
 */
private const val SAYS_ALREADY = """CASE sg.kind
    WHEN 'DESCRIPTION' THEN a.description IS NOT DISTINCT FROM sg.text_value
    WHEN 'ORIGIN_NOTE' THEN a.origin_note IS NOT DISTINCT FROM sg.text_value
    WHEN 'ORIGIN' THEN a.origin IS NOT DISTINCT FROM sg.origin
    WHEN 'CLASSIFICATION' THEN EXISTS (SELECT 1 FROM asset_classifications ac
        WHERE ac.asset_id = sg.asset_id AND ac.classification_id = sg.classification_id) = (sg.action = 'ADD')
    ELSE FALSE
END"""

/**
 * Whether the text or origin `sg` would replace is no longer what it was: its md5 is not `base_hash`. Fails closed: a text or origin
 * suggestion without a base (which no step stores) counts as changed. A classification has none and is judged against the present.
 */
private const val CHANGED = """sg.kind IN ('DESCRIPTION', 'ORIGIN', 'ORIGIN_NOTE') AND (sg.base_hash IS NULL OR sg.base_hash <> md5(COALESCE(
    CASE sg.kind WHEN 'DESCRIPTION' THEN a.description WHEN 'ORIGIN_NOTE' THEN a.origin_note WHEN 'ORIGIN' THEN a.origin END, '')))"""

/** Another pending suggestion about the same fact of the same asset: of another key, since a key has one; a revoked key's counts. */
private const val HAS_RIVAL = """EXISTS (SELECT 1 FROM suggestions r
    WHERE r.status = 'PENDING' AND r.asset_id = sg.asset_id AND r.subject = sg.subject AND r.id <> sg.id)"""

/**
 * THE definition of a pending suggestion's [SuggestionCondition], as a SQL expression over the joins of [SUGGESTION_JOINS]: the
 * first that holds wins. The list filters and shows with it, and a decision judges with the same text, so a suggestion shown as
 * ready is the one a decision finds ready. A decision evaluates it in its own transaction in a SEPARATE statement AFTER it took its
 * locks (databases, suggestion rows, asset rows, classifications), which is what makes the answer hold for the write; the rival
 * check reads other rows nobody locked, so it is advisory. It says nothing about the suggestion's own status.
 */
internal const val SUGGESTION_CONDITION = """CASE
    WHEN a.state <> 'ACTIVE' OR (sg.target_id IS NOT NULL AND ta.state <> 'ACTIVE') THEN 'ASSET_REMOVED'
    WHEN sg.kind = 'CLASSIFICATION' AND c.marked_as_deleted THEN 'CLASSIFICATION_GONE'
    WHEN ($SAYS_ALREADY) THEN 'ALREADY_SO'
    WHEN ($CHANGED) THEN 'CHANGED_SINCE'
    WHEN ($HAS_RIVAL) THEN 'RIVAL'
    ELSE 'OK'
END"""

private val SORT_EXPRESSIONS = mapOf(
    "id" to "sg.id",
    "createdAt" to "sg.created_at",
    "decidedAt" to "sg.decided_at",
)
private const val PATH_SORT = "path"
val SUGGESTION_SORT_FIELDS: Set<String> = SORT_EXPRESSIONS.keys + PATH_SORT
val SUGGESTION_DEFAULT_SORT: List<SortField> = listOf(SortField(PATH_SORT, descending = false))

private fun orderBy(sort: List<SortField>): String = sort.joinToString(", ") { field ->
    when {
        field.name != PATH_SORT -> "${SORT_EXPRESSIONS.getValue(field.name)} ${if (field.descending) "DESC" else "ASC"} NULLS LAST"
        // The asset's id before the suggestion's, whichever way: names that differ only in case must not interleave an asset's rows.
        field.descending -> "$BY_PATH_DESC, a.id"
        else -> BY_PATH
    }
}

/** One page of the suggestions matching [filter], and how many match. */
internal suspend fun suggestionPage(filter: SuggestionFilter, paging: PageRequest): Pair<List<SuggestionResponse>, Long> {
    val where = { filter.conditions().joined(" AND ") }
    val total = SqlText("SELECT count(*) FROM assets a $SUGGESTION_JOINS WHERE ").add(where()).long()
    if (total == 0L) return emptyList<SuggestionResponse>() to 0L
    val ids = SqlText("SELECT sg.id FROM $ASSET_WITH_PARENTS $SUGGESTION_JOINS WHERE ").add(where())
        .sql(" ORDER BY ${orderBy(paging.sort)}").page(paging).rows { it.id("id") }
    return suggestions(ids) to total
}

/** The references of the suggestions of a page, found before their rows are read. */
private class Ends(val assetId: UInt, val tableId: UInt?, val targetId: UInt?, val classificationId: UInt?)

/** The suggestions with [ids], in that order; one whose asset left the catalog meanwhile is skipped. */
private suspend fun suggestions(ids: List<UInt>): List<SuggestionResponse> {
    val ends = SqlText(
        "SELECT sg.id, sg.asset_id, a.table_id, sg.target_id, sg.classification_id FROM assets a $SUGGESTION_JOINS " +
            "WHERE a.state <> 'DELETED' AND sg.id = ",
    ).bindAnyId(ids).rows {
        it.id("id") to Ends(it.id("asset_id"), it.idOrNull("table_id"), it.idOrNull("target_id"), it.idOrNull("classification_id"))
    }.toMap()
    val refs = assetRefs(ends.values.flatMapTo(HashSet()) { listOfNotNull(it.assetId, it.tableId, it.targetId) })
    val classifications = classificationRefs(ends.values.mapNotNullTo(HashSet()) { it.classificationId })
    val byId = SqlText(
        """SELECT sg.id, sg.status, sg.kind, sg.action, sg.asset_id, sg.asset_path, sg.target_id, sg.target_path, sg.text_value,
                  sg.origin, sg.classification_id, sg.link_kind, sg.transformation, sg.link_id, sg.client_id, sg.created_at,
                  sg.decided_at, sg.reason, sg.edited, a.table_id AS asset_table_id, a.revision AS asset_revision,
                  CASE sg.kind WHEN 'DESCRIPTION' THEN a.description WHEN 'ORIGIN_NOTE' THEN a.origin_note END AS current_text,
                  CASE WHEN sg.kind = 'ORIGIN' THEN a.origin END AS current_origin,
                  CASE WHEN sg.status = 'PENDING' THEN $SUGGESTION_CONDITION END AS suggestion_condition,
                  ic.name AS client_name, ic.revoked_at IS NOT NULL AS client_revoked, du.name AS decided_by_name
             FROM assets a $SUGGESTION_JOINS
             JOIN integration_clients ic ON ic.id = sg.client_id
             LEFT JOIN users du ON du.id = sg.decided_by
            WHERE a.state <> 'DELETED' AND sg.id = """,
    ).bindAnyId(ends.keys).rows { it.toResponse(refs, classifications) }.associateBy { it.id }
    return ids.mapNotNull(byId::get)
}

private suspend fun classificationRefs(ids: Collection<UInt>): Map<UInt, ClassificationRef> {
    if (ids.isEmpty()) return emptyMap()
    return SqlText("SELECT c.* FROM classifications c WHERE c.id = ").bindAnyId(ids).rows { it.toClassificationRef() }.associateBy { it.id }
}

/**
 * The asset is in [refs] because the statement that read it saw it not DELETED and DELETED never reverts; the other end is not when
 * it is gone, and then only the path the row remembers says where it was.
 */
private fun Row.toResponse(refs: Map<UInt, AssetRef>, classifications: Map<UInt, ClassificationRef>) = SuggestionResponse(
    id = id("id"),
    status = SuggestionStatus.valueOf(text("status")),
    kind = SuggestionKind.valueOf(text("kind")),
    action = SuggestionAction.valueOf(text("action")),
    asset = refs.getValue(id("asset_id")),
    table = idOrNull("asset_table_id")?.let(refs::get),
    suggestedPath = text("asset_path"),
    suggestedTargetPath = textOrNull("target_path"),
    text = textOrNull("text_value"),
    origin = textOrNull("origin")?.let(DataOrigin::valueOf),
    classification = idOrNull("classification_id")?.let(classifications::get),
    linkKind = textOrNull("link_kind")?.let(LinkKind::valueOf),
    target = idOrNull("target_id")?.let(refs::get),
    transformation = textOrNull("transformation")?.let(LinkTransformation::valueOf),
    linkId = idOrNull("link_id"),
    current = SuggestionCurrent(textOrNull("current_text"), textOrNull("current_origin")?.let(DataOrigin::valueOf)),
    condition = textOrNull("suggestion_condition")?.let(SuggestionCondition::valueOf),
    assetRevision = long("asset_revision"),
    client = SuggestionClient(id("client_id"), text("client_name"), bool("client_revoked")),
    createdAt = long("created_at"),
    decidedByName = textOrNull("decided_by_name"),
    decidedAt = longOrNull("decided_at"),
    reason = textOrNull("reason"),
    edited = bool("edited"),
)
