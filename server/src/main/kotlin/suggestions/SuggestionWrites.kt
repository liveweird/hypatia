package ch.nokillswit.suggestions

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.MAX_DESCRIPTION_LENGTH
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.assetRefs
import ch.nokillswit.catalog.normalized
import ch.nokillswit.catalog.optionalAgentText
import ch.nokillswit.catalog.shareDatabasesOf
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.validation.requireNoInvisibleCharacters
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * The writes of the suggestions table, which run in the caller's transaction (`SuggestionService` opens it). A row's content never
 * changes: a correction deletes the key's pending row and inserts a new one with a new id, so approving id N always approves what
 * the reviewer saw for id N. The new row INHERITS the base hash and the creation time of the row it replaces (what it would replace,
 * and when the fact was first suggested): a reworded rerun must not renew the protection against what somebody changed since. Only
 * a withdrawal and a new suggestion start again. A row about a link differs in its base, not in its time ([baseOf]). What an
 * agent wrote is judged like what a person types, and in addition refused when it hides characters
 * (`requireNoInvisibleCharacters`). Nothing here puts the text of a suggestion in a message.
 */

private const val SUBJECT_DESCRIPTION = "description"
private const val SUBJECT_ORIGIN = "origin"
private const val SUBJECT_ORIGIN_NOTE = "originNote"
private const val SUBJECT_OWNER = "owner"

/** The base of a reference whose names meant no entity: md5 of the empty text (`entityHash`). */
private const val NO_ENTITY_HASH = "d41d8cd98f00b204e9800998ecf8427e"

/**
 * A fact after validation, in the shape it is stored; [subject] says which fact it is, so one key has one pending row per subject.
 * A link is about its source ([assetId]) and carries [link]; a reference to Toadie carries [reference].
 */
internal class Proposal(
    val assetId: UInt,
    val kind: SuggestionKind,
    val action: SuggestionAction,
    val subject: String,
    val text: String? = null,
    val origin: DataOrigin? = null,
    val classificationId: UInt? = null,
    val ownerId: UInt? = null,
    val link: ProposedLink? = null,
    val reference: ProposedReference? = null,
    /**
     * What the row remembers of the reading the proposal was made of: for a link to remove or correct the hash of what it said
     * ([linkContents]), for a reference to add that of the entity its names mean, whose id is in [ProposedReference.meant]. A text's or
     * an owner's is its asset's.
     */
    val readBase: String? = null,
) {
    val fact get() = assetId to subject
    val linkKind get() = link?.kind
    val targetId get() = link?.targetId
    val transformation get() = link?.transformation
    val linkId get() = link?.linkId
}

/**
 * What a link to add, to remove or to correct says besides its source: the edge's [kind] and [targetId], the [transformation] the
 * link is to have (one to add or to correct), the [linkId] of a link to remove or to correct (a removal carries neither text nor
 * transformation), and whether the catalog already says it ([saidByCatalog]: a link to add that is there, or a correction that says
 * what the link says).
 */
internal class ProposedLink(
    val kind: LinkKind,
    val targetId: UInt,
    val transformation: LinkTransformation? = null,
    val linkId: UInt? = null,
    val saidByCatalog: Boolean = false,
)

/**
 * What a reference to add or to remove says: its [names], the [referenceId] of one to remove, and, of one to add, the entity those
 * names [meant] in the reading of `readBase` and whether the asset says the same already ([saidByCatalog]). [unknown] is the refusal
 * of names that the copy does not have, raised unless the key has this suggestion waiting.
 */
internal class ProposedReference(
    val names: ReferenceNames,
    val referenceId: UInt? = null,
    val saidByCatalog: Boolean = false,
    val meant: KeptEntity? = null,
    val unknown: BadRequestException? = null,
)

/** Toadie's id of an entity and the era of ids it is one of (`toadie_status.ids_era`): they are stored together or not at all. */
internal data class KeptEntity(val id: Long, val era: Int)

/** What a row remembers of one reading: the base [hash] and, for a reference to add, the [entity] that hash is of. */
private class Base(val hash: String?, val entity: KeptEntity? = null) {
    /** This, without the entity where the names now [meant] another one. None (they mean nothing, or it cannot be said) keeps it. */
    fun unlessAnother(meant: KeptEntity?): Base = if (entity != null && meant != null && meant.id != entity.id) Base(hash) else this
}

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
    is SuggestedOwner -> Proposal(
        assetId, SuggestionKind.OWNER, if (ownerId == null) SuggestionAction.CLEAR else SuggestionAction.SET, SUBJECT_OWNER,
        ownerId = ownerId,
    )
}

private fun SuggestedMetadata.textProposal(kind: SuggestionKind, subject: String, field: String, limit: Int, raw: String?): Proposal {
    val text = optionalAgentText(raw, field, limit)
    return Proposal(assetId, kind, if (text == null) SuggestionAction.CLEAR else SuggestionAction.SET, subject, text = text)
}

/** What the catalog says now about an asset, with the hashes a text or origin suggestion remembers (PostgreSQL's own `md5`). */
private class Confirmed(
    val description: String?,
    val origin: DataOrigin?,
    val originNote: String?,
    val classificationIds: Set<UInt>,
    val ownerId: UInt?,
    val hashes: Map<SuggestionKind, String>,
)

/** True when the catalog already says what [proposal] would make it say. */
private fun Confirmed.says(proposal: Proposal): Boolean = when (proposal.kind) {
    SuggestionKind.DESCRIPTION -> description == proposal.text
    SuggestionKind.ORIGIN_NOTE -> originNote == proposal.text
    SuggestionKind.ORIGIN -> origin == proposal.origin
    SuggestionKind.CLASSIFICATION ->
        (proposal.classificationId in classificationIds) == (proposal.action == SuggestionAction.ADD)
    SuggestionKind.OWNER -> ownerId == proposal.ownerId
    SuggestionKind.LINK -> checkNotNull(proposal.link).saidByCatalog
    SuggestionKind.REFERENCE -> checkNotNull(proposal.reference).saidByCatalog
}

/** The key's own waiting row for a fact: all a repeat is compared with. */
private class PendingRow(
    val id: UInt,
    val action: SuggestionAction?,
    val text: String?,
    val origin: DataOrigin?,
    val transformation: LinkTransformation?,
    val ownerId: UInt?,
    val toadieKind: ToadieReferenceKind?,
    val base: Base,
    val createdAt: Long,
)

private fun PendingRow.sameAs(proposal: Proposal) = action == proposal.action && text == proposal.text && origin == proposal.origin &&
    transformation == proposal.transformation && ownerId == proposal.ownerId && toadieKind == proposal.reference?.names?.kind

/**
 * The newest rejection of one content: [reason] is what the person said (or nothing), [rejectedAt] when. What makes two
 * suggestions the same content is `sameContent` (`SuggestionMemory.kt`), judged in SQL and nowhere else.
 */
private class Rejection(val reason: String?, val rejectedAt: Long)

private fun Proposal.refusedBy(rejection: Rejection) =
    SuggestionRefusal(assetId, kind, action, subject, rejection.reason, rejection.rejectedAt, reference?.names)

/** A row to store: [base] and [createdAt] are the replaced row's where it keeps them ([plan]); [createdAt] null is now. */
private data class Insert(val proposal: Proposal, val base: Base, val createdAt: Long?)

/** What one call will do, worked out before anything is written, so the cap can refuse the whole call. */
private class Plan(
    val inserts: List<Insert>,
    val deletes: List<UInt>,
    val unchanged: Int,
    val alreadyWaiting: Int,
    val withdrawn: Int,
    val refused: List<SuggestionRefusal>,
)

/**
 * Stores [facts] as suggestions of the key [clientId] (its service account is [suggestedBy]), or refuses the whole call: `404`
 * names an asset that is not active (or a link that is not there), `400` an unknown classification, a link to remove or to
 * correct whose end is not active (named by its path), a text that would be refused when typed by hand, a link that cannot join
 * its ends or a transformation that does not fit the link, what a reference to Toadie is refused for (`SuggestionReferenceWrites.kt`:
 * `404`, `403`, `400`), `409` a link to remove or correct that the database declares and a
 * call that would leave the key with more than [maxPending] suggestions waiting (a call that does not add to what is waiting is
 * never refused, even over the cap). A fact that [reach] may not change refuses the call too: a link's
 * ([Reach.requireLinkChange]: `404` for a hidden end, as for a link that is not there, then `403`) before a database's link is a
 * `409` and before the link's values are judged, an asset's ([Reach.requireChange]) after the `404`s of those facts and before
 * their values are judged against the catalog. A fact that a person rejected before, with the same content, is not stored and
 * comes back in [SuggestOutcome.refused] item by item, never as an error. Two facts about the same thing in one call count as
 * one: the later wins, except for the same link to add or to correct, where the first does (`LinkService.create` inserts the
 * first and skips the second, and `LinkService.updateMany` takes the first), and the same reference to add (`addToadieReferences`
 * does so too). Locks, in this order: the databases of every asset
 * the call names (both ends of a link) `FOR SHARE`, the key's advisory lock, the key's pending rows of the facts in the call `FOR
 * UPDATE` in id order (`.claude/docs/persistence.md`). A link row is never locked: a link to remove or to correct is read, its
 * databases shared, and read again; so is a reference to remove, and nothing of the copy of Toadie is locked.
 */
internal suspend fun storeSuggestions(
    clientId: UInt,
    suggestedBy: UInt,
    facts: List<SuggestedFact>,
    maxPending: Int,
    reach: Reach,
): SuggestOutcome {
    val metadata = facts.filterIsInstance<SuggestedMetadata>().map(SuggestedMetadata::toProposal)
    // The same edge twice in one call: the first wins, as in `LinkService.create` (the later of two facts about one thing wins).
    val additions = facts.filterIsInstance<SuggestedLink>().map { suggested ->
        requireNoInvisibleCharacters(suggested.link.note, "note")
        suggested.link.normalized()
    }.distinctBy { Triple(it.kind, it.sourceId, it.targetId) }
    val corrections = facts.filterIsInstance<SuggestedLinkChange>().map { it.change }.distinctBy { it.linkId }
    val removals = linksAskedFor(facts.filterIsInstance<SuggestedLinkRemoval>().map { it.linkId }, reach)
    val corrected = linksAskedFor(corrections.map { it.linkId }, reach)
    val references = referencesAskedFor(facts, reach)
    val assetIds = LinkedHashSet<UInt>()
    metadata.mapTo(assetIds) { it.assetId }
    additions.forEach { assetIds += listOf(it.sourceId, it.targetId) }
    (removals + corrected).forEach { assetIds += listOf(it.sourceId, it.targetId) }
    assetIds += references.assetIds
    shareDatabasesOf(assetIds)
    val refs = assetRefs(assetIds)
    val present = stillThere(removals)
    val current = stillThere(corrected)
    // What a key may do to a link turns on both of its ends and its kind: judged again, from what was read under the lock, before
    // the links are judged as links (`linkProposals`).
    reach.requireLinkChanges(additions + (present + current).map { LinkRequest(it.kind, it.sourceId, it.targetId) }, refs)
    // Each of the very reading it was made of: no lock holds a link, so no second reading may be trusted.
    val links = linkProposals(additions, present, refs, linkContents(present)) +
        correctionProposals(corrections, current, refs, linkContents(current))
    val wanted = (metadata + links + referenceProposals(references, refs, reach)).associateBy(Proposal::fact).values.toList()
    val paths = activePaths(metadata.mapTo(LinkedHashSet()) { it.assetId }, refs)
    reach.requireChange(metadata.map { refs.getValue(it.assetId) })
    requireOwnable(wanted, refs)
    requireKnownClassifications(wanted)
    requireKnownOwners(wanted)
    lockKey(clientId)
    val pending = lockPending(clientId, wanted)
    requireEntities(wanted, pending)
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

/** An owner is of a database, schema or table: a column has none of its own, and the suggestion names it by its path. */
private fun requireOwnable(wanted: List<Proposal>, refs: Map<UInt, AssetRef>) {
    wanted.firstOrNull { it.kind == SuggestionKind.OWNER && refs[it.assetId]?.kind == AssetKind.COLUMN }?.let {
        throw BadRequestException("${refs.getValue(it.assetId).path}: a column has no owner of its own")
    }
}

/** `400` for an owner that is unknown or deleted: an agent names one from `list_owners` and never creates one. */
private suspend fun requireKnownOwners(wanted: List<Proposal>) {
    val ids = wanted.mapNotNullTo(LinkedHashSet()) { it.ownerId }
    if (ids.isEmpty()) return
    val known = SqlText("SELECT id FROM owners WHERE NOT marked_as_deleted AND id = ").bindAnyId(ids).rows { it.id("id") }.toSet()
    ids.firstOrNull { it !in known }?.let { throw BadRequestException("Unknown owner: $it") }
}

private suspend fun requireKnownClassifications(wanted: List<Proposal>) {
    val ids = wanted.mapNotNullTo(LinkedHashSet()) { it.classificationId }
    if (ids.isEmpty()) return
    val known = SqlText("SELECT id FROM classifications WHERE NOT marked_as_deleted AND id = ").bindAnyId(ids).rows { it.id("id") }.toSet()
    ids.firstOrNull { it !in known }?.let { throw BadRequestException("Unknown classification: $it") }
}

/**
 * `400` for a reference to add whose names the copy does not have, the first in the call, unless the key has that very suggestion
 * waiting: its entity was renamed since, and a rerun of the call must not be refused for it.
 */
private fun requireEntities(wanted: List<Proposal>, pending: Map<Pair<UInt, String>, PendingRow>) {
    wanted.firstNotNullOfOrNull { proposal -> proposal.reference?.unknown?.takeIf { proposal.fact !in pending } }?.let { throw it }
}

/** One lock per key to the end of the transaction, so the cap is exact however many requests a key makes at once. */
internal suspend fun lockKey(clientId: UInt) {
    SqlText("SELECT 1 AS locked FROM pg_advisory_xact_lock(hashtext('hypatia.suggestions'), CAST(").bind(clientId.toInt().toLong())
        .sql(" AS integer))").rows { it.int("locked") }
}

/**
 * The key's pending rows for exactly the facts of this call (asset AND subject), `FOR UPDATE` in id order. Never more: a row of
 * another fact may name databases this call has not shared, and a description must not wait on the key's note.
 */
private suspend fun lockPending(clientId: UInt, wanted: List<Proposal>): Map<Pair<UInt, String>, PendingRow> {
    return SqlText(
        "SELECT s.id, s.asset_id, s.subject, s.action, s.text_value, s.origin, s.transformation, s.owner_id, s.toadie_kind, " +
            "s.base_hash, s.toadie_id, s.toadie_ids_era, s.created_at ",
    )
        .sql("FROM suggestions s JOIN ")
        .sql("jsonb_to_recordset(CAST(").bind(factsJson(wanted)).sql(" AS jsonb)) AS f(asset_id bigint, subject text) ")
        .sql("ON f.asset_id = s.asset_id AND f.subject = s.subject WHERE s.status = 'PENDING' AND s.client_id = ").bind(clientId)
        .sql(" ORDER BY s.id FOR UPDATE OF s").rows { row ->
            (row.id("asset_id") to row.text("subject")) to PendingRow(
                id = row.id("id"),
                // A row the key left waiting and that was damaged since is replaced by whatever the key says now: it is not "the same".
                action = row.optionalEnum<SuggestionAction>("action", StoredRow("Suggestion", row.id("id"))),
                text = row.textOrNull("text_value"),
                origin = row.optionalEnum<DataOrigin>("origin", StoredRow("Suggestion", row.id("id"))),
                transformation = row.optionalEnum<LinkTransformation>("transformation", StoredRow("Suggestion", row.id("id"))),
                ownerId = row.idOrNull("owner_id"),
                toadieKind = row.optionalEnum<ToadieReferenceKind>("toadie_kind", StoredRow("Suggestion", row.id("id"))),
                base = Base(
                    row.textOrNull("base_hash"),
                    row.longOrNull("toadie_id")?.let { KeptEntity(it, row.int("toadie_ids_era")) },
                ),
                createdAt = row.long("created_at"),
            )
        }.toMap()
}

private fun factsJson(wanted: List<Proposal>): String =
    JsonArray(wanted.map { buildJsonObject { put("asset_id", it.assetId.toLong()); put("subject", it.subject) } }).toString()

/**
 * The contents of [wanted] as the rows `jsonb_to_recordset` reads back, numbered by their place in the list (`ord`); a null text or
 * origin stays a JSON null. The columns carry the names of `suggestions`, which is what `sameContent` compares.
 */
private fun contentsJson(wanted: List<Proposal>): String = JsonArray(
    wanted.mapIndexed { index, proposal ->
        buildJsonObject {
            put("ord", index)
            put("asset_id", proposal.assetId.toLong())
            put("subject", proposal.subject)
            put("action", proposal.action.name)
            put("kind", proposal.kind.name)
            put("text_value", proposal.text)
            put("origin", proposal.origin?.name)
            put("transformation", proposal.transformation?.name)
            put("owner_id", proposal.ownerId?.toLong())
            put("toadie_kind", proposal.reference?.names?.kind?.name)
            put("toadie_id", proposal.reference?.meant?.id)
            put("toadie_ids_era", proposal.reference?.meant?.era)
        }
    },
).toString()

/**
 * The newest rejection of each content [wanted] asks about, by any key, that no later approval of the same content outweighs
 * (`standingRejection`), by the place of the fact in [wanted]: what a person said no to stays refused, whoever asks again, until a
 * person says yes to it. The comparison is the SQL's alone, so the answer carries the place and no text is compared here. A
 * decided row changes only when a person reopens a rejected one (`reopenSuggestion`), and nothing is locked: a read just before
 * a reopen refuses what the next call no longer would. One row per fact is read however often it was rejected.
 */
private suspend fun readRejections(wanted: List<Proposal>): Map<Int, Rejection> =
    SqlText("SELECT DISTINCT ON (f.ord) f.ord, s.reason, s.decided_at FROM jsonb_to_recordset(CAST(").bind(contentsJson(wanted))
        .sql(" AS jsonb)) AS f(ord bigint, asset_id bigint, subject text, action text, kind text, text_value text, origin text, ")
        .sql("transformation text, owner_id bigint, toadie_kind text, toadie_id bigint, toadie_ids_era integer) ")
        .sql("JOIN suggestions s ON ${standingRejection("s", "f")} ")
        .sql("ORDER BY f.ord, s.decided_at DESC, s.id DESC")
        .rows { row -> row.int("ord") to Rejection(row.textOrNull("reason"), row.long("decided_at")) }.toMap()

internal suspend fun pendingCount(clientId: UInt): Int =
    SqlText("SELECT count(*) FROM suggestions WHERE status = 'PENDING' AND client_id = ").bind(clientId).long().toInt()

private suspend fun readConfirmed(assetIds: Set<UInt>): Map<UInt, Confirmed> {
    val classified = SqlText("SELECT asset_id, classification_id FROM asset_classifications WHERE asset_id = ").bindAnyId(assetIds)
        .rows { it.id("asset_id") to it.id("classification_id") }.groupBy({ it.first }, { it.second })
    return SqlText(
        """SELECT id, description, origin, origin_note, owner_id, md5(COALESCE(description, '')) AS description_hash,
                  md5(COALESCE(origin, '')) AS origin_hash, md5(COALESCE(origin_note, '')) AS origin_note_hash,
                  md5(COALESCE(CAST(owner_id AS text), '')) AS owner_hash
             FROM assets WHERE id = """,
    ).bindAnyId(assetIds).rows { row ->
        row.id("id") to Confirmed(
            description = row.textOrNull("description"),
            origin = row.optionalEnum<DataOrigin>("origin", StoredRow("Asset", row.id("id"))),
            originNote = row.textOrNull("origin_note"),
            classificationIds = classified[row.id("id")].orEmpty().toSet(),
            ownerId = row.idOrNull("owner_id"),
            hashes = mapOf(
                SuggestionKind.DESCRIPTION to row.text("description_hash"),
                SuggestionKind.ORIGIN to row.text("origin_hash"),
                SuggestionKind.ORIGIN_NOTE to row.text("origin_note_hash"),
                SuggestionKind.OWNER to row.text("owner_hash"),
            ),
        )
    }.toMap()
}

/**
 * For each fact, in this order: the same as the catalog says stores nothing and takes the key's pending row back; the same as a
 * person rejected before (by any key) is refused with the newest reason, and the key's pending row, if any, stays as it is; the same
 * as the key's pending row is left alone, with its old base (a repeat never renews it: a blind rerun must not hide that the field
 * changed since); anything else replaces that row, with ITS base and creation time (a reworded rerun is no fresh look at the field
 * either; which base a row about a link gets is [baseOf]), or is new.
 */
private fun plan(
    wanted: List<Proposal>,
    confirmed: Map<UInt, Confirmed>,
    pending: Map<Pair<UInt, String>, PendingRow>,
    rejections: Map<Int, Rejection>,
): Plan {
    val inserts = ArrayList<Insert>()
    val deletes = ArrayList<UInt>()
    val refused = ArrayList<SuggestionRefusal>()
    var unchanged = 0
    var alreadyWaiting = 0
    var withdrawn = 0
    for ((index, proposal) in wanted.withIndex()) {
        val waiting = pending[proposal.fact]
        val present = confirmed.getValue(proposal.assetId)
        val already = present.says(proposal)
        val rejection = rejections[index]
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
                // A correction keeps when the row it replaces was first suggested, and what that one remembers ([baseOf]).
                inserts += Insert(proposal, baseOf(proposal, waiting, present), waiting?.createdAt)
            }
        }
    }
    return Plan(inserts, deletes, unchanged, alreadyWaiting, withdrawn, refused)
}

/**
 * What the row of [proposal] remembers, when it replaces [waiting] or is new. A text's, an owner's and a reference's base is the
 * replaced row's: the row holds nothing of a later reading. A reference's entity and era go with its base, never one of another
 * reading beside it (a row from before ids were kept stays without). Where the names of the new call mean ANOTHER entity than the
 * one kept, the row keeps the base and loses the id and era: it goes by its names, which the old hash does not match, and so reads
 * as changed. Only a reference whose names meant no entity yet remembers the one they mean by now, which protects more and hides
 * nothing. A row about a link does hold something of it (a correction keeps fields of the link as just read), so:
 *
 * - replacing a row with another action (a removal and a correction of one link), it has the base of its own reading. It keeps the
 *   date all the same, from which a removal is judged by the history too: a removal that replaces a correction reads
 *   `CHANGED_SINCE` at once after a hand edit, which fails closed;
 * - replacing one with the same action, it keeps that base while the link still says what it stands for, and otherwise gets none:
 *   the old base does not vouch for fields of the newer reading (the link changed back would make the row `OK`, holding what nobody
 *   suggested), and the newer one would renew the protection. A correction without a base reads `CHANGED_SINCE` until it is
 *   withdrawn.
 */
private fun baseOf(proposal: Proposal, waiting: PendingRow?, confirmed: Confirmed): Base {
    val read = Base(proposal.readBase ?: confirmed.hashes[proposal.kind], proposal.reference?.meant)
    return when {
        waiting == null -> read
        proposal.kind == SuggestionKind.REFERENCE && waiting.base.hash == NO_ENTITY_HASH -> read
        proposal.kind != SuggestionKind.LINK -> waiting.base.unlessAnother(read.entity)
        waiting.action != proposal.action -> Base(proposal.readBase)
        else -> Base(waiting.base.hash.takeIf { it == proposal.readBase })
    }
}

private suspend fun write(clientId: UInt, suggestedBy: UInt, plan: Plan, paths: Map<UInt, String>) {
    if (plan.deletes.isNotEmpty()) SqlText("DELETE FROM suggestions WHERE id = ").bindAnyId(plan.deletes).execute()
    val now = System.currentTimeMillis()
    Suggestions.insertRows(plan.inserts) { (proposal, base, createdAt) ->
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
        this[Suggestions.ownerId] = proposal.ownerId
        this[Suggestions.linkKind] = proposal.linkKind
        this[Suggestions.targetId] = proposal.targetId
        this[Suggestions.targetPath] = proposal.targetId?.let { paths.getValue(it) }
        this[Suggestions.transformation] = proposal.transformation
        this[Suggestions.linkId] = proposal.linkId
        this[Suggestions.toadieKind] = proposal.reference?.names?.kind
        this[Suggestions.toadieBlueprint] = proposal.reference?.names?.blueprint
        this[Suggestions.toadieIdentifier] = proposal.reference?.names?.identifier
        this[Suggestions.referenceId] = proposal.reference?.referenceId
        this[Suggestions.toadieId] = base.entity?.id
        this[Suggestions.toadieIdsEra] = base.entity?.era
        this[Suggestions.baseHash] = base.hash
        this[Suggestions.status] = SuggestionStatus.PENDING
        this[Suggestions.createdAt] = createdAt ?: now
    }
}
