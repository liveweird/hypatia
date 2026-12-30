package ch.nokillswit.suggestions

import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TOO_MANY_TOADIE_REFERENCES
import ch.nokillswit.catalog.ToadieReferenceEntry
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceToAdd
import ch.nokillswit.catalog.hasRoomForToadieReference
import ch.nokillswit.catalog.removeToadieReference
import ch.nokillswit.catalog.storeToadieReference
import ch.nokillswit.infra.db.EventLog

/*
 * Applying approved suggestions about references to Toadie, in the caller's transaction, after the conditions were read under the
 * locks (`judge` in `SuggestionApproval.kt`). The reference is written as a person would have (`catalog/ToadieReferenceWrites.kt`): the
 * approver is who added it, never the agent, and the asset gets the ordinary history line with one more param, `suggestedBy`. No
 * revision is taken, as for any reference. Nothing here puts a note in a message.
 */

/**
 * What applying the ready rows about references did: the references added and removed, the assets that got a history line, the rows
 * that went in, and those whose asset has no room for another reference.
 */
internal class ReferencesApplied(
    val created: List<UInt>,
    val removed: List<UInt>,
    val changed: Set<UInt>,
    val applied: List<Ready>,
    val limited: List<Ready>,
)

/** The entity a suggestion to add a reference means, under the names it goes by now, which are what an approval writes. */
internal class MeantEntity(val id: Long, val blueprint: String, val identifier: String)

/** A reference to add as its asset tells them apart: by the entity it means, else by the names without case ([means]). */
private data class Said(val assetId: UInt, val kind: ToadieReferenceKind, val means: String)

private val Ready.toToadie: ReadyReference get() = checkNotNull(reference) { "suggestion $id names no reference" }

/**
 * Removes and adds the references of [ready] (rows about references that may be applied, in id order) as [actingUserId]; [entities]
 * has the entity each one to add was judged to mean, and [edited] says that a person changed the note of the one row there is. The
 * removals come first, in the order of the references, and make room; then the additions, each only while its asset has room, so
 * that one that does not fit is left and never the whole call refused. Rows that say the same (two keys, one reference to add or to
 * remove; also two that named one entity differently with one note) make it once, with that note and one history line that names
 * both keys; with other notes they are rivals and never come here together. A reference to add takes the names its entity has now,
 * and the suggested ones where it means none.
 */
internal suspend fun applyReferences(
    events: EventLog,
    ready: List<Ready>,
    entities: Map<UInt, MeantEntity>,
    actingUserId: UInt,
    edited: Boolean = false,
): ReferencesApplied {
    val removals = ready.filter { it.action == SuggestionAction.REMOVE }.groupBy { checkNotNull(it.toToadie.referenceId) }.toSortedMap()
    val additions = ready.filter { it.action == SuggestionAction.ADD }
        .groupBy { Said(it.assetId, it.toToadie.names.kind, entities[it.id]?.id?.toString() ?: it.toToadie.subject) }
    for ((id, rows) in removals) {
        val params = suggestionEventParams(rows, edited = false)
        removeToadieReference(events, id, actingUserId, Reach.EVERYTHING, ToadieReferenceEntry.PERSON, params)
    }
    val created = ArrayList<UInt>()
    val applied = ArrayList(removals.values.flatten())
    val limited = ArrayList<Ready>()
    for ((said, rows) in additions) {
        if (!hasRoomForToadieReference(said.assetId)) {
            limited += rows
            continue
        }
        val first = rows.first()
        val names = first.toToadie.names
        val meant = entities[first.id]
        val request =
            ToadieReferenceRequest(names.kind, meant?.blueprint ?: names.blueprint, meant?.identifier ?: names.identifier, first.text)
        val item = ToadieReferenceToAdd(said.assetId, request, suggestionEventParams(rows, edited))
        created += storeToadieReference(events, item, meant?.id, actingUserId)
        applied += rows
    }
    return ReferencesApplied(created, removals.keys.toList(), applied.mapTo(HashSet()) { it.assetId }, applied, limited)
}

/**
 * The conditions `force` carries a person over for a reference. Not `ASSET_REMOVED`: an asset that is no longer in its database takes
 * no reference, whoever adds it.
 */
private val REFERENCE_FORCEABLE = setOf(SuggestionCondition.CHANGED_SINCE, SuggestionCondition.REJECTED_BEFORE, SuggestionCondition.RIVAL)

/** What a suggestion can do to a reference. A row that says anything else was not written by the app, and no `force` passes it. */
private val REFERENCE_ACTIONS = setOf(SuggestionAction.ADD, SuggestionAction.REMOVE)

/**
 * Approves one suggestion about a reference, whose condition was read under the locks ([judged]), as [actingUserId]. The answers in
 * the order of `SuggestionApproveOne.kt`: `409` for what no `force` passes (the asset is gone from its database, has the reference
 * already when the person changed its note, or has 50 references already), then for a `revision` that is not the asset's (a
 * reference takes none itself), then for the conditions of [REFERENCE_FORCEABLE] without `force` and, with it, for a
 * `conditionStamp` that is not the suggestion's now. One that is `ALREADY_SO` is approved and nothing is written. A forced one to
 * add means what the row means now (`SuggestionReferenceReads.kt`), also none, with the suggested names then, as when a person types
 * them. [applied] is [row] with the person's note in it, which
 * only one to add can have; an approval with another note than the agent's is `edited`.
 */
internal suspend fun approveOneReference(
    row: Ready,
    applied: Ready,
    judged: Judged,
    request: SuggestionApproveOneRequest,
    actingUserId: UInt,
    events: EventLog,
): SingleApproval {
    val condition = judged.conditions[row.id] ?: SuggestionCondition.ASSET_REMOVED
    if (condition == SuggestionCondition.ASSET_REMOVED) {
        throw TypedConflictException("The asset is no longer in its database", SuggestionSkipReason.ASSET_REMOVED.problemType)
    }
    val edited = applied != row
    val writes = condition != SuggestionCondition.ALREADY_SO
    // Nothing is written then, so approving would drop the note the person typed.
    if (edited && !writes) {
        throw TypedConflictException("The asset has this reference already; approving does not set its note", ALREADY_SO_PROBLEM_TYPE)
    }
    if (writes && row.action == SuggestionAction.ADD && !hasRoomForToadieReference(row.assetId)) {
        throw TypedConflictException(TOO_MANY_TOADIE_REFERENCES, SuggestionSkipReason.LIMIT.problemType)
    }
    if (request.revision != null && revisionOf(row.assetId) != request.revision) {
        throw TypedConflictException("Somebody changed this asset in the meantime", REVISION_CHANGED_PROBLEM_TYPE)
    }
    val forced = request.force && condition in REFERENCE_FORCEABLE && row.action in REFERENCE_ACTIONS
    if (!forced) condition.skipReason()?.let { throw it.conflict() }
    if (forced) requireSeen(request.conditionStamp, judged.stamps[row.id])
    val result = if (writes) applyReferences(events, listOf(applied), judged.entities, actingUserId, edited) else null
    markDecided(setOf(row.id), SuggestionStatus.APPROVED, actingUserId, reason = null, edited = edited)
    return SingleApproval(
        assetId = row.assetId,
        changed = result != null,
        edited = edited,
        forced = forced,
        clientId = row.clientId,
        metadataChanged = false,
        referenceCreated = result?.created?.singleOrNull(),
        referenceRemoved = result?.removed?.singleOrNull(),
    )
}
