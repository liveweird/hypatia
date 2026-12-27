package ch.nokillswit.suggestions

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.LINK_FROM_DATABASE
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.StoredLink
import ch.nokillswit.catalog.existingLinkProvenance
import ch.nokillswit.catalog.linkProblem
import ch.nokillswit.catalog.requireLinkInReach
import ch.nokillswit.catalog.storedLink
import io.ktor.server.plugins.BadRequestException

/*
 * What `suggest()` does for the facts about links, in the caller's transaction (`SuggestionWrites.kt` calls these in the order its
 * own header gives). A link is judged as when entered by hand: what may be joined (`400`), what can be removed (`404` for no such
 * link, `400` naming an end that left its database, `409` for a database's). A link to add that is there already, whoever entered or
 * declared it, is a fact the catalog already says, so nothing is stored for it, as for a classification the asset has (and the call
 * is not refused for it: the others in it still count). The note of a link is text and is never in a message. What a key's reach
 * does not allow comes before all of that (`Reach.requireLinkChange`): a link with a hidden end is not there for the key.
 */

/**
 * The links [removals] name, read without a lock: only which databases to share is wanted from this read, and a link never changes
 * its ends. `404` for a link that is not there or that [reach] does not see, `403` for one it may not change
 * ([requireLinkInReach]), then `409` for one a database declares. Before any lock, so a key never waits for a database it does
 * not see.
 */
internal suspend fun removableLinks(removals: List<SuggestedLinkRemoval>, reach: Reach): List<StoredLink> =
    removals.map { removal ->
        val link = storedLink(removal.linkId)
        if (link != null && !reach.changesEverything) requireLinkInReach(link, reach)
        requireRemovable(link)
    }

/** [links] read again once their databases are shared: one deleted in between is a `404` as well. */
internal suspend fun stillThere(links: List<StoredLink>): List<StoredLink> = links.map { requireRemovable(storedLink(it.id)) }

private fun requireRemovable(link: StoredLink?): StoredLink {
    if (link == null) throw NotFoundException("Link not found")
    if (link.provenance == LinkProvenance.DATABASE) throw ConflictException(LINK_FROM_DATABASE)
    return link
}

/**
 * The proposals for the links to add ([additions], already normalized) and to remove ([removals], read again under the shared
 * databases). [refs] holds every end. A link to add: `400` when it cannot join its ends (the reasons of the direct write), and
 * `saidByCatalog` when the edge is there, entered by a person or an agent or declared by the database. A link to remove: `400`
 * naming the end by its path when an end is not active any more (it could not be approved, so it is not suggested; the words are
 * `linkProblem`'s). The subject is `link:<KIND>:<target id>` for an addition and `unlink:<link id>` for a removal; a symmetric link
 * is stored in one direction, so it is one subject whichever end was named first.
 */
internal suspend fun linkProposals(
    additions: List<LinkRequest>,
    removals: List<StoredLink>,
    refs: Map<UInt, AssetRef>,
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
            subject = "unlink:${link.id}",
            link = ProposedLink(link.kind, link.targetId, linkId = link.id),
        )
    }
    return added + removed
}
