package ch.nokillswit.catalog

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull

/*
 * How the references to Toadie are read through Hypatia's copy of it (`.claude/docs/catalog-model.md` "References to Toadie"). A
 * reference goes by the names of the entity it was found to mean (`toadie/ToadieReferenceIds.kt`), by the last ones Hypatia knew
 * while it is set aside, and by those a person typed while it was never found: the same names whether or not the server still
 * reads Toadie, since a typed name may by now be another entity's. Only where it reads it does it also say what became of the
 * entity. `x` is `asset_toadie_references` and `e` the entity its id names, throughout.
 */

private const val JOIN_ENTITY = " LEFT JOIN toadie_entities e ON e.id = x.toadie_id"

/** Whether the reference `x` is not newer than the copy, which may then say what its typed names mean. */
private const val COPY_HAS_SEEN = "x.created_at <= (SELECT last_success_at FROM toadie_status WHERE id = 1)"

/** The reference's entity while it was never found: the one still there that its typed names find (exact spelling, lowest id). */
private const val JOIN_NAMESAKE = " LEFT JOIN LATERAL (SELECT p.id, p.blueprint, p.identifier, p.title FROM toadie_entities p " +
    "WHERE x.toadie_id IS NULL AND x.toadie_last_id IS NULL AND $COPY_HAS_SEEN AND p.gone_since IS NULL " +
    "AND LOWER(p.blueprint) = LOWER(x.blueprint) AND LOWER(p.identifier) = LOWER(x.identifier) " +
    "ORDER BY (p.blueprint = x.blueprint AND p.identifier = x.identifier) DESC, p.id LIMIT 1) n ON TRUE"

/** The [part] (`blueprint` or `identifier`) that the reference `x` goes by where its typed names are not looked up. */
private fun currentName(part: String) = "COALESCE(e.$part, x.toadie_last_$part, x.$part)"

/** The joins that [referenceEntityColumns] reads, after `asset_toadie_references x`. */
internal fun referenceEntityJoins(readsToadie: Boolean): String = JOIN_ENTITY + if (readsToadie) JOIN_NAMESAKE else ""

/**
 * `blueprint`, `identifier`, `title`, `toadie_state` and `gone_since` of a reference, and `entity_id`: Toadie's id of the entity
 * it means, where Toadie is read.
 */
internal fun referenceEntityColumns(readsToadie: Boolean): String {
    if (!readsToadie) {
        return "${currentName("blueprint")} AS blueprint, ${currentName("identifier")} AS identifier, NULL::text AS title, " +
            "'${ToadieState.NOT_READ}' AS toadie_state, NULL::bigint AS gone_since, NULL::bigint AS entity_id"
    }
    fun name(part: String) = "COALESCE(e.$part, n.$part, x.toadie_last_$part, x.$part) AS $part"
    return "${name("blueprint")}, ${name("identifier")}, NULLIF(COALESCE(e.title, n.title, x.toadie_last_title), '') AS title, " +
        "CASE WHEN x.toadie_last_id IS NOT NULL THEN '${ToadieState.GONE}' " +
        "WHEN x.toadie_id IS NOT NULL THEN CASE WHEN e.id IS NOT NULL AND e.gone_since IS NULL " +
        "THEN '${ToadieState.CURRENT}' ELSE '${ToadieState.GONE}' END " +
        "WHEN n.id IS NOT NULL THEN '${ToadieState.CURRENT}' " +
        "WHEN $COPY_HAS_SEEN THEN '${ToadieState.UNKNOWN}' ELSE '${ToadieState.NOT_READ}' END AS toadie_state, e.gone_since, " +
        "COALESCE(x.toadie_id, n.id) AS entity_id"
}

/** The blueprint that a reference goes by, whether or not Toadie is read: its FROM list needs [QUERY_ENTITY_JOIN]. */
internal val CURRENT_BLUEPRINT_SQL = currentName("blueprint")

/** The text of a reference in the query language by the names it goes by: its FROM list needs [QUERY_ENTITY_JOIN]. */
internal val QUERY_ITEM_SQL = "${currentName("blueprint")} || ' ' || ${currentName("identifier")}"

internal const val QUERY_ENTITY_JOIN = JOIN_ENTITY

/**
 * A reference whose entity is gone, while an entity that is still there has its name: whoever asks for that name asks for the one
 * that is there, not for this one.
 */
internal val NAME_TAKEN_SQL = "COALESCE(x.toadie_id, x.toadie_last_id) IS NOT NULL AND (e.id IS NULL OR e.gone_since IS NOT NULL) " +
    "AND EXISTS (SELECT 1 FROM toadie_entities p WHERE p.gone_since IS NULL " +
    "AND LOWER(p.blueprint) = LOWER(${currentName("blueprint")}) AND LOWER(p.identifier) = LOWER(${currentName("identifier")}))"

/** `LOWER(<columns>) = LOWER(<names>)` for a blueprint and an identifier, which the indexes on those expressions serve. */
private fun SqlText.named(table: String, blueprint: String, identifier: String, prefix: String = ""): SqlText =
    sql("LOWER($table.${prefix}blueprint) = LOWER(").bind(blueprint).sql(") AND LOWER($table.${prefix}identifier) = LOWER(")
        .bind(identifier).sql(")")

/**
 * The ids of the references that a lookup of an entity by its names is about: those found to mean the entity that is there under
 * them (the exact spelling first, then the lowest id), those never found whose typed names they are, and, only while no entity that
 * is there has them, the gone and set aside ones that go by them. One branch for each way a reference can have a name, so that each
 * is served by an index.
 */
internal fun referencesNamed(blueprint: String, identifier: String): SqlText =
    SqlText("WITH there AS (SELECT p.id FROM toadie_entities p WHERE p.gone_since IS NULL AND ")
        .named("p", blueprint, identifier)
        .sql(" ORDER BY (p.blueprint = ").bind(blueprint).sql(" AND p.identifier = ").bind(identifier).sql(") DESC, p.id LIMIT 1")
        .sql(") SELECT x.id FROM asset_toadie_references x WHERE x.toadie_id IN (SELECT id FROM there)")
        .sql(" UNION ALL SELECT x.id FROM asset_toadie_references x WHERE x.toadie_id IS NULL AND x.toadie_last_id IS NULL AND ")
        .named("x", blueprint, identifier)
        .sql(" UNION ALL SELECT g.id FROM (")
        // Gone, and the copy still has the entity.
        .sql("SELECT x.id FROM toadie_entities e JOIN asset_toadie_references x ON x.toadie_id = e.id ")
        .sql("WHERE e.gone_since IS NOT NULL AND ").named("e", blueprint, identifier)
        // Found, and the copy does not have the entity: only the typed names are left.
        .sql(" UNION ALL SELECT x.id FROM asset_toadie_references x WHERE x.toadie_id IS NOT NULL AND ")
        .named("x", blueprint, identifier)
        .sql(" AND NOT EXISTS (SELECT 1 FROM toadie_entities e WHERE e.id = x.toadie_id)")
        .sql(" UNION ALL SELECT x.id FROM asset_toadie_references x WHERE x.toadie_last_id IS NOT NULL AND ")
        .named("x", blueprint, identifier, "toadie_last_")
        .sql(") g WHERE NOT EXISTS (SELECT 1 FROM there)")

/** What the copy knows of the entity of these names, in the caller's transaction. */
internal suspend fun entityState(blueprint: String, identifier: String, readsToadie: Boolean): ToadieEntityState {
    fun unknown(state: ToadieState) = ToadieEntityState(blueprint, identifier, null, state, null)
    if (!readsToadie) return unknown(ToadieState.NOT_READ)
    val found = SqlText(
        "SELECT e.blueprint, e.identifier, NULLIF(e.title, '') AS title, e.gone_since FROM toadie_entities e WHERE ",
    ).named("e", blueprint, identifier)
        // One that is there first (NULL sorts first under DESC), else the one that went last.
        .sql(" ORDER BY e.gone_since DESC, (e.blueprint = ").bind(blueprint).sql(" AND e.identifier = ").bind(identifier)
        .sql(") DESC, e.id LIMIT 1")
        .rows {
            val gone = it.longOrNull("gone_since")
            val state = if (gone == null) ToadieState.CURRENT else ToadieState.GONE
            ToadieEntityState(it.text("blueprint"), it.text("identifier"), it.textOrNull("title"), state, gone)
        }.singleOrNull()
    if (found != null) return found
    val read = SqlText("SELECT id FROM toadie_status WHERE id = 1 AND last_success_at IS NOT NULL").rows { true }.isNotEmpty()
    return unknown(if (read) ToadieState.UNKNOWN else ToadieState.NOT_READ)
}
