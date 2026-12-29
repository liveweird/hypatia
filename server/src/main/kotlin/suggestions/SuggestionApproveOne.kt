package ch.nokillswit.suggestions

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.catalog.AssetMetadata
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.MAX_DESCRIPTION_LENGTH
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.StoredLink
import ch.nokillswit.catalog.inSoundDatabase
import ch.nokillswit.catalog.optionalText
import ch.nokillswit.catalog.requireTransformationFits
import ch.nokillswit.catalog.storedLink
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.ktor.server.plugins.BadRequestException

/*
 * Approving ONE suggestion, in the caller's transaction (`SuggestionService` opens it): what the bulk approval does not do. A person
 * may change the value first, and may approve over a newer value, once, knowingly. The locks and the order are the bulk approval's
 * (`SuggestionApproval.kt`: databases, the row, the asset, the classification, and only THEN the condition, in a statement of its
 * own), and so are its steps, which are reused here. The text of a suggestion or of an edit is never in a message, nor in
 * an event param but for the note of a corrected link (`.claude/docs/persistence.md` "Event tables").
 *
 * What is refused, with `409` and a problem type that names why (`SuggestionSkipReason.problemType`, the bulk approval's vocabulary),
 * where the bulk approval would have skipped the row and said so: without `force` every condition but `OK` and `ALREADY_SO`; with
 * `force` (which needs the asset's revision and the suggestion's `conditionStamp` as the person saw them) still what no `force`
 * passes: `CLASSIFICATION_GONE`, `OWNER_GONE`, the asset's limit of classifications (`LIMIT`), for a link also `ASSET_REMOVED` (an
 * end that is gone cannot be joined or told apart), the same for an asset in a database that was damaged outside the app, and a
 * suggestion that is not pending. For a reference to Toadie: [REFERENCE_FORCEABLE].
 *
 * The order of the answers, every one before the next: `400` for a request wrong on its face (`force` without `revision` or
 * `conditionStamp`, `conditionStamp` or `linkSeen` without `force`, a text that is too long or has a control character), `404` (no
 * such suggestion, one replaced, one that cannot be read because a name of it was damaged outside the app, one whose asset is
 * DELETED: all alike, whatever the body), `409` not pending,
 * `400` for an edit that does not fit the kind, a blank text among them (and for a `linkSeen` on what neither corrects nor removes
 * a link, or such a forced approval without it),
 * `409` for what `force` cannot pass (as far as it is known before the write; also a link that is there already when the person
 * changed it, and a reference that is when they changed its note: their own problem type), `409` for a `revision` that is not the
 * asset's (for a link: its source's, read and not locked) or a `linkSeen` that is not what the link says (the same type; read under
 * the link's lock), and last `409` for the conditions `force` passes: without `force` for the condition's own reason, with it for a
 * `conditionStamp` that is not the one read under the locks (`condition-changed`). The stamp is compared only where `force` carries
 * the suggestion over a condition: one that is `OK` or `ALREADY_SO` by then is approved as it would be without `force`.
 *
 * A reference to Toadie (`approveOneReference`) is applied as the bulk approval applies it; the one thing a person may change is
 * the note of one to add, where a blank text takes the note away.
 *
 * A link (`approveOneLink`) is applied as the bulk approval applies it (`SuggestionLinkApproval.kt`); the one thing a person may
 * change is the transformation of a link to add or to correct. `LINK_GONE` (the link of a correction was removed) is one of what no
 * `force` passes. A forced correction or removal also says what the person saw on the link (`linkSeen`): an edit of a link takes
 * no revision, so the source's revision alone does not show that what `force` overwrites or deletes is what they saw.
 */

/** The actions of a link suggestion that carry a transformation, which a person may change before approving. */
private val TRANSFORMED_ACTIONS = setOf(SuggestionAction.ADD, SuggestionAction.CHANGE)

/** The actions of a link suggestion that take words off a link that is there, so a forced one says which words were seen. */
private val SEEN_ACTIONS = setOf(SuggestionAction.CHANGE, SuggestionAction.REMOVE)

/** The fields of an approval that say something: absent means keep. */
private class Edit(val text: String?, val origin: DataOrigin?, val transformation: LinkTransformation?, val ownerId: UInt?)

internal fun SuggestionSkipReason.conflict() = TypedConflictException(message, problemType)

/**
 * `409` where `force` would carry the suggestion over what the person did not see: [seen], the stamp they sent, is not [now], the one
 * read under the locks in the statement that judged the condition.
 */
internal fun requireSeen(seen: String?, now: String?) {
    if (seen != now) {
        throw TypedConflictException("Something about this suggestion changed in the meantime", CONDITION_CHANGED_PROBLEM_TYPE)
    }
}

/**
 * What a request says that no row is needed to judge: `400` for `force` without `revision` or `conditionStamp`, for
 * `conditionStamp` or `linkSeen` without `force`, for a `linkSeen` with a text longer than a note can be, and for a text that has
 * a control character or an emoji cut in two, or is too long (the limit is the description's here; the row's kind may make it
 * shorter, [requireEdit]).
 * Returns the text as it would be typed by hand, empty for a blank one: whether blank says something depends on the row.
 */
private fun requireFace(request: SuggestionApproveOneRequest): String? {
    if (request.force && request.revision == null) throw BadRequestException("revision is required with force")
    if (request.force && request.conditionStamp == null) throw BadRequestException("conditionStamp is required with force")
    if (request.conditionStamp != null && !request.force) throw BadRequestException("conditionStamp is only sent with force")
    if (request.linkSeen != null && !request.force) throw BadRequestException("linkSeen is only sent with force")
    if ((request.linkSeen?.text?.length ?: 0) > MAX_NOTE_LENGTH) throw BadRequestException("linkSeen.text is longer than a note can be")
    return request.text?.let { optionalText(it, "text", MAX_DESCRIPTION_LENGTH).orEmpty() }
}

/**
 * What the person said, judged for the kind of [row] as it would be when typed by hand: a text ([text], from [requireFace]) fits a
 * description, an origin note or the note of a reference to add (its limit), an origin fits an origin, a transformation fits a link
 * to add or to change that is DERIVED_FROM, and nothing fits a classification. A blank text is "no note" for a reference and refused
 * for the rest. A value that is the agent's own is no edit, and is dropped here.
 */
private fun requireEdit(row: Ready, request: SuggestionApproveOneRequest, text: String?): Edit {
    if (request.transformation != null) {
        if (row.kind != SuggestionKind.LINK || row.action !in TRANSFORMED_ACTIONS) {
            throw BadRequestException("transformation does not fit a ${row.kind} ${row.action} suggestion")
        }
        requireTransformationFits(checkNotNull(row.linkKind), request.transformation)
    }
    val limit = when (row.kind) {
        SuggestionKind.DESCRIPTION -> MAX_DESCRIPTION_LENGTH
        SuggestionKind.ORIGIN_NOTE -> MAX_NOTE_LENGTH
        SuggestionKind.REFERENCE -> MAX_NOTE_LENGTH.takeIf { row.action == SuggestionAction.ADD }
        else -> null
    }
    if (text != null && limit == null) throw BadRequestException("text does not fit a ${row.kind} suggestion")
    // Clearing a field is for an agent to suggest and a person to reject; a reference without a note is still the one suggested.
    if (text != null && text.isEmpty() && row.kind != SuggestionKind.REFERENCE) throw BadRequestException("text must not be blank")
    if (text != null && text.length > checkNotNull(limit)) throw BadRequestException("text must be at most $limit characters")
    if (request.origin != null && row.kind != SuggestionKind.ORIGIN) {
        throw BadRequestException("origin does not fit a ${row.kind} suggestion")
    }
    // Another owner replaces the agent's; clearing is the agent's to suggest and a person rejects it, as for a blank text.
    if (request.ownerId != null && (row.kind != SuggestionKind.OWNER || row.action != SuggestionAction.SET)) {
        throw BadRequestException("ownerId does not fit a ${row.kind} ${row.action} suggestion")
    }
    return Edit(
        text?.takeIf { it != row.text.orEmpty() },
        request.origin?.takeIf { it != row.origin },
        request.transformation?.takeIf { it != row.transformation },
        request.ownerId?.takeIf { it != row.ownerId },
    )
}

/**
 * `400` for a `linkSeen` on what neither corrects nor removes a link, and for a forced correction or removal without it. Judged by
 * the row alone, so also for a removal whose link is gone already: what a request must say does not depend on what happened since.
 */
private fun requireLinkSeen(row: Ready, request: SuggestionApproveOneRequest) {
    val seen = row.kind == SuggestionKind.LINK && row.action in SEEN_ACTIONS
    if (request.linkSeen != null && !seen) {
        throw BadRequestException("linkSeen does not fit a ${row.kind} ${row.action} suggestion")
    }
    if (request.linkSeen == null && seen && request.force) throw BadRequestException("linkSeen is required with force")
}

private fun Ready.withEdit(edit: Edit) =
    copy(
        // An empty edit takes the note of a reference away.
        text = if (edit.text == null) text else edit.text.ifEmpty { null },
        origin = edit.origin ?: origin,
        transformation = edit.transformation ?: transformation,
        ownerId = edit.ownerId ?: ownerId,
    )

/** The confirmed metadata of the asset and its revision, read after its row is locked. */
private class Current(val metadata: AssetMetadata, val revision: Long)

private suspend fun readCurrent(assetId: UInt): Current {
    val classifications = SqlText("SELECT classification_id FROM asset_classifications WHERE asset_id = ").bind(assetId)
        .rows { it.id("classification_id") }.toSet()
    return SqlText("SELECT description, origin, origin_note, owner_id, revision FROM assets WHERE id = ").bind(assetId).rows {
        val origin = it.optionalEnum<DataOrigin>("origin", StoredRow("Asset", assetId))
        val metadata = AssetMetadata(
            it.textOrNull("description"),
            origin,
            it.textOrNull("origin_note"),
            classifications,
            it.idOrNull("owner_id"),
        )
        Current(metadata, it.long("revision"))
    }.single()
}

/** `400` for an owner a person picked that does not exist or was deleted; the write takes it `FOR SHARE` and judges it again. */
private suspend fun requireKnownOwner(id: UInt) {
    val known = SqlText("SELECT id FROM owners WHERE NOT marked_as_deleted AND id = ").bind(id).rows { it.id("id") }.isNotEmpty()
    if (!known) throw BadRequestException("Unknown owner: $id")
}

/** True when the owner [id] (its row is locked) was deleted. */
private suspend fun ownerDeleted(id: UInt): Boolean =
    SqlText("SELECT marked_as_deleted FROM owners WHERE id = ").bind(id).rows { it.bool("marked_as_deleted") }.single()

/** True when the classification [id] (its row is locked) was deleted: the condition names it only when the asset is still active. */
private suspend fun classificationDeleted(id: UInt): Boolean =
    SqlText("SELECT marked_as_deleted FROM classifications WHERE id = ").bind(id).rows { it.bool("marked_as_deleted") }.single()

/** True when the catalog already says what [row] (as it will be applied) would make it say; false for every other kind. */
private fun Current.says(row: Ready): Boolean = when (row.kind) {
    SuggestionKind.DESCRIPTION -> metadata.description == row.text
    SuggestionKind.ORIGIN_NOTE -> metadata.originNote == row.text
    SuggestionKind.ORIGIN -> metadata.origin == row.origin
    SuggestionKind.OWNER -> metadata.ownerId == row.ownerId
    SuggestionKind.CLASSIFICATION, SuggestionKind.LINK, SuggestionKind.REFERENCE -> false
}

/**
 * The condition that governs [applied], the row with the person's edit in it. Without an edit it is [raw], the condition of the
 * agent's row. With one: `ASSET_REMOVED`, `CLASSIFICATION_GONE` and `OWNER_GONE` stay (the owner the agent named is gone: no edit makes
 * that approvable, a person sets the owner they want by hand); a value the catalog already says is `ALREADY_SO` (nothing is
 * overwritten, so nothing was changed since that matters, and a rival is not picked); and an agent's value that the catalog already
 * says is no longer so, because the person's value would replace it: a text typed since is what `CHANGED_SINCE` means.
 */
private fun effectiveCondition(raw: SuggestionCondition, row: Ready, applied: Ready, current: Current): SuggestionCondition = when {
    applied == row || raw in UNEDITABLE -> raw
    current.says(applied) -> SuggestionCondition.ALREADY_SO
    raw == SuggestionCondition.ALREADY_SO -> SuggestionCondition.CHANGED_SINCE
    else -> raw
}

/** What an edit of the person's does not change the judgement of. */
private val UNEDITABLE = setOf(
    SuggestionCondition.ASSET_REMOVED,
    SuggestionCondition.CLASSIFICATION_GONE,
    SuggestionCondition.OWNER_GONE,
)

/** The conditions `force` carries a person over: they know what is there now, by the revision and the stamp they saw. */
private val FORCEABLE = setOf(
    SuggestionCondition.CHANGED_SINCE,
    SuggestionCondition.REJECTED_BEFORE,
    SuggestionCondition.RIVAL,
    SuggestionCondition.ASSET_REMOVED,
)

/** `404` for a suggestion that is not there or whose asset is DELETED (as no list shows it), `409` for one that was decided. */
private suspend fun notPendingOrGone(id: UInt): Nothing {
    val state = SqlText("SELECT a.state FROM suggestions sg JOIN assets a ON a.id = sg.asset_id WHERE sg.id = ").bind(id)
        .rows { it.text("state") }.singleOrNull()
    if (state == null || state == "DELETED") throw NotFoundException("Suggestion $id not found")
    throw SuggestionSkipReason.NOT_PENDING.conflict()
}

/**
 * Approves suggestion [id] as the person [actingUserId], with the person's edit if there is one: the answers in the order the file
 * header gives, the locks as the bulk approval takes them, the condition in a statement of its own after them, then the write
 * (nothing is written for `ALREADY_SO`, nor when it is refused: the transaction rolls back whatever was). The row keeps the agent's
 * content; `edited` says the applied value is another, and the history line says so (`suggestionEdited`).
 */
internal suspend fun approveOneSuggestion(
    id: UInt,
    request: SuggestionApproveOneRequest,
    actingUserId: UInt,
    events: EventLog,
): SingleApproval {
    requireHumanDecider(actingUserId)
    val text = requireFace(request)
    val row = readRows(listOf(id)).singleOrNull() ?: throw NotFoundException("Suggestion $id not found")
    if (id !in lockPendingForDecision(listOf(id))) notPendingOrGone(id)
    val edit = requireEdit(row, request, text)
    requireLinkSeen(row, request)
    val applied = row.withEdit(edit)
    val judged = judge(listOf(row), picked = edit.ownerId, stamped = request.force)
    val raw = judged.conditions[id] ?: SuggestionCondition.ASSET_REMOVED
    // After the locks, the owner's row among them: the one the agent named is judged `OWNER_GONE`, the one the person picked is checked
    // here.
    edit.ownerId?.let { requireKnownOwner(it) }
    if (row.kind == SuggestionKind.LINK) return approveOneLink(row, applied, judged, request, actingUserId, events)
    if (row.kind == SuggestionKind.REFERENCE) return approveOneReference(row, applied, judged, request, actingUserId, events)
    // The asset of a database that cannot be told (`DamagedRows`) is not found: `force` carries a person over a removed one, not this.
    if (raw == SuggestionCondition.ASSET_REMOVED && inDamagedDatabase(row.assetId)) throw SuggestionSkipReason.ASSET_REMOVED.conflict()
    val current = readCurrent(row.assetId)
    val condition = effectiveCondition(raw, row, applied, current)
    requireWhatForceCannotPass(row, applied, condition, current)
    if (request.revision != null && current.revision != request.revision) {
        throw TypedConflictException("Somebody changed this asset in the meantime", REVISION_CHANGED_PROBLEM_TYPE)
    }
    val forced = request.force && condition in FORCEABLE
    condition.skipReason()?.takeUnless { forced }?.let { throw it.conflict() }
    if (forced) requireSeen(request.conditionStamp, judged.stamps[id])
    val edited = applied != row
    val written = if (condition == SuggestionCondition.ALREADY_SO) null else write(events, listOf(applied), actingUserId, edited)
    markDecided(setOf(id), SuggestionStatus.APPROVED, actingUserId, reason = null, edited = edited)
    return SingleApproval(row.assetId, written?.changed?.isNotEmpty() == true, edited, forced, row.clientId)
}

/** Whether the asset [id] is in a database whose engine or TLS mode was damaged outside the app. */
private suspend fun inDamagedDatabase(id: UInt): Boolean =
    SqlText("SELECT a.id FROM assets a WHERE NOT ${inSoundDatabase("a")} AND a.id = ").bind(id).rows { it.id("id") }.isNotEmpty()

/** The conditions `force` carries a person over for a link: what changed since is for them to see, but an end that is gone is not. */
private val LINK_FORCEABLE = setOf(SuggestionCondition.CHANGED_SINCE, SuggestionCondition.REJECTED_BEFORE, SuggestionCondition.RIVAL)

private fun linkAlreadySo() = TypedConflictException("The link is already there; change it directly", ALREADY_SO_PROBLEM_TYPE)

/** The revision of the asset [id] as it is now; read, not locked: a link takes no revision, so nothing here waits for an edit. */
internal suspend fun revisionOf(id: UInt): Long =
    SqlText("SELECT revision FROM assets WHERE id = ").bind(id).rows { it.long("revision") }.single()

private fun StoredLink.says(note: String?, transformation: LinkTransformation?) =
    this.note == note && this.transformation == transformation

/**
 * [effectiveCondition] for a link, whose [namedLink] (null for an addition) is read under its lock: a correction that the person
 * changed to what the link says already overwrites nothing, so it is `ALREADY_SO`. Any other edit of a row that is `ALREADY_SO` is
 * refused ([linkAlreadySo]): approving would drop what they asked for. A removal cannot be edited.
 */
private fun effectiveLinkCondition(
    raw: SuggestionCondition,
    applied: Ready,
    edited: Boolean,
    namedLink: StoredLink?,
): SuggestionCondition = when {
    !edited -> raw
    namedLink?.says(applied.text, applied.transformation) == true -> SuggestionCondition.ALREADY_SO
    raw == SuggestionCondition.ALREADY_SO -> throw linkAlreadySo()
    else -> raw
}

/**
 * Approves one link suggestion whose condition was read under the locks ([judged]). The `409`s are the conditions' (the bulk
 * approval's vocabulary), `force` passes only [LINK_FORCEABLE], and an `ALREADY_SO` row is approved with nothing written and no edit
 * recorded: the link that is there is not changed by an addition. A person who changed the transformation of a link that is there
 * already (or of a correction that is already so) is refused instead ([linkAlreadySo]): approving would drop what they asked for. So
 * is one who adds an edge that somebody entered between the judgement and the insert. A correction whose link is gone is refused as
 * `LINK_GONE`, forced or not; one that the person changed to what the link says already is approved with nothing written, whatever
 * the condition of the agent's row. A `revision` that is sent is the source's, as for any kind (read, not locked). A `linkSeen`
 * (a forced correction or removal has one) is compared with the link under its row's lock, exactly: another note or
 * transformation is the `409` of a stale revision. A removal whose link is gone already is `ALREADY_SO`: a link's id is never
 * used again, so nothing can be deleted unseen, its `linkSeen` has nothing to be compared with and the row is approved with
 * nothing written, forced or not. The person's transformation, if any, is part of the link that is written, so the history line
 * says it was edited (`suggestionEdited`).
 */
private suspend fun approveOneLink(
    row: Ready,
    applied: Ready,
    judged: Judged,
    request: SuggestionApproveOneRequest,
    actingUserId: UInt,
    events: EventLog,
): SingleApproval {
    val raw = judged.conditions[row.id] ?: SuggestionCondition.ASSET_REMOVED
    val edited = applied != row
    if (raw == SuggestionCondition.ASSET_REMOVED) {
        throw TypedConflictException("An end of the link is no longer in its database", SuggestionSkipReason.ASSET_REMOVED.problemType)
    }
    if (raw == SuggestionCondition.LINK_GONE) throw SuggestionSkipReason.LINK_GONE.conflict()
    // The link a correction or a removal names, under the lock `judge` took on its row. A correction's is there, or the condition
    // was `LINK_GONE`; a removal's may be gone, and then there is nothing left to see or to delete.
    val namedLink = row.linkId?.let { storedLink(it) }
    val condition = effectiveLinkCondition(raw, applied, edited, namedLink)
    if (request.revision != null && revisionOf(row.assetId) != request.revision) {
        throw TypedConflictException("Somebody changed this asset in the meantime", REVISION_CHANGED_PROBLEM_TYPE)
    }
    val seen = request.linkSeen
    if (seen != null && namedLink != null && !namedLink.says(seen.text, seen.transformation)) {
        throw TypedConflictException("Somebody changed this link in the meantime", REVISION_CHANGED_PROBLEM_TYPE)
    }
    val forced = request.force && condition in LINK_FORCEABLE
    if (!forced) condition.skipReason()?.let { throw it.conflict() }
    if (forced) requireSeen(request.conditionStamp, judged.stamps[row.id])
    val result = if (condition == SuggestionCondition.ALREADY_SO) null else applyLinks(events, listOf(applied), actingUserId, edited)
    // Of an addition only: a correction creates no link.
    if (edited && row.action == SuggestionAction.ADD && result != null && result.created.isEmpty()) throw linkAlreadySo()
    markDecided(setOf(row.id), SuggestionStatus.APPROVED, actingUserId, reason = null, edited = edited)
    return SingleApproval(
        assetId = row.assetId,
        changed = result?.changed?.isNotEmpty() == true,
        edited = edited,
        forced = forced,
        clientId = row.clientId,
        metadataChanged = false,
        linkCreated = result?.created?.singleOrNull(),
        linkRemoved = result?.removed?.singleOrNull(),
        linkUpdated = result?.updated?.singleOrNull(),
    )
}

/**
 * The refusals no `force` and no revision changes, all known before anything is written: a classification or an owner that was
 * deleted (also under a removed asset, which the condition ranks first), and one the asset has no room for. They are answered before a
 * stale
 * revision, so a person is not told to look again at what they could not approve in any case.
 */
private suspend fun requireWhatForceCannotPass(row: Ready, applied: Ready, condition: SuggestionCondition, current: Current) {
    if (row.classificationId?.let { classificationDeleted(it) } == true) throw SuggestionSkipReason.CLASSIFICATION_GONE.conflict()
    if (row.ownerId?.let { ownerDeleted(it) } == true) throw SuggestionSkipReason.OWNER_GONE.conflict()
    if (condition != SuggestionCondition.ALREADY_SO && fold(current.metadata, listOf(applied)).limited.isNotEmpty()) {
        throw SuggestionSkipReason.LIMIT.conflict()
    }
}
