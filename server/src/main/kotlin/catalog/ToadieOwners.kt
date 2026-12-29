package ch.nokillswit.catalog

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
 * The `_team` entity still there that the team `f.team` names, spelled exactly; the folded names are the index's. The lowest id of
 * them, which is the one a tie takes, so that an asset never has two.
 */
private const val TEAM_ENTITY = "SELECT t.id FROM toadie_entities t WHERE t.gone_since IS NULL " +
    "AND LOWER(t.blueprint) = '_team' AND LOWER(t.identifier) = LOWER(f.team) " +
    "AND t.blueprint = '_team' AND t.identifier = f.team ORDER BY t.id LIMIT 1"

/**
 * The assets that Toadie gives an owner themselves, at most one row each: `asset_id`, `owner_id` and `team`, the identifier the
 * entities name. It binds no value, so it can be part of any statement.
 */
internal val TOADIE_OWNED: String = "SELECT f.asset_id, o.id AS owner_id, f.team FROM (" +
    "SELECT said.asset_id, min(m.team) AS team FROM toadie_connection c " +
    "JOIN asset_toadie_references said ON said.kind = '${ToadieReferenceKind.SAME}' AND said.toadie_id IS NOT NULL " +
    "JOIN toadie_entities e ON e.id = said.toadie_id AND e.gone_since IS NULL " +
    "JOIN toadie_entity_teams m ON m.entity_id = e.id " +
    "WHERE c.id = 1 AND c.enabled GROUP BY said.asset_id HAVING count(DISTINCT m.team) = 1) f " +
    "CROSS JOIN LATERAL ($TEAM_ENTITY) n " +
    "JOIN owners o ON o.toadie_team_id = n.id AND NOT o.marked_as_deleted"

/**
 * The id of the owner that Toadie gives the asset whose id the SQL [id] yields (text this codebase wrote), NULL when it gives none.
 * [TOADIE_OWNED] is read whole, once for a statement however many assets are tested, into an object that each asset is looked up in:
 * the subquery does not depend on the row. A lookup of its own for every asset costs several times as much, and without Toadie
 * the object is NULL and nothing is looked up (figures: `.claude/docs/catalog-model.md` "Finding by owner").
 */
internal fun toadieOwnerOf(id: String): String =
    "CAST((SELECT jsonb_object_agg(gives.asset_id, gives.owner_id) FROM ($TOADIE_OWNED) gives) ->> CAST($id AS text) AS bigint)"
