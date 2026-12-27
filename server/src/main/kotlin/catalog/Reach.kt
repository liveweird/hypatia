package ch.nokillswit.catalog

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

    fun sees(databaseId: UInt): Boolean = seenIds?.contains(databaseId) ?: true

    fun changes(databaseId: UInt): Boolean = sees(databaseId) && (changeableIds?.contains(databaseId) ?: true)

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
