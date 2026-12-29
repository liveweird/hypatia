package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SharedQuery

/*
 * Which owner a team of Toadie gives an asset (`.claude/docs/catalog-model.md` "Owners"): the one definition, in SQL. Worked out when
 * it is read and never written to `assets.owner_id`, so it takes no history line, no revision and no lock, and it goes by itself with
 * its cause. `ownerInEffect` reads it, after the asset's own hand-set owner and level by level.
 *
 * An asset takes it from its own `SAME` references that have an entity still in Toadie: those entities name exactly one team among
 * them, that team is the `_team` entity still there under that exact identifier, and an owner that is not deleted is tied to it.
 * Only while the connection to Toadie is switched on.
 */

/**
 * The `_team` entity still there that a team name means: its identifier spelled exactly as the SQL [name] yields it (text this
 * codebase wrote), the lowest id of them; the folded names are the index's. `id` and `title`. The one definition for the reads: who a
 * team is (`toadieUsersOf`, `toadieTeamsOf`, which also says why no owner follows) and which owner it gives ([TOADIE_OWNED]), so
 * that the two never differ. The tie takes the same entity by the same rule (`OwnerService`, the write of a tie).
 */
internal fun toadieTeamEntity(name: String): String =
    "SELECT t.id, NULLIF(t.title, '') AS title FROM toadie_entities t WHERE t.gone_since IS NULL " +
        "AND LOWER(t.blueprint) = '_team' AND LOWER(t.identifier) = LOWER($name) " +
        "AND t.blueprint = '_team' AND t.identifier = $name ORDER BY t.id LIMIT 1"

/**
 * The assets that Toadie would give an owner themselves if [said] were all the references there are, at most one row each: `asset_id`,
 * `owner_id` and `team`, the identifier the entities name. [said] is a table or a subquery in parentheses (SQL this codebase wrote)
 * with the `asset_id`, `kind` and `toadie_id` of a reference. The `asset_id` only tells the sets of references apart: a statement
 * that asks about several changes of one asset gives each a number of its own there.
 */
internal fun toadieOwned(said: String): String = "SELECT f.asset_id, o.id AS owner_id, f.team FROM (" +
    "SELECT said.asset_id, min(m.team) AS team FROM toadie_connection c " +
    "JOIN $said said ON said.kind = '${ToadieReferenceKind.SAME}' AND said.toadie_id IS NOT NULL " +
    "JOIN toadie_entities e ON e.id = said.toadie_id AND e.gone_since IS NULL " +
    "JOIN toadie_entity_teams m ON m.entity_id = e.id " +
    "WHERE c.id = 1 AND c.enabled GROUP BY said.asset_id HAVING count(DISTINCT m.team) = 1) f " +
    "CROSS JOIN LATERAL (${toadieTeamEntity("f.team")}) n " +
    "JOIN owners o ON o.toadie_team_id = n.id AND NOT o.marked_as_deleted"

/** [toadieOwned] of the references there are: the owners that Toadie gives. It binds no value, so it can be part of any statement. */
internal val TOADIE_OWNED: String = toadieOwned("asset_toadie_references")

/**
 * What [TOADIE_OWNED] gives, as one object from the asset's id to the owner's, NULL where it gives nothing. A statement that names it
 * gets it at its head, where it runs (`SqlText`), and builds it once however often it asks.
 */
internal val TOADIE_OWNER_MAP = SharedQuery(
    "toadie_owner_map",
    "SELECT jsonb_object_agg(gives.asset_id, gives.owner_id) AS owners FROM ($TOADIE_OWNED) gives",
)

/**
 * The id of the owner that Toadie gives the asset whose id the SQL [id] yields (text this codebase wrote), NULL when it gives none.
 * Each asset is looked up in [TOADIE_OWNER_MAP]: the subquery does not depend on the row. The map is built once for a statement,
 * not once for each place that asks: a query of the language can ask hundreds of times, and a map for each took over a gigabyte
 * (figures: `.claude/docs/catalog-model.md` "Finding by owner"). The text works only in a statement that `SqlText` runs.
 */
internal fun toadieOwnerOf(id: String): String =
    "CAST((SELECT owners FROM ${TOADIE_OWNER_MAP.name}) ->> CAST($id AS text) AS bigint)"
