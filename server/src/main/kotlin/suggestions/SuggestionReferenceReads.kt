package ch.nokillswit.suggestions

import ch.nokillswit.catalog.SAME_REFERENCE_SQL
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.catalog.referenceEntityColumns
import ch.nokillswit.catalog.referenceEntityJoins
import ch.nokillswit.catalog.sameReferenceAmong
import ch.nokillswit.catalog.toadieOwned
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.toadie.TOADIE_COPY_CAN_BE_ASKED
import ch.nokillswit.toadie.toadieEntityNow
import ch.nokillswit.toadie.toadieIsRead

/*
 * What the reads and the condition of a suggestion (`SuggestionReads.kt`) ask about a suggested reference to Toadie. A waiting one is
 * words: which entity they mean is worked out here from the copy as it is, every time, and no publish touches the row. Whether the
 * asset says the same already is `SAME_REFERENCE_SQL`, the rule of the references themselves.
 */

/** SQL: what `base_hash` remembers of the entity whose id the SQL [entity] yields: the hash of the empty text for none. */
internal fun entityHash(entity: String): String = "md5(COALESCE(CAST($entity AS text), ''))"

/** SQL: the entity the names of the suggestion [sg] mean now: NULL for none, and while Toadie is not read or a reading is held back. */
private fun entityNow(sg: String): String = toadieEntityNow("$sg.toadie_blueprint", "$sg.toadie_identifier")

/**
 * The suggestion [sg] as the row `w` that [SAME_REFERENCE_SQL] is asked of. The entity is looked up once for a row, however often
 * that names it: without the OFFSET the planner puts the lookup in the place of every mention.
 */
private fun asReference(sg: String): String =
    "(SELECT $sg.asset_id, $sg.toadie_kind AS kind, $sg.toadie_blueprint AS blueprint, $sg.toadie_identifier AS identifier, " +
        "${entityNow(sg)} AS entity OFFSET 0) w"

/** SQL: the entity a suggestion `sg` to add a reference means now, which its approval gives the reference; NULL for every other one. */
internal val REFERENCE_ENTITY = "CASE WHEN sg.kind = 'REFERENCE' AND sg.action = 'ADD' THEN ${entityNow("sg")} END"

/** SQL: the reference that `sg` would remove is gone. False for every other suggestion. */
internal const val REFERENCE_TO_REMOVE_GONE = "(sg.kind = 'REFERENCE' AND sg.action = 'REMOVE' " +
    "AND NOT EXISTS (SELECT 1 FROM asset_toadie_references gr WHERE gr.id = sg.reference_id))"

/** SQL for a REFERENCE suggestion `sg`: the asset has the reference to add, whatever its note says, or not the one to remove. */
internal val REFERENCE_SAID = """CASE sg.action
        WHEN 'ADD' THEN (SELECT $SAME_REFERENCE_SQL FROM ${asReference("sg")})
        WHEN 'REMOVE' THEN $REFERENCE_TO_REMOVE_GONE
        ELSE FALSE
    END"""

/**
 * SQL: a reference of the kind and the names that `sg` would add was removed from the asset after `sg` was suggested, so that what
 * somebody took off is not put back in bulk. The names are those it was entered by, without case. By the history, as `LINK_TOUCHED`
 * in `SuggestionReads.kt`, the same millisecond included.
 *
 * COUPLED TO THE EVENT ENCODING: the params `kind`, `blueprint` and `identifier` are `referenceParams` in
 * `catalog/ToadieReferenceWrites.kt`; `SuggestionReferenceTest` pins it through the real write path.
 */
private const val REFERENCE_TAKEN_OFF = """EXISTS (SELECT 1 FROM asset_events ev
        CROSS JOIN LATERAL (SELECT CAST(ev.params AS jsonb) AS p) j
        WHERE ev.asset_id = sg.asset_id AND ev.event_type = 'REFERENCE_REMOVED' AND ev.created_at >= sg.created_at
          AND j.p ->> 'kind' = sg.toadie_kind AND LOWER(j.p ->> 'blueprint') = LOWER(sg.toadie_blueprint)
          AND LOWER(j.p ->> 'identifier') = LOWER(sg.toadie_identifier))"""

/**
 * SQL for a REFERENCE suggestion `sg`: its names meant an entity when it was suggested (`base_hash`, [entityHash]) and mean another
 * or none now, or the copy can be asked and has none (one suggested while it could not be: an agent that suggests it now is refused),
 * or somebody took such a reference off meanwhile ([REFERENCE_TAKEN_OFF]). Names that meant none then may have come to mean one:
 * that is what a reading does for every reference. A row to add without a base fails closed. A removal names its reference by the id
 * and is never changed; an action a reference does not have fails closed too.
 */
internal val REFERENCE_CHANGED = """CASE sg.action
        WHEN 'ADD' THEN sg.base_hash IS NULL OR $REFERENCE_TAKEN_OFF OR (SELECT
            (sg.base_hash <> md5('') AND sg.base_hash <> ${entityHash("w.entity")}) OR (w.entity IS NULL AND $TOADIE_COPY_CAN_BE_ASKED)
            FROM ${asReference("sg")})
        WHEN 'REMOVE' THEN FALSE
        ELSE TRUE
    END"""

/**
 * SQL: the rivals `r` of a suggestion `sg` to remove a reference, as a `FROM ... WHERE`: every pending one that would add that very
 * reference, whatever key made it. The reverse needs no asking: while the reference is there, the suggestion to add it is already so.
 */
internal val REFERENCE_RIVALS = """FROM suggestions r
        CROSS JOIN LATERAL ${asReference("r")}
        WHERE sg.kind = 'REFERENCE' AND sg.action = 'REMOVE'
          AND r.status = 'PENDING' AND r.kind = 'REFERENCE' AND r.action = 'ADD' AND r.asset_id = sg.asset_id
          AND ${sameReferenceAmong("x.id = sg.reference_id")}"""

/** What [SuggestedReference] says of the suggestions of a page that are about a reference, by the suggestion's id, in one statement. */
internal suspend fun suggestedReferences(ids: Collection<UInt>): Map<UInt, SuggestedReference> {
    if (ids.isEmpty()) return emptyMap()
    val readsToadie = toadieIsRead()
    return SqlText(
        """SELECT sg.id, sg.toadie_kind, sg.reference_id,
                  CASE WHEN r.id IS NOT NULL THEN r.blueprint ELSE sg.toadie_blueprint END AS blueprint,
                  CASE WHEN r.id IS NOT NULL THEN r.identifier ELSE sg.toadie_identifier END AS identifier,
                  CASE WHEN r.id IS NOT NULL THEN r.title ELSE NULLIF(m.title, '') END AS title,
                  CASE WHEN r.id IS NOT NULL THEN r.toadie_state WHEN m.id IS NOT NULL THEN '${ToadieState.CURRENT}'
                      WHEN $TOADIE_COPY_CAN_BE_ASKED THEN '${ToadieState.UNKNOWN}' ELSE '${ToadieState.NOT_READ}' END AS toadie_state,
                  r.gone_since
             FROM suggestions sg
             LEFT JOIN LATERAL (SELECT x.id, ${referenceEntityColumns(readsToadie)} FROM asset_toadie_references x
                 ${referenceEntityJoins(readsToadie)} WHERE x.id = sg.reference_id) r ON TRUE
             CROSS JOIN LATERAL ${asReference("sg")}
             LEFT JOIN toadie_entities m ON m.id = w.entity
            WHERE sg.id = """,
    ).bindAnyId(ids).rows {
        it.id("id") to SuggestedReference(
            kind = ToadieReferenceKind.valueOf(it.text("toadie_kind")),
            blueprint = it.text("blueprint"),
            identifier = it.text("identifier"),
            referenceId = it.idOrNull("reference_id"),
            title = it.textOrNull("title"),
            toadieState = ToadieState.valueOf(it.text("toadie_state")),
            goneSince = it.longOrNull("gone_since"),
        )
    }.toMap()
}

/** Approving one of these changes nothing or is refused whatever the person says, so there is no owner it would give or take. */
private val WITHOUT_EFFECT = setOf(SuggestionCondition.ALREADY_SO, SuggestionCondition.ASSET_REMOVED)

/**
 * [rows] with `ownerEffect` set on each pending one about a `SAME` reference whose approval would change the owner that Toadie gives
 * its asset. In the caller's transaction: no statement when no row can, else one. For people only, like `markNarrowedKeys`.
 */
internal suspend fun markOwnerEffects(rows: List<SuggestionResponse>): List<SuggestionResponse> {
    val asked = rows.filter {
        it.status == SuggestionStatus.PENDING && it.reference?.kind == ToadieReferenceKind.SAME && it.condition !in WITHOUT_EFFECT
    }.map { it.id }
    if (asked.isEmpty()) return rows
    val effects = ownerEffects(asked)
    return rows.map { row -> effects[row.id]?.let { row.copy(reference = row.reference?.copy(ownerEffect = it)) } ?: row }
}

/**
 * The owner that Toadie gives the asset of each of the suggestions [ids] now and after that suggestion alone, by the suggestion's id;
 * those that change nothing are left out. [toadieOwned] tells sets of references apart by a number, so each suggestion has two there:
 * twice its id for the references as they are, and one more for those with the change.
 */
private suspend fun ownerEffects(ids: Collection<UInt>): Map<UInt, ToadieOwnerEffect> {
    val said = "(SELECT 2 * q.id + v.changed AS asset_id, r.kind, r.toadie_id FROM asked q CROSS JOIN (VALUES (0), (1)) AS v(changed) " +
        "JOIN asset_toadie_references r ON r.asset_id = q.asset_id AND (v.changed = 0 OR r.id IS DISTINCT FROM q.reference_id) " +
        "UNION ALL SELECT 2 * q.id + 1, q.toadie_kind, q.entity FROM asked q WHERE q.entity IS NOT NULL)"
    val owners = SqlText(
        "WITH asked AS MATERIALIZED (SELECT sg.id, sg.asset_id, sg.toadie_kind, sg.reference_id, $REFERENCE_ENTITY AS entity " +
            "FROM suggestions sg WHERE sg.id = ",
    ).bindAnyId(ids).sql(
        ") SELECT g.asset_id / 2 AS suggestion, g.asset_id % 2 = 1 AS changed, o.id AS o_id, o.key AS o_key, o.name AS o_name, " +
            "o.contact AS o_contact FROM (${toadieOwned(said)}) g JOIN owners o ON o.id = g.owner_id",
    ).rows { (it.id("suggestion") to it.bool("changed")) to it.ownerRef("o") }.toMap()
    return ids.associateWith { ToadieOwnerEffect(owners[it to false], owners[it to true]) }
        .filterValues { it.toadieOwnerNow?.id != it.toadieOwnerThen?.id }
}
