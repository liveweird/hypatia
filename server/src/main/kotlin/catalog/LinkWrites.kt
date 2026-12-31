package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.FieldChange
import ch.nokillswit.infra.db.Leaf
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.changeFor
import ch.nokillswit.infra.db.encodeChanges
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.text
import io.ktor.server.plugins.BadRequestException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.update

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

/** Who says this edge already: the provenance of every stored link with the link's kind, source and target (none when it is new). */
internal suspend fun existingLinkProvenance(link: LinkRequest): Set<LinkProvenance> =
    SqlText("SELECT provenance FROM asset_links WHERE kind = ").bind(link.kind.name)
        .sql(" AND source_id = ").bind(link.sourceId).sql(" AND target_id = ").bind(link.targetId)
        .rows { LinkProvenance.valueOf(it.text("provenance")) }.toSet()

internal const val DATABASE_DECLARES_LINK = "The database already declares this link"

/** Why a link a database declared cannot be removed here. */
internal const val LINK_FROM_DATABASE = "The link comes from the database: change it there and import the schema again"

/** Why the link cannot be created because it is already there; null when it is new. */
internal suspend fun existingLinkConflict(link: LinkRequest): String? {
    val provenance = existingLinkProvenance(link)
    return when {
        LinkProvenance.DATABASE in provenance -> DATABASE_DECLARES_LINK
        provenance.isNotEmpty() -> DUPLICATE_LINK
        else -> null
    }
}

/**
 * Stores the link and writes its history for both ends; [ends] holds both of its assets. Returns the id. [eventParams] are added to
 * the params of both history lines (the keys of the link itself are never overwritten). An edge that exists already (somebody's
 * entered link, as the unique index `uq_asset_links_edge` sees it) fails with the duplicate `409`: a direct write says so.
 */
internal suspend fun insertLink(
    events: EventLog,
    link: LinkRequest,
    ends: Map<UInt, AssetRef>,
    provenance: LinkProvenance,
    actingUserId: UInt,
    eventParams: Map<String, String> = emptyMap(),
): UInt {
    val id = AssetLinks.insert { it.fillLink(link, ends, provenance, actingUserId) }[AssetLinks.id].value
    recordLink(events, link, ends, actingUserId, eventParams)
    return id
}

/**
 * [insertLink] for a writer that has no business with a duplicate: an edge somebody entered meanwhile (the unique index, which makes
 * this insert wait for another transaction's uncommitted one and then see it) stores nothing and writes no history, and the result
 * is null: the catalog says it already. A caller that judged the edge new under its locks meets this only when a direct write or
 * another approval of the same edge went first.
 */
internal suspend fun insertLinkIfNew(
    events: EventLog,
    link: LinkRequest,
    ends: Map<UInt, AssetRef>,
    provenance: LinkProvenance,
    actingUserId: UInt,
    eventParams: Map<String, String> = emptyMap(),
): UInt? {
    val source = ends.getValue(link.sourceId)
    val target = ends.getValue(link.targetId)
    // Plain SQL: Exposed's `insertIgnore` does not read the id back, and an insert that did nothing must be told from one that did.
    val insert = SqlText(
        "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, transformation, note, " +
            "created_by, created_at) VALUES (",
    ).bind(link.kind.name).sql(", ").bind(link.sourceId).sql(", ").bind(link.targetId)
        .sql(", ").bind(source.tableId ?: source.id).sql(", ").bind(target.tableId ?: target.id)
        .sql(", ").bind(provenance.name).sql(", ")
    link.transformation?.let { insert.bind(it.name) } ?: insert.sql("NULL")
    insert.sql(", ")
    link.note?.let { insert.bind(it) } ?: insert.sql("NULL")
    insert.sql(", ").bind(actingUserId).sql(", ").bind(System.currentTimeMillis()).sql(") ON CONFLICT DO NOTHING RETURNING id")
    val id = insert.rows { it.id("id") }.singleOrNull() ?: return null
    recordLink(events, link, ends, actingUserId, eventParams)
    return id
}

private fun UpdateBuilder<*>.fillLink(link: LinkRequest, ends: Map<UInt, AssetRef>, provenance: LinkProvenance, actingUserId: UInt) {
    val source = ends.getValue(link.sourceId)
    val target = ends.getValue(link.targetId)
    this[AssetLinks.kind] = link.kind
    this[AssetLinks.sourceId] = link.sourceId
    this[AssetLinks.targetId] = link.targetId
    this[AssetLinks.sourceTableId] = source.tableId ?: source.id
    this[AssetLinks.targetTableId] = target.tableId ?: target.id
    this[AssetLinks.provenance] = provenance
    this[AssetLinks.transformation] = link.transformation
    this[AssetLinks.note] = link.note
    this[AssetLinks.createdBy] = actingUserId
    this[AssetLinks.createdAt] = System.currentTimeMillis()
}

private suspend fun recordLink(
    events: EventLog,
    link: LinkRequest,
    ends: Map<UInt, AssetRef>,
    actingUserId: UInt,
    eventParams: Map<String, String>,
) = recordLink(
    events, AssetEventType.LINK_ADDED, link.kind, ends.getValue(link.sourceId), ends.getValue(link.targetId), link.transformation,
    actingUserId, eventParams,
)

/**
 * Deletes a link people or agents entered and writes its history for both ends (with [eventParams] added, as [insertLink], and the note
 * that goes with the link, [removedNoteParams]); `404` when there is none, `409` for a database's, and what [reach] does not allow as
 * [editableLink] says.
 */
internal suspend fun removeEditableLink(
    events: EventLog,
    id: UInt,
    actingUserId: UInt,
    reach: Reach,
    eventParams: Map<String, String> = emptyMap(),
) {
    val (link, source, target) = editableLink(id, reach)
    AssetLinks.deleteWhere { AssetLinks.id eq id }
    val params = eventParams + removedNoteParams(link.note)
    recordLink(events, AssetEventType.LINK_REMOVED, link.kind, source, target, link.transformation, actingUserId, params)
}

/**
 * What the history of a removed link, or of a removed reference to Toadie, keeps of its note: the whole of it, as [linkChanges] does
 * of a replaced one and for the same reason; nothing where there was none.
 */
internal fun removedNoteParams(note: String?): Map<String, String> = if (note == null) emptyMap() else mapOf("note" to note)

/**
 * Changes the note and the transformation of a link people or agents entered to what [change] says of the link as read under its
 * lock (a field kept is the one it has), and writes the history of both ends (what changed, [linkChanges], and [eventParams] added,
 * as [insertLink]). False, with nothing written, when the link says that already. The note is taken as given: the caller has
 * validated it. `404` when there is none, `409` for a database's, what [reach] does not allow as [editableLink] says, and `400` for
 * a transformation that does not fit the link's kind.
 */
internal suspend fun changeEditableLink(
    events: EventLog,
    id: UInt,
    actingUserId: UInt,
    reach: Reach,
    eventParams: Map<String, String> = emptyMap(),
    change: (StoredLink) -> LinkUpdateRequest,
): Boolean {
    val (link, source, target) = editableLink(id, reach)
    val after = change(link)
    requireTransformationFits(link.kind, after.transformation)
    if (link.note == after.note && link.transformation == after.transformation) return false
    AssetLinks.update({ AssetLinks.id eq id }) {
        it[note] = after.note
        it[transformation] = after.transformation
    }
    val params = eventParams + encodeChanges(linkChanges(link, after))
    recordLink(events, AssetEventType.LINK_CHANGED, link.kind, source, target, after.transformation, actingUserId, params)
    return true
}

/**
 * What the history says a link said before and says now, of the fields that changed: `from` is absent where there was none, `to`
 * where it was cleared. The note is stored in FULL on both sides, not named only beyond [MAX_CHANGE_VALUE_LENGTH] as `changeFor`
 * would: a named exception to "free text is recorded as the fact that it changed" (`.claude/docs/persistence.md` "Event tables"),
 * because a replaced note could be read nowhere else.
 */
private fun linkChanges(before: StoredLink, after: LinkUpdateRequest): List<FieldChange> = listOfNotNull(
    changeFor(
        "transformation",
        before.transformation?.let { Leaf.Scalar(it.name) },
        after.transformation?.let { Leaf.Scalar(it.name) },
    ),
    FieldChange("note", from = before.note, to = after.note).takeIf { before.note != after.note },
)

/**
 * The link rows [ids], `FOR UPDATE OF l` in id order, those that are there; for a caller that must judge them under the lock before it
 * changes any of them, and takes more than one (two callers that took the same rows in another order would wait for each other). The
 * caller shares the databases of their ends first, as [editableLink] does.
 */
internal suspend fun lockLinkRows(ids: Collection<UInt>): Set<UInt> {
    if (ids.isEmpty()) return emptySet()
    return SqlText("SELECT id FROM asset_links WHERE id = ").bindAnyId(ids).sql(" ORDER BY id FOR UPDATE").rows { it.id("id") }.toSet()
}

/** A link somebody asks to change, with the two assets it joins. */
internal class AskedLink(val link: StoredLink, val source: AssetRef, val target: AssetRef)

/**
 * The links [ids], in that order, judged for a key that wants them removed or corrected, all of them by each rule before the next:
 * `404`, as for no such link, for the first that is not there or has an end [reach] does not see, then `403` for the first it may not
 * change ([Reach.requireLinkChange]), then `409` for one a database declares. Nothing is locked: before a caller's locks, so that a
 * key never waits for a database it does not see, and again under them.
 */
internal suspend fun askedLinks(ids: List<UInt>, reach: Reach): List<AskedLink> {
    if (ids.isEmpty()) return emptyList()
    val links = SqlText("$SELECT_LINK WHERE l.id = ").bindAnyId(ids).rows { it.toLink() }.associateBy { it.id }
    val ends = assetRefs(links.values.flatMapTo(HashSet()) { listOf(it.sourceId, it.targetId) })
    val asked = ids.map { id ->
        val link = links[id] ?: throw NotFoundException("Link not found")
        reach.requireSeen(listOfNotNull(ends[link.sourceId], ends[link.targetId]), missing = "Link not found")
        // An end in a database that cannot be told (`DamagedRows`) is not found, so the link is not: as by its asset.
        val source = ends[link.sourceId] ?: throw NotFoundException("Link not found")
        val target = ends[link.targetId] ?: throw NotFoundException("Link not found")
        AskedLink(link, source, target)
    }
    asked.forEach { reach.requireLinkChange(it.link.kind, it.source, it.target) }
    if (asked.any { it.link.provenance == LinkProvenance.DATABASE }) throw ConflictException(LINK_FROM_DATABASE)
    return asked
}

/**
 * What [asked] would say once [change] is made to it: a field the change does not say is the link's own. `400` for what depends on
 * the link, in this order: a transformation on anything but DERIVED_FROM, an end that is no longer in its database (named by its
 * path), and a note that hides characters or is too long. Only what the change says is judged: a kept note is the link's already.
 */
internal fun correctedLink(change: LinkChange, asked: AskedLink): LinkUpdateRequest {
    val transformation = change.transformation.let { if (it == null) asked.link.transformation else it.value }
    requireTransformationFits(asked.link.kind, transformation)
    listOf(asked.source, asked.target).firstOrNull { it.state != AssetState.ACTIVE }
        ?.let { throw BadRequestException("${it.path} is no longer in its database") }
    val note = if (change.note == null) asked.link.note else optionalAgentText(change.note, "note", MAX_NOTE_LENGTH)
    return LinkUpdateRequest(transformation, note)
}

/**
 * The stored [link] judged for a key that wants it gone: `404`, as for no such link, when [reach] does not see an end of it (or an
 * end cannot be told), then `403` when [reach] may not change it ([Reach.requireLinkChange]).
 */
internal suspend fun requireLinkInReach(link: StoredLink, reach: Reach) {
    val ends = assetRefs(listOf(link.sourceId, link.targetId))
    reach.requireSeen(ends.values, missing = "Link not found")
    val source = ends[link.sourceId] ?: throw NotFoundException("Link not found")
    val target = ends[link.targetId] ?: throw NotFoundException("Link not found")
    reach.requireLinkChange(link.kind, source, target)
}

/**
 * The link and its ends, locked; `404` when there is none, then what [reach] does not allow ([requireLinkInReach]), then `409`
 * when the database owns it.
 */
internal suspend fun editableLink(id: UInt, reach: Reach): Triple<StoredLink, AssetRef, AssetRef> {
    val found = storedLink(id) ?: throw NotFoundException("Link not found")
    // Before any lock too: a key must not wait for a database it does not see, which would tell it that something happens there.
    if (!reach.changesEverything) requireLinkInReach(found, reach)
    shareDatabasesOf(listOf(found.sourceId, found.targetId))
    val link = storedLink(id, lock = true) ?: throw NotFoundException("Link not found")
    if (!reach.changesEverything) requireLinkInReach(link, reach)
    if (link.provenance == LinkProvenance.DATABASE) {
        throw ConflictException(LINK_FROM_DATABASE)
    }
    val ends = assetRefs(listOf(link.sourceId, link.targetId))
    // An end in a database that cannot be told (`DamagedRows`) is not found, so the link is not: as by its asset.
    val source = ends[link.sourceId] ?: throw NotFoundException("Link not found")
    val target = ends[link.targetId] ?: throw NotFoundException("Link not found")
    return Triple(link, source, target)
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
    eventParams: Map<String, String> = emptyMap(),
) {
    for ((asset, other, direction) in listOf(Triple(source, target, "OUT"), Triple(target, source, "IN"))) {
        events.createInTransaction(asset.id, actingUserId, type.name, eventParams + linkEventParams(kind, direction, other, transformation))
    }
}
