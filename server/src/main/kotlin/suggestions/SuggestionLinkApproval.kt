package ch.nokillswit.suggestions

import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.assetRefs
import ch.nokillswit.catalog.insertLinkIfNew
import ch.nokillswit.catalog.removeEditableLink
import ch.nokillswit.infra.db.EventLog

/*
 * Applying approved link suggestions, in the caller's transaction (`SuggestionService` opens it), after the conditions were read under
 * the locks (`SuggestionApproval.kt`: the databases of both ends shared, the suggestion rows, the rows of the links to remove). The
 * link is written as a person would have entered it (`insertLink`, `removeEditableLink` of `catalog/LinkWrites.kt`): the approver is
 * its author and its provenance is USER, never the agent's, and both ends get the ordinary history line with one more param,
 * `suggestedBy` (and `suggestionEdited` when a person changed the transformation first). Nothing here puts a note in a message.
 */

/**
 * What applying the ready link rows did: the links added and removed, the assets that got a history line (the ends of those, and of
 * nothing that was already there), and the rows that went in (every one, also those whose edge somebody had made meanwhile).
 */
internal class LinksApplied(
    val created: List<UInt>,
    val removed: List<UInt>,
    val changed: Set<UInt>,
    val applied: List<Ready>,
)

/** An edge as the links of the catalog know it: a symmetric link is stored in one direction, as the suggestion row already has it. */
private data class Edge(val kind: LinkKind, val source: UInt, val target: UInt)

private val EDGE_ORDER = compareBy<Edge>({ it.kind }, { it.source }, { it.target })

/**
 * Removes and adds the links of [ready] (rows whose condition is `OK`, of kind LINK, in id order) as [actingUserId]. Rows that make
 * the same link make it once: two keys that suggested the same edge (the same note and transformation, or they would be rivals), or
 * the removal of the same link; every row of such a group goes in. A removal comes first, in the order of the link ids, then the
 * additions in the order of their edges, so two approvals that overlap always meet in the same order (`persistence.md`: an insert
 * that meets the other's uncommitted edge waits for it, and an order of their own for each would be a deadlock). A link row that
 * is not there or belongs to the database is a `404` or `409` and the whole approval is rolled back; neither can happen to a row
 * that was `OK` under the locks of the caller. An edge that somebody entered since the rows were judged (another approval of the
 * same edge, or a direct write, which no lock of ours keeps out) is stored by nobody: the insert waits for the other transaction and
 * then does nothing ([insertLinkIfNew]), so the catalog says it already, and the rows are approved with no history and no count.
 */
internal suspend fun applyLinks(events: EventLog, ready: List<Ready>, actingUserId: UInt, edited: Boolean = false): LinksApplied {
    if (ready.isEmpty()) return LinksApplied(emptyList(), emptyList(), emptySet(), emptyList())
    val ends = assetRefs(ready.flatMapTo(HashSet()) { listOfNotNull(it.assetId, it.targetId) })
    val removals = ready.filter { it.action == SuggestionAction.REMOVE }.groupBy { checkNotNull(it.linkId) }.toSortedMap()
    val additions = ready.filter { it.action == SuggestionAction.ADD }
        .groupBy { Edge(checkNotNull(it.linkKind), it.assetId, checkNotNull(it.targetId)) }
        .entries.sortedWith(compareBy(EDGE_ORDER) { it.key })
    for ((linkId, rows) in removals) removeEditableLink(events, linkId, actingUserId, Reach.EVERYTHING, suggestionEventParams(rows, edited))
    val made = additions.mapNotNull { (edge, rows) ->
        val first = rows.first()
        val link = LinkRequest(edge.kind, edge.source, edge.target, first.transformation, first.text)
        insertLinkIfNew(events, link, ends, LinkProvenance.USER, actingUserId, suggestionEventParams(rows, edited))?.let { it to rows }
    }
    return LinksApplied(
        created = made.map { it.first },
        removed = removals.keys.toList(),
        changed = (removals.values.flatten() + made.flatMap { it.second }).flatMapTo(HashSet()) { listOfNotNull(it.assetId, it.targetId) },
        applied = ready,
    )
}
