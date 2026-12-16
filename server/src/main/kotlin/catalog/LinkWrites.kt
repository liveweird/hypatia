package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.text
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert

/*
 * Link writes that run in the transaction of their caller and never open one. The caller has taken the locks first: the rows of the
 * databases involved `FOR SHARE` (`shareDatabasesOf`), as `.claude/docs/persistence.md` "Locks and cooperating writers" says.
 */

private val LINKABLE = setOf(AssetKind.TABLE, AssetKind.COLUMN)

/** Why the link cannot join these [ends]; null when it can. */
internal fun linkProblem(link: LinkRequest, ends: Map<UInt, AssetRef>): String? {
    val source = ends[link.sourceId] ?: return "Unknown asset: ${link.sourceId}"
    val target = ends[link.targetId] ?: return "Unknown asset: ${link.targetId}"
    if (source.kind != target.kind || source.kind !in LINKABLE) return "A link joins two tables or two columns"
    return listOf(source, target).firstOrNull { it.state != AssetState.ACTIVE }?.let { "${it.path} is no longer in its database" }
}

/** Why the link cannot be created because it is already there; null when it is new. */
internal suspend fun existingLinkConflict(link: LinkRequest): String? {
    val provenance = SqlText("SELECT provenance FROM asset_links WHERE kind = ").bind(link.kind.name)
        .sql(" AND source_id = ").bind(link.sourceId).sql(" AND target_id = ").bind(link.targetId)
        .rows { LinkProvenance.valueOf(it.text("provenance")) }
    return when {
        LinkProvenance.DATABASE in provenance -> "The database already declares this link"
        provenance.isNotEmpty() -> DUPLICATE_LINK
        else -> null
    }
}

/** Stores the link and writes its history for both ends; [ends] holds both of its assets. Returns the id. */
internal suspend fun insertLink(
    events: EventLog,
    link: LinkRequest,
    ends: Map<UInt, AssetRef>,
    provenance: LinkProvenance,
    actingUserId: UInt,
): UInt {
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
    recordLink(events, AssetEventType.LINK_ADDED, link.kind, source, target, link.transformation, actingUserId)
    return id
}

/** Deletes a link people or agents entered and writes its history for both ends; `404` when there is none, `409` for a database's. */
internal suspend fun removeEditableLink(events: EventLog, id: UInt, actingUserId: UInt) {
    val (link, source, target) = editableLink(id)
    AssetLinks.deleteWhere { AssetLinks.id eq id }
    recordLink(events, AssetEventType.LINK_REMOVED, link.kind, source, target, link.transformation, actingUserId)
}

/** The link and its ends, locked; `404` when there is none, `409` when the database owns it. */
internal suspend fun editableLink(id: UInt): Triple<StoredLink, AssetRef, AssetRef> {
    val found = storedLink(id) ?: throw NotFoundException("Link not found")
    shareDatabasesOf(listOf(found.sourceId, found.targetId))
    val link = storedLink(id, lock = true) ?: throw NotFoundException("Link not found")
    if (link.provenance == LinkProvenance.DATABASE) {
        throw ConflictException("The link comes from the database: change it there and import the schema again")
    }
    val ends = assetRefs(listOf(link.sourceId, link.targetId))
    return Triple(link, ends.getValue(link.sourceId), ends.getValue(link.targetId))
}

/** A link is history for both of its ends. */
internal suspend fun recordLink(
    events: EventLog,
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
