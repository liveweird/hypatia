package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.toadie.teamOrUserBlueprintSql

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
 *
 * Without [teams] a reference that goes by the name of a team or a person of Toadie is none, for an integration key, which is not told
 * of them ([ToadieReferenceService.listForKey]).
 */
private fun ownToadieCarriers(kind: ToadieReferenceKind?, teams: Boolean, matching: ((item: SqlText) -> SqlText)?): SqlText {
    val join = if (matching == null && teams) "" else QUERY_ENTITY_JOIN
    val carriers = SqlText("SELECT x.asset_id FROM asset_toadie_references x$join WHERE ")
    carriers.sql(kind?.let { "x.kind = '${it.name}'" } ?: "TRUE")
    if (!teams && matching == null) carriers.sql(" AND NOT (${teamOrUserBlueprintSql(CURRENT_BLUEPRINT_SQL)})")
    matching?.let {
        carriers.sql(" AND ").add(told(teams, CURRENT_BLUEPRINT_SQL, it(SqlText(QUERY_ITEM_SQL)))).sql(" AND NOT ($NAME_TAKEN_SQL)")
    }
    return carriers
}

/**
 * [match], which is asked of the item of a [blueprint] that is a team's or a person's only with [teams]. In a `CASE`, since PostgreSQL
 * may ask the conditions of an `AND` in any order, and the time of a pattern that backtracks would tell what the item holds.
 */
internal fun told(teams: Boolean, blueprint: String, match: SqlText): SqlText =
    if (teams) SqlText("(").add(match).sql(")")
    else SqlText("CASE WHEN ${teamOrUserBlueprintSql(blueprint)} THEN FALSE ELSE (").add(match).sql(") END")

/**
 * Whether the asset [a] has a reference to Toadie in effect, of [kind] (any when null) and, when [matching] is given, one whose text
 * it holds for: one it carries itself or one of its table, schema or database (a column has none of its own and has its table's;
 * nothing below counts, unlike a classification). A reference does not depend on the asset's state: it stays on an asset that left
 * its database. The subqueries do not depend on [a], so PostgreSQL evaluates each once and hashes it however many assets are
 * tested, as it does for [classified]. Never NULL, so it can be negated. Without [teams] as in [ownToadieCarriers].
 */
fun toadieReferenced(
    a: String,
    kind: ToadieReferenceKind?,
    teams: Boolean,
    matching: ((item: SqlText) -> SqlText)? = null,
): SqlText = inEffect(a) { ownToadieCarriers(kind, teams, matching) }

/**
 * Whether anybody uses, according to Toadie, what a `SAME` reference in effect of the asset [a] means, and, when [matching] is
 * given, somebody whose text it holds for ([toadieUsedCarriers]). Never NULL; subqueries as in [toadieReferenced].
 */
fun toadieUsed(a: String, teams: Boolean, matching: ((item: SqlText) -> SqlText)? = null): SqlText =
    inEffect(a) { toadieUsedCarriers(teams, matching) }

/** Whether the asset [a], its table, its schema or its database is one of [carriers]. */
private fun inEffect(a: String, carriers: () -> SqlText): SqlText =
    SqlText("COALESCE($a.id IN (").add(carriers())
        .sql(") OR $a.table_id IN (").add(carriers())
        .sql(") OR $a.schema_id IN (").add(carriers())
        .sql(") OR $a.database_id IN (SELECT r.database_id FROM assets r WHERE r.kind = 'DATABASE' AND r.id IN (").add(carriers())
        .sql(")), FALSE)")

/** The condition of the `toadieReference` filter over `assets` aliased [a]. Only people have the filter, so teams count. */
internal fun toadieCondition(a: String, filter: ToadieLinkFilter): SqlText = when (filter) {
    ToadieLinkFilter.NONE -> SqlText("NOT ").add(toadieReferenced(a, null, teams = true))
    else -> toadieReferenced(a, filter.kind, teams = true)
}
