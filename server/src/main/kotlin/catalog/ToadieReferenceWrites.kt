package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.toadie.isTeamOrUserBlueprint
import ch.nokillswit.toadie.lockToadieReferencesToAdd
import ch.nokillswit.toadie.shareToadieStatusOrGiveUp
import ch.nokillswit.toadie.toadieCopyCanBeAsked
import ch.nokillswit.toadie.toadieEntityToMean
import ch.nokillswit.toadie.toadieIsRead
import ch.nokillswit.toadie.toadieLastReadAt
import io.ktor.server.plugins.BadRequestException
import java.time.Instant

/*
 * Writes of references to Toadie that run in the transaction of their caller and never open one. They take their locks themselves, in
 * the order of `.claude/docs/persistence.md` "Locks and cooperating writers"; a caller that holds some of them already took them in
 * that order.
 */

internal const val DUPLICATE_TOADIE_REFERENCE = "This reference already exists"
internal const val TOO_MANY_TOADIE_REFERENCES = "An asset can have at most $MAX_TOADIE_REFERENCES_PER_ASSET references of its own"
internal const val REFERENCE_NOT_FOUND = "Reference not found"
private const val NO_COLUMN_REFERENCES = "A column has no references of its own: it shows those of its table and what is above it"
private const val SAY_IT_OF_THE_TABLE = "a column takes no reference to Toadie; say it of its table"

/** Who enters a reference or takes one away, which decides how it is judged ([addToadieReferences], [removeToadieReference]). */
internal enum class ToadieReferenceEntry {
    /** An entity the copy does not have is no refusal, since Toadie may be ahead of it; the same reference again is one. */
    PERSON,

    /**
     * The same reference again is left as it is, whatever it means by now. Any other of an entity that the copy does not have is
     * refused while the copy can be asked ([toadieCopyCanBeAsked]). The note is judged as any text of an agent ([optionalAgentText]).
     * A key is told nothing of the teams and people of Toadie, so an agent's reference to one is refused whether or not there is such
     * an entity, and one that a person entered is not there for an agent to take away.
     */
    AGENT,
}

/** A reference to add to an asset. [eventParams] are added to the params of its history line; its own keys are never overwritten. */
internal class ToadieReferenceToAdd(
    val assetId: UInt,
    val reference: ToadieReferenceRequest,
    val eventParams: Map<String, String> = emptyMap(),
)

/**
 * Adds every one of [items] or none, each with its history line, and returns their ids in the order of the items: null for one that its
 * asset has already, which only an agent's [entry] leaves as it is (a person's is a `409`). An agent is told which item is refused.
 *
 * `404` for the first asset that is not there or that [reach] does not see, in the same words, then `403` for one it may not change.
 * A reach with a limit is judged before anything else, so that a key never waits for a database it does not see, and again under the
 * locks; without a limit a value that cannot be a reference (`400`) comes before the assets are looked for. Then `400` for a column,
 * an asset that an import found gone from its database (as for a link) and an agent's entity that the copy does not have; then `409`
 * for the same reference again or one too many.
 *
 * Locks: the databases `FOR SHARE`, the assets' rows `FOR NO KEY UPDATE` in id order, so that two writers cannot both count 49 and both
 * add one, then, once for all items, the share of the copy's status row and the references' table. The caller's transaction is READ
 * COMMITTED, so that what is read after waiting for a publish is what it committed.
 *
 * Where Toadie is read, a reference takes the id of the entity its names find in the copy ([toadieEntityToMean]); without one it is
 * never found yet, and a reading gives it one. While a publish writes references this waits for it, and is a `409` when that takes
 * too long.
 */
internal suspend fun addToadieReferences(
    events: EventLog,
    items: List<ToadieReferenceToAdd>,
    actingUserId: UInt,
    reach: Reach,
    entry: ToadieReferenceEntry,
): List<UInt?> {
    val ids = items.mapTo(LinkedHashSet()) { it.assetId }
    if (!reach.changesEverything) changeableAssets(ids, reach, entry)
    val wanted = items.mapIndexed { index, item -> item.reference.normalized(entry, entry.at(index)) }
    shareDatabasesOf(ids)
    lockAssetsAndClassifications(ids, classificationIds = emptyList())
    val assets = changeableAssets(ids, reach, entry)
    items.forEachIndexed { index, item ->
        val asset = assets.getValue(item.assetId)
        requireTakesReferences(asset, entry, index)
    }
    val meant = entitiesToMean(wanted)
    lockToadieReferencesToAdd()
    val entities = if (entry == ToadieReferenceEntry.AGENT) entitiesOfAgent(items, wanted, meant) else meant
    return items.mapIndexed { index, item ->
        val reference = wanted[index]
        if (exists(item.assetId, reference, entities[index])) {
            if (entry == ToadieReferenceEntry.PERSON) throw ConflictException(DUPLICATE_TOADIE_REFERENCE)
            return@mapIndexed null
        }
        // Those that this call has added are counted too.
        if (!hasRoomForToadieReference(item.assetId)) throw tooMany(assets.getValue(item.assetId), entry, index)
        storeToadieReference(events, ToadieReferenceToAdd(item.assetId, reference, item.eventParams), entities[index], actingUserId)
    }
}

/** Whether the asset may be given one more reference of its own; its row is locked, or another writer could count the same. */
internal suspend fun hasRoomForToadieReference(assetId: UInt): Boolean =
    SqlText("SELECT count(*) FROM asset_toadie_references WHERE asset_id = ").bind(assetId).long() < MAX_TOADIE_REFERENCES_PER_ASSET

/**
 * Stores the reference of [item], whose names mean [entity] (null for none), with its history line, and returns its id. Nothing is
 * judged here: the caller holds the locks of [addToadieReferences] and has found under them that the asset may have it.
 */
internal suspend fun storeToadieReference(events: EventLog, item: ToadieReferenceToAdd, entity: Long?, actingUserId: UInt): UInt {
    val reference = item.reference
    val id = insertReference(item.assetId, reference, entity, actingUserId)
    val params = item.eventParams + referenceParams(reference.kind, reference.blueprint, reference.identifier)
    events.createInTransaction(item.assetId, actingUserId, AssetEventType.REFERENCE_ADDED.name, params)
    return id
}

/**
 * What a caller that must judge references under their locks takes before it adds any or removes [ids]: the table, then the rows `FOR
 * UPDATE` in id order. The table comes first, because a publish holds it and then changes rows: whoever held a row and asked for the
 * table would wait for the publish, which waits for that row. A `409` when a publish holds the table for too long.
 */
internal suspend fun lockToadieReferences(ids: Collection<UInt>) {
    lockToadieReferencesToAdd()
    if (ids.isEmpty()) return
    SqlText("SELECT id FROM asset_toadie_references WHERE id = ").bindAnyId(ids).sql(" ORDER BY id FOR UPDATE").rows { it.id("id") }
}

/**
 * Removes a reference (also one on an asset that an import found gone) and leaves its history line, with [eventParams] added as in
 * [ToadieReferenceToAdd] and the note that goes with the reference ([removedNoteParams]). `404` when there is none, and in the same
 * words what [referenceToRemove] says is not there for this [entry] and [reach]; `403` when [reach] may not change its asset. Both are
 * judged before the lock on the database, for which a key that does not see it never waits, and again under the locks.
 *
 * Locks: the database `FOR SHARE`, then the references' table, then the row. While a publish writes references this waits for it,
 * and is a `409` when that takes too long. Returns the id of the asset.
 */
internal suspend fun removeToadieReference(
    events: EventLog,
    id: UInt,
    actingUserId: UInt,
    reach: Reach,
    entry: ToadieReferenceEntry,
    eventParams: Map<String, String> = emptyMap(),
): UInt {
    val judged = entry == ToadieReferenceEntry.AGENT || !reach.changesEverything
    val assetId = if (judged) referenceToRemove(id, reach, entry).id else assetOfReference(id)
    shareDatabasesOf(listOf(assetId))
    // The table before the row: whoever held the row and asked for the table would wait for a publish that waits for that row.
    lockToadieReferencesToAdd()
    if (judged) referenceToRemove(id, reach, entry)
    // Looked for again under the lock: a database that was being deleted has taken its references with it.
    val gone = SqlText("DELETE FROM asset_toadie_references WHERE id = ").bind(id).sql(" RETURNING kind, blueprint, identifier, note")
        .rows {
            referenceParams(ToadieReferenceKind.valueOf(it.text("kind")), it.text("blueprint"), it.text("identifier")) +
                removedNoteParams(it.textOrNull("note"))
        }
        .singleOrNull() ?: throw NotFoundException(REFERENCE_NOT_FOUND)
    events.createInTransaction(assetId, actingUserId, AssetEventType.REFERENCE_REMOVED.name, eventParams + gone)
    return assetId
}

/** What a refusal starts with: an agent gives several items at once and is told which one it is. */
internal fun ToadieReferenceEntry.at(index: Int) = if (this == ToadieReferenceEntry.AGENT) "items[$index]: " else ""

/** `400` for a column and for an asset that an import found gone from its database, the [index]-th of the call. */
internal fun requireTakesReferences(asset: AssetRef, entry: ToadieReferenceEntry, index: Int) {
    if (asset.kind == AssetKind.COLUMN) {
        throw BadRequestException(if (entry == ToadieReferenceEntry.AGENT) entry.at(index) + SAY_IT_OF_THE_TABLE else NO_COLUMN_REFERENCES)
    }
    if (asset.state != AssetState.ACTIVE) throw BadRequestException("${entry.at(index)}${asset.path} is no longer in its database")
}

/** The refusal of one reference too many. An agent, who names several assets at once, is told which one is full. */
private fun tooMany(asset: AssetRef, entry: ToadieReferenceEntry, index: Int) = ConflictException(
    when (entry) {
        ToadieReferenceEntry.PERSON -> TOO_MANY_TOADIE_REFERENCES
        ToadieReferenceEntry.AGENT -> "${entry.at(index)}${asset.path} already has $MAX_TOADIE_REFERENCES_PER_ASSET references to Toadie"
    },
)

/**
 * The refusal of an agent's [reference] to an entity that the copy, last read at [readAt], does not have: a newer one is there after
 * the next reading. The message starts with [at].
 */
internal fun noSuchEntity(reference: ToadieReferenceRequest, at: String, readAt: Long?): BadRequestException {
    val read = readAt?.let { ", read ${Instant.ofEpochMilli(it)}" }.orEmpty()
    return BadRequestException("${at}no entity ${reference.blueprint}/${reference.identifier} in Hypatia's copy of Toadie$read")
}

/** The assets [ids], read now and judged by [requireChangeable]. */
internal suspend fun changeableAssets(ids: Set<UInt>, reach: Reach, entry: ToadieReferenceEntry): Map<UInt, AssetRef> =
    assetRefs(ids).also { requireChangeable(ids, it, reach, entry) }

/**
 * Every one of [ids] is among the [assets] read and one that [reach] may change. The first in their order that is not there or not
 * seen is the one refused, in the same words: neither which of several is named nor how tells a hidden asset from none.
 */
internal fun requireChangeable(ids: Set<UInt>, assets: Map<UInt, AssetRef>, reach: Reach, entry: ToadieReferenceEntry) {
    for (id in ids) {
        val missing = if (entry == ToadieReferenceEntry.PERSON) "Asset not found" else "Asset $id not found"
        reach.requireSeen(listOf(assets[id] ?: throw NotFoundException(missing)), missing)
    }
    reach.requireChange(ids.map(assets::getValue))
}

/** The entity each of [references] means in the copy, null for none. */
private suspend fun entitiesToMean(references: List<ToadieReferenceRequest>): List<Long?> {
    if (!toadieIsRead()) return references.map { null }
    shareToadieStatusOrGiveUp()
    return references.map { toadieEntityToMean(it.blueprint, it.identifier) }
}

/**
 * [meant], where none is `400` for an agent, unless the copy cannot be asked or the asset says the same already. Such an entity is
 * looked for again, after it is known that the copy can be asked: a held back reading may have been accepted since the first look,
 * which then saw no entity at all.
 */
private suspend fun entitiesOfAgent(
    items: List<ToadieReferenceToAdd>,
    references: List<ToadieReferenceRequest>,
    meant: List<Long?>,
): List<Long?> {
    if (null !in meant || !toadieCopyCanBeAsked()) return meant
    return meant.mapIndexed { index, entity ->
        val reference = references[index]
        val found = entity ?: toadieEntityToMean(reference.blueprint, reference.identifier)
        if (found == null && !exists(items[index].assetId, reference, entity = null)) {
            throw noSuchEntity(reference, ToadieReferenceEntry.AGENT.at(index), toadieLastReadAt())
        }
        found
    }
}

/**
 * Whether an asset already says the same, the one definition: an SQL condition over a row `w` of the statement it stands in, with
 * `asset_id`, `kind`, `blueprint`, `identifier` and `entity`, the id of the entity those names mean, NULL where they find none. It
 * binds no value.
 *
 * It is judged by the entity where there is one, else by the names. A reference goes by an id or by names: one never found by those
 * it was typed with, one found by those its entity has now (only asked when `entity` is NULL), and one whose entity is gone, or that
 * is set aside, by none, so that an entity that took its name can be added. Blueprint and identifier compare without case, as the
 * unique index does: PostgreSQL's `lower`, never Kotlin's (one fold).
 */
internal val SAME_REFERENCE_SQL = sameReferenceAmong("x.asset_id = w.asset_id")

/** [SAME_REFERENCE_SQL] over the references `x` that [which] picks (SQL this codebase wrote), instead of all of the asset. */
internal fun sameReferenceAmong(which: String): String =
    "EXISTS (SELECT 1 FROM asset_toadie_references x LEFT JOIN toadie_entities e ON e.id = x.toadie_id AND e.gone_since IS NULL " +
        "WHERE $which AND x.kind = w.kind AND (x.toadie_id IS NULL AND x.toadie_last_id IS NULL " +
        "AND LOWER(x.blueprint) = LOWER(w.blueprint) AND LOWER(x.identifier) = LOWER(w.identifier) " +
        "OR x.toadie_id = w.entity " +
        "OR w.entity IS NULL AND LOWER(e.blueprint) = LOWER(w.blueprint) AND LOWER(e.identifier) = LOWER(w.identifier)))"

/** [SAME_REFERENCE_SQL] of one reference, whose names mean [entity]. */
private suspend fun exists(assetId: UInt, reference: ToadieReferenceRequest, entity: Long?): Boolean {
    val asked = SqlText("SELECT $SAME_REFERENCE_SQL AS said FROM (SELECT CAST(").bind(assetId)
        .sql(" AS bigint) AS asset_id, CAST(").bind(reference.kind.name)
        .sql(" AS text) AS kind, CAST(").bind(reference.blueprint)
        .sql(" AS text) AS blueprint, CAST(").bind(reference.identifier).sql(" AS text) AS identifier, CAST(")
    entity?.let { asked.bind(it) } ?: asked.sql("NULL")
    return asked.sql(" AS bigint) AS entity) w").rows { it.bool("said") }.single()
}

private suspend fun insertReference(assetId: UInt, reference: ToadieReferenceRequest, entity: Long?, actingUserId: UInt): UInt {
    val insert = SqlText(
        "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, toadie_id, note, created_by, created_at) VALUES (",
    ).bind(assetId).sql(", ").bind(reference.kind.name)
        .sql(", ").bind(reference.blueprint).sql(", ").bind(reference.identifier).sql(", ")
    entity?.let { insert.bind(it) } ?: insert.sql("NULL")
    insert.sql(", ")
    reference.note?.let { insert.bind(it) } ?: insert.sql("NULL")
    return insert.sql(", ").bind(actingUserId).sql(", ").bind(System.currentTimeMillis()).sql(") RETURNING id")
        .rows { it.id("id") }.single()
}

/** The asset the reference [id] is said on; `404` when there is no such reference. */
private suspend fun assetOfReference(id: UInt): UInt =
    SqlText("SELECT asset_id FROM asset_toadie_references WHERE id = ").bind(id).rows { it.id("asset_id") }.singleOrNull()
        ?: throw NotFoundException(REFERENCE_NOT_FOUND)

/**
 * The asset of the reference [id], for a call that takes the reference away or suggests to. `404` when there is no such reference, and
 * in the same words when [reach] does not see the asset and, for an agent, when the reference means a team or a person of Toadie, by
 * the name it goes by, as in what a key is told of an asset ([ToadieReferenceService.listForKey]). Only then `403` where [reach] may
 * not change the asset, which would tell that there is one.
 */
internal suspend fun referenceToRemove(id: UInt, reach: Reach, entry: ToadieReferenceEntry): AssetRef {
    val (assetId, blueprint) = SqlText(
        "SELECT x.asset_id, $CURRENT_BLUEPRINT_SQL AS blueprint FROM asset_toadie_references x$QUERY_ENTITY_JOIN WHERE x.id = ",
    ).bind(id).rows { it.id("asset_id") to it.text("blueprint") }.singleOrNull() ?: throw NotFoundException(REFERENCE_NOT_FOUND)
    // An asset in a database that cannot be told (`DamagedRows`) is not found, so what is said on it is not.
    val asset = assetRefs(listOf(assetId))[assetId] ?: throw NotFoundException(REFERENCE_NOT_FOUND)
    reach.requireSeen(listOf(asset), missing = REFERENCE_NOT_FOUND)
    if (entry == ToadieReferenceEntry.AGENT && isTeamOrUserBlueprint(blueprint)) {
        throw HiddenTeamException(REFERENCE_NOT_FOUND, asset.databaseId)
    }
    reach.requireChange(listOf(asset))
    return asset
}

/** What the history of the asset says about a reference: which entity of Toadie, and how it relates. */
private fun referenceParams(kind: ToadieReferenceKind, blueprint: String, identifier: String) =
    mapOf("kind" to kind.name, "blueprint" to blueprint, "identifier" to identifier)
