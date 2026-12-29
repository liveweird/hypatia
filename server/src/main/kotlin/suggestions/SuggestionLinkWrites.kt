package ch.nokillswit.suggestions

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AskedLink
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.LINK_FROM_DATABASE
import ch.nokillswit.catalog.LinkChange
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.StoredLink
import ch.nokillswit.catalog.askedLinks
import ch.nokillswit.catalog.correctedLink
import ch.nokillswit.catalog.existingLinkProvenance
import ch.nokillswit.catalog.linkProblem
import ch.nokillswit.catalog.storedLink
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.text
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/*
 * What `suggest()` does for the facts about links, in the caller's transaction (`SuggestionWrites.kt` calls these in the order
 * its own header gives). A link is judged as when entered by hand: what may be joined (`400`), what can be removed or corrected
 * (`404` for no such link, `409` for a database's, `400` naming an end that left its database). A link to add that is there
 * already, whoever entered or declared it, is a fact the catalog already says, so nothing is stored for it, as for a
 * classification the asset has (and the call is not refused for it: the others in it still count). The note of a link is text and
 * is never in a message. What a key's reach does not allow comes before all of that (`Reach.requireLinkChange`): a link with a
 * hidden end is not there for the key.
 */

/**
 * The links [ids] that a call removes or corrects, read without a lock ([askedLinks]: `404` for a link that is not there or that
 * [reach] does not see, `403` for one it may not change, `409` for one a database declares): only which databases to share is wanted
 * from this read, and a link never changes its ends. Before any lock, so a key never waits for a database it does not see.
 */
internal suspend fun linksAskedFor(ids: List<UInt>, reach: Reach): List<StoredLink> = askedLinks(ids, reach).map { it.link }

/** [links] read again once their databases are shared: one deleted in between is a `404` as well. */
internal suspend fun stillThere(links: List<StoredLink>): List<StoredLink> = links.map { requireEntered(storedLink(it.id)) }

private fun requireEntered(link: StoredLink?): StoredLink {
    if (link == null) throw NotFoundException("Link not found")
    if (link.provenance == LinkProvenance.DATABASE) throw ConflictException(LINK_FROM_DATABASE)
    return link
}

/**
 * The proposals for the links to add ([additions], already normalized) and to remove ([removals], read again under the shared
 * databases; [contents] holds the hash of what each said there, which its row remembers). [refs] holds every end. A link to add:
 * `400` when it cannot join its ends (the reasons of the direct write), and `saidByCatalog` when the edge is there, entered by a
 * person or an agent or declared by the database. A link to remove: `400` naming the end by its path when an end is not active any
 * more (it could not be approved, so it is not suggested; the words are `linkProblem`'s). The subject is `link:<KIND>:<target id>`
 * for an addition and `unlink:<link id>` for a removal; a symmetric link is stored in one direction, so it is one subject whichever
 * end was named first.
 */
internal suspend fun linkProposals(
    additions: List<LinkRequest>,
    removals: List<StoredLink>,
    refs: Map<UInt, AssetRef>,
    contents: Map<UInt, String>,
): List<Proposal> {
    val added = additions.map { link ->
        linkProblem(link, refs)?.let { throw BadRequestException(it) }
        Proposal(
            assetId = link.sourceId,
            kind = SuggestionKind.LINK,
            action = SuggestionAction.ADD,
            subject = "link:${link.kind.name}:${link.targetId}",
            text = link.note,
            link = ProposedLink(link.kind, link.targetId, link.transformation, saidByCatalog = existingLinkProvenance(link).isNotEmpty()),
        )
    }
    val removed = removals.map { link ->
        listOf(link.sourceId, link.targetId).firstOrNull { refs[it]?.state != AssetState.ACTIVE }
            ?.let { throw BadRequestException("${refs[it]?.path ?: "An end of the link"} is no longer in its database") }
        Proposal(
            assetId = link.sourceId,
            kind = SuggestionKind.LINK,
            action = SuggestionAction.REMOVE,
            subject = linkRowSubject(link.id),
            link = ProposedLink(link.kind, link.targetId, linkId = link.id),
            readBase = contents.getValue(link.id),
        )
    }
    return added + removed
}

/**
 * The proposals for the corrections [changes] of [links] (read again under the shared databases, in the same order). The row holds
 * what the link would say afterwards, a field the change leaves out as the link has it now; `400` for what a correction may not say
 * of its link ([correctedLink]), and `saidByCatalog` when the link says all of it already. It has the subject of a removal of the
 * link, so one key has one waiting row per link. [contents] holds the hash of what each of [links] said, as read there: the row
 * remembers it, and reads `CHANGED_SINCE` when the link says something else, so a field it keeps cannot undo a change.
 */
internal fun correctionProposals(
    changes: List<LinkChange>,
    links: List<StoredLink>,
    refs: Map<UInt, AssetRef>,
    contents: Map<UInt, String>,
): List<Proposal> = changes.zip(links) { change, link ->
    val asked = AskedLink(link, linkEnd(refs, link.sourceId), linkEnd(refs, link.targetId))
    val after = correctedLink(change, asked)
    val said = after.note == link.note && after.transformation == link.transformation
    Proposal(
        assetId = link.sourceId,
        kind = SuggestionKind.LINK,
        action = SuggestionAction.CHANGE,
        subject = linkRowSubject(link.id),
        text = after.note,
        link = ProposedLink(link.kind, link.targetId, after.transformation, link.id, saidByCatalog = said),
        readBase = contents.getValue(link.id),
    )
}

/**
 * The hash of what each of [links] says ([linkContentHash], PostgreSQL's own), of the note and the transformation exactly as they are
 * in [links]: not read again, so the hash belongs to the link as it was judged, whatever is committed meanwhile.
 */
internal suspend fun linkContents(links: List<StoredLink>): Map<UInt, String> {
    if (links.isEmpty()) return emptyMap()
    val read = JsonArray(
        links.map {
            buildJsonObject {
                put("id", it.id.toLong())
                put("note", it.note)
                put("transformation", it.transformation?.name)
            }
        },
    )
    return SqlText("SELECT f.id, ${linkContentHash("f")} AS content FROM jsonb_to_recordset(CAST(").bind(read.toString())
        .sql(" AS jsonb)) AS f(id bigint, note text, transformation text)")
        .rows { it.id("id") to it.text("content") }.toMap()
}

/** An end in a database that cannot be told is not found, so the link is not. */
private fun linkEnd(refs: Map<UInt, AssetRef>, id: UInt): AssetRef = refs[id] ?: throw NotFoundException("Link not found")

/** The subject of a row about the link [id]: it names the link, and the action says what happens to it. */
private fun linkRowSubject(id: UInt) = "unlink:$id"
