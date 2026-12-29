package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.violatesUnique
import ch.nokillswit.toadie.ToadieNotEnabled
import ch.nokillswit.toadie.followToadieTeamName
import ch.nokillswit.toadie.lockOwnersToWrite
import ch.nokillswit.toadie.shareToadieStatusOrGiveUp
import ch.nokillswit.toadie.toadieIsRead
import ch.nokillswit.toadie.toadieTransaction
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val OwnerServiceKey = AttributeKey<OwnerService>("OwnerService")

internal const val TOADIE_TEAM_TAKEN = "Another owner has this team"
internal const val TOADIE_TEAM_INDEX = "uq_owners_toadie_team"
private const val OWNER_NOT_FOUND = "Owner not found"

private const val HELD = "FROM assets a WHERE a.state <> 'DELETED'"

/** Every asset that has one, also in a database that is left out: deleting it would strip what people recorded there. */
private const val HOLDERS = "SELECT count(*) $HELD"

/**
 * What an owner `o` says of its team of Toadie, `e` being the entity its tie names. A set aside tie says what it was set aside with;
 * a tied one whose entity the copy no longer has, nothing.
 */
private const val TEAM_COLUMNS = "COALESCE(o.toadie_team_id, o.toadie_team_last_id) AS team_id, " +
    "COALESCE(e.identifier, o.toadie_team_last_identifier, '') AS team_identifier, " +
    "COALESCE(e.title, o.toadie_team_last_title, '') AS team_title, " +
    "e.id IS NOT NULL AND e.gone_since IS NULL AS team_current, e.gone_since AS team_gone_since"
private const val JOIN_TEAM = "LEFT JOIN toadie_entities e ON e.id = o.toadie_team_id"

/**
 * The owners that are not deleted, all of them whatever [reach]: the list is shared vocabulary. The count shown is the one of the
 * assets a list shows, so a database that is left out (`DamagedRows`) is not counted, nor one that [reach] does not see.
 */
private fun countedOwners(reach: Reach): SqlText {
    val seen = reach.seen("a.database_id") ?: return SqlText(
        "SELECT o.*, $TEAM_COLUMNS, ($HOLDERS AND ${inSoundDatabase("a")} AND a.owner_id = o.id) AS asset_count " +
            "FROM owners o $JOIN_TEAM WHERE NOT o.marked_as_deleted",
    )
    // Counted once for all of them. Counted per entry, a database imported since the last ANALYZE is expected to hold one row
    // and is read whole for every entry.
    return SqlText("WITH held AS MATERIALIZED (SELECT a.owner_id AS id, count(*) AS assets $HELD")
        .sql(" AND a.owner_id IS NOT NULL AND ${inSoundDatabase("a")} AND ").add(seen).sql(" GROUP BY a.owner_id) ")
        .sql("SELECT o.*, $TEAM_COLUMNS, COALESCE(h.assets, 0) AS asset_count FROM owners o LEFT JOIN held h ON h.id = o.id ")
        .sql("$JOIN_TEAM ")
        .sql("WHERE NOT o.marked_as_deleted")
}

/** The statement of [OwnerService.list]. */
internal fun listedOwners(reach: Reach): SqlText = countedOwners(reach).sql(" ORDER BY LOWER(o.name), o.id")

class OwnerService(private val database: R2dbcDatabase) {
    suspend fun list(reach: Reach): List<OwnerResponse> = suspendTransaction(database) {
        listedOwners(reach).rows { it.toOwner() }
    }

    suspend fun read(id: UInt): OwnerResponse? = suspendTransaction(database) {
        countedOwners(Reach.EVERYTHING).sql(" AND o.id = ").bind(id).rows { it.toOwner() }.singleOrNull()
    }

    /** The ids of [keys] among the owners that are not deleted; an unknown key maps to nothing. */
    suspend fun idsByKey(keys: Collection<String>): Map<String, UInt> = suspendTransaction(database) {
        SqlText("SELECT id, key FROM owners WHERE NOT marked_as_deleted AND key = ").bindAnyText(keys)
            .rows { it.text("key") to it.id("id") }.toMap()
    }

    // Two creates at once could both read 499 rows: the lock makes the limit hold.
    suspend fun create(request: OwnerRequest): UInt =
        lockingTransaction(database, "LOCK TABLE owners IN SHARE ROW EXCLUSIVE MODE") {
            val count = Owners.selectAll().where { Owners.markedAsDeleted eq false }.count()
            if (count >= MAX_OWNERS) throw ConflictException("The list already has $MAX_OWNERS owners")
            Owners.insert { it.fill(request) }[Owners.id].value
        }

    /**
     * Replaces the owner; `0` = not found. While it is tied to a team of Toadie, set aside or not, it keeps its name, which is the
     * team's, and the name in [sent] is not judged.
     */
    suspend fun update(id: UInt, sent: OwnerRequest): Int = suspendTransaction(database) {
        val row = lockOwner(id)
        val request = (if (row?.teamId == null) sent else sent.copy(name = row.name)).sanitized()
        validateOwner(request)
        if (row == null) 0 else Owners.update({ Owners.id eq id }) { it.fill(request) }
    }

    /**
     * Deletes an unused owner. `409` while it is tied to a team of Toadie, and while an asset has it: deleting it would silently
     * strip what people recorded.
     */
    suspend fun delete(id: UInt): Int = suspendTransaction(database) {
        val row = lockOwner(id) ?: return@suspendTransaction 0
        if (row.teamId != null) throw OwnerTied()
        val used = SqlText(HOLDERS).sql(" AND a.owner_id = ").bind(id).long()
        if (used > 0) throw ConflictException("The owner is in use by $used assets")
        // Untied by now, so Toadie gives it to nothing: an answer that was about it can never be asked for again.
        removeOwnerKeepsOfToadieOwner(id)
        Owners.update({ Owners.id eq id }) { it[markedAsDeleted] = true }
    }

    /**
     * Ties the owner to the `_team` entity of [identifier] that is in the copy now; the same again changes nothing. The status row is
     * shared before the owner is locked, the order of a publish. `409` while Toadie is not read or a reading is held back, since the
     * copy is then not what a person sees in Toadie.
     */
    suspend fun tie(id: UInt, identifier: String): TeamTie {
        var wanted: Long? = null
        return catchingFailures({ write(id, identifier) { wanted = it } }) { failure ->
            if (!failure.violatesUnique(TOADIE_TEAM_INDEX)) throw failure
            // Another tie of the team committed first. This transaction is over, so its owner is looked up in a new one.
            val other = suspendTransaction(database) { otherOwnerOf(checkNotNull(wanted), id) }
            TeamTie.TakenBy(other ?: throw ToadieTeamTaken())
        }
    }

    /**
     * Gives a tied owner the name of its team, after [tie] and in a transaction of its own: a name that cannot be had must not undo
     * the tie. It never fails; the next reading of Toadie takes what this did not.
     */
    suspend fun takeTeamName(id: UInt) {
        followToadieTeamName(database, id)
    }

    /** The one transaction of [tie]; [found] is told the team before anything is written. */
    private suspend fun write(id: UInt, identifier: String, found: (Long) -> Unit): TeamTie = toadieTransaction(database) {
        shareToadieStatusOrGiveUp()
        val row = lockOwner(id) ?: throw NotFoundException(OWNER_NOT_FOUND)
        requireReadCopy()
        val team = SqlText("SELECT id FROM toadie_entities WHERE gone_since IS NULL AND blueprint = '_team' AND identifier = ")
            .bind(identifier).sql(" ORDER BY id LIMIT 1").rows { it.long("id") }.singleOrNull()
            ?: throw BadRequestException("identifier must be that of a team in Toadie")
        found(team)
        if (row.tiedId == team) return@toadieTransaction TeamTie.Unchanged
        val other = otherOwnerOf(team, id)
        if (other != null) return@toadieTransaction TeamTie.TakenBy(other)
        setTeam(id, team)
        TeamTie.Tied(team, previousTeamId = row.teamId)
    }

    /** The owner that is not deleted and is tied to the team, other than [id]. */
    private suspend fun otherOwnerOf(team: Long, id: UInt): UInt? =
        SqlText("SELECT id FROM owners WHERE toadie_team_id = ").bind(team).sql(" AND NOT marked_as_deleted AND id <> ").bind(id)
            .rows { it.id("id") }.singleOrNull()

    /** Takes the tie off, set aside or not, and says which team it was. `404` where the owner has none. */
    suspend fun untie(id: UInt): Long = toadieTransaction(database) {
        shareToadieStatusOrGiveUp()
        val row = lockOwner(id) ?: throw NotFoundException(OWNER_NOT_FOUND)
        val team = row.teamId ?: throw NotFoundException("The owner is tied to no team")
        setTeam(id, null)
        team
    }

    /** [tiedId] is the team it is tied to; [teamId] that one or the one a set aside tie meant. */
    private class LockedOwner(val name: String, val tiedId: Long?, val teamId: Long?)

    /** The owner that is not deleted, locked until the caller commits; the table first ([lockOwnersToWrite]). */
    private suspend fun lockOwner(id: UInt): LockedOwner? {
        lockOwnersToWrite()
        return SqlText("SELECT name, toadie_team_id, COALESCE(toadie_team_id, toadie_team_last_id) AS team_id FROM owners WHERE id = ")
            .bind(id).sql(" AND NOT marked_as_deleted FOR UPDATE")
            .rows { LockedOwner(it.text("name"), it.longOrNull("toadie_team_id"), it.longOrNull("team_id")) }.singleOrNull()
    }

    private suspend fun requireReadCopy() {
        if (!toadieIsRead()) throw ToadieNotEnabled()
        SqlText("SELECT held_back IS NOT NULL AS held FROM toadie_status WHERE id = 1 AND last_success_at IS NOT NULL")
            .rows { it.bool("held") }.singleOrNull()
            .let { held ->
                if (held == null) throw ToadieNotReady("Toadie has not been read yet")
                if (held) throw ToadieNotReady("A reading of Toadie is held back")
            }
    }

    private suspend fun setTeam(id: UInt, team: Long?) {
        Owners.update({ Owners.id eq id }) {
            it[toadieTeamId] = team
            it[toadieTeamLastId] = null
            it[toadieTeamLastIdentifier] = null
            it[toadieTeamLastTitle] = null
        }
    }

    private fun UpdateBuilder<*>.fill(request: OwnerRequest) {
        this[Owners.key] = request.key
        this[Owners.name] = request.name
        this[Owners.contact] = request.contact
        this[Owners.description] = request.description
    }
}

private fun Row.toOwner() = OwnerResponse(
    id = id("id"),
    key = text("key"),
    name = text("name"),
    contact = textOrNull("contact"),
    description = textOrNull("description"),
    assetCount = long("asset_count"),
    toadieTeam = toToadieTeam(),
)

private fun Row.toToadieTeam(): OwnerToadieTeam? {
    if (longOrNull("team_id") == null) return null
    val current = bool("team_current")
    val state = if (current) ToadieTeamState.CURRENT else ToadieTeamState.GONE
    val title = text("team_title")
    val nameFollows = !current || ownerNameFrom(title) == text("name")
    return OwnerToadieTeam(text("team_identifier"), title, state, longOrNull("team_gone_since"), nameFollows)
}

/** How a tie ended: made, there already, or refused because another owner has the team. */
sealed interface TeamTie {
    /** [previousTeamId]: the team the owner was tied to, or set aside from, until now. */
    class Tied(val teamId: Long, val previousTeamId: Long?) : TeamTie

    data object Unchanged : TeamTie

    class TakenBy(val ownerId: UInt) : TeamTie
}
