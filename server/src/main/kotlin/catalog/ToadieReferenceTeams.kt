package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull

/*
 * The teams that the entity of a `SAME` reference names, each with the owner tied to it, so that the asset can say why no owner
 * follows (`.claude/docs/catalog-model.md` "References to Toadie"). By the id a reference has (`x.toadie_id`): one that no reading
 * has given its entity yet names none. A team is the `_team` entity of exactly its identifier that is still there, the lowest id
 * where there are two, and its owner the one that is not deleted and tied to that id.
 */

/** The most teams one reference says. */
internal const val MAX_TOADIE_REFERENCE_TEAMS = 10

/**
 * The teams of each of [references] (ids of references), by title (else identifier), in one statement in the caller's transaction.
 * A reference that is no `SAME` one, or whose entity is gone or names no team, has no entry.
 */
internal suspend fun toadieTeamsOf(references: Collection<UInt>): Map<UInt, List<ToadieReferenceTeam>> {
    if (references.isEmpty()) return emptyMap()
    return SqlText(
        "SELECT f.reference, f.identifier, f.title, f.team_id IS NOT NULL AS in_toadie, " +
            "o.id AS owner_id, o.key, o.name, o.contact FROM (" +
            "SELECT x.id AS reference, m.team AS identifier, n.title, n.id AS team_id, " +
            "row_number() OVER (PARTITION BY x.id ORDER BY LOWER(COALESCE(n.title, m.team)), m.team) AS place " +
            "FROM asset_toadie_references x JOIN toadie_entities e ON e.id = x.toadie_id AND e.gone_since IS NULL " +
            "JOIN toadie_entity_teams m ON m.entity_id = e.id LEFT JOIN LATERAL (${toadieTeamEntity("m.team")}) n ON TRUE " +
            "WHERE x.kind = '${ToadieReferenceKind.SAME}' AND x.id = ",
    ).bindAnyId(references)
        .sql(") f LEFT JOIN owners o ON o.toadie_team_id = f.team_id AND NOT o.marked_as_deleted ")
        .sql("WHERE f.place <= $MAX_TOADIE_REFERENCE_TEAMS ORDER BY f.reference, f.place")
        .rows { row ->
            val owner = row.textOrNull("key")?.let { OwnerRef(row.id("owner_id"), it, row.text("name"), row.textOrNull("contact")) }
            val team = ToadieReferenceTeam(row.text("identifier"), row.textOrNull("title"), owner, row.bool("in_toadie"))
            row.id("reference") to team
        }
        .groupBy({ it.first }, { it.second })
}
