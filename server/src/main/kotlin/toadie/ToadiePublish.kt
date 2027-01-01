package ch.nokillswit.toadie

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

/*
 * Moving a staged reading into the copy: one transaction that holds the status row from its first statement to its commit
 * (`.claude/docs/persistence.md` "Toadie copy"). Only what differs is written. Teams and relations are compared with `EXCEPT`,
 * which sorts or hashes whatever the planner believes about the tables; the join that then deletes them needs statistics. A
 * publish never writes `suggestions`: an approval locks suggestion rows and then shares the status row, so the other order
 * could deadlock.
 */

/** How a publish ended. */
internal sealed interface ToadiePublished {
    class Done(val idsForgotten: Boolean) : ToadiePublished

    /** Not published: nothing was written. */
    class HeldBack(val problem: ToadieProblem) : ToadiePublished

    data object Overtaken : ToadiePublished
}

internal class ToadiePublisher(private val database: R2dbcDatabase) {
    /**
     * Publishes what [claim] staged, which [reading] read from [address], when the claim is still the last one. A reading from
     * another source or of an older revision is held back unless [accepted] is that very hold and it was recorded before. An
     * accepted one also looks for the references' entities again (`ToadieReferenceIds.kt`), because the ids belonged to what was
     * there before, and begins a new era of ids (`ids_era`), so that an id a waiting suggestion keeps no longer counts. A reading
     * of no entity at all is published like any other: entities that references point at are only marked gone, and the next good
     * reading brings everything back. The copy is current as of when the claim was taken, before Toadie was asked: that is what a
     * reference is compared with, and what an entity is gone since.
     *
     * The ties of owners (`ToadieOwnerTies.kt`) and then the references are written last, so that people who change one of
     * either do not wait for the entities and relations.
     */
    suspend fun publish(
        claim: ToadieClaim,
        reading: ToadieReading,
        address: String,
        accepted: ToadieProblem?,
        next: Long,
    ): ToadiePublished = toadieTransaction(database) {
        val (number, stored) = SqlText("SELECT reading, $TOADIE_STORED_COLUMNS FROM toadie_status WHERE id = 1 FOR UPDATE")
            .rows { it.long("reading") to it.toadieStored() }.single()
        if (number != claim.number) return@toadieTransaction ToadiePublished.Overtaken
        val hold = holdOf(stored, reading, address)
        if (hold != null && !(accepted == hold && stored.heldBack == hold)) {
            return@toadieTransaction ToadiePublished.HeldBack(hold)
        }

        // Staging is filled and emptied within minutes, so what the planner knows of it is about another reading: it then expects
        // no row, and joins the relations to the entities by a nested loop that does not end within the statement timeout.
        SqlText("ANALYZE toadie_staged_entities").execute()
        SqlText("ANALYZE toadie_staged_relations").execute()
        // The copy too: an ANALYZE of autovacuum that came while a reading was being written counted none of it.
        SqlText("ANALYZE toadie_entities, toadie_entity_teams, toadie_relations").execute()
        // Read from the copy as it is, before the reading renames anything.
        val before = if (hold == null) beforeOrdinaryPublish() else beforeAcceptedPublish(claim.number, hold)
        val ties = if (hold == null) emptyList() else tiesBeforeAcceptedPublish()
        writeEntities(claim.number, claim.takenAt)
        // Once more: the copy may have been empty until now, and the references are joined to it.
        SqlText("ANALYZE toadie_entities").execute()
        writeTeams(claim.number)
        writeRelations(claim.number)
        // Owners before references: the order of the locks.
        writeOwnerTies(ties, before.renumbered)
        writeToadieReferences(before)
        // EXCEPT reads the references once whatever the planner believes of them; NOT EXISTS took seconds at thousands on stale statistics.
        SqlText(
            "DELETE FROM toadie_entities e USING (SELECT id FROM toadie_entities WHERE gone_since IS NOT NULL " +
                "EXCEPT SELECT toadie_id FROM asset_toadie_references WHERE toadie_id IS NOT NULL " +
                "EXCEPT SELECT toadie_team_id FROM owners WHERE toadie_team_id IS NOT NULL AND NOT marked_as_deleted) unused " +
                "WHERE e.id = unused.id",
        ).execute()
        SqlText("UPDATE toadie_status SET revision = ").bind(reading.revision)
            .sql(", source_address_sha256 = ").bind(address)
            .sql(", last_success_at = ").bind(claim.takenAt)
            .sql(", next_reading_at = ").bind(next)
            .sql(if (hold == null) "" else ", ids_era = ids_era + 1")
            .sql(", problem = NULL, held_back = NULL, revision_hold_covered = FALSE, claimed_until = NULL, ")
            .sql("entity_count = (SELECT count(*) FROM toadie_entities WHERE gone_since IS NULL) WHERE id = 1")
            .execute()
        deleteStaged("<=", claim.number)
        ToadiePublished.Done(idsForgotten = hold != null)
    }

    /** What stands between this reading and the copy, or null. */
    private fun holdOf(stored: ToadieStored, reading: ToadieReading, address: String): ToadieProblem? = when {
        stored.isOfAnotherSource(address) -> ToadieProblem.SOURCE_IS_ANOTHER
        stored.heldBack == ToadieProblem.REVISION_WENT_BACK -> ToadieProblem.REVISION_WENT_BACK
        stored.revision != null && reading.revision < stored.revision -> ToadieProblem.REVISION_WENT_BACK
        else -> null
    }

    /** Upserts by id, which also brings back one that was gone, and marks what the reading no longer has. */
    private suspend fun writeEntities(reading: Long, now: Long) {
        SqlText(
            "INSERT INTO toadie_entities AS e (id, blueprint, identifier, title) " +
                "SELECT id, blueprint, identifier, title FROM toadie_staged_entities WHERE reading = ",
        ).bind(reading).sql(
            " ON CONFLICT (id) DO UPDATE SET blueprint = excluded.blueprint, identifier = excluded.identifier, " +
                "title = excluded.title, gone_since = NULL " +
                "WHERE e.gone_since IS NOT NULL OR (e.blueprint, e.identifier, e.title) " +
                "IS DISTINCT FROM (excluded.blueprint, excluded.identifier, excluded.title)",
        ).execute()
        SqlText("UPDATE toadie_entities e SET gone_since = ").bind(now)
            .sql(" WHERE e.gone_since IS NULL AND NOT EXISTS (SELECT 1 FROM toadie_staged_entities s WHERE s.reading = ")
            .bind(reading).sql(" AND s.id = e.id)")
            .execute()
    }

    private suspend fun writeTeams(reading: Long) {
        fun wanted() = SqlText(
            "SELECT s.id AS entity_id, u.team FROM toadie_staged_entities s CROSS JOIN LATERAL unnest(s.teams) AS u(team) " +
                "WHERE s.reading = ",
        ).bind(reading)
        SqlText("WITH gone AS (SELECT entity_id, team FROM toadie_entity_teams EXCEPT ").add(wanted())
            .sql(") DELETE FROM toadie_entity_teams t USING gone g WHERE t.entity_id = g.entity_id AND t.team = g.team")
            .execute()
        // EXCEPT also keeps one of a team that an entity has twice.
        SqlText("INSERT INTO toadie_entity_teams (entity_id, team) ").add(wanted())
            .sql(" EXCEPT SELECT entity_id, team FROM toadie_entity_teams")
            .execute()
    }

    /** A target is the entity of this reading with that blueprint and identifier, byte for byte; none gives no relation. */
    private suspend fun writeRelations(reading: Long) {
        fun wanted() = SqlText(
            "SELECT r.from_id, r.relation, t.id AS to_id FROM toadie_staged_relations r " +
                "JOIN toadie_staged_entities t ON t.reading = r.reading AND t.blueprint = r.target_blueprint " +
                "AND t.identifier = r.target_identifier WHERE r.reading = ",
        ).bind(reading)
        SqlText("WITH gone AS (SELECT from_id, relation, to_id FROM toadie_relations EXCEPT ").add(wanted())
            .sql(") DELETE FROM toadie_relations t USING gone g ")
            .sql("WHERE t.from_id = g.from_id AND t.relation = g.relation AND t.to_id = g.to_id")
            .execute()
        SqlText("INSERT INTO toadie_relations (from_id, relation, to_id) ").add(wanted())
            .sql(" EXCEPT SELECT from_id, relation, to_id FROM toadie_relations")
            .execute()
    }
}
