package ch.nokillswit.suggestions

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.REFERENCE_NOT_FOUND
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.SAME_REFERENCE_SQL
import ch.nokillswit.catalog.ToadieReferenceEntry
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.at
import ch.nokillswit.catalog.changeableAssets
import ch.nokillswit.catalog.noSuchEntity
import ch.nokillswit.catalog.normalized
import ch.nokillswit.catalog.referenceEntityColumns
import ch.nokillswit.catalog.referenceEntityJoins
import ch.nokillswit.catalog.referenceToRemove
import ch.nokillswit.catalog.requireChangeable
import ch.nokillswit.catalog.requireTakesReferences
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.toadie.TOADIE_COPY_CAN_BE_ASKED
import ch.nokillswit.toadie.TOADIE_LAST_READ_AT
import ch.nokillswit.toadie.json
import ch.nokillswit.toadie.toadieEntityNow
import ch.nokillswit.toadie.toadieIsRead
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.put

/*
 * What `suggest()` does for the facts about references to Toadie, in the caller's transaction (`SuggestionWrites.kt` calls these in
 * the order its own header gives). A reference to add is judged as one an agent adds at once (`addToadieReferences`), and refused in
 * the same words. Nothing of the copy of Toadie is locked: a suggestion remembers which entity its names meant (`toadie_id` with
 * `toadie_ids_era`, and `base_hash` of it), and a reading that is published meanwhile is seen when the suggestion is judged
 * (`SuggestionReferenceReads.kt`).
 */

/** The references a call is about, before any lock: those to add, their names and note judged, and those to remove with their asset. */
internal class ReferencesAskedFor(val additions: List<SuggestedReferenceAddition>, val removals: Map<UInt, UInt>) {
    val assetIds: Set<UInt> get() = additions.mapTo(LinkedHashSet()) { it.assetId } + removals.values
}

/**
 * The references among [facts]. A reach with a limit is judged first, so that a key never waits for a database it does not see: `404`
 * for an asset or a reference that is not there or that [reach] does not see, and for a reference that means a team or a person,
 * `403` for one it may not change. Then `400` for names and a note that an agent's reference cannot have, a team's or a person's
 * among them, before anything is asked of the copy, the asset's references or the suggestions.
 */
internal suspend fun referencesAskedFor(facts: List<SuggestedFact>, reach: Reach): ReferencesAskedFor {
    val additions = facts.filterIsInstance<SuggestedReferenceAddition>()
    val removals = facts.filterIsInstance<SuggestedReferenceRemoval>().map { it.referenceId }.distinct()
        .associateWith { id -> referenceToRemove(id, reach, ToadieReferenceEntry.AGENT).id }
    if (additions.isNotEmpty() && !reach.changesEverything) {
        changeableAssets(additions.mapTo(LinkedHashSet()) { it.assetId }, reach, ToadieReferenceEntry.AGENT)
    }
    val judged = additions.mapIndexed { index, addition ->
        val entry = ToadieReferenceEntry.AGENT
        addition.copy(reference = addition.reference.normalized(entry, entry.at(index)))
    }
    return ReferencesAskedFor(judged, removals)
}

/**
 * The proposals for the references [asked] for, once their databases are shared; [refs] holds their assets, read under those locks,
 * and [reach] is judged again by it. The subject is `ref:<KIND>:<hash of the names without case>` for one to add and
 * `unref:<reference id>` for one to remove. The same reference to add twice in one call counts once: the first.
 */
internal suspend fun referenceProposals(asked: ReferencesAskedFor, refs: Map<UInt, AssetRef>, reach: Reach): List<Proposal> =
    additionProposals(asked.additions, refs, reach) + removalProposals(asked.removals, refs, reach)

/**
 * `400` for a column and for an asset that is no longer in its database. An entity that the copy does not have while it can be asked
 * is noted with its refusal, which the caller raises unless the key has the suggestion waiting; one the asset says already is not
 * refused for that. All is asked of the copy in ONE statement, so that a reading that is
 * accepted meanwhile is seen by the whole answer or by none of it: an entity's id, its hash and the era of the id are of one reading.
 */
private suspend fun additionProposals(
    additions: List<SuggestedReferenceAddition>,
    refs: Map<UInt, AssetRef>,
    reach: Reach,
): List<Proposal> {
    if (additions.isEmpty()) return emptyList()
    val entry = ToadieReferenceEntry.AGENT
    requireChangeable(additions.mapTo(LinkedHashSet()) { it.assetId }, refs, reach, entry)
    additions.forEachIndexed { index, addition -> requireTakesReferences(refs.getValue(addition.assetId), entry, index) }
    val wanted = json(additions.withIndex().toList()) { (index, addition) ->
        put("ord", index)
        put("asset_id", addition.assetId.toLong())
        put("kind", addition.reference.kind.name)
        put("blueprint", addition.reference.blueprint)
        put("identifier", addition.reference.identifier)
    }
    return SqlText(
        "SELECT w.ord, md5(LOWER(w.blueprint) || chr(31) || LOWER(w.identifier)) AS names_hash, " +
            "${entityHash("w.entity")} AS entity_hash, w.entity, (SELECT ids_era FROM toadie_status WHERE id = 1) AS ids_era, " +
            "$SAME_REFERENCE_SQL AS said, " +
            "w.entity IS NULL AND $TOADIE_COPY_CAN_BE_ASKED AS missing, $TOADIE_LAST_READ_AT AS read_at FROM (SELECT f.*, " +
            "${toadieEntityNow("f.blueprint", "f.identifier")} AS entity FROM jsonb_to_recordset(CAST(",
    ).bind(wanted)
        .sql(" AS jsonb)) AS f(ord bigint, asset_id bigint, kind text, blueprint text, identifier text) OFFSET 0) w ORDER BY w.ord")
        .rows { row ->
            val index = row.int("ord")
            val addition = additions[index]
            val said = row.bool("said")
            val missing = row.bool("missing") && !said
            Proposal(
                assetId = addition.assetId,
                kind = SuggestionKind.REFERENCE,
                action = SuggestionAction.ADD,
                subject = "ref:${addition.reference.kind}:${row.text("names_hash")}",
                text = addition.reference.note,
                reference = ProposedReference(
                    addition.reference.names(),
                    saidByCatalog = said,
                    meant = row.longOrNull("entity")?.let { KeptEntity(it, row.int("ids_era")) },
                    unknown = if (missing) noSuchEntity(addition.reference, entry.at(index), row.longOrNull("read_at")) else null,
                ),
                readBase = row.text("entity_hash"),
            )
        }.distinctBy(Proposal::fact)
}

private fun ToadieReferenceRequest.names() = ReferenceNames(kind, blueprint, identifier)

/**
 * `404` for a reference that was removed meanwhile, as for any that [referenceToRemove] does not give an agent, `400` for one on an
 * asset that is no longer in its database (it could not be approved, so it is not suggested, as for a link). The row keeps the names
 * the reference goes by now and no base: it names the reference by its id, which is never used again, so nothing else can come to be
 * meant.
 */
private suspend fun removalProposals(removals: Map<UInt, UInt>, refs: Map<UInt, AssetRef>, reach: Reach): List<Proposal> {
    if (removals.isEmpty()) return emptyList()
    removals.keys.forEach { referenceToRemove(it, reach, ToadieReferenceEntry.AGENT) }
    val readsToadie = toadieIsRead()
    val names = SqlText(
        "SELECT x.id, x.kind, ${referenceEntityColumns(readsToadie)} FROM asset_toadie_references x " +
            "${referenceEntityJoins(readsToadie)} WHERE x.id = ",
    ).bindAnyId(removals.keys).rows {
        it.id("id") to ReferenceNames(ToadieReferenceKind.valueOf(it.text("kind")), it.text("blueprint"), it.text("identifier"))
    }.toMap()
    return removals.map { (id, assetId) ->
        val asset = refs.getValue(assetId)
        val named = names[id] ?: throw NotFoundException(REFERENCE_NOT_FOUND)
        if (asset.state != AssetState.ACTIVE) throw BadRequestException("${asset.path} is no longer in its database")
        Proposal(
            assetId = assetId,
            kind = SuggestionKind.REFERENCE,
            action = SuggestionAction.REMOVE,
            subject = "unref:$id",
            reference = ProposedReference(named, referenceId = id),
        )
    }
}
