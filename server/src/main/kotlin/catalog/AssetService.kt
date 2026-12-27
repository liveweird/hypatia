package ch.nokillswit.catalog

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.known
import ch.nokillswit.infra.db.noticeDamaged
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.toPage
import io.ktor.util.AttributeKey
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val AssetServiceKey = AttributeKey<AssetService>("AssetService")

/** One asset's metadata edit out of a batch, addressed by id; [change] turns the stored metadata into the wanted one. */
class MetadataEdit(val assetId: UInt, val change: (AssetMetadata) -> AssetMetadata)

class AssetService(private val database: R2dbcDatabase) {
    private val events = EventLog(database, AssetEvents)

    suspend fun list(filter: AssetFilter, paging: PageRequest, reach: Reach): AssetPage = suspendTransaction(database) {
        val (items, total) = assetPage(filter, paging, reach)
        paging.toPage(items, total)
    }

    /** The asset [id] with its keys and how many links it has; null when there is none that [reach] sees. */
    suspend fun read(id: UInt, reach: Reach): AssetDetailResponse? = suspendTransaction(database) {
        val asset = assets(listOf(id)).singleOrNull()?.takeIf { reach.sees(it.databaseId) } ?: return@suspendTransaction null
        val keys = if (asset.kind == AssetKind.TABLE) tableKeys(id) else emptyList()
        AssetDetailResponse(asset, keys, linkCounts(asset, reach))
    }

    /**
     * The ids of the active assets at [paths] (`AssetPath`), in order; `404` names the first that does not exist. One in a database
     * [reach] does not see does not exist: the same `404` with the same message, as an [OutOfSightException] for the audit trail. It
     * takes the same statements too, two lookups for a hidden path and for a missing one, so that the time tells no more than the text.
     */
    suspend fun resolve(paths: List<String>, reach: Reach): List<UInt> {
        val names = paths.map(AssetPath::parse)
        return suspendTransaction(database) {
            names.map { path ->
                val missing = "No asset at ${AssetPath.format(path)}"
                assetIdAt(path, reach) ?: run {
                    val hidden = if (reach.seesEverything) null else databaseIdAt(path)
                    throw if (hidden == null) NotFoundException(missing) else OutOfSightException(missing, hidden)
                }
            }
        }
    }

    /**
     * [Reach.requireChange] for the assets [ids], each named as [paths] spelled it to [resolve]. One that left the catalog since
     * is left to the write, which does not find it.
     */
    suspend fun requireChange(ids: List<UInt>, paths: List<String>, reach: Reach) {
        if (reach.changesEverything) return
        suspendTransaction(database) {
            val refs = assetRefs(ids)
            reach.requireChange(ids.zip(paths).mapNotNull { (id, path) -> refs[id]?.copy(path = AssetPath.format(AssetPath.parse(path))) })
        }
    }

    /** The kinds of the assets [ids] that exist and are not DELETED. */
    suspend fun kindsOf(ids: Collection<UInt>): Map<UInt, AssetKind> =
        suspendTransaction(database, readOnly = true) { assetRefs(ids).mapValues { it.value.kind } }

    /** Replaces the metadata of one asset; false when it already was as wanted. */
    suspend fun updateMetadata(id: UInt, wanted: AssetMetadata, revision: Long, actingUserId: UInt): Boolean =
        suspendTransaction(database) {
            changeMetadata(events, listOf(id), actingUserId, Reach.EVERYTHING, revision) { _, _ -> wanted }.isNotEmpty()
        }

    /**
     * Applies every edit or none; returns how many assets changed. Edits of one asset apply in order. None when [reach] may not
     * change one of the assets ([Reach.requireChange]).
     */
    suspend fun editMetadata(edits: List<MetadataEdit>, actingUserId: UInt, reach: Reach): Int {
        val byAsset = edits.groupBy { it.assetId }
        return suspendTransaction(database) {
            changeMetadata(events, byAsset.keys, actingUserId, reach) { id, metadata ->
                byAsset.getValue(id).fold(metadata) { current, edit -> edit.change(current) }
            }.size
        }
    }

    suspend fun bulkUpdate(request: AssetBulkMetadataRequest, actingUserId: UInt): AssetBulkMetadataResponse {
        validateBulkMetadata(request)
        val ids = request.assetIds.distinct()
        val removed = request.removeClassificationIds.toSet()
        val changed = editMetadata(
            ids.map { id ->
                MetadataEdit(id) { current ->
                    current.copy(
                        origin = request.origin ?: current.origin,
                        ownerId = if (request.clearOwner) null else request.ownerId ?: current.ownerId,
                        classificationIds = current.classificationIds + request.addClassificationIds - removed,
                    )
                }
            },
            actingUserId,
            Reach.EVERYTHING,
        )
        return AssetBulkMetadataResponse(changed, ids.size - changed)
    }

    /** The asset's history, or null when there is no such asset. */
    suspend fun events(id: UInt, paging: PageRequest): PageResponse<AssetEventResponse>? {
        suspendTransaction(database) { assetRefs(listOf(id)) }[id] ?: return null
        // An event of a type nobody knows (written past the application) is in neither the page nor the total; the log names it.
        val page = events.listFor(id, paging, AssetEventType.entries.map { it.name })
        suspendTransaction(database) {
            noticeDamaged(
                "events/$id", "Asset event", "asset_events", "event_type", "NOT ${known<AssetEventType>("t.event_type")}",
                scope = SqlText("t.asset_id = ").bind(id),
            )
        }
        return paging.toPage(
            page.items.map {
                AssetEventResponse(
                    id = it.id,
                    timestamp = it.timestamp,
                    userId = it.userId,
                    userName = it.userName,
                    userDeleted = it.userDeleted,
                    byAgent = it.userServiceAccount,
                    type = AssetEventType.valueOf(it.type),
                    params = it.params,
                )
            },
            page.total,
        )
    }
}
