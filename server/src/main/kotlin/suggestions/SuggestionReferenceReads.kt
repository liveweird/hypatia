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
import ch.nokillswit.toadie.TOADIE_IS_READ
import ch.nokillswit.toadie.toadieEntityMeant
import ch.nokillswit.toadie.toadieIsRead

/*
 * What the reads and the condition of a suggestion (`SuggestionReads.kt`) ask about a suggested reference to Toadie. A waiting one
 * keeps the names it was given and, where they meant an entity then, that entity's id (`toadie_id`) with the era of the ids it is one
 * of (`toadie_ids_era`). What it means is worked out here from the copy as it is, every time, and no publish touches the row. Whether
 * the asset says the same already is `SAME_REFERENCE_SQL`, the rule of the references themselves.
 */

/** SQL: what `base_hash` remembers of the entity whose id the SQL [entity] yields: the hash of the empty text for none. */
internal fun entityHash(entity: String): String = "md5(COALESCE(CAST($entity AS text), ''))"

/**
 * SQL: `FROM ... WHERE` of the entity `k` whose id the suggestion [sg] keeps, as the copy has it, only while the copy's ids are of
 * the era it was taken in: an accepted reading (another Toadie, or a restored one) may have given the id to another entity. No row
 * for a suggestion that keeps none.
 */
private fun keptEntity(sg: String): String = "FROM toadie_entities k " +
    "JOIN toadie_status st ON st.id = 1 AND st.ids_era = $sg.toadie_ids_era WHERE k.id = $sg.toadie_id"

/**
 * SQL: the entity that the suggestion [sg] means now, the one definition: the one it keeps the id of while that is there, else the
 * one its names mean. NULL for none, and while Toadie is not read or a reading is held back. `base_hash` judges the result, so an
 * entity that is gone whose name another one took reads as changed.
 */
private fun entityNow(sg: String): String = "CASE WHEN $TOADIE_IS_READ THEN COALESCE(" +
    "(SELECT k.id ${keptEntity(sg)} AND k.gone_since IS NULL AND st.held_back IS NULL), " +
    "${toadieEntityMeant("$sg.toadie_blueprint", "$sg.toadie_identifier")}) END"

/**
 * The suggestion [sg] as the row `w` that [SAME_REFERENCE_SQL] is asked of: the entity it means now and the names that entity has,
 * or, where it means none, the names it was given. The entity is looked up once for a row, however often that names it: without the
 * OFFSET the planner puts the lookup in the place of every mention.
 */
private fun asReference(sg: String): String =
    "(SELECT $sg.asset_id, $sg.toadie_kind AS kind, COALESCE(n.blueprint, $sg.toadie_blueprint) AS blueprint, " +
        "COALESCE(n.identifier, $sg.toadie_identifier) AS identifier, m.entity " +
        "FROM (SELECT ${entityNow(sg)} AS entity OFFSET 0) m LEFT JOIN toadie_entities n ON n.id = m.entity OFFSET 0) w"

/**
 * SQL: the suggestion `sg` keeps an entity that it does not mean any more, as far as the copy can say: that one is gone, and its
 * names mean none or another. While the copy cannot be asked this is false, for then nothing is known.
 */
internal val KEPT_ENTITY_LEFT = "(sg.toadie_id IS NOT NULL AND $TOADIE_COPY_CAN_BE_ASKED " +
    "AND ${entityNow("sg")} IS DISTINCT FROM sg.toadie_id)"

/** SQL: the entity a suggestion `sg` to add a reference means now, which its approval gives the reference; NULL for every other one. */
internal val REFERENCE_ENTITY = "CASE WHEN sg.kind = 'REFERENCE' AND sg.action = 'ADD' THEN ${entityNow("sg")} END"

/**
 * Appended to the joins of `SUGGESTION_JOINS`: `meant`, the `entity` that a suggestion `sg` to add a reference means now and the
 * `blueprint` and `identifier` it goes by, which its approval writes. All NULL for every other suggestion, and `entity` for one that
 * means none.
 */
internal val REFERENCE_MEANT_JOIN = "LEFT JOIN LATERAL (SELECT w.entity, w.blueprint, w.identifier FROM ${asReference("sg")} " +
    "WHERE sg.kind = 'REFERENCE' AND sg.action = 'ADD') meant ON TRUE"

/** SQL: the reference that `sg` would remove is gone. False for every other suggestion. */
internal const val REFERENCE_TO_REMOVE_GONE = "(sg.kind = 'REFERENCE' AND sg.action = 'REMOVE' " +
    "AND NOT EXISTS (SELECT 1 FROM asset_toadie_references gr WHERE gr.id = sg.reference_id))"

/** SQL for a REFERENCE suggestion `sg`: the asset has the reference to add, whatever its note says, or not the one to remove. */
internal val REFERENCE_SAID = """CASE sg.action
        WHEN 'ADD' THEN (SELECT $SAME_REFERENCE_SQL FROM ${asReference("sg")})
        WHEN 'REMOVE' THEN $REFERENCE_TO_REMOVE_GONE
        ELSE FALSE
    END"""

/** SQL: the removal in the event params `j.p` is of the names [blueprint] and [identifier] (SQL), without case. */
private fun removedAs(blueprint: String, identifier: String): String =
    "LOWER(j.p ->> 'blueprint') = LOWER($blueprint) AND LOWER(j.p ->> 'identifier') = LOWER($identifier)"

/**
 * SQL: a reference of the kind that `sg` would add, by the names it was given or by those that the entity it keeps has now, was
 * removed from the asset after `sg` was suggested, so that what somebody took off is not put back in bulk. A removal is in the
 * history under the names its reference was entered by, without case here: those given to `sg`, or, once the entity was renamed,
 * often its new ones. A name the entity had in between is not known and not found. By the history, as `LINK_TOUCHED` in
 * `SuggestionReads.kt`, the same millisecond included.
 *
 * COUPLED TO THE EVENT ENCODING: the params `kind`, `blueprint` and `identifier` are `referenceParams` in
 * `catalog/ToadieReferenceWrites.kt`; `SuggestionReferenceTest` pins it through the real write path.
 */
private val REFERENCE_TAKEN_OFF = """EXISTS (SELECT 1 FROM asset_events ev
        CROSS JOIN LATERAL (SELECT CAST(ev.params AS jsonb) AS p) j
        WHERE ev.asset_id = sg.asset_id AND ev.event_type = 'REFERENCE_REMOVED' AND ev.created_at >= sg.created_at
          AND j.p ->> 'kind' = sg.toadie_kind AND (${removedAs("sg.toadie_blueprint", "sg.toadie_identifier")}
            OR EXISTS (SELECT 1 ${keptEntity("sg")} AND ${removedAs("k.blueprint", "k.identifier")})))"""

/**
 * SQL for a REFERENCE suggestion `sg`: it meant an entity when it was suggested (`base_hash`, [entityHash]) and means another or
 * none now ([entityNow]: a rename alone changes nothing), or the copy can be asked and has none (one suggested while it could not be:
 * an agent that suggests it now is refused), or somebody took such a reference off meanwhile ([REFERENCE_TAKEN_OFF]). Names that
 * meant none then may have come to mean one: that is what a reading does for every reference. A row to add without a base fails
 * closed. A removal names its reference by the id and is never changed; an action a reference does not have fails closed too.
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

/**
 * SQL: the rivals `r` of a suggestion `sg` to add a reference that are about another fact and yet about the same reference, as a
 * `FROM ... WHERE`: every pending one of its asset and kind that means the same entity now, under other names, and has another note,
 * whatever key made it. Approved together they would make one reference and lose a note, so a person decides. No note and an empty
 * one are the same. With the same note they are no rivals and make one reference. Rows of one subject are the first kind's.
 *
 * A row can mean that entity only by keeping its id or by having its names, so only such a one is asked what it means.
 */
internal val REFERENCE_NOTE_RIVALS = """FROM (SELECT w.entity, w.blueprint, w.identifier FROM ${asReference("sg")}
            WHERE sg.kind = 'REFERENCE' AND sg.action = 'ADD' OFFSET 0) mine
        CROSS JOIN suggestions r
        CROSS JOIN LATERAL ${asReference("r")}
        WHERE r.status = 'PENDING' AND r.kind = 'REFERENCE' AND r.action = 'ADD' AND r.asset_id = sg.asset_id
          AND r.toadie_kind = sg.toadie_kind AND r.subject <> sg.subject
          AND COALESCE(r.text_value, '') <> COALESCE(sg.text_value, '')
          AND (r.toadie_id = mine.entity
              OR LOWER(r.toadie_blueprint) = LOWER(mine.blueprint) AND LOWER(r.toadie_identifier) = LOWER(mine.identifier))
          AND w.entity = mine.entity"""

/** What a page says of a suggestion about a reference ([reference], for people) and the names it was [written] with (for its key). */
internal class ReferenceRead(val reference: SuggestedReference, val written: ReferenceNames)

/** The [ReferenceRead] of each of the suggestions [ids] of a page, by the suggestion's id, in one statement. */
internal suspend fun suggestedReferences(ids: Collection<UInt>): Map<UInt, ReferenceRead> {
    if (ids.isEmpty()) return emptyMap()
    val readsToadie = toadieIsRead()
    return SqlText(
        """SELECT sg.id, sg.action, sg.toadie_kind, sg.reference_id,
                  sg.toadie_blueprint AS written_blueprint, sg.toadie_identifier AS written_identifier,
                  CASE WHEN r.id IS NOT NULL THEN r.blueprint WHEN sg.action = 'ADD' THEN w.blueprint
                      ELSE sg.toadie_blueprint END AS blueprint,
                  CASE WHEN r.id IS NOT NULL THEN r.identifier WHEN sg.action = 'ADD' THEN w.identifier
                      ELSE sg.toadie_identifier END AS identifier,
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
        val kind = ToadieReferenceKind.valueOf(it.text("toadie_kind"))
        val written = ReferenceNames(kind, it.text("written_blueprint"), it.text("written_identifier"))
        val blueprint = it.text("blueprint")
        val identifier = it.text("identifier")
        // A removal was given an id and no names.
        val addition = it.text("action") == SuggestionAction.ADD.name
        val renamed = addition && (blueprint != written.blueprint || identifier != written.identifier)
        it.id("id") to ReferenceRead(
            SuggestedReference(
                kind = kind,
                blueprint = blueprint,
                identifier = identifier,
                referenceId = it.idOrNull("reference_id"),
                title = it.textOrNull("title"),
                toadieState = ToadieState.valueOf(it.text("toadie_state")),
                goneSince = it.longOrNull("gone_since"),
                suggestedAs = if (renamed) SuggestedAs(written.blueprint, written.identifier) else null,
            ),
            written,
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
