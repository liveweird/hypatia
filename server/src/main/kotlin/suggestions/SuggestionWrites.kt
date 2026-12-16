package ch.nokillswit.suggestions

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.MAX_DESCRIPTION_LENGTH
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.assetRefs
import ch.nokillswit.catalog.normalized
import ch.nokillswit.catalog.optionalText
import ch.nokillswit.catalog.shareDatabasesOf
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.textOrNull
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * The writes of the suggestions table, which run in the caller's transaction (`SuggestionService` opens it). A row's content never
 * changes: a correction deletes the key's pending row and inserts a new one with a new id, so approving id N always approves what
 * the reviewer saw for id N. Nothing here puts the text of a suggestion in a message.
 */

private const val SUBJECT_DESCRIPTION = "description"
private const val SUBJECT_ORIGIN = "origin"
private const val SUBJECT_ORIGIN_NOTE = "originNote"

/**
 * A fact after validation, in the shape it is stored; [subject] says which fact it is, so one key has one pending row per subject.
 * A link is about its source ([assetId]) and carries [link].
 */
internal class Proposal(
    val assetId: UInt,
    val kind: SuggestionKind,
    val action: SuggestionAction,
    val subject: String,
    val text: String? = null,
    val origin: DataOrigin? = null,
    val classificationId: UInt? = null,
    val link: ProposedLink? = null,
) {
    val fact get() = assetId to subject
    val linkKind get() = link?.kind
    val targetId get() = link?.targetId
    val transformation get() = link?.transformation
    val linkId get() = link?.linkId
}

/**
 * What a link suggestion says besides its source: the edge's [kind] and [targetId], the [transformation] of a link to add, the
 * [linkId] of a link to remove (which carries neither text nor transformation), and whether the catalog already says it
 * ([saidByCatalog]: a link to add that people or agents entered).
 */
internal class ProposedLink(
    val kind: LinkKind,
    val targetId: UInt,
    val transformation: LinkTransformation? = null,
    val linkId: UInt? = null,
    val saidByCatalog: Boolean = false,
)

internal fun SuggestedMetadata.toProposal(): Proposal = when (this) {
    is SuggestedDescription -> textProposal(SuggestionKind.DESCRIPTION, SUBJECT_DESCRIPTION, "description", MAX_DESCRIPTION_LENGTH, text)
    is SuggestedOriginNote -> textProposal(SuggestionKind.ORIGIN_NOTE, SUBJECT_ORIGIN_NOTE, "originNote", MAX_NOTE_LENGTH, text)
    is SuggestedOrigin -> Proposal(
        assetId, SuggestionKind.ORIGIN, if (origin == null) SuggestionAction.CLEAR else SuggestionAction.SET, SUBJECT_ORIGIN,
        origin = origin,
    )
    is SuggestedClassification -> Proposal(
        assetId, SuggestionKind.CLASSIFICATION, if (add) SuggestionAction.ADD else SuggestionAction.REMOVE,
        "classification:$classificationId", classificationId = classificationId,
    )
}

private fun SuggestedMetadata.textProposal(kind: SuggestionKind, subject: String, field: String, limit: Int, raw: String?): Proposal {
    val text = optionalText(raw, field, limit)
    return Proposal(assetId, kind, if (text == null) SuggestionAction.CLEAR else SuggestionAction.SET, subject, text = text)
}

/** What the catalog says now about an asset, with the hashes a text or origin suggestion remembers (PostgreSQL's own `md5`). */
private class Confirmed(
    val description: String?,
    val origin: DataOrigin?,
    val originNote: String?,
    val classificationIds: Set<UInt>,
    val hashes: Map<SuggestionKind, String>,
)

/** True when the catalog already says what [proposal] would make it say. */
private fun Confirmed.says(proposal: Proposal): Boolean = when (proposal.kind) {
    SuggestionKind.DESCRIPTION -> description == proposal.text
    SuggestionKind.ORIGIN_NOTE -> originNote == proposal.text
    SuggestionKind.ORIGIN -> origin == proposal.origin
    SuggestionKind.CLASSIFICATION ->
        (proposal.classificationId in classificationIds) == (proposal.action == SuggestionAction.ADD)
    SuggestionKind.LINK -> checkNotNull(proposal.link).saidByCatalog
}

/** The key's own waiting row for a fact: all a repeat is compared with. */
private class PendingRow(
    val id: UInt,
    val action: SuggestionAction,
    val text: String?,
    val origin: DataOrigin?,
    val transformation: LinkTransformation?,
)

private fun PendingRow.sameAs(proposal: Proposal) =
    action == proposal.action && text == proposal.text && origin == proposal.origin && transformation == proposal.transformation

/**
 * The newest rejection of one content: [reason] is what the person said (or nothing), [rejectedAt] when. The content is what makes
 * two suggestions the same: the fact (asset and subject), the action and the value; never who suggested it. The value of a link is
 * its transformation, not its note: a link that was said no to does not come back with other words.
 */
private class Rejection(val reason: String?, val rejectedAt: Long)

private data class Content(
    val assetId: UInt,
    val subject: String,
    val action: SuggestionAction,
    val text: String?,
    val origin: DataOrigin?,
    val transformation: LinkTransformation?,
)

private fun Proposal.refusedBy(rejection: Rejection) =
    SuggestionRefusal(assetId, kind, action, subject, rejection.reason, rejection.rejectedAt)

/** The text that is part of what a rejection is about: none for a link, whose note is not (the link is what was said no to). */
private fun Proposal.contentText() = text.takeUnless { kind == SuggestionKind.LINK }

private fun Proposal.content() = Content(assetId, subject, action, contentText(), origin, transformation)

/** What one call will do, worked out before anything is written, so the cap can refuse the whole call. */
private class Plan(
    val inserts: List<Pair<Proposal, String?>>,
    val deletes: List<UInt>,
    val unchanged: Int,
    val alreadyWaiting: Int,
    val withdrawn: Int,
    val refused: List<SuggestionRefusal>,
)

/**
 * Stores [facts] as suggestions of the key [clientId] (its service account is [suggestedBy]), or refuses the whole call: `404` names
 * an asset that is not active (or a link that is not there), `400` an unknown classification, a link to remove whose end is not
 * active (named by its path), a text that would be refused when typed by hand or a link that cannot join its ends, `409` a link to
 * remove that the database declares and a call that would leave the key with more than [maxPending] suggestions waiting (a call that
 * does not add to what is waiting is never refused, even over the cap). A fact that a person rejected before, with the same content,
 * is not stored and comes back in [SuggestOutcome.refused] item by item, never as an error. Two facts about the same thing in one
 * call count as one: the later wins, except for the same link to add, where the first does (`LinkService.create` inserts the first
 * and skips the second). Locks, in this order: the databases of every asset the call names (both ends of a link) `FOR SHARE`, the
 * key's advisory lock, the key's pending rows of the facts in the call `FOR UPDATE` in id order (`.claude/docs/persistence.md`). A
 * link row is never locked: a link to remove is read, its databases shared, and read again.
 */
internal suspend fun storeSuggestions(clientId: UInt, suggestedBy: UInt, facts: List<SuggestedFact>, maxPending: Int): SuggestOutcome {
    val metadata = facts.filterIsInstance<SuggestedMetadata>().map(SuggestedMetadata::toProposal)
    // The same edge twice in one call: the first wins, as in `LinkService.create` (the later of two facts about one thing wins).
    val additions = facts.filterIsInstance<SuggestedLink>().map { it.link.normalized() }
        .distinctBy { Triple(it.kind, it.sourceId, it.targetId) }
    val removals = removableLinks(facts.filterIsInstance<SuggestedLinkRemoval>())
    val assetIds = LinkedHashSet<UInt>()
    metadata.mapTo(assetIds) { it.assetId }
    additions.forEach { assetIds += listOf(it.sourceId, it.targetId) }
    removals.forEach { assetIds += listOf(it.sourceId, it.targetId) }
    shareDatabasesOf(assetIds)
    val refs = assetRefs(assetIds)
    val wanted = (metadata + linkProposals(additions, stillThere(removals), refs)).associateBy(Proposal::fact).values.toList()
    val paths = activePaths(metadata.mapTo(LinkedHashSet()) { it.assetId }, refs)
    requireKnownClassifications(wanted)
    lockKey(clientId)
    val pending = lockPending(clientId, wanted)
    // After the lock, in a later statement: a person rejecting this very row just now is seen, and the repeat is refused.
    val plan = plan(wanted, readConfirmed(assetIds), pending, readRejections(wanted))
    val pendingNow = pendingCount(clientId)
    val pendingAfter = pendingNow + plan.inserts.size - plan.deletes.size
    if (plan.inserts.size > plan.deletes.size && pendingAfter > maxPending) {
        throw ConflictException("A key may have at most $maxPending suggestions waiting; this call would leave $pendingAfter")
    }
    write(clientId, suggestedBy, plan, paths)
    return SuggestOutcome(
        plan.inserts.size, plan.unchanged, plan.withdrawn, pendingAfter, maxPending, plan.refused, plan.alreadyWaiting,
    )
}

/**
 * The paths of every asset in [refs], read after their databases are locked; one of [assetIds] (the assets the metadata facts are
 * about) that is not active, or unknown, is a `404`. The ends of a link are judged with the link (`SuggestionLinkWrites.kt`).
 */
private fun activePaths(assetIds: Set<UInt>, refs: Map<UInt, AssetRef>): Map<UInt, String> {
    assetIds.firstOrNull { refs[it]?.state != AssetState.ACTIVE }?.let { throw NotFoundException("Asset $it not found") }
    return refs.mapValues { it.value.path }
}

private suspend fun requireKnownClassifications(wanted: List<Proposal>) {
    val ids = wanted.mapNotNullTo(LinkedHashSet()) { it.classificationId }
    if (ids.isEmpty()) return
    val known = SqlText("SELECT id FROM classifications WHERE NOT marked_as_deleted AND id = ").bindAnyId(ids).rows { it.id("id") }.toSet()
    ids.firstOrNull { it !in known }?.let { throw BadRequestException("Unknown classification: $it") }
}

/** One lock per key to the end of the transaction, so the cap is exact however many requests a key makes at once. */
private suspend fun lockKey(clientId: UInt) {
    SqlText("SELECT 1 AS locked FROM pg_advisory_xact_lock(hashtext('hypatia.suggestions'), CAST(").bind(clientId.toInt().toLong())
        .sql(" AS integer))").rows { it.int("locked") }
}

/**
 * The key's pending rows for exactly the facts of this call (asset AND subject), `FOR UPDATE` in id order. Never more: a row of
 * another fact may name databases this call has not shared, and a description must not wait on the key's note.
 */
private suspend fun lockPending(clientId: UInt, wanted: List<Proposal>): Map<Pair<UInt, String>, PendingRow> {
    return SqlText("SELECT s.id, s.asset_id, s.subject, s.action, s.text_value, s.origin, s.transformation FROM suggestions s JOIN ")
        .sql("jsonb_to_recordset(CAST(").bind(factsJson(wanted)).sql(" AS jsonb)) AS f(asset_id bigint, subject text) ")
        .sql("ON f.asset_id = s.asset_id AND f.subject = s.subject WHERE s.status = 'PENDING' AND s.client_id = ").bind(clientId)
        .sql(" ORDER BY s.id FOR UPDATE OF s").rows { row ->
            (row.id("asset_id") to row.text("subject")) to PendingRow(
                id = row.id("id"),
                action = SuggestionAction.valueOf(row.text("action")),
                text = row.textOrNull("text_value"),
                origin = row.textOrNull("origin")?.let(DataOrigin::valueOf),
                transformation = row.textOrNull("transformation")?.let(LinkTransformation::valueOf),
            )
        }.toMap()
}

private fun factsJson(wanted: List<Proposal>): String =
    JsonArray(wanted.map { buildJsonObject { put("asset_id", it.assetId.toLong()); put("subject", it.subject) } }).toString()

/** The facts and contents of [wanted] as the rows `jsonb_to_recordset` reads back; a null text or origin stays a JSON null. */
private fun contentsJson(wanted: List<Proposal>): String = JsonArray(
    wanted.map {
        buildJsonObject {
            put("asset_id", it.assetId.toLong())
            put("subject", it.subject)
            put("action", it.action.name)
            put("text_value", it.contentText())
            put("origin", it.origin?.name)
            put("transformation", it.transformation?.name)
        }
    },
).toString()

/**
 * A person's approval of the same content (the fact, the action, the text and the origin) AFTER the rejection `s`, which then no
 * longer counts: the newest decision wins. An approval is ordered after a rejection by when it was decided, and by id when both
 * were in one millisecond. One that a person edited (`edited`) does not count, because they did not approve THIS content.
 */
private const val APPROVED_AFTER = """SELECT 1 FROM suggestions p WHERE p.status = 'APPROVED' AND NOT p.edited
    AND p.asset_id = s.asset_id AND p.subject = s.subject AND p.action = s.action
    AND (s.kind = 'LINK' OR p.text_value IS NOT DISTINCT FROM s.text_value) AND p.origin IS NOT DISTINCT FROM s.origin
    AND p.transformation IS NOT DISTINCT FROM s.transformation
    AND (p.decided_at, p.id) > (s.decided_at, s.id)"""

/** The text of a rejected row that is part of its content: none for a link (see [Rejection]); `contentText` is the same rule. */
private const val REJECTED_TEXT = "(CASE WHEN s.kind = 'LINK' THEN NULL ELSE s.text_value END)"

/**
 * The newest rejection of each content [wanted] asks about, by any key, that no later approval of the same content outweighs: what a
 * person said no to stays refused, whoever asks again, until a person says yes to it. Only those contents are read (the join
 * compares action, text and origin, with a null equal to a null). Decided rows never change, so nothing is locked; one row per
 * content is read however often it was rejected.
 */
private suspend fun readRejections(wanted: List<Proposal>): Map<Content, Rejection> =
    SqlText("SELECT DISTINCT ON (s.asset_id, s.subject, s.action, $REJECTED_TEXT, s.origin, s.transformation) ")
        .sql("s.asset_id, s.subject, s.action, $REJECTED_TEXT AS text_value, s.origin, s.transformation, s.reason, s.decided_at FROM ")
        .sql("suggestions s JOIN jsonb_to_recordset(CAST(").bind(contentsJson(wanted)).sql(" AS jsonb)) ")
        .sql("AS f(asset_id bigint, subject text, action text, text_value text, origin text, transformation text) ")
        .sql("ON f.asset_id = s.asset_id AND f.subject = s.subject AND f.action = s.action ")
        .sql("AND f.text_value IS NOT DISTINCT FROM $REJECTED_TEXT AND f.origin IS NOT DISTINCT FROM s.origin ")
        .sql("AND f.transformation IS NOT DISTINCT FROM s.transformation ")
        .sql("WHERE s.status = 'REJECTED' AND NOT EXISTS (").sql(APPROVED_AFTER).sql(") ")
        .sql("ORDER BY s.asset_id, s.subject, s.action, $REJECTED_TEXT, s.origin, s.transformation, s.decided_at DESC, s.id DESC")
        .rows { row ->
            Content(
                assetId = row.id("asset_id"),
                subject = row.text("subject"),
                action = SuggestionAction.valueOf(row.text("action")),
                text = row.textOrNull("text_value"),
                origin = row.textOrNull("origin")?.let(DataOrigin::valueOf),
                transformation = row.textOrNull("transformation")?.let(LinkTransformation::valueOf),
            ) to Rejection(row.textOrNull("reason"), row.long("decided_at"))
        }.toMap()

private suspend fun pendingCount(clientId: UInt): Int =
    SqlText("SELECT count(*) FROM suggestions WHERE status = 'PENDING' AND client_id = ").bind(clientId).long().toInt()

private suspend fun readConfirmed(assetIds: Set<UInt>): Map<UInt, Confirmed> {
    val classified = SqlText("SELECT asset_id, classification_id FROM asset_classifications WHERE asset_id = ").bindAnyId(assetIds)
        .rows { it.id("asset_id") to it.id("classification_id") }.groupBy({ it.first }, { it.second })
    return SqlText(
        """SELECT id, description, origin, origin_note, md5(COALESCE(description, '')) AS description_hash,
                  md5(COALESCE(origin, '')) AS origin_hash, md5(COALESCE(origin_note, '')) AS origin_note_hash
             FROM assets WHERE id = """,
    ).bindAnyId(assetIds).rows { row ->
        row.id("id") to Confirmed(
            description = row.textOrNull("description"),
            origin = row.textOrNull("origin")?.let(DataOrigin::valueOf),
            originNote = row.textOrNull("origin_note"),
            classificationIds = classified[row.id("id")].orEmpty().toSet(),
            hashes = mapOf(
                SuggestionKind.DESCRIPTION to row.text("description_hash"),
                SuggestionKind.ORIGIN to row.text("origin_hash"),
                SuggestionKind.ORIGIN_NOTE to row.text("origin_note_hash"),
            ),
        )
    }.toMap()
}

/**
 * For each fact, in this order: the same as the catalog says stores nothing and takes the key's pending row back; the same as a
 * person rejected before (by any key) is refused with the newest reason, and the key's pending row, if any, stays as it is; the same
 * as the key's pending row is left alone, with its old base (a repeat never renews it: a blind rerun must not hide that the field
 * changed since); anything else replaces that row, or is new.
 */
private fun plan(
    wanted: List<Proposal>,
    confirmed: Map<UInt, Confirmed>,
    pending: Map<Pair<UInt, String>, PendingRow>,
    rejections: Map<Content, Rejection>,
): Plan {
    val inserts = ArrayList<Pair<Proposal, String?>>()
    val deletes = ArrayList<UInt>()
    val refused = ArrayList<SuggestionRefusal>()
    var unchanged = 0
    var alreadyWaiting = 0
    var withdrawn = 0
    for (proposal in wanted) {
        val waiting = pending[proposal.fact]
        val present = confirmed.getValue(proposal.assetId)
        val already = present.says(proposal)
        val rejection = rejections[proposal.content()]
        when {
            already && waiting != null -> {
                deletes += waiting.id
                withdrawn++
            }
            already -> unchanged++
            rejection != null -> refused += proposal.refusedBy(rejection)
            waiting != null && waiting.sameAs(proposal) -> alreadyWaiting++
            else -> {
                waiting?.let { deletes += it.id }
                inserts += proposal to present.hashes[proposal.kind]
            }
        }
    }
    return Plan(inserts, deletes, unchanged, alreadyWaiting, withdrawn, refused)
}

private suspend fun write(clientId: UInt, suggestedBy: UInt, plan: Plan, paths: Map<UInt, String>) {
    if (plan.deletes.isNotEmpty()) SqlText("DELETE FROM suggestions WHERE id = ").bindAnyId(plan.deletes).execute()
    val now = System.currentTimeMillis()
    Suggestions.insertRows(plan.inserts) { (proposal, baseHash) ->
        this[Suggestions.clientId] = clientId
        this[Suggestions.suggestedBy] = suggestedBy
        this[Suggestions.assetId] = proposal.assetId
        this[Suggestions.assetPath] = paths.getValue(proposal.assetId)
        this[Suggestions.kind] = proposal.kind
        this[Suggestions.action] = proposal.action
        this[Suggestions.subject] = proposal.subject
        this[Suggestions.textValue] = proposal.text
        this[Suggestions.origin] = proposal.origin
        this[Suggestions.classificationId] = proposal.classificationId
        this[Suggestions.linkKind] = proposal.linkKind
        this[Suggestions.targetId] = proposal.targetId
        this[Suggestions.targetPath] = proposal.targetId?.let { paths.getValue(it) }
        this[Suggestions.transformation] = proposal.transformation
        this[Suggestions.linkId] = proposal.linkId
        this[Suggestions.baseHash] = baseHash
        this[Suggestions.status] = SuggestionStatus.PENDING
        this[Suggestions.createdAt] = now
    }
}
