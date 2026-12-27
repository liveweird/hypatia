package ch.nokillswit.suggestions

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.joined
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/*
 * How many suggestions wait about a table or a column: the badge of the two lists, and the one place where a list of the CONFIRMED
 * catalog is allowed to ask (`AssetFilter.hasWaitingSuggestions`, people only). The number must be the `total` of the list of
 * suggestions the badge leads to: for a table what its `tableId` filter finds (the table and its columns), for a column what its
 * `assetId` filter finds (about it, and links that end at it). Both are read here as [waitingEnds], from the conditions of
 * `SuggestionFilter` (the exclusions of the list: a DELETED asset, a damaged database or row, status PENDING), so the filter on the
 * asset list and the counts cannot disagree, and neither can disagree with the list but through its scope, which the tests pin.
 */

/** The most assets one question of counts names: a page of the lists is 100 at most. */
const val MAX_COUNTED_ASSETS = 100

/** How many suggestions wait about one asset (`SuggestionCountResponse`). */
@Serializable
data class SuggestionCount(val assetId: UInt, val pending: Int)

/** The answer of the counts: unpaged, one entry per asked table or column that exists, in the order of their ids. */
@Serializable
data class SuggestionCounts(val items: List<SuggestionCount>)

/** The `assetId` parameters of the counts: one to [MAX_COUNTED_ASSETS] non-negative ids, each once. */
fun List<String>.toCountedIds(): List<UInt> {
    if (isEmpty()) throw BadRequestException("assetId is required: at least one, at most $MAX_COUNTED_ASSETS")
    if (size > MAX_COUNTED_ASSETS) throw BadRequestException("assetId may be given at most $MAX_COUNTED_ASSETS times")
    return map { it.toUIntOrNull() ?: throw BadRequestException("assetId must be a non-negative integer") }.distinct()
}

/**
 * The asset a waiting suggestion counts for, one row per suggestion and asset, as `end_id` over the joins `assets a` (the asset it
 * is about) and `suggestions sg`, for the lists of [kinds] (TABLE and COLUMN only). A table counts the suggestions about itself and
 * about its columns (`COALESCE(a.table_id, a.id)`: a column's table, a table's own id); a column those about it and the links that
 * end at it. `end_kind` says which list the row belongs to. The conditions are the list's own, for a pending suggestion without
 * any other filter.
 */
private fun waitingEnds(kinds: Set<AssetKind>): SqlText {
    val base = SuggestionFilter().conditions(Reach.EVERYTHING).joined(" AND ")
    val from = " FROM assets a JOIN suggestions sg ON sg.asset_id = a.id WHERE "
    val branches = buildList {
        if (AssetKind.TABLE in kinds) add("SELECT COALESCE(a.table_id, a.id) AS end_id, 'TABLE' AS end_kind$from")
        if (AssetKind.COLUMN in kinds) {
            add("SELECT sg.asset_id AS end_id, 'COLUMN' AS end_kind$from")
            // A link never starts and ends at one asset (`LinkRequest.normalized`, `ck_asset_links_distinct`), so no row is found twice.
            add("SELECT sg.target_id AS end_id, 'COLUMN' AS end_kind$from sg.target_id IS NOT NULL AND ")
        }
    }
    val result = SqlText()
    branches.forEachIndexed { index, branch ->
        if (index > 0) result.sql(" UNION ALL ")
        result.sql(branch).add(base)
    }
    return result
}

/**
 * The condition that the asset [a] of [kind] has (or, with [has] false, has no) waiting suggestion, for the asset list. The only
 * thing outside this package that is told of the table, and it is told a condition only; `AssetFilter` carries the flag, and only
 * the asset list's own parameters set it (never the graph, the query language, a saved query or a tool of a key).
 *
 * Spelled as `COALESCE(a.id IN (...), FALSE)`, like `classified` of `AssetFilter.kt`: the subquery does not depend on [a], so
 * PostgreSQL evaluates it once and hashes the ends of what waits, however many assets are tested, and it is never NULL, so it can be
 * negated. A plain `NOT EXISTS` over the same ends was joined as a nested loop over every column in the order of its path (the
 * planner counted on stopping after a page, and the first group of a one-schema database is the whole database): 19 s for the
 * page of 200,000 columns with 7,000 suggestions waiting, against 40 ms like this.
 */
fun waitingSuggestions(a: String, kind: AssetKind, has: Boolean): SqlText {
    require(kind == AssetKind.TABLE || kind == AssetKind.COLUMN) { "waiting suggestions are asked of tables and columns, not of $kind" }
    return SqlText(if (has) "" else "NOT ").sql("COALESCE($a.id IN (SELECT e.end_id FROM (").add(waitingEnds(setOf(kind)))
        .sql(") e), FALSE)")
}

/**
 * How many suggestions wait about each of [ids] that is a table or a column of the catalog (any state but DELETED), in one
 * statement, in the order of their ids. An id that is none, or is another kind of asset, has no entry: the question is about the
 * two lists, and what is not there is as good as none. A table or column with nothing waiting is in the answer, with 0.
 */
internal suspend fun waitingCounts(ids: List<UInt>): SuggestionCounts {
    noticeDamagedSuggestions()
    val items = SqlText("WITH ends AS (").add(waitingEnds(setOf(AssetKind.TABLE, AssetKind.COLUMN)))
        .sql(") SELECT t.id, count(e.end_id) AS pending FROM assets t LEFT JOIN ends e ON e.end_id = t.id AND e.end_kind = t.kind ")
        .sql("WHERE t.kind IN ('TABLE', 'COLUMN') AND t.state <> 'DELETED' AND t.id = ").bindAnyId(ids)
        .sql(" GROUP BY t.id ORDER BY t.id")
        .rows { SuggestionCount(it.id("id"), it.int("pending")) }
    return SuggestionCounts(items)
}
