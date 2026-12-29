package ch.nokillswit.toadie

import ch.nokillswit.audit.audit
import ch.nokillswit.catalog.ownerNameFrom
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.plugins.safeForLog
import ch.nokillswit.plugins.violatesUnique
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.slf4j.LoggerFactory

/*
 * The ties of owners to teams of Toadie through a publish, and the name that a tied owner takes (`.claude/docs/persistence.md`
 * "Toadie copy"). A tie is in one of two states, which a CHECK of `owners` holds: tied (`toadie_team_id`, which follows the entity
 * through renames) or set aside (`toadie_team_last_id`, `toadie_team_last_identifier`, `toadie_team_last_title`).
 *
 * Whoever writes an owner takes the table first ([lockOwnersToWrite]), and a publish takes it against writers. So no tie is made,
 * moved or taken off from the publish's lock to its commit, and one that came later reads the new copy.
 */

private const val OWNER_NAME_INDEX = "uq_owners_name_active"

/** How often one call goes over the names while one is still being taken. */
private const val MAX_NAME_PASSES = 10

private val logger = LoggerFactory.getLogger("ch.nokillswit.toadie.ToadieOwnerTies")

/** A tie as the copy had it before an accepted publish. [gone]: its team was not there. */
internal class ToadieWasTied(val owner: UInt, val team: Long, val identifier: String, val title: String, val gone: Boolean)

/** Before a change of an owner locks its row: beside every other writer of an owner, and never beside a publish. */
internal suspend fun lockOwnersToWrite() = SqlText("LOCK TABLE owners IN ROW EXCLUSIVE MODE").execute()

/** For an accepted publish, before it writes the entities: the names of the copy of before are there only until then. */
internal suspend fun tiesBeforeAcceptedPublish(): List<ToadieWasTied> = SqlText(
    "SELECT o.id AS owner, o.toadie_team_id AS team, COALESCE(e.identifier, '') AS identifier, COALESCE(e.title, '') AS title, " +
        "e.id IS NULL OR e.gone_since IS NOT NULL AS gone " +
        "FROM owners o LEFT JOIN toadie_entities e ON e.id = o.toadie_team_id " +
        "WHERE o.toadie_team_id IS NOT NULL AND NOT o.marked_as_deleted",
).rows { ToadieWasTied(it.id("owner"), it.long("team"), it.text("identifier"), it.text("title"), it.bool("gone")) }

/**
 * The ties of a publish, after its entities. It locks the owners in every publish, also where it writes none, so that the prune
 * that follows sees every tie there is. Readers and whoever shares an owner to give it to an asset are not held up.
 *
 * In an accepted publish every tie is first set aside under the names [found] noted, where the owner still has the team that was
 * noted: an untie may have come between. Then, like every other set aside tie, it is the same team where a `_team` that is there
 * has its id and identifier; else, where its team was not gone, it takes the one of its identifier that is not among [renumbered].
 */
internal suspend fun writeOwnerTies(found: List<ToadieWasTied>, renumbered: List<UInt>) {
    SqlText("LOCK TABLE owners IN SHARE ROW EXCLUSIVE MODE").execute()
    // Every row that may be written, in id order, which is how whoever shares several of them takes them.
    SqlText("SELECT id FROM owners WHERE NOT marked_as_deleted AND (toadie_team_last_id IS NOT NULL OR id = ")
        .bindAnyId(found.map { it.owner })
        .sql(") ORDER BY id FOR NO KEY UPDATE")
        .rows { it.id("id") }
    setTiesAside(found)
    giveTeamsBack(found.filterNot { it.gone }, renumbered)
}

private suspend fun setTiesAside(found: List<ToadieWasTied>) {
    if (found.isEmpty()) return
    val names = json(found) {
        put("owner", it.owner.toLong())
        put("team", it.team)
        put("identifier", it.identifier)
        put("title", it.title)
    }
    SqlText(
        "UPDATE owners o SET toadie_team_id = NULL, toadie_team_last_id = k.team, toadie_team_last_identifier = k.identifier, " +
            "toadie_team_last_title = k.title FROM jsonb_to_recordset(CAST(",
    ).bind(names)
        .sql(" AS jsonb)) AS k(owner bigint, team bigint, identifier text, title text) ")
        .sql("WHERE o.id = k.owner AND o.toadie_team_id = k.team AND NOT o.marked_as_deleted")
        .execute()
}

/**
 * Gives set aside ties the team they mean, where no owner is tied to it; of two that mean one team the owner of the lower id gets
 * it and the other stays set aside. [byIdentifier] are those that this publish set aside and whose team was there before.
 */
private suspend fun giveTeamsBack(byIdentifier: List<ToadieWasTied>, renumbered: List<UInt>) {
    val wanted = json(byIdentifier) {
        put("owner", it.owner.toLong())
        put("team", it.team)
        put("identifier", it.identifier)
    }
    val teams = "SELECT e.id FROM toadie_entities e WHERE e.gone_since IS NULL AND e.blueprint = '_team' "
    SqlText("WITH noted AS (SELECT * FROM jsonb_to_recordset(CAST(").bind(wanted)
        .sql(" AS jsonb)) AS k(owner bigint, team bigint, identifier text)), ")
        .sql("meant AS (SELECT o.id AS owner, COALESCE(")
        .sql("($teams AND e.id = o.toadie_team_last_id AND e.identifier = o.toadie_team_last_identifier), ")
        .sql("($teams AND e.identifier = (SELECT k.identifier FROM noted k WHERE k.owner = o.id ")
        .sql("AND k.team = o.toadie_team_last_id) AND NOT e.id = ").bindAnyId(renumbered)
        .sql(" ORDER BY e.id LIMIT 1)) AS team FROM owners o ")
        .sql("WHERE o.toadie_team_last_id IS NOT NULL AND NOT o.marked_as_deleted), ")
        .sql("given AS (SELECT min(m.owner) AS owner, m.team FROM meant m WHERE m.team IS NOT NULL AND NOT EXISTS ")
        .sql("(SELECT 1 FROM owners x WHERE x.toadie_team_id = m.team AND NOT x.marked_as_deleted) GROUP BY m.team) ")
        .sql("UPDATE owners o SET toadie_team_id = g.team, toadie_team_last_id = NULL, toadie_team_last_identifier = NULL, ")
        .sql("toadie_team_last_title = NULL FROM given g ")
        .sql("WHERE o.id = g.owner AND o.toadie_team_id IS NULL AND NOT o.marked_as_deleted")
        .execute()
}

/**
 * Gives every tied owner whose team is there the team's title as its name, one owner in a transaction of its own. A name that one
 * owner gives up may be the one another waits for, so it goes over them again while a name was taken: a chain settles in one call,
 * one longer than [MAX_NAME_PASSES] over the next readings. Two that want each other's names stay as they are.
 */
internal suspend fun followToadieTeamNames(database: R2dbcDatabase) {
    repeat(MAX_NAME_PASSES) {
        val otherwise = toadieTransaction(database) {
            SqlText(
                "SELECT o.id FROM owners o JOIN toadie_entities e ON e.id = o.toadie_team_id AND e.gone_since IS NULL " +
                    "WHERE NOT o.marked_as_deleted AND o.name <> BTRIM(e.title) ORDER BY o.id",
            ).rows { it.id("id") }
        }
        if (otherwise.count { followToadieTeamName(database, it) } == 0) return
    }
}

/**
 * [followToadieTeamNames] for one owner, if it is tied to a team that is there; true when its name changed, which is audited. It
 * keeps its name where the title cannot be a name ([ownerNameFrom]) or another owner has it, without case. No history, no
 * revision: it is bookkeeping. A failure is logged, by ids alone, and is nobody else's: it only answers false.
 */
internal suspend fun followToadieTeamName(database: R2dbcDatabase, owner: UInt): Boolean {
    val team = catchingFailures({ toadieTransaction(database) { takeTeamName(owner) } }) { failure ->
        // Another owner took the name after it was looked for: as where it was seen to be taken.
        if (!failure.violatesUnique(OWNER_NAME_INDEX)) logNameFailure(owner, failure)
        null
    } ?: return false
    audit("owner.name_followed", "ownerId" to owner.toLong(), "toadieTeamId" to team)
    return true
}

/** A database failure as its SQLSTATE and classes, anything else as its class: a message could hold a name or a title. */
private fun logNameFailure(owner: UInt, failure: Exception) {
    val what = "An owner did not take the name of its team of Toadie (ownerId={}, {})"
    val safe = failure.safeForLog()
    if (safe !== failure) {
        logger.error(what, owner.toLong(), "database failure", safe)
    } else {
        logger.error(what, owner.toLong(), failure.javaClass.name)
    }
}

/** The team whose title the owner took as its name, or null where the name stays. */
private suspend fun takeTeamName(owner: UInt): Long? {
    lockOwnersToWrite()
    val name = SqlText("SELECT name FROM owners WHERE id = ").bind(owner).sql(" AND NOT marked_as_deleted FOR NO KEY UPDATE")
        .rows { it.text("name") }.singleOrNull() ?: return null
    // Read once the row is held, in a statement of its own: of two that take a name, the later one has the newer title.
    val title = SqlText(
        "SELECT e.title FROM owners o JOIN toadie_entities e ON e.id = o.toadie_team_id AND e.gone_since IS NULL WHERE o.id = ",
    ).bind(owner).rows { it.text("title") }.singleOrNull() ?: return null
    val wanted = ownerNameFrom(title)?.takeIf { it != name } ?: return null
    return SqlText("UPDATE owners SET name = ").bind(wanted).sql(" WHERE id = ").bind(owner)
        .sql(" AND NOT EXISTS (SELECT 1 FROM owners x WHERE NOT x.marked_as_deleted AND x.id <> ").bind(owner)
        .sql(" AND LOWER(x.name) = LOWER(").bind(wanted).sql(")) RETURNING toadie_team_id")
        .rows { it.long("toadie_team_id") }.singleOrNull()
}
