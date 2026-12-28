package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText

/**
 * What the `toadieReference` filter of the asset list and the graph asks: [ANY] reference in effect, one of the kind [SAME] or
 * [USED_BY], or [NONE] at all. "In effect" is what the card of an asset shows: its own and those of its table, schema and database.
 */
enum class ToadieLinkFilter(val kind: ToadieReferenceKind?) {
    ANY(null),
    SAME(ToadieReferenceKind.SAME),
    USED_BY(ToadieReferenceKind.USED_BY),
    NONE(null),
}

/**
 * The ids of the assets that carry a reference themselves, of [kind] (any when null), that [matching], when given, holds for.
 *
 * The text a reference has in the query language is its blueprint, one space, its identifier ([QUERY_ITEM_SQL], by the names it
 * goes by). A reference is two values and an identifier may hold a slash, so a text joined by another character would be
 * ambiguous; neither value can hold a space (`toadieName` refuses it, and the names of the copy are Toadie's own, which has none
 * either), so this one is not.
 */
fun ownToadieCarriers(kind: ToadieReferenceKind?, matching: ((item: SqlText) -> SqlText)? = null): SqlText {
    val join = if (matching == null) "" else QUERY_ENTITY_JOIN
    val carriers = SqlText("SELECT x.asset_id FROM asset_toadie_references x$join WHERE ")
    carriers.sql(kind?.let { "x.kind = '${it.name}'" } ?: "TRUE")
    matching?.let {
        carriers.sql(" AND (").add(it(SqlText(QUERY_ITEM_SQL))).sql(") AND NOT ($NAME_TAKEN_SQL)")
    }
    return carriers
}

/**
 * Whether the asset [a] has a reference to Toadie in effect, of [kind] (any when null) and, when [matching] is given, one whose text
 * it holds for: one it carries itself or one of its table, schema or database (a column has none of its own and has its table's;
 * nothing below counts, unlike a classification). A reference does not depend on the asset's state: it stays on an asset that left
 * its database. The subqueries do not depend on [a], so PostgreSQL evaluates each once and hashes it however many assets are
 * tested, as it does for [classified]. Never NULL, so it can be negated.
 */
fun toadieReferenced(a: String, kind: ToadieReferenceKind?, matching: ((item: SqlText) -> SqlText)? = null): SqlText =
    inEffect(a) { ownToadieCarriers(kind, matching) }

/**
 * Whether anybody uses, according to Toadie, what a `SAME` reference in effect of the asset [a] means, and, when [matching] is
 * given, somebody whose text it holds for ([toadieUsedCarriers]). Never NULL; subqueries as in [toadieReferenced].
 */
fun toadieUsed(a: String, matching: ((item: SqlText) -> SqlText)? = null): SqlText = inEffect(a) { toadieUsedCarriers(matching) }

/** Whether the asset [a], its table, its schema or its database is one of [carriers]. */
private fun inEffect(a: String, carriers: () -> SqlText): SqlText =
    SqlText("COALESCE($a.id IN (").add(carriers())
        .sql(") OR $a.table_id IN (").add(carriers())
        .sql(") OR $a.schema_id IN (").add(carriers())
        .sql(") OR $a.database_id IN (SELECT r.database_id FROM assets r WHERE r.kind = 'DATABASE' AND r.id IN (").add(carriers())
        .sql(")), FALSE)")

/** The condition of the `toadieReference` filter over `assets` aliased [a]. */
internal fun toadieCondition(a: String, filter: ToadieLinkFilter): SqlText = when (filter) {
    ToadieLinkFilter.NONE -> SqlText("NOT ").add(toadieReferenced(a, null))
    else -> toadieReferenced(a, filter.kind)
}
