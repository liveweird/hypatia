package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.encodeParams
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val LinkServiceKey = AttributeKey<LinkService>("LinkService")

const val MAX_LISTED_LINKS = 1_000

/** A link as stored; its ends are resolved to [AssetRef]s separately, once for a whole list. */
private class StoredLink(
    val id: UInt,
    val kind: LinkKind,
    val sourceId: UInt,
    val targetId: UInt,
    val provenance: LinkProvenance,
    val constraintName: String?,
    val transformation: LinkTransformation?,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
)

/** Links people and agents enter. Links read from a database belong to its import (`sync/`) and are read-only here. */
class LinkService(private val database: R2dbcDatabase) {
    private val events = EventLog(database, AssetEvents)

    /** Every link touching the asset, for a table also those of its columns; null when there is no such asset. */
    suspend fun listFor(assetId: UInt): LinkList? = suspendTransaction(database) {
        val asset = assetRefs(listOf(assetId))[assetId] ?: return@suspendTransaction null
        val end = if (asset.kind == AssetKind.TABLE) "_table_id" else "_id"
        val links = SqlText("$SELECT_LINK WHERE l.source$end = ").bind(assetId).sql(" OR l.target$end = ").bind(assetId)
            .sql(" ORDER BY l.kind, l.constraint_name, l.position, l.id LIMIT ${MAX_LISTED_LINKS + 1}").rows { it.toLink() }
        LinkList(links.take(MAX_LISTED_LINKS).toResponses(), truncated = links.size > MAX_LISTED_LINKS)
    }

    suspend fun read(id: UInt): LinkResponse? = suspendTransaction(database) {
        listOfNotNull(stored(id)).toResponses().singleOrNull()
    }

    /**
     * Creates every link or none and returns their ids, in order. A link that exists already is a `409`, or left as it is and out of
     * the result with [skipExisting].
     */
    suspend fun create(
        requests: List<LinkRequest>,
        provenance: LinkProvenance,
        actingUserId: UInt,
        skipExisting: Boolean = false,
    ): List<UInt> {
        val links = requests.map { it.normalized() }
        return suspendTransaction(database) {
            val ids = links.flatMapTo(LinkedHashSet()) { listOf(it.sourceId, it.targetId) }
            shareDatabasesOf(ids)
            val ends = assetRefs(ids)
            links.mapNotNull { link ->
                requireLinkable(link, ends)
                val conflict = conflictOf(link)
                if (conflict != null && !skipExisting) throw ConflictException(conflict)
                if (conflict == null) insert(link, ends, provenance, actingUserId) else null
            }
        }
    }

    private suspend fun insert(link: LinkRequest, ends: Map<UInt, AssetRef>, provenance: LinkProvenance, actingUserId: UInt): UInt {
        val source = ends.getValue(link.sourceId)
        val target = ends.getValue(link.targetId)
        val id = AssetLinks.insert {
            it[kind] = link.kind
            it[sourceId] = link.sourceId
            it[targetId] = link.targetId
            it[sourceTableId] = source.tableId ?: source.id
            it[targetTableId] = target.tableId ?: target.id
            it[AssetLinks.provenance] = provenance
            it[transformation] = link.transformation
            it[note] = link.note
            it[createdBy] = actingUserId
            it[createdAt] = System.currentTimeMillis()
        }[AssetLinks.id].value
        record(AssetEventType.LINK_ADDED, link.kind, source, target, link.transformation, actingUserId)
        return id
    }

    private fun requireLinkable(link: LinkRequest, ends: Map<UInt, AssetRef>) {
        val source = ends[link.sourceId] ?: throw BadRequestException("Unknown asset: ${link.sourceId}")
        val target = ends[link.targetId] ?: throw BadRequestException("Unknown asset: ${link.targetId}")
        if (source.kind != target.kind || source.kind !in LINKABLE) {
            throw BadRequestException("A link joins two tables or two columns")
        }
        listOf(source, target).firstOrNull { it.state != AssetState.ACTIVE }?.let {
            throw BadRequestException("${it.path} is no longer in its database")
        }
    }

    /** Why the link cannot be created because it is already there; null when it is new. */
    private suspend fun conflictOf(link: LinkRequest): String? {
        val provenance = SqlText("SELECT provenance FROM asset_links WHERE kind = ").bind(link.kind.name)
            .sql(" AND source_id = ").bind(link.sourceId).sql(" AND target_id = ").bind(link.targetId)
            .rows { LinkProvenance.valueOf(it.text("provenance")) }
        return when {
            LinkProvenance.DATABASE in provenance -> "The database already declares this link"
            provenance.isNotEmpty() -> DUPLICATE_LINK
            else -> null
        }
    }

    suspend fun update(id: UInt, request: LinkUpdateRequest, actingUserId: UInt): Boolean {
        val note = optionalText(request.note, "note", MAX_NOTE_LENGTH)
        return suspendTransaction(database) {
            val (link, source, target) = editable(id)
            requireTransformationFits(link.kind, request.transformation)
            if (link.note == note && link.transformation == request.transformation) return@suspendTransaction false
            AssetLinks.update({ AssetLinks.id eq id }) {
                it[AssetLinks.note] = note
                it[transformation] = request.transformation
            }
            record(AssetEventType.LINK_CHANGED, link.kind, source, target, request.transformation, actingUserId)
            true
        }
    }

    suspend fun delete(id: UInt, actingUserId: UInt) = suspendTransaction(database) {
        val (link, source, target) = editable(id)
        AssetLinks.deleteWhere { AssetLinks.id eq id }
        record(AssetEventType.LINK_REMOVED, link.kind, source, target, link.transformation, actingUserId)
    }

    /** The link and its ends, locked; `404` when there is none, `409` when the database owns it. */
    private suspend fun editable(id: UInt): Triple<StoredLink, AssetRef, AssetRef> {
        val found = stored(id) ?: throw NotFoundException("Link not found")
        shareDatabasesOf(listOf(found.sourceId, found.targetId))
        val link = stored(id, lock = true) ?: throw NotFoundException("Link not found")
        if (link.provenance == LinkProvenance.DATABASE) {
            throw ConflictException("The link comes from the database: change it there and import the schema again")
        }
        val ends = assetRefs(listOf(link.sourceId, link.targetId))
        return Triple(link, ends.getValue(link.sourceId), ends.getValue(link.targetId))
    }

    private suspend fun stored(id: UInt, lock: Boolean = false): StoredLink? =
        SqlText("$SELECT_LINK WHERE l.id = ").bind(id).sql(if (lock) " FOR UPDATE OF l" else "").rows { it.toLink() }.singleOrNull()

    /** A link is history for both of its ends. */
    private suspend fun record(
        type: AssetEventType,
        kind: LinkKind,
        source: AssetRef,
        target: AssetRef,
        transformation: LinkTransformation?,
        actingUserId: UInt,
    ) {
        for ((asset, other, direction) in listOf(Triple(source, target, "OUT"), Triple(target, source, "IN"))) {
            events.createInTransaction(asset.id, actingUserId, type.name, linkEventParams(kind, direction, other, transformation))
        }
    }

    private suspend fun List<StoredLink>.toResponses(): List<LinkResponse> {
        val ends = assetRefs(flatMapTo(HashSet()) { listOf(it.sourceId, it.targetId) })
        return map { link ->
            LinkResponse(
                id = link.id,
                kind = link.kind,
                source = ends.getValue(link.sourceId),
                target = ends.getValue(link.targetId),
                provenance = link.provenance,
                constraintName = link.constraintName,
                transformation = link.transformation,
                note = link.note,
                createdAt = link.createdAt,
                createdByName = link.createdByName,
            )
        }
    }

    private companion object {
        val LINKABLE = setOf(AssetKind.TABLE, AssetKind.COLUMN)
        const val SELECT_LINK = "SELECT l.*, u.name AS created_by_name FROM asset_links l LEFT JOIN users u ON u.id = l.created_by"
    }
}

/** What the history of one end of a link says; [direction] is `OUT` for the source and `IN` for the target. */
private fun linkEventParams(kind: LinkKind, direction: String, other: AssetRef, transformation: LinkTransformation?) = buildMap {
    put("kind", kind.name)
    put("direction", direction)
    put("other", other.path)
    put("otherId", other.id.toString())
    transformation?.let { put("transformation", it.name) }
}

private class LostLink(
    val kind: LinkKind,
    val keptId: UInt,
    val lostId: UInt,
    val keptIsSource: Boolean,
    val transformation: LinkTransformation?,
)

/**
 * Removes every link of a database that leaves the catalog, in the caller's transaction. Assets of other databases stay, so
 * what people and agents entered about them has to be seen to go: it gets a line in their history.
 */
internal suspend fun removeLinksOfDatabase(databaseId: UInt, actingUserId: UInt) {
    lockCrossDatabaseLinks()
    val lost = SqlText(
        """SELECT l.kind, l.transformation, t.database_id = """,
    ).bind(databaseId).sql(
        """ AS kept_is_source, l.source_id, l.target_id
             FROM asset_links l JOIN assets s ON s.id = l.source_id JOIN assets t ON t.id = l.target_id
            WHERE l.provenance <> 'DATABASE' AND s.database_id <> t.database_id AND (s.database_id = """,
    ).bind(databaseId).sql(" OR t.database_id = ").bind(databaseId).sql(")").rows { row ->
        val ends = listOf(row.id("source_id"), row.id("target_id"))
        val keptIsSource = row.bool("kept_is_source")
        LostLink(
            kind = LinkKind.valueOf(row.text("kind")),
            keptId = if (keptIsSource) ends.first() else ends.last(),
            lostId = if (keptIsSource) ends.last() else ends.first(),
            keptIsSource = keptIsSource,
            transformation = row.textOrNull("transformation")?.let(LinkTransformation::valueOf),
        )
    }
    val refs = assetRefs(lost.mapTo(HashSet()) { it.lostId })
    val now = System.currentTimeMillis()
    AssetEvents.insertRows(lost) {
        val direction = if (it.keptIsSource) "OUT" else "IN"
        this[AssetEvents.ownerId] = it.keptId
        this[AssetEvents.userId] = actingUserId
        this[AssetEvents.timestamp] = now
        this[AssetEvents.eventType] = AssetEventType.LINK_REMOVED.name
        this[AssetEvents.params] = encodeParams(linkEventParams(it.kind, direction, refs.getValue(it.lostId), it.transformation))
    }
    SqlText("DELETE FROM asset_links l USING assets a WHERE a.id IN (l.source_id, l.target_id) AND a.database_id = ").bind(databaseId)
        .execute()
}

internal const val DUPLICATE_LINK = "This link already exists"

private fun Row.toLink() = StoredLink(
    id = id("id"),
    kind = LinkKind.valueOf(text("kind")),
    sourceId = id("source_id"),
    targetId = id("target_id"),
    provenance = LinkProvenance.valueOf(text("provenance")),
    constraintName = text("constraint_name").takeIf { it.isNotEmpty() },
    transformation = textOrNull("transformation")?.let(LinkTransformation::valueOf),
    note = textOrNull("note"),
    createdAt = long("created_at"),
    createdByName = textOrNull("created_by_name"),
)
