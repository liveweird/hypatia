package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textList
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.toadie.TEAM_BLUEPRINT
import ch.nokillswit.toadie.teamOrUserBlueprintSql
import io.r2dbc.spi.Row
import kotlinx.serialization.json.Json

/*
 * Who uses what, according to Toadie (`.claude/docs/catalog-model.md` "References to Toadie", "Who uses it"): the entity `u` uses
 * the entity E when the copy has a relation `r` from `u` to E with one of the names that the connection says mean use. Worked out
 * when it is read, never stored. The same rule serves the references of an asset ([toadieUsersOf]) and the query language
 * ([toadieUsedCarriers]).
 */

/** The most users one reference lists, and the most teams of each. */
internal const val MAX_TOADIE_USERS = 50
internal const val MAX_TOADIE_USER_TEAMS = 10

/** That the source `u` of the relation `r` is still in Toadie and is not what it is said to use. The names are judged beside it. */
private const val USER_OF_RELATION = "u.id = r.from_id AND u.gone_since IS NULL AND r.from_id <> r.to_id"

/** The users of one entity: the first of them, and how many there are. */
internal class ToadieUsers(val first: List<ToadieUser>, val total: Int)

/** Which users of an entity are read: the first [most], with [teams] their teams and those that are a team themselves. */
internal class ToadieUsersAsked(val most: Int, val teams: Boolean) {
    companion object {
        /** What a person sees. */
        val ALL = ToadieUsersAsked(MAX_TOADIE_USERS, teams = true)
    }
}

/** The first teams of the entity `p`, by title (else identifier), as JSON. */
private val TEAMS = "SELECT COALESCE(jsonb_agg(jsonb_build_object('identifier', f.identifier, 'title', f.title) " +
    "ORDER BY f.place), '[]'::jsonb)::text FROM (SELECT m.team AS identifier, n.title, " +
    "row_number() OVER (ORDER BY LOWER(COALESCE(n.title, m.team)), m.team) AS place " +
    "FROM toadie_entity_teams m LEFT JOIN LATERAL (${toadieTeamEntity("m.team")}) n ON TRUE WHERE m.entity_id = p.id " +
    "ORDER BY place LIMIT $MAX_TOADIE_USER_TEAMS) f"

/**
 * Who uses each of [entities] (Toadie's ids) by one of [relations], in one statement in the caller's transaction, however many
 * entities are asked about: as many as are [asked] for by title, else identifier. An entity nobody uses has no entry; the total
 * counts whoever is left out.
 */
internal suspend fun toadieUsersOf(
    entities: Collection<UInt>,
    relations: List<String>,
    asked: ToadieUsersAsked,
): Map<UInt, ToadieUsers> {
    if (entities.isEmpty() || relations.isEmpty()) return emptyMap()
    // Teams that are left out stand last, so that they take no place, and one line is always read, for the total it carries.
    val order = if (asked.teams) "" else "LOWER(blueprint) = '$TEAM_BLUEPRINT', "
    val rows = SqlText(
        "WITH line AS (SELECT r.to_id AS used, u.id, u.blueprint, u.identifier, NULLIF(u.title, '') AS title, " +
            "array_agg(r.relation::text ORDER BY r.relation) AS relations FROM toadie_relations r JOIN toadie_entities u ON " +
            "$USER_OF_RELATION WHERE r.to_id = ",
    ).bindAnyId(entities).sql(" AND r.relation = ").bindAnyText(relations)
        .sql(" GROUP BY r.to_id, u.id), placed AS (SELECT line.*, count(*) OVER (PARTITION BY used) AS total, ")
        .sql("row_number() OVER (PARTITION BY used ORDER BY ${order}LOWER(COALESCE(title, identifier)), id) AS place FROM line) ")
        .sql("SELECT p.used, p.blueprint, p.identifier, p.title, p.relations, p.total, ")
        .sql("${if (asked.teams) "($TEAMS)" else "'[]'"} AS teams FROM placed p ")
        .sql("WHERE p.place <= ${asked.most.coerceAtLeast(1)} ORDER BY p.used, p.place")
        .rows { Line(it.long("used").toUInt(), it.int("total"), it.toUser()) }
    return rows.groupBy { it.used }.mapValues { (_, lines) ->
        val users = lines.map { it.user }.filter { asked.teams || !it.blueprint.equals(TEAM_BLUEPRINT, ignoreCase = true) }
        ToadieUsers(users.take(asked.most), lines.first().total)
    }
}

private class Line(val used: UInt, val total: Int, val user: ToadieUser)

private fun Row.toUser() = ToadieUser(
    blueprint = text("blueprint"),
    identifier = text("identifier"),
    title = textOrNull("title"),
    teams = Json.decodeFromString<List<ToadieUserTeam>>(text("teams")),
    relations = textList("relations"),
)

/**
 * The ids of the assets that carry a `SAME` reference themselves to an entity that somebody uses, somebody [matching], when given,
 * holds for: the item is the user's blueprint, one space, its identifier. By the id a reference has (`x.toadie_id`), and empty
 * where Toadie is not read, as the references of an asset say it. It reads the connection's row itself, so it asks nothing of
 * whoever builds the statement.
 *
 * Without [teams], for an integration key, a team that uses it is nobody, and neither is a reference to a team one that counts: that
 * somebody uses it would tell of the reference.
 */
internal fun toadieUsedCarriers(teams: Boolean, matching: ((item: SqlText) -> SqlText)?): SqlText {
    val carriers = SqlText(
        "SELECT x.asset_id FROM toadie_connection c JOIN toadie_relations r ON r.relation = ANY(c.usage_relations) " +
            "JOIN toadie_entities u ON $USER_OF_RELATION " +
            "JOIN asset_toadie_references x ON x.toadie_id = r.to_id AND x.kind = '${ToadieReferenceKind.SAME}' " +
            "WHERE c.id = 1 AND c.enabled",
    )
    if (!teams) {
        carriers.sql(" AND NOT (${teamOrUserBlueprintSql("u.blueprint")}) AND NOT EXISTS (SELECT 1 FROM toadie_entities m ")
            .sql("WHERE m.id = r.to_id AND ${teamOrUserBlueprintSql("m.blueprint")})")
    }
    matching?.let { carriers.sql(" AND ").add(told(teams, "u.blueprint", it(SqlText("u.blueprint || ' ' || u.identifier")))) }
    return carriers
}
