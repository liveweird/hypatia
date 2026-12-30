package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.encodeParams
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.translatingFailures
import ch.nokillswit.integration.EXECUTION_TIMEOUT_MILLIS
import ch.nokillswit.plugins.isQueryCanceled
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import kotlin.time.Duration.Companion.milliseconds
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val LinkServiceKey = AttributeKey<LinkService>("LinkService")

const val MAX_LISTED_LINKS = 1_000

/**
 * The most a statement of the list of links may run: what the tool that asks for it waits. The tool's deadline alone does not stop a
 * statement the database is working on, which keeps its connection of the pool, and the answer waits for it.
 */
private val LIST_STATEMENT_SECONDS = EXECUTION_TIMEOUT_MILLIS.milliseconds.inWholeSeconds.toInt()

/** The database stopped a statement of [LinkService.list] that ran longer than [LIST_STATEMENT_SECONDS]. */
class LinkListTooSlowException :
    RuntimeException("The list took longer than $LIST_STATEMENT_SECONDS seconds: narrow it by within (a schema, a table or a column)")

/** A link as stored; its ends are resolved to [AssetRef]s separately, once for a whole list. */
internal class StoredLink(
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

    /**
     * Every link touching the asset, for a table also those of its columns; null when there is no such asset that [reach] sees. Only
     * links with both ends seen are listed and count towards [MAX_LISTED_LINKS]; the others are only counted ([LinkList.outside]).
     */
    suspend fun listFor(assetId: UInt, reach: Reach): LinkList? = suspendTransaction(database) {
        val asset = assetRefs(listOf(assetId))[assetId]?.takeIf { reach.sees(it.databaseId) } ?: return@suspendTransaction null
        val links = listedLinks(assetId, asset.kind, reach).rows { it.toLink() }
        val outside = linksOutside(assetId, asset.kind, reach)?.long()?.toInt() ?: 0
        LinkList(links.take(MAX_LISTED_LINKS).toResponses(), truncated = links.size > MAX_LISTED_LINKS, outside = outside)
    }

    /**
     * The links of [filter] that have both ends seen by [reach], the page [paging] asks for and how many there are, in id order; and
     * how many more links of the place lead to a database it does not see ([LinkListPage.outside]).
     */
    suspend fun list(filter: LinkFilter, paging: PageRequest, reach: Reach): LinkListPage =
        translatingFailures({ if (it.isQueryCanceled()) LinkListTooSlowException() else null }) {
            suspendTransaction(database) {
                queryTimeout = LIST_STATEMENT_SECONDS
                val total = countedLinks(filter, reach).long()
                val links = pagedLinks(filter, paging, reach).rows { it.toLink() }
                val outside = countedOutside(filter, reach)?.long() ?: 0
                LinkListPage(paging.toPage(links.toResponses(), total), outside)
            }
        }

    /**
     * The link [id]; null when there is none. One with an end [reach] does not see is none for who asks either: the same `404`,
     * thrown here as an [OutOfSightException] for the audit trail.
     */
    suspend fun read(id: UInt, reach: Reach): LinkResponse? = suspendTransaction(database) {
        val link = storedLink(id)
        if (link != null && !reach.seesEverything) {
            reach.requireSeen(assetRefs(listOf(link.sourceId, link.targetId)).values, missing = "Link not found")
        }
        listOfNotNull(link).toResponses().singleOrNull()
    }

    /**
     * [Reach.requireLinkChange] for each of [links], whose ends [paths] spelled to `AssetService.resolve`, source then target of
     * each: a `403` names the end as it was spelled. An end that left the catalog since is left to the write, which does not find it.
     */
    suspend fun requireChange(links: List<LinkRequest>, paths: List<String>, reach: Reach) {
        if (reach.changesEverything) return
        suspendTransaction(database) {
            val ids = links.flatMap { listOf(it.sourceId, it.targetId) }
            val refs = assetRefs(ids)
            reach.requireSeen(ids.mapNotNull(refs::get))
            links.zip(paths.chunked(2)).forEach { (link, spelled) ->
                val (source, target) = listOf(link.sourceId, link.targetId).zip(spelled) { id, path ->
                    refs[id]?.copy(path = AssetPath.format(AssetPath.parse(path)))
                }
                if (source != null && target != null) reach.requireLinkChange(link.kind, source, target)
            }
        }
    }

    /**
     * Creates every link or none and returns their ids, in the order of the requests. A link that exists already (in the database
     * or earlier in the same call) is a `409`, or left as it is and out of the result with [skipExisting]. Every link is judged
     * in the order of the requests, so the first that cannot be made is the one that is named; they are then inserted in the order
     * of their edges (kind, source, target), as an approval of suggested links does (`applyLinks`), so that two writers of
     * overlapping edges meet in one order and never wait for each other in a circle (`.claude/docs/persistence.md`). None when
     * [reach] may not add one of them ([Reach.requireLinkChange]), judged before any of them is looked for in the catalog.
     */
    suspend fun create(
        requests: List<LinkRequest>,
        provenance: LinkProvenance,
        actingUserId: UInt,
        reach: Reach,
        skipExisting: Boolean = false,
    ): List<UInt> {
        val links = requests.map { it.normalized() }
        return suspendTransaction(database) {
            val ids = links.flatMapTo(LinkedHashSet()) { listOf(it.sourceId, it.targetId) }
            shareDatabasesOf(ids)
            val ends = assetRefs(ids)
            reach.requireLinkChanges(links, ends)
            val seen = HashSet<Triple<LinkKind, UInt, UInt>>()
            val wanted = links.withIndex().filter { (_, link) ->
                linkProblem(link, ends)?.let { throw BadRequestException(it) }
                val repeated = !seen.add(Triple(link.kind, link.sourceId, link.targetId))
                val conflict = existingLinkConflict(link) ?: DUPLICATE_LINK.takeIf { repeated }
                if (conflict != null && !skipExisting) throw ConflictException(conflict)
                conflict == null
            }
            wanted.sortedWith(compareBy({ it.value.kind }, { it.value.sourceId }, { it.value.targetId }))
                .map { (index, link) -> index to insertLink(events, link, ends, provenance, actingUserId) }
                .sortedBy { it.first }
                .map { it.second }
        }
    }

    suspend fun update(id: UInt, request: LinkUpdateRequest, actingUserId: UInt): Boolean {
        val note = optionalText(request.note, "note", MAX_NOTE_LENGTH)
        return suspendTransaction(database) {
            changeEditableLink(events, id, actingUserId, Reach.EVERYTHING) { LinkUpdateRequest(request.transformation, note) }
        }
    }

    /**
     * The links [ids], in that order, for a key about to suggest corrections of them: `404`, `403` and `409` as [askedLinks] says.
     * Read without a lock; what is stored is judged again by the write.
     */
    suspend fun linksToChange(ids: List<UInt>, reach: Reach): List<LinkResponse> = suspendTransaction(database) {
        askedLinks(ids, reach).map { it.link }.toResponses()
    }

    /**
     * Makes every correction of [changes] or none, as [actingUserId], and returns the ids of the links that really changed, in the
     * order of the changes; a link changed twice takes the first. Each keeps its id, provenance, author and creation time, as under
     * a person's edit ([changeEditableLink]). `404`, `403` and `409` as [askedLinks] says, judged before any lock is taken and again
     * under them, then `400` for what a correction may not say of its link ([correctedLink]). Locks: the databases of every end
     * `FOR SHARE`, then the link rows `FOR UPDATE` in id order (`.claude/docs/persistence.md`).
     */
    suspend fun updateMany(changes: List<LinkChange>, actingUserId: UInt, reach: Reach): List<UInt> = suspendTransaction(database) {
        val wanted = changes.distinctBy { it.linkId }
        val ids = wanted.map { it.linkId }
        shareDatabasesOf(askedLinks(ids, reach).flatMap { listOf(it.link.sourceId, it.link.targetId) })
        lockLinkRows(ids)
        // Under the locks: what a field keeps is what the link says now.
        val after = wanted.zip(askedLinks(ids, reach), ::correctedLink)
        wanted.zip(after)
            .filter { (change, next) -> changeEditableLink(events, change.linkId, actingUserId, reach) { next } }
            .map { it.first.linkId }
    }

    suspend fun delete(id: UInt, actingUserId: UInt, reach: Reach) = suspendTransaction(database) {
        removeEditableLink(events, id, actingUserId, reach)
    }

    private suspend fun List<StoredLink>.toResponses(): List<LinkResponse> {
        val ends = assetRefs(flatMapTo(HashSet()) { listOf(it.sourceId, it.targetId) })
        // An end that cannot be read (its database is damaged, `DamagedDatabases.kt`) leaves the link out; the list asks for the same
        // links, so none is missing from it but a link that was made since.
        return mapNotNull { link ->
            LinkResponse(
                id = link.id,
                kind = link.kind,
                source = ends[link.sourceId] ?: return@mapNotNull null,
                target = ends[link.targetId] ?: return@mapNotNull null,
                provenance = link.provenance,
                constraintName = link.constraintName,
                transformation = link.transformation,
                note = link.note,
                createdAt = link.createdAt,
                createdByName = link.createdByName,
            )
        }
    }
}

internal const val SELECT_LINK = "SELECT l.*, u.name AS created_by_name FROM asset_links l LEFT JOIN users u ON u.id = l.created_by"

/** The condition on `asset_links l` for the links that touch the asset [assetId], or for a table also one of its columns. */
private fun linksTouching(assetId: UInt, kind: AssetKind): SqlText {
    val end = if (kind == AssetKind.TABLE) "_table_id" else "_id"
    return SqlText("(l.source$end = ").bind(assetId).sql(" OR l.target$end = ").bind(assetId).sql(") AND ${linkEndsSound("l")}")
}

/** The statement of [LinkService.listFor]: one more than is listed, to tell whether there are more. */
internal fun listedLinks(assetId: UInt, kind: AssetKind, reach: Reach): SqlText {
    val statement = SqlText("$SELECT_LINK WHERE ").add(linksTouching(assetId, kind))
    reach.seenLink("l")?.let { statement.sql(" AND ").add(it) }
    return statement.sql(" ORDER BY l.kind, l.constraint_name, l.position, l.id LIMIT ${MAX_LISTED_LINKS + 1}")
}

/** How many links of the asset lead to a database [reach] does not see; null when it sees them all and there is nothing to ask. */
internal fun linksOutside(assetId: UInt, kind: AssetKind, reach: Reach): SqlText? = reach.seenLink("l")?.let { seen ->
    SqlText("SELECT count(*) FROM asset_links l WHERE ").add(linksTouching(assetId, kind)).sql(" AND NOT (").add(seen).sql(")")
}

internal suspend fun storedLink(id: UInt, lock: Boolean = false): StoredLink? =
    SqlText("$SELECT_LINK WHERE l.id = ").bind(id).sql(if (lock) " FOR UPDATE OF l" else "").rows { it.toLink() }.singleOrNull()

/** What the history of one end of a link says; [direction] is `OUT` for the source and `IN` for the target. */
internal fun linkEventParams(kind: LinkKind, direction: String, other: AssetRef, transformation: LinkTransformation?) = buildMap {
    put("kind", kind.name)
    put("direction", direction)
    put("other", other.path)
    put("otherId", other.id.toString())
    transformation?.let { put("transformation", it.name) }
}

private class LostLink(
    val id: UInt,
    val kind: LinkKind,
    val keptId: UInt,
    val lostId: UInt,
    val keptIsSource: Boolean,
    val transformation: LinkTransformation?,
)

/**
 * Removes every link of a database that leaves the catalog, in the caller's transaction. Assets of other databases stay, so
 * what people and agents entered about them has to be seen to go: it gets a line in their history, with the link's note.
 */
internal suspend fun removeLinksOfDatabase(databaseId: UInt, actingUserId: UInt) {
    lockCrossDatabaseLinks()
    val lost = SqlText(
        """SELECT l.id, l.kind, l.transformation, t.database_id = """,
    ).bind(databaseId).sql(
        """ AS kept_is_source, l.source_id, l.target_id
             FROM asset_links l JOIN assets s ON s.id = l.source_id JOIN assets t ON t.id = l.target_id
            WHERE l.provenance <> 'DATABASE' AND s.database_id <> t.database_id AND (s.database_id = """,
    ).bind(databaseId).sql(" OR t.database_id = ").bind(databaseId).sql(")").rows { row ->
        val ends = listOf(row.id("source_id"), row.id("target_id"))
        val keptIsSource = row.bool("kept_is_source")
        LostLink(
            id = row.id("id"),
            kind = LinkKind.valueOf(row.text("kind")),
            keptId = if (keptIsSource) ends.first() else ends.last(),
            lostId = if (keptIsSource) ends.last() else ends.first(),
            keptIsSource = keptIsSource,
            transformation = row.optionalEnum<LinkTransformation>("transformation", StoredRow("Link", row.id("id"))),
        )
    }
    // The end in the database that is removed is one of this one's, whether or not that database can be told any more.
    val refs = assetRefs(lost.mapTo(HashSet()) { it.lostId }, ofDamagedDatabases = true)
    val now = System.currentTimeMillis()
    for (some in lost.chunked(NOTES_AT_A_TIME)) {
        val notes = linkNotes(some.map { it.id })
        AssetEvents.insertRows(some) {
            val direction = if (it.keptIsSource) "OUT" else "IN"
            val params = linkEventParams(it.kind, direction, refs.getValue(it.lostId), it.transformation) + removedNoteParams(notes[it.id])
            this[AssetEvents.ownerId] = it.keptId
            this[AssetEvents.userId] = actingUserId
            this[AssetEvents.timestamp] = now
            this[AssetEvents.eventType] = AssetEventType.LINK_REMOVED.name
            this[AssetEvents.params] = encodeParams(params)
        }
    }
    SqlText("DELETE FROM asset_links l USING assets a WHERE a.id IN (l.source_id, l.target_id) AND a.database_id = ").bind(databaseId)
        .execute()
}

/** A note has up to [MAX_NOTE_LENGTH] characters and a database any number of links: all of their notes at once could fill the heap. */
internal const val NOTES_AT_A_TIME = 512

private suspend fun linkNotes(ids: List<UInt>): Map<UInt, String> =
    SqlText("SELECT id, note FROM asset_links WHERE note IS NOT NULL AND id = ").bindAnyId(ids)
        .rows { it.id("id") to it.text("note") }.toMap()

internal const val DUPLICATE_LINK = "This link already exists"

internal fun Row.toLink() = StoredLink(
    id = id("id"),
    kind = LinkKind.valueOf(text("kind")),
    sourceId = id("source_id"),
    targetId = id("target_id"),
    provenance = LinkProvenance.valueOf(text("provenance")),
    constraintName = text("constraint_name").takeIf { it.isNotEmpty() },
    transformation = optionalEnum<LinkTransformation>("transformation", StoredRow("Link", id("id"))),
    note = textOrNull("note"),
    createdAt = long("created_at"),
    createdByName = textOrNull("created_by_name"),
)
