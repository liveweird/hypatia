package ch.nokillswit.suggestions

import ch.nokillswit.catalog.SAME_REFERENCE_SQL
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.catalog.referenceEntityColumns
import ch.nokillswit.catalog.referenceEntityJoins
import ch.nokillswit.catalog.sameReferenceAmong
import ch.nokillswit.infra.db.SqlText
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
 * SQL: another pending suggestion would add the reference that `sg` would remove, whatever key made it. The reverse needs no asking:
 * while the reference is there, the suggestion to add it is already so.
 */
internal val REFERENCE_HAS_RIVAL = """(sg.kind = 'REFERENCE' AND sg.action = 'REMOVE' AND EXISTS (SELECT 1 FROM suggestions r
        CROSS JOIN LATERAL ${asReference("r")}
        WHERE r.status = 'PENDING' AND r.kind = 'REFERENCE' AND r.action = 'ADD' AND r.asset_id = sg.asset_id
          AND ${sameReferenceAmong("x.id = sg.reference_id")}))"""

/** What [SuggestedReference] says of the suggestions of a page that are about a reference, by the suggestion's id, in one statement. */
internal suspend fun suggestedReferences(ids: Collection<UInt>): Map<UInt, SuggestedReference> {
    if (ids.isEmpty()) return emptyMap()
    val readsToadie = toadieIsRead()
    return SqlText(
        """SELECT sg.id, sg.toadie_kind, sg.toadie_blueprint, sg.toadie_identifier, sg.reference_id,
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
            blueprint = it.text("toadie_blueprint"),
            identifier = it.text("toadie_identifier"),
            referenceId = it.idOrNull("reference_id"),
            title = it.textOrNull("title"),
            toadieState = ToadieState.valueOf(it.text("toadie_state")),
            goneSince = it.longOrNull("gone_since"),
        )
    }.toMap()
}
