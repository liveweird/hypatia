package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse

/*
 * The statements of `LinkService.list`: the links within a database, schema, table or column, a page at a time. A link is within a
 * place when an end of it is, and it is looked for by the columns of the ends' tables, which are indexed
 * (`.claude/docs/persistence.md` "Paging"). The count and the page are asked with one condition.
 */

/** Which end of a link has to be in the place a list is narrowed to. */
enum class LinkEnd { SOURCE, TARGET, EITHER }

/** What is asked of a list of links: the database, schema, table or column [within], and what else a link has to be. */
data class LinkFilter(
    val within: AssetResponse,
    val end: LinkEnd = LinkEnd.EITHER,
    val kind: LinkKind? = null,
    val provenance: LinkProvenance? = null,
    val noteContains: String? = null,
)

/**
 * A page of links, and [outside]: how many links of the same place and end lead to a database the reach does not see. [outside]
 * knows nothing of the filter's kind, provenance or note: a number that did would tell what a hidden link's note says.
 */
data class LinkListPage(val page: PageResponse<LinkResponse>, val outside: Long)

/** How many links the list has: those of [filter] with both ends seen. */
internal fun countedLinks(filter: LinkFilter, reach: Reach): SqlText =
    SqlText("SELECT count(*) FROM asset_links l WHERE ").add(listed(filter, reach))

/**
 * One page of them, in id order, so that a link entered meanwhile lands on the last page. The order is `l.id + 0` and has to stay
 * so: for `ORDER BY l.id LIMIT` PostgreSQL may walk the primary key and compare every link of the catalog with the whole array of
 * tables, which took over 20 s where a small database's links are the newest beside a large one (`.claude/docs/persistence.md`
 * "The list of links"). An expression has no index, so the links are found by their tables and then sorted.
 */
internal fun pagedLinks(filter: LinkFilter, paging: PageRequest, reach: Reach): SqlText =
    SqlText("$SELECT_LINK WHERE ").add(listed(filter, reach))
        .sql(" ORDER BY l.id + 0 LIMIT ").bind(paging.pageSize.toLong()).sql(" OFFSET ").bind((paging.page - 1L) * paging.pageSize)

/** How many links of the place lead to a database [reach] does not see; null when it sees them all and there is nothing to ask. */
internal fun countedOutside(filter: LinkFilter, reach: Reach): SqlText? = reach.seenLink("l")?.let { seen ->
    SqlText("SELECT count(*) FROM asset_links l WHERE ").add(linksWithin(filter.within, filter.end)).sql(" AND NOT (").add(seen).sql(")")
}

private fun listed(filter: LinkFilter, reach: Reach): SqlText {
    val condition = linksWithin(filter.within, filter.end)
    filter.kind?.let { condition.sql(" AND l.kind = ").bind(it.name) }
    filter.provenance?.let { condition.sql(" AND l.provenance = ").bind(it.name) }
    filter.noteContains?.let { condition.sql(" AND ").containsNormalized("l.note", it) }
    reach.seenLink("l")?.let { condition.sql(" AND ").add(it) }
    return condition
}

private fun linksWithin(within: AssetResponse, end: LinkEnd): SqlText {
    val condition = when (end) {
        LinkEnd.SOURCE -> endWithin("l.source", within)
        LinkEnd.TARGET -> endWithin("l.target", within)
        LinkEnd.EITHER -> SqlText("(").add(endWithin("l.source", within)).sql(" OR ").add(endWithin("l.target", within)).sql(")")
    }
    return condition.sql(" AND ${linkEndsSound("l")}")
}

/**
 * The condition on the end [end] (`l.source` or `l.target`: text this codebase wrote) for being [within]. The tables of a database
 * or schema are an array, read once and looked up in the index of the end's table: of an `IN (SELECT …)` on either end PostgreSQL
 * makes a read of every link of the catalog, however small the place.
 */
private fun endWithin(end: String, within: AssetResponse): SqlText {
    val tables = "${end}_table_id = ANY(ARRAY(SELECT t.id FROM assets t WHERE t.kind = 'TABLE' AND "
    return when (within.kind) {
        AssetKind.DATABASE -> SqlText("${tables}t.database_id = ").bind(within.databaseId).sql("))")
        AssetKind.SCHEMA -> SqlText("${tables}t.schema_id = ").bind(within.id).sql("))")
        AssetKind.TABLE -> SqlText("${end}_table_id = ").bind(within.id)
        AssetKind.COLUMN ->
            SqlText("(${end}_table_id = ").bind(checkNotNull(within.tableId)).sql(" AND ${end}_id = ").bind(within.id).sql(")")
    }
}
