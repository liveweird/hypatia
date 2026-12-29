package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.FieldChange
import ch.nokillswit.infra.db.Leaf
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.changeFor
import ch.nokillswit.infra.db.encodeChanges
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.quantizedForInList
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.ktor.server.plugins.BadRequestException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * Keeps an import and everybody else apart: a schema import and the removal of a database hold the database's row FOR UPDATE, and
 * every other write to its assets or their links holds it FOR SHARE, taken first and in id order. So an import never meets
 * a half-made edit, two writers never deadlock on asset rows, and people still edit side by side.
 *
 * A write does not wait long for a database that is held: after a few seconds it is refused and has changed nothing
 * ([lockNamedDatabases], a `409` that names the database). So whoever calls for an integration key has judged BEFORE this that
 * the key sees every one of [assetIds]: it must neither wait for a database it does not see nor be told its name.
 */
internal suspend fun shareDatabasesOf(assetIds: Collection<UInt>) {
    // Read without a lock: an asset never changes its database, and the row of a database is never deleted.
    val names = SqlText("SELECT d.id, d.name FROM databases d WHERE d.id IN (SELECT a.database_id FROM assets a WHERE a.id = ")
        .bindAnyId(assetIds).sql(")").rows { it.id("id") to it.text("name") }.toMap()
    lockNamedDatabases(names) { SqlText("SELECT id FROM databases WHERE id = ").bind(it).sql(" FOR SHARE") }
}

/**
 * Taken to the end of the transaction, after the database's own row, by whoever changes links between databases without holding
 * both of them: an import that settles which links are active, and the removal of a database.
 */
internal suspend fun lockCrossDatabaseLinks() {
    SqlText("SELECT 1 AS locked FROM pg_advisory_xact_lock(hashtext('hypatia.asset_links'))").rows { it.int("locked") }
}

private class StoredMetadata(val metadata: AssetMetadata, val revision: Long, val kind: AssetKind)

/**
 * Applies [next] to the metadata of every asset in [assetIds], in the caller's transaction, and records one history event per
 * asset that really changed. Returns the ids of those. `404` names an unknown asset, `400` an unknown classification or owner or an
 * owner on a column, `409` an asset whose revision is no longer [expectedRevision]. An asset that [reach] may not change is judged
 * after the unknown ones and before any value ([Reach.requireChange]). [eventParams] adds to the params of an asset's
 * event what the caller knows about it (the keys of the changes themselves are never overwritten); it runs after every [next] has,
 * once per asset that changed.
 */
internal suspend fun changeMetadata(
    events: EventLog,
    assetIds: Collection<UInt>,
    actingUserId: UInt,
    reach: Reach,
    expectedRevision: Long? = null,
    eventParams: (UInt) -> Map<String, String> = { emptyMap() },
    next: (UInt, AssetMetadata) -> AssetMetadata,
): Set<UInt> {
    shareDatabasesOf(assetIds)
    val stored = lockMetadata(assetIds)
    assetIds.firstOrNull { it !in stored }?.let { throw NotFoundException("Asset $it not found") }
    if (!reach.changesEverything) {
        val refs = assetRefs(assetIds)
        reach.requireChange(assetIds.map(refs::getValue))
    }
    if (expectedRevision != null && stored.values.any { it.revision != expectedRevision }) {
        throw ConflictException("Somebody changed this asset in the meantime")
    }
    val wanted = stored.mapValues { (id, before) -> next(id, before.metadata) }
        .filter { (id, after) -> after != stored.getValue(id).metadata }
    if (wanted.isEmpty()) return emptySet()
    wanted.values.forEach { requireClassificationCount(it.classificationIds.size) }
    if (wanted.any { (id, after) -> after.ownerId != null && stored.getValue(id).kind == AssetKind.COLUMN }) {
        throw BadRequestException("A column has no owner of its own")
    }
    val keys = classificationKeys(
        wanted.flatMapTo(HashSet()) { (id, after) -> after.classificationIds + stored.getValue(id).metadata.classificationIds },
    )
    val ownerKeys = ownerKeys(wanted.filter { (id, after) -> after.ownerId != stored.getValue(id).metadata.ownerId }, stored)
    val now = System.currentTimeMillis()
    for ((id, after) in wanted) {
        val before = stored.getValue(id)
        writeMetadata(id, before, after, actingUserId, now)
        val params = eventParams(id) + encodeChanges(changes(before.metadata, after, keys, ownerKeys))
        events.createInTransaction(id, actingUserId, AssetEventType.METADATA_CHANGED.name, params)
    }
    // A Keep was the answer for the owner an asset had: changed and changed back, the question is asked again.
    removeOwnerKeepsOfAssets(wanted.filter { (id, after) -> after.ownerId != stored.getValue(id).metadata.ownerId }.keys)
    return wanted.keys
}

/**
 * What [changeMetadata] locks after the databases, taken ahead of it by a caller that must judge the metadata under the locks before
 * it changes any: the asset rows `FOR NO KEY UPDATE` in id order, then the classifications `FOR SHARE` in id order, then the owners
 * `FOR SHARE` in id order, last as in [changeMetadata] (those classifications and owners too that were deleted, so that the caller can
 * see that they were). A deletion of an owner that comes first is judged `OWNER_GONE`, and one that comes later waits for the caller
 * and finds the owner in use. The caller shares the databases of [assetIds] first.
 *
 * The owners are [ownerIds], which the caller may give out, and those that the [reowned] assets have now, which it may take away:
 * EVERY owner that its write will share, in ONE statement. A publish of Toadie locks several owners in id order
 * (`toadie/ToadieOwnerTies.kt`), so whoever shares them in two steps can deadlock with it.
 */
internal suspend fun lockAssetsAndClassifications(
    assetIds: Collection<UInt>,
    classificationIds: Collection<UInt>,
    ownerIds: Collection<UInt> = emptyList(),
    reowned: Collection<UInt> = emptyList(),
) {
    if (assetIds.isNotEmpty()) {
        SqlText("SELECT id FROM assets WHERE state <> 'DELETED' AND ${inSoundDatabase("assets")} AND id = ").bindAnyId(assetIds)
            .sql(" ORDER BY id FOR NO KEY UPDATE").rows { it.id("id") }
    }
    if (classificationIds.isNotEmpty()) {
        SqlText("SELECT id FROM classifications WHERE id = ").bindAnyId(classificationIds).sql(" ORDER BY id FOR SHARE")
            .rows { it.id("id") }
    }
    shareOwners(ownerIds, reowned)
}

/**
 * The owners that [lockAssetsAndClassifications] shares, for a caller that has something to lock between the assets and them: it
 * holds the rows of the [reowned] assets, so their owners are the ones they keep until its transaction ends.
 */
internal suspend fun shareOwners(ownerIds: Collection<UInt>, reowned: Collection<UInt>) {
    if (ownerIds.isEmpty() && reowned.isEmpty()) return
    SqlText("SELECT id FROM owners WHERE id = ").bindAnyId(ownerIds)
        .sql(" OR id IN (SELECT owner_id FROM assets WHERE id = ").bindAnyId(reowned)
        .sql(") ORDER BY id FOR SHARE").rows { it.id("id") }
}

private suspend fun lockMetadata(assetIds: Collection<UInt>): Map<UInt, StoredMetadata> {
    val own = SqlText("SELECT asset_id, classification_id FROM asset_classifications WHERE asset_id = ").bindAnyId(assetIds)
    // NO KEY, so that a link being added to one of them, which shares their keys in an order of its own, never waits for this.
    val rows = SqlText(
        "SELECT id, kind, description, origin, origin_note, owner_id, revision FROM assets " +
            "WHERE state <> 'DELETED' AND ${inSoundDatabase("assets")} AND id = ",
    ).bindAnyId(assetIds).sql(" ORDER BY id FOR NO KEY UPDATE").rows { row ->
            row.id("id") to StoredMetadata(
                AssetMetadata(
                    description = row.textOrNull("description"),
                    // Damaged outside the app, an origin reads as not set (`DamagedRows`) and is written only where it is changed.
                    origin = row.optionalEnum<DataOrigin>("origin", StoredRow("Asset", row.id("id"))),
                    originNote = row.textOrNull("origin_note"),
                    classificationIds = emptySet(),
                    ownerId = row.idOrNull("owner_id"),
                ),
                row.long("revision"),
                AssetKind.valueOf(row.text("kind")),
            )
        }
    // Read after the rows are locked: an edit that was ahead of this one has committed its classifications by now.
    val classificationIds = own.rows { it.id("asset_id") to it.id("classification_id") }.groupBy({ it.first }, { it.second })
    return rows.associate { (id, row) ->
        id to StoredMetadata(row.metadata.copy(classificationIds = classificationIds[id].orEmpty().toSet()), row.revision, row.kind)
    }
}

/** The keys of [ids], which are held until commit so that no classification is deleted while it is being given out. */
private suspend fun classificationKeys(ids: Set<UInt>): Map<UInt, String> {
    if (ids.isEmpty()) return emptyMap()
    val keys = SqlText("SELECT id, key FROM classifications WHERE NOT marked_as_deleted AND id = ").bindAnyId(ids)
        .sql(" ORDER BY id FOR SHARE").rows { it.id("id") to it.text("key") }.toMap()
    ids.firstOrNull { it !in keys }?.let { throw BadRequestException("Unknown classification: $it") }
    return keys
}

/**
 * The keys of the owners [changing] gives up or takes, held until commit: the new ones must be there and not deleted (deletion is
 * soft, so the foreign key does not say), and deleting one waits for this transaction and then finds it in use.
 */
private suspend fun ownerKeys(changing: Map<UInt, AssetMetadata>, stored: Map<UInt, StoredMetadata>): Map<UInt, String> {
    val ids = changing.flatMapTo(HashSet()) { (id, after) -> listOfNotNull(after.ownerId, stored.getValue(id).metadata.ownerId) }
    if (ids.isEmpty()) return emptyMap()
    val keys = SqlText("SELECT id, key FROM owners WHERE NOT marked_as_deleted AND id = ").bindAnyId(ids)
        .sql(" ORDER BY id FOR SHARE").rows { it.id("id") to it.text("key") }.toMap()
    val unknown = changing.values.firstNotNullOfOrNull { it.ownerId?.takeIf { id -> id !in keys } }
    if (unknown != null) throw BadRequestException("Unknown owner: $unknown")
    return keys
}

private suspend fun writeMetadata(id: UInt, before: StoredMetadata, after: AssetMetadata, actingUserId: UInt, now: Long) {
    Assets.update({ Assets.id eq id }) {
        it[description] = after.description
        if (before.metadata.origin != after.origin) it[origin] = after.origin
        it[originNote] = after.originNote
        it[ownerId] = after.ownerId
        it[annotatedBy] = actingUserId
        it[annotatedAt] = now
        it[Assets.revision] = before.revision + 1
    }
    val removed = before.metadata.classificationIds - after.classificationIds
    if (removed.isNotEmpty()) {
        AssetClassifications.deleteWhere { (assetId eq id) and (classificationId inList removed.quantizedForInList()) }
    }
    AssetClassifications.insertRows(after.classificationIds - before.metadata.classificationIds) {
        this[AssetClassifications.assetId] = id
        this[AssetClassifications.classificationId] = it
        this[AssetClassifications.addedBy] = actingUserId
        this[AssetClassifications.addedAt] = now
    }
}

private fun changes(
    before: AssetMetadata,
    after: AssetMetadata,
    keys: Map<UInt, String>,
    ownerKeys: Map<UInt, String>,
): List<FieldChange> {
    fun classifications(metadata: AssetMetadata) = Leaf.Items(metadata.classificationIds.map(keys::getValue).sorted())
    fun owner(metadata: AssetMetadata) = metadata.ownerId?.let { Leaf.Scalar(ownerKeys.getValue(it)) }
    return listOfNotNull(
        changeFor("description", before.description?.let(Leaf::Opaque), after.description?.let(Leaf::Opaque)),
        changeFor("origin", before.origin?.let { Leaf.Scalar(it.name) }, after.origin?.let { Leaf.Scalar(it.name) }),
        changeFor("originNote", before.originNote?.let(Leaf::Opaque), after.originNote?.let(Leaf::Opaque)),
        changeFor("classifications", classifications(before), classifications(after)),
        // The keys are read only of owners that change hands.
        if (before.ownerId == after.ownerId) null else changeFor("owner", owner(before), owner(after)),
    )
}
