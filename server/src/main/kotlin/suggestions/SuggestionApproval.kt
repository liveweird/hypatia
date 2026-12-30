package ch.nokillswit.suggestions

import ch.nokillswit.catalog.AssetMetadata
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.MAX_CLASSIFICATIONS_PER_ASSET
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.changeMetadata
import ch.nokillswit.catalog.lockAssetsAndClassifications
import ch.nokillswit.catalog.lockLinkRows
import ch.nokillswit.catalog.lockToadieReferences
import ch.nokillswit.catalog.shareOwners
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.toadie.shareToadieStatusOrGiveUp
import ch.nokillswit.toadie.toadieIsRead

/*
 * Approving suggestions, in the caller's transaction (`SuggestionService` opens it): where an agent's text becomes confirmed metadata,
 * so the order is the point. Locks first, in the global order (`.claude/docs/persistence.md`): the databases of both ends of every row
 * `FOR SHARE`, the suggestion rows `FOR UPDATE` in id order (`lockPendingForDecision`), the asset rows `FOR NO KEY UPDATE` in id order,
 * the classifications `FOR SHARE` in id order, for a reference to Toadie the share of the copy's status row (before the owners, as a
 * publish takes the two), the owners `FOR SHARE` in id order (after the classifications, as `changeMetadata` takes them: every owner
 * the write will share, those it sets and those it takes away, in one statement; a deletion of an owner that came first is
 * `OWNER_GONE`, one that comes later waits and then finds the owner in use), the rows of the links to remove or change `FOR UPDATE`
 * in id order, and for a reference the references' table and then the rows of those to remove (`lockToadieReferences`). Only THEN, in
 * a statement of its own, is the condition of every row read; a condition read earlier could be overtaken by a hand edit that commits
 * while this waits for the asset row. Then ONE `changeMetadata` call writes all that was ready (one history event per asset), the links
 * are removed, changed and added (`SuggestionLinkApproval.kt`), the references to Toadie are removed and added
 * (`SuggestionReferenceApproval.kt`), and the rows are marked in the same transaction.
 *
 * Every row of a request is judged against the catalog as it is when the locks are held, never as the request would leave it, so a
 * row never depends on another row of the request, with three exceptions that are decided here and nowhere else: two rival rows sent
 * together are both rivals of each other, the classifications (and the references to Toadie) of one asset that do not fit its limit
 * together are skipped, and rows that make the same link (two keys that suggested the same edge, or the removal or the same
 * correction of one link) or the same change of a reference make it once.
 * Nothing here puts the text of a suggestion in a message, nor in an event param but for the note of a corrected link
 * (`.claude/docs/persistence.md` "Event tables").
 */

/**
 * A pending row as an approval needs it; its content never changes, so this read needs no lock of its own. Shared with
 * `SuggestionApproveOne.kt`, which approves one row, perhaps with another value than the agent's.
 */
internal data class Ready(
    val id: UInt,
    val assetId: UInt,
    val kind: SuggestionKind,
    val action: SuggestionAction,
    val text: String?,
    val origin: DataOrigin?,
    val classificationId: UInt?,
    val ownerId: UInt?,
    val keyName: String,
    val clientId: UInt,
    val linkKind: LinkKind? = null,
    val targetId: UInt? = null,
    val transformation: LinkTransformation? = null,
    val linkId: UInt? = null,
    val reference: ReadyReference? = null,
)

/** What a row about a reference to Toadie names: the one to remove ([referenceId]) or to add; [subject] tells names apart without case. */
internal class ReadyReference(val names: ReferenceNames, val subject: String, val referenceId: UInt?)

internal suspend fun readRows(ids: Collection<UInt>): List<Ready> = SqlText(
    """SELECT sg.id, sg.asset_id, sg.kind, sg.action, sg.text_value, sg.origin, sg.classification_id, sg.owner_id, ic.name AS key_name,
              sg.link_kind, sg.target_id, sg.transformation, sg.link_id, sg.client_id, sg.subject, sg.toadie_kind, sg.toadie_blueprint,
              sg.toadie_identifier, sg.reference_id
         FROM suggestions sg JOIN integration_clients ic ON ic.id = sg.client_id WHERE ${soundSuggestion("sg")} AND sg.id = """,
).bindAnyId(ids).sql(" ORDER BY sg.id").rows { row ->
    Ready(
        id = row.id("id"),
        assetId = row.id("asset_id"),
        kind = SuggestionKind.valueOf(row.text("kind")),
        action = SuggestionAction.valueOf(row.text("action")),
        text = row.textOrNull("text_value"),
        origin = row.textOrNull("origin")?.let(DataOrigin::valueOf),
        classificationId = row.idOrNull("classification_id"),
        ownerId = row.idOrNull("owner_id"),
        keyName = row.text("key_name"),
        clientId = row.id("client_id"),
        linkKind = row.textOrNull("link_kind")?.let(LinkKind::valueOf),
        targetId = row.idOrNull("target_id"),
        transformation = row.textOrNull("transformation")?.let(LinkTransformation::valueOf),
        linkId = row.idOrNull("link_id"),
        reference = row.textOrNull("toadie_kind")?.let { kind ->
            val names = ReferenceNames(ToadieReferenceKind.valueOf(kind), row.text("toadie_blueprint"), row.text("toadie_identifier"))
            ReadyReference(names, row.text("subject"), row.idOrNull("reference_id"))
        },
    )
}

/**
 * What [judge] found: the condition of each row, the entity that each reference to add means, with its names, where it means one, and
 * the stamp of each row where it was asked for (`CONDITION_STAMP`). All are of one statement, so what is added is what was judged,
 * also when a reading is published in between, and the stamp is of the condition it stands beside.
 */
internal class Judged(
    val conditions: Map<UInt, SuggestionCondition>,
    val entities: Map<UInt, MeantEntity>,
    val stamps: Map<UInt, String>,
)

/**
 * The condition of [rows], read after the asset rows and the classifications they name, and the links to remove or change, are locked, in a
 * statement of its own: this is what makes the answer hold for the write that follows. All rows are read in this ONE statement,
 * before any is marked, so two rival rows of one request see each other pending. The assets of a link are not locked: what it needs
 * of them (that they are active) cannot change while their databases are shared, and a link takes no revision. [picked] is an owner
 * the person chose instead of the suggested one. Where a row is about a reference to Toadie, a reading that is being published is
 * waited for, so that names mean what a person sees in the copy; one that takes too long is not, and they mean what they did before
 * it, as for a new reference. Only when it then holds the references' table for too long is it a `409` and nothing is decided.
 * [stamped] asks for the stamps, which only a forced approval compares.
 */
internal suspend fun judge(rows: List<Ready>, picked: UInt? = null, stamped: Boolean = false): Judged {
    if (rows.isEmpty()) return Judged(emptyMap(), emptyMap(), emptyMap())
    val metadata = rows.filter { it.kind != SuggestionKind.LINK }
    lockAssetsAndClassifications(
        metadata.mapTo(HashSet()) { it.assetId },
        metadata.mapNotNullTo(HashSet()) { it.classificationId },
    )
    val references = rows.mapNotNull { it.reference }
    if (references.isNotEmpty() && toadieIsRead()) shareToadieStatusOrGiveUp()
    shareOwners(
        metadata.mapNotNullTo(HashSet()) { it.ownerId } + listOfNotNull(picked),
        reowned = metadata.filter { it.kind == SuggestionKind.OWNER }.mapTo(HashSet()) { it.assetId },
    )
    lockLinkRows(rows.mapNotNullTo(HashSet()) { it.linkId })
    if (references.isNotEmpty()) lockToadieReferences(references.mapNotNullTo(HashSet()) { it.referenceId })
    val entities = HashMap<UInt, MeantEntity>()
    val stamps = HashMap<UInt, String>()
    val stamp = if (stamped) CONDITION_STAMP else "NULL"
    val conditions = SqlText(
        "SELECT sg.id, cnd.said AS suggestion_condition, meant.entity, meant.blueprint AS meant_blueprint, " +
            "meant.identifier AS meant_identifier, $stamp AS condition_stamp " +
            "FROM assets a $SUGGESTION_JOINS $CONDITION_SAID $REFERENCE_MEANT_JOIN WHERE sg.id = ",
    ).bindAnyId(rows.map { it.id }).rows { row ->
        row.longOrNull("entity")?.let {
            entities[row.id("id")] = MeantEntity(it, row.text("meant_blueprint"), row.text("meant_identifier"))
        }
        row.textOrNull("condition_stamp")?.let { stamps[row.id("id")] = it }
        row.id("id") to SuggestionCondition.valueOf(row.text("suggestion_condition"))
    }.toMap()
    return Judged(conditions, entities, stamps)
}

/** What folding the ready rows of one asset into its metadata left: the new metadata, and which rows went in and which did not fit. */
internal class Folded(val metadata: AssetMetadata, val applied: List<Ready>, val limited: List<Ready>)

/**
 * [rows] (about one asset, in id order) applied to [current]. Texts and origins replace; the classifications are applied removals
 * first and then additions in the order of their ids, each only while the asset has fewer than [MAX_CLASSIFICATIONS_PER_ASSET], so
 * the result is the same whichever of two rows came first and an addition that does not fit is skipped, never the whole call refused.
 */
internal fun fold(current: AssetMetadata, rows: List<Ready>): Folded {
    val (marks, texts) = rows.partition { it.kind == SuggestionKind.CLASSIFICATION }
    var metadata = texts.fold(current) { next, row -> next.with(row) }
    val removals = marks.filter { it.action == SuggestionAction.REMOVE }
    val additions = marks.filter { it.action == SuggestionAction.ADD }
    var classifications = metadata.classificationIds - removals.mapNotNull { it.classificationId }.toSet()
    val limited = ArrayList<Ready>()
    for (row in additions) {
        val id = checkNotNull(row.classificationId)
        val fits = id in classifications || classifications.size < MAX_CLASSIFICATIONS_PER_ASSET
        if (fits) classifications = classifications + id else limited += row
    }
    metadata = metadata.copy(classificationIds = classifications)
    return Folded(metadata, rows - limited.toSet(), limited)
}

private fun AssetMetadata.with(row: Ready): AssetMetadata = when (row.kind) {
    SuggestionKind.DESCRIPTION -> copy(description = row.text)
    SuggestionKind.ORIGIN -> copy(origin = row.origin)
    SuggestionKind.ORIGIN_NOTE -> copy(originNote = row.text)
    SuggestionKind.OWNER -> copy(ownerId = row.ownerId)
    SuggestionKind.CLASSIFICATION, SuggestionKind.LINK, SuggestionKind.REFERENCE -> error("${row.kind} is not a text or an origin")
}

/** What was written: the assets that really changed, the rows that went in and the ones that did not fit. */
internal class Written(val changed: Set<UInt>, val applied: List<Ready>, val limited: List<Ready>)

/**
 * Writes [ready] with ONE `changeMetadata` call, as [actingUserId]: the approver is the author of what was entered and of the
 * history line, and the line names the keys whose suggestions it applied (`suggestedBy`, each key once, in the order of its first
 * suggestion, comma and space apart: one event covers every row of its asset, whoever made it). [edited] adds `suggestionEdited`
 * = `true`: the words are then the person's, not the agent's.
 */
internal suspend fun write(events: EventLog, ready: List<Ready>, actingUserId: UInt, edited: Boolean = false): Written {
    if (ready.isEmpty()) return Written(emptySet(), emptyList(), emptyList())
    val byAsset = ready.groupBy { it.assetId }
    val folded = HashMap<UInt, Folded>()
    val changed = changeMetadata(
        events,
        byAsset.keys.sorted(),
        actingUserId,
        Reach.EVERYTHING,
        eventParams = { asset -> suggestionEventParams(folded.getValue(asset).applied, edited) },
    ) { asset, current ->
        fold(current, byAsset.getValue(asset)).also { folded[asset] = it }.metadata
    }
    val results = folded.values
    return Written(changed, results.flatMap { it.applied }.sortedBy { it.id }, results.flatMap { it.limited }.sortedBy { it.id })
}

/** The param of a history line that says which keys' suggestions it applied (and, when a person changed the value first, that). */
internal fun suggestionEventParams(applied: List<Ready>, edited: Boolean): Map<String, String> {
    val keys = applied.map { it.keyName }.distinct().joinToString(", ")
    return if (edited) mapOf("suggestedBy" to keys, "suggestionEdited" to "true") else mapOf("suggestedBy" to keys)
}

internal fun SuggestionCondition.skipReason(): SuggestionSkipReason? = when (this) {
    SuggestionCondition.OK, SuggestionCondition.ALREADY_SO -> null
    SuggestionCondition.ASSET_REMOVED -> SuggestionSkipReason.ASSET_REMOVED
    SuggestionCondition.CLASSIFICATION_GONE -> SuggestionSkipReason.CLASSIFICATION_GONE
    SuggestionCondition.OWNER_GONE -> SuggestionSkipReason.OWNER_GONE
    SuggestionCondition.LINK_GONE -> SuggestionSkipReason.LINK_GONE
    SuggestionCondition.CHANGED_SINCE -> SuggestionSkipReason.CHANGED_SINCE
    SuggestionCondition.REJECTED_BEFORE -> SuggestionSkipReason.REJECTED_BEFORE
    SuggestionCondition.RIVAL -> SuggestionSkipReason.RIVAL
}

/**
 * Approves the pending suggestions among [ids] as the person [actingUserId]. A service account is refused first, whatever the call
 * says. A row is applied only when its condition is `OK`; one the catalog already says is marked approved and changes nothing (no
 * history, no revision); every other is left pending and reported with its reason, so a bulk approval never overwrites what somebody
 * changed since, never overrides what a person rejected before and never picks between rivals. The answer counts an asset once when
 * it got a history line: its metadata changed, it is an end of a link that was added, removed or changed, or a reference to Toadie of
 * its own was added or removed.
 */
internal suspend fun approveSuggestions(ids: List<UInt>, actingUserId: UInt, events: EventLog): Approval {
    requireHumanDecider(actingUserId)
    val wanted = requireDecisionIds(ids)
    val locked = lockPendingForDecision(wanted)
    val rows = if (locked.isEmpty()) emptyList() else readRows(locked)
    val judged = judge(rows)
    val conditions = judged.conditions
    val skipped = HashMap<UInt, SuggestionSkipReason>()
    // A row whose condition is missing cannot be shown to be applicable.
    rows.forEach { row -> (conditions[row.id] ?: SuggestionCondition.ASSET_REMOVED).skipReason()?.let { skipped[row.id] = it } }
    val ready = rows.filter { conditions[it.id] == SuggestionCondition.OK }
    val written = write(events, ready.filter { it.kind != SuggestionKind.LINK && it.kind != SuggestionKind.REFERENCE }, actingUserId)
    written.limited.forEach { skipped[it.id] = SuggestionSkipReason.LIMIT }
    val links = applyLinks(events, ready.filter { it.kind == SuggestionKind.LINK }, actingUserId)
    val references = applyReferences(events, ready.filter { it.kind == SuggestionKind.REFERENCE }, judged.entities, actingUserId)
    references.limited.forEach { skipped[it.id] = SuggestionSkipReason.LIMIT }
    val alreadySo = rows.filter { conditions[it.id] == SuggestionCondition.ALREADY_SO }.map { it.id }
    val approved = (written.applied + links.applied + references.applied).mapTo(HashSet()) { it.id } + alreadySo
    markDecided(approved, SuggestionStatus.APPROVED, actingUserId, reason = null)
    val skips = wanted.mapNotNull { id ->
        // A row that cannot be read (it was damaged outside the app) is not one that can be decided: it is not pending for this.
        val readable = id in locked && rows.any { it.id == id }
        if (!readable) SuggestionSkip(id, SuggestionSkipReason.NOT_PENDING) else skipped[id]?.let { SuggestionSkip(id, it) }
    }
    val changed = written.changed + links.changed + references.changed
    val response = SuggestionDecisionResponse(approved.size, changed.size, skips)
    val clientIds = rows.filter { it.id in approved }.map { it.clientId }.distinct().sorted()
    return Approval(
        response, written.changed.size, links.created, links.removed, links.updated, references.created, references.removed, clientIds,
    )
}
