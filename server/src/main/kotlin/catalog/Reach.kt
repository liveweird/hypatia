package ch.nokillswit.catalog

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.SqlText

/**
 * What an integration key reaches: the databases it sees and, among them, those it may change. It is not called a limit: those are
 * the rate limits of `integration/IntegrationLimits.kt`.
 *
 * The unit is the DATABASE, and that is what makes inherited metadata safe to answer with: classifications, owners and references to
 * Toadie are inherited only inside one database, so whoever sees an asset may see all it inherits. A finer reach (a schema, a table)
 * would break that.
 */
class Reach private constructor(
    /** The databases seen; null for all of them, new ones included. An empty set is none of them. */
    private val seenIds: Set<UInt>?,
    /** The databases that may be changed, as far as they are seen; null for every one that is seen. */
    private val changeableIds: Set<UInt>?,
) {
    /** Whether no database is hidden, whatever may be changed: there is then nothing to ask about what is read. */
    val seesEverything: Boolean get() = seenIds == null

    /** Whether nothing is hidden and nothing is read only: there is then nothing to ask about what is changed. */
    val changesEverything: Boolean get() = seenIds == null && changeableIds == null

    fun sees(databaseId: UInt): Boolean = seenIds?.contains(databaseId) ?: true

    fun changes(databaseId: UInt): Boolean = sees(databaseId) && (changeableIds?.contains(databaseId) ?: true)

    /**
     * Judges the [assets] a call is about to change, all of them before any: an [OutOfSightException] for the first that is not
     * seen, worded as for one that is not there, then an [OutOfReachException] naming the first, by its `path`, that is seen and
     * may not be changed. The one judgement of it: a tool asks before it judges values, with the paths as they were given, and
     * the write asks again with what it read itself under its lock on the database.
     */
    fun requireChange(assets: Collection<AssetRef>) {
        requireSeen(assets)
        assets.firstOrNull { !changes(it.databaseId) }?.let { throw OutOfReachException(it.path, it.databaseId) }
    }

    /** As [requireChange], for the database an import is to write to; [named] is what the one who asked is told it was. */
    fun requireChangeOf(databaseId: UInt, named: String) {
        if (!sees(databaseId)) throw OutOfSightException("Database not found", databaseId)
        if (!changes(databaseId)) throw OutOfReachException(named, databaseId)
    }

    /**
     * This reach with a database the key has just made. Whatever its modes are by then, the key may see and change it: a mode that
     * is "all" covers it, and a chosen list took it in the transaction that made it.
     */
    fun joined(databaseId: UInt): Reach =
        if (changesEverything) this else Reach(seenIds?.plus(databaseId), changeableIds?.plus(databaseId))

    /**
     * An [OutOfSightException] for the first of [assets] that is not seen, worded as for one that is not there: [missing] when the
     * call did not ask for the asset itself, as with a link it named by its id.
     */
    fun requireSeen(assets: Collection<AssetRef>, missing: String? = null) {
        assets.firstOrNull { !sees(it.databaseId) }
            ?.let { throw OutOfSightException(missing ?: "Asset ${it.id} not found", it.databaseId) }
    }

    /**
     * Whether a link may be added or removed, or suggested so: both ends are seen and the end that counts may be changed. The
     * one home of that rule.
     *
     * For REFERENCES and DERIVED_FROM the end that counts is [source], where the link starts (`asset_links.source_id`): the
     * referring column of a REFERENCES, the copy or result of a DERIVED_FROM. [target] only has to be seen, so that lineage from
     * one's own database into another one can be said. A DUPLICATES has no direction (it is stored smaller id first), so either
     * end is enough.
     */
    fun changesLink(kind: LinkKind, source: AssetRef, target: AssetRef): Boolean =
        sees(source.databaseId) && sees(target.databaseId) &&
            (changes(source.databaseId) || (kind == LinkKind.DUPLICATES && changes(target.databaseId)))

    /**
     * Judges a link a call is about to add or remove, or to suggest so, by [changesLink]: an [OutOfSightException] unless both
     * ends are seen, then an [OutOfReachException], which names [source], unless the end that counts may be changed.
     */
    fun requireLinkChange(kind: LinkKind, source: AssetRef, target: AssetRef) {
        requireSeen(listOf(source, target))
        if (!changesLink(kind, source, target)) throw OutOfReachException(source.path, source.databaseId)
    }

    /**
     * [requireLinkChange] for each of [links] in order, after every end was found to be seen. A link with an end [refs] does not
     * hold is left to what judges it next.
     */
    fun requireLinkChanges(links: List<LinkRequest>, refs: Map<UInt, AssetRef>) {
        requireSeen(links.flatMap { listOf(it.sourceId, it.targetId) }.mapNotNull(refs::get))
        for (link in links) requireLinkChange(link.kind, refs[link.sourceId] ?: continue, refs[link.targetId] ?: continue)
    }

    /**
     * SQL: the database id in [column] (text this codebase wrote) is one that is seen. Null when every database is, so that such a
     * statement keeps the text it has without a reach.
     */
    fun seen(column: String): SqlText? = seenIds?.let { SqlText("$column = ").bindAnyId(it) }

    /** As [seen], for the asset whose id the SQL [assetId] yields, such as an end of a link. [assetId] may not use the alias `v`. */
    fun seenAsset(assetId: String): SqlText? =
        seenIds?.let { SqlText("(SELECT v.database_id FROM assets v WHERE v.id = $assetId) = ").bindAnyId(it) }

    /** As [seenAsset], for both ends of the link aliased [l]: a link into a database that is not seen is not one that is seen. */
    fun seenLink(l: String): SqlText? = seenAsset("$l.source_id")?.sql(" AND ")?.add(checkNotNull(seenAsset("$l.target_id")))

    companion object {
        val EVERYTHING = Reach(seenIds = null, changeableIds = null)

        /**
         * From what is stored of a key: its two modes and its list ([listed]: database id to "may change"). A mode that is "all"
         * takes nothing from the list; a chosen one takes only what the list says, so an empty one reaches nothing.
         */
        fun of(seesAll: Boolean, changesAll: Boolean, listed: Map<UInt, Boolean>): Reach {
            if (seesAll && changesAll) return EVERYTHING
            return Reach(
                seenIds = if (seesAll) null else listed.keys.toSet(),
                changeableIds = if (changesAll) null else listed.filterValues { it }.keys.toSet(),
            )
        }
    }
}

/**
 * What a path leads to is in a database the reach does not see. Whoever asked is answered exactly as for a path that leads nowhere
 * (the message is the same, built from what was asked); the subclass only lets the server say in its audit trail which database it was.
 */
class OutOfSightException(message: String, val databaseId: UInt) : NotFoundException(message)

/**
 * What was asked for means a team or a person of Toadie, of which an integration key is told nothing. As with [OutOfSightException] it
 * is answered as what is not there, and only the audit trail tells the two apart.
 */
class HiddenTeamException(message: String, val databaseId: UInt) : NotFoundException(message)

/**
 * [path] leads into a database the reach sees and may not change. Unlike [OutOfSightException] the one who asked is told so, and
 * in other words than a scope that does not suffice.
 */
class OutOfReachException(path: String, val databaseId: UInt) : ForbiddenException(
    "This key sees $path but may not change it, so nothing of this call was stored. " +
        "An administrator chooses the databases a key may change.",
)
