package ch.nokillswit.infra.db

import java.sql.Connection

/**
 * Whether the trigram indexes of V21 exist in this database. V21 creates them only where `pg_trgm` can be installed, and
 * `SqlText.containsAssetText` spells the filter for them only when they do: without them the spelling through `fold_text`, which
 * PostgreSQL never inlines, would make the scan about three times slower than it was before V21. Read once after the migrations
 * ([configureFlyway]), so indexes created by hand later are used from the next start.
 */
object SearchIndexes {
    private val TRIGRAM_INDEXES = listOf("idx_assets_name_trgm", "idx_assets_description_trgm", "idx_assets_db_comment_trgm")

    /** True until a boot has looked: a statement built before that is only ever built by a test. */
    @Volatile
    var trigram: Boolean = true
        internal set

    /** Whether all three trigram indexes exist and are valid, as [connection] sees them (a DROP in its open transaction counts). */
    internal fun trigramIndexesExist(connection: Connection): Boolean =
        connection.prepareStatement(
            """SELECT count(*) FROM pg_index i JOIN pg_class c ON c.oid = i.indexrelid
                WHERE i.indisvalid AND c.relname = ANY (?) AND c.relnamespace = 'public'::regnamespace""",
        ).use { statement ->
            statement.setArray(1, connection.createArrayOf("text", TRIGRAM_INDEXES.toTypedArray()))
            statement.executeQuery().use { it.next() && it.getInt(1) == TRIGRAM_INDEXES.size }
        }
}
