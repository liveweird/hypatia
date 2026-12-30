package ch.nokillswit.suggestions

import ch.nokillswit.catalog.ASSET_WITH_PARENTS
import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.BY_PATH
import ch.nokillswit.catalog.BY_PATH_DESC
import ch.nokillswit.catalog.ClassificationRef
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TOADIE_OWNED
import ch.nokillswit.catalog.assetRefs
import ch.nokillswit.catalog.inSoundDatabase
import ch.nokillswit.catalog.page
import ch.nokillswit.catalog.toClassificationRef
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import io.r2dbc.spi.Row

/*
 * The reads of the suggestions table, all in the caller's transaction. A list first picks the ids of its page, then reads those rows
 * with everything the response needs, so what costs something per row (the condition, the references) is paid for one page only.
 */

/**
 * What a suggestion is read with, appended to a FROM that starts at `assets a` (a plain `FROM assets a` or [ASSET_WITH_PARENTS]):
 * `sg` the suggestion about `a`, `ta` the other end of a link, `c` the classification, `so` the owner suggested (whether or not it
 * is deleted). [SUGGESTION_CONDITION] needs exactly these.
 */
internal const val SUGGESTION_JOINS =
    "JOIN suggestions sg ON sg.asset_id = a.id " +
        "LEFT JOIN assets ta ON ta.id = sg.target_id " +
        "LEFT JOIN classifications c ON c.id = sg.classification_id " +
        "LEFT JOIN owners so ON so.id = sg.owner_id"

/**
 * Whether the catalog already says what the suggestion `sg` would make it say. A classification is judged by the asset's OWN marks,
 * never by those it inherits, and an owner by the asset's OWN owner (`a.owner_id`), never the inherited one; a NULL on both sides is
 * the same ("it has none" and "take it away"), hence IS NOT DISTINCT FROM. A link to add is already so when the edge (kind, source,
 * target) is there, whoever entered or declared
 * it and whatever its note or transformation say: a suggestion to add never changes a link that exists. A link to remove is already
 * so when the link (by its id, which is never used again) is gone; a correction when the link has the note and the transformation the
 * row carries (a correction of a link that is gone is `LINK_GONE`, which is judged first). A reference to Toadie: [REFERENCE_SAID].
 * Every action of a link and of a reference is named: an `ELSE` would read a new one as one of them.
 */
private val SAYS_ALREADY = """CASE sg.kind
    WHEN 'DESCRIPTION' THEN a.description IS NOT DISTINCT FROM sg.text_value
    WHEN 'ORIGIN_NOTE' THEN a.origin_note IS NOT DISTINCT FROM sg.text_value
    WHEN 'ORIGIN' THEN a.origin IS NOT DISTINCT FROM sg.origin
    WHEN 'OWNER' THEN a.owner_id IS NOT DISTINCT FROM sg.owner_id
    WHEN 'CLASSIFICATION' THEN EXISTS (SELECT 1 FROM asset_classifications ac
        WHERE ac.asset_id = sg.asset_id AND ac.classification_id = sg.classification_id) = (sg.action = 'ADD')
    WHEN 'LINK' THEN CASE sg.action
        WHEN 'ADD' THEN EXISTS (SELECT 1 FROM asset_links al
            WHERE al.kind = sg.link_kind AND al.source_id = sg.asset_id AND al.target_id = sg.target_id)
        WHEN 'REMOVE' THEN NOT EXISTS (SELECT 1 FROM asset_links al WHERE al.id = sg.link_id)
        WHEN 'CHANGE' THEN EXISTS (SELECT 1 FROM asset_links al WHERE al.id = sg.link_id
            AND al.note IS NOT DISTINCT FROM sg.text_value AND al.transformation IS NOT DISTINCT FROM sg.transformation)
        ELSE FALSE
    END
    WHEN 'REFERENCE' THEN $REFERENCE_SAID
    ELSE FALSE
END"""

/**
 * Somebody gave or took THIS classification after `sg` was suggested, even if it is now as it
 * was: the asset's history has a `METADATA_CHANGED` event, at or after `sg.created_at`, whose `classifications.added` or
 * `classifications.removed` names the classification's key. So a REMOVE that somebody undid is not carried out in bulk, nor an ADD
 * that somebody took off. A change of ANOTHER classification does not count. An event that names `classifications` among its changed
 * fields but lists neither (the lists are withheld when they are long) counts as touching it: fail closed.
 *
 * COUPLED TO THE EVENT ENCODING: the param names and the comma-joined keys are `encodeChanges` in `infra/db/EventChanges.kt` (field
 * `classifications`, written by `MetadataWrites.kt`), a classification key never contains a comma (`KEY_PATTERN`), and the name-only
 * rule is `listChange`. `SuggestionApprovalTest` pins this through the real edit path, so a change of the encoding fails there.
 * Uses `idx_asset_events_asset (asset_id, created_at DESC)`. The two text tests before the JSON ones are a cheap superset (the key is
 * in the text, or neither list is) that keeps the JSON parse to the few events that can matter: with them, an asset with a long history
 * costs a text scan per event, not a parse.
 */
private const val CLASSIFICATION_TOUCHED = """sg.kind = 'CLASSIFICATION' AND EXISTS (
    SELECT 1 FROM asset_events ev CROSS JOIN LATERAL (SELECT CAST(ev.params AS jsonb) AS p) j
    WHERE ev.asset_id = sg.asset_id AND ev.event_type = 'METADATA_CHANGED' AND ev.created_at >= sg.created_at
      AND (position(c.key IN ev.params) > 0
        OR (ev.params NOT LIKE '%"classifications.added"%' AND ev.params NOT LIKE '%"classifications.removed"%'))
      AND 'classifications' = ANY(string_to_array(j.p ->> 'changed', ','))
      AND ((j.p ->> 'classifications.added') IS NULL AND (j.p ->> 'classifications.removed') IS NULL
        OR c.key = ANY(string_to_array(concat_ws(',', j.p ->> 'classifications.added', j.p ->> 'classifications.removed'), ',')))
)"""

/**
 * The database has declared, at or after `sg.created_at`, the edge of the link that `sg` would remove (a `DATABASE` link), so that
 * taking the person's link away would not make the edge go. Of a column's link an import writes its history on the table, so no event
 * of the asset tells it: [LINK_TOUCHED] and [CONDITION_STAMP] ask the links.
 */
private const val DECLARED_SINCE = """(sg.kind = 'LINK' AND sg.action = 'REMOVE' AND EXISTS (SELECT 1 FROM asset_links dl
    WHERE dl.provenance = 'DATABASE' AND dl.kind = sg.link_kind AND dl.source_id = sg.asset_id AND dl.target_id = sg.target_id
      AND dl.created_at >= sg.created_at))"""

/**
 * Somebody did something to this very link after `sg` was suggested, even if it is as it was now: the history of the link's source
 * (`direction` OUT) has a `LINK_ADDED`, `LINK_REMOVED` or `LINK_CHANGED` event, at or after `sg.created_at`, for the same kind and
 * the same other end (`otherId`). So an addition that somebody made and took back again is not carried out in bulk, and a removal
 * of a link whose note or transformation somebody changed (the agent judged another link) is not either. For
 * a removal also: the database declared the same edge since ([DECLARED_SINCE]). Fail closed, as [CLASSIFICATION_TOUCHED]: the same
 * millisecond counts.
 * A correction is not judged by the history but by what its link says, and a removal by both ([LINK_REWRITTEN]).
 *
 * COUPLED TO THE EVENT ENCODING: the params `kind`, `direction` and `otherId` are `linkEventParams` in `catalog/LinkService.kt`, the
 * events are written by `recordLink` in `catalog/LinkWrites.kt`, and `SuggestionLinkTest` pins both through the real write path. An
 * import that removes a link a database declared leaves no event; none is needed, because a database's link is never suggested.
 * The first text test is a cheap superset of the JSON ones, as in [CLASSIFICATION_TOUCHED]: the other end's id as the encoding writes
 * it (`"otherId":"<id>"`, a string, no space, from `encodeParams` of `infra/db/JsonParams.kt`) must be in the text, which keeps the
 * parse to the few events of this edge (about ten times faster on an asset with a long history). It is coupled to the same
 * encoding, so a change of it (the quoting of the id, a space after the colon) turns every link suggestion into one that is never
 * changed since: `SuggestionLinkTest` ("a link added and taken back ...") fails then.
 */
private const val LINK_TOUCHED = """sg.kind = 'LINK' AND sg.action <> 'CHANGE' AND (
    EXISTS (SELECT 1 FROM asset_events ev CROSS JOIN LATERAL (SELECT CAST(ev.params AS jsonb) AS p) j
        WHERE ev.asset_id = sg.asset_id AND ev.event_type IN ('LINK_ADDED', 'LINK_REMOVED', 'LINK_CHANGED')
          AND ev.created_at >= sg.created_at AND position('"otherId":"' || sg.target_id || '"' IN ev.params) > 0
          AND j.p ->> 'direction' = 'OUT' AND j.p ->> 'kind' = sg.link_kind
          AND j.p ->> 'otherId' = CAST(sg.target_id AS text))
    OR $DECLARED_SINCE)"""

/**
 * What the link [link] says, as one hash: of the note and the transformation together, as a JSON array, so that no note and an
 * empty one, and where the one ends and the other starts, are told apart. `md5` is PostgreSQL's own, as for a text.
 */
internal fun linkContentHash(link: String): String = "md5(CAST(jsonb_build_array($link.note, $link.transformation) AS text))"

/**
 * The link `sg` would correct or remove no longer says what it said when it was read for it (`base_hash`, [linkContentHash]),
 * judged as a text is: by content and not by a date, so neither an edit that was not committed at that reading nor the clocks of two
 * instances can hide one. A correction without a base counts as changed (fails closed); a removal without one, as stored before
 * removals remembered it, is judged by the history alone ([LINK_TOUCHED], which judges every removal too).
 */
private val LINK_REWRITTEN = """sg.kind = 'LINK' AND (
    (sg.action = 'CHANGE' AND NOT EXISTS (SELECT 1 FROM asset_links cl
        WHERE cl.id = sg.link_id AND ${linkContentHash("cl")} = sg.base_hash))
    OR (sg.action = 'REMOVE' AND EXISTS (SELECT 1 FROM asset_links cl
        WHERE cl.id = sg.link_id AND ${linkContentHash("cl")} <> sg.base_hash)))"""

/**
 * Whether what `sg` would change is no longer what it was when it was suggested. A text or origin: its md5 is not `base_hash` (fails
 * closed: one without a base, which no step stores, counts as changed). An owner: the base is md5 of the id of the asset's own owner
 * when the suggestion was made (md5 of the empty text when it had none, which is not the same as no base: NULL), compared with the
 * same of the owner it has now, so the IDENTITY is compared and a renamed key changes nothing; fails closed like a text. A
 * classification has no base; it is judged by the asset's history, [CLASSIFICATION_TOUCHED]. A link to add has none either:
 * [LINK_TOUCHED]. A link to correct or to remove has one: [LINK_REWRITTEN]. A reference to Toadie to add has one, one to remove has
 * none: [REFERENCE_CHANGED].
 */
private val CHANGED = """(sg.kind IN ('DESCRIPTION', 'ORIGIN', 'ORIGIN_NOTE') AND (sg.base_hash IS NULL OR sg.base_hash <> md5(COALESCE(
    CASE sg.kind WHEN 'DESCRIPTION' THEN a.description WHEN 'ORIGIN_NOTE' THEN a.origin_note WHEN 'ORIGIN' THEN a.origin END, ''))))
    OR (sg.kind = 'OWNER' AND (sg.base_hash IS NULL OR sg.base_hash <> md5(COALESCE(CAST(a.owner_id AS text), ''))))
    OR ($CLASSIFICATION_TOUCHED) OR ($LINK_TOUCHED) OR ($LINK_REWRITTEN)
    OR (sg.kind = 'REFERENCE' AND $REFERENCE_CHANGED)"""

/** The rejections `rj` of the content of `sg` that still stand (`standingRejection` in `SuggestionMemory.kt`). */
private val REJECTIONS = "FROM suggestions rj WHERE ${standingRejection("rj", "sg")}"

/** Of [REJECTIONS] the newest one. */
private const val NEWEST_FIRST = "ORDER BY rj.decided_at DESC, rj.id DESC LIMIT 1"

/**
 * A person rejected the same CONTENT as `sg` (the same fact of the same asset, action, origin, transformation and a text that looks
 * the same, whichever key suggested it), and no person approved that content, unedited, after that (for a reference to Toadie an
 * approval with another note counts too, since the note is no part of its content): what was said no to stays refused until a
 * person says yes to it (`standingRejection` in `SuggestionMemory.kt`, the one definition, which the check of a repeat suggestion
 * uses too). Uses `idx_suggestions_asset (asset_id, subject)` and, for a row that kept an entity, `idx_suggestions_entity (asset_id,
 * toadie_id)` (V33): the texts are compared only for the rows of the same asset that are about the same fact.
 */
private val REJECTED_BEFORE = "EXISTS (SELECT 1 $REJECTIONS)"

/**
 * The rivals `r` of `sg`, each way of being one as a `FROM ... WHERE` of its own: another pending suggestion about the same fact of
 * the same asset that says something else (another action, text, origin or link detail, NULL equal to NULL): of another key, since a
 * key has one. Two references to add that were written with the same names and keep two different entities of one era are not about
 * one fact ([otherEntities]). Two keys that suggest the SAME content are not rivals, and a revoked key's row counts. A link has a
 * second kind of rival, because "add this edge" and "remove that link" have different subjects: a pending suggestion to add the edge
 * (kind, source, target) that a pending one to remove a link of that edge would take away, or the reverse, whatever key made it (a
 * key may hold both, once somebody entered the link in between). A pending removal counts only while its link is still there: once
 * it is gone the removal is already so, and an addition of the edge is nobody's rival. A correction is no part of this second kind
 * (an addition of its edge is already so, and must not dispute it); it shares the subject of a removal of its link, so the two, and
 * two corrections that say different things, are rivals of the first kind. A reference to Toadie to remove has a rival of the second
 * kind too ([REFERENCE_RIVALS]). Its names are not compared in the first kind: the subject says them, without case. One to add has a
 * third kind: another subject that means the same entity and has another note ([REFERENCE_NOTE_RIVALS]), also of the same key.
 */
private val RIVALS = listOf(
    """FROM suggestions r
    WHERE r.status = 'PENDING' AND r.asset_id = sg.asset_id AND r.subject = sg.subject AND r.id <> sg.id
      AND NOT ${otherEntities("r", "sg")}
      AND NOT (r.action = sg.action AND r.text_value IS NOT DISTINCT FROM sg.text_value AND r.origin IS NOT DISTINCT FROM sg.origin
        AND r.link_kind IS NOT DISTINCT FROM sg.link_kind AND r.target_id IS NOT DISTINCT FROM sg.target_id
        AND r.owner_id IS NOT DISTINCT FROM sg.owner_id AND r.transformation IS NOT DISTINCT FROM sg.transformation
        AND r.link_id IS NOT DISTINCT FROM sg.link_id)""",
    """FROM suggestions r
        WHERE sg.kind = 'LINK' AND r.status = 'PENDING' AND r.kind = 'LINK' AND r.asset_id = sg.asset_id AND r.target_id = sg.target_id
          AND r.link_kind = sg.link_kind AND r.action <> sg.action AND 'CHANGE' NOT IN (sg.action, r.action)
          AND (r.action = 'ADD' OR EXISTS (SELECT 1 FROM asset_links rl WHERE rl.id = r.link_id))""",
    REFERENCE_RIVALS,
    REFERENCE_NOTE_RIVALS,
)

/** `sg` has a rival ([RIVALS]). */
private val HAS_RIVAL = RIVALS.joinToString(" OR ", "(", ")") { "EXISTS (SELECT 1 $it)" }

/** The ids of the rivals of `sg` ([RIVALS]) as one JSON array, NULL where it has none. */
private val RIVAL_IDS = RIVALS.joinToString(" UNION ALL ", "(SELECT jsonb_agg(v.id ORDER BY v.id) FROM (", ") v)") { "SELECT r.id $it" }

/**
 * The link [link] is one the correction `sg` can be applied to: the link it names is there, a person's or an agent's and not a
 * database's, with the kind and the ends the row says, and of a kind that takes the transformation the row carries. The app writes
 * no correction of any other; a row that says otherwise is `LINK_GONE`, which a bulk approval skips, and has no current value.
 * The same link is the current value of a removal (which carries no transformation): what a person would delete.
 */
private fun correctable(link: String): String =
    "$link.id = sg.link_id AND $link.provenance <> 'DATABASE' AND $link.kind = sg.link_kind AND $link.source_id = sg.asset_id " +
        "AND $link.target_id = sg.target_id AND (sg.transformation IS NULL OR $link.kind = 'DERIVED_FROM')"

/**
 * THE definition of a pending suggestion's [SuggestionCondition], as a SQL expression over the joins of [SUGGESTION_JOINS]: the
 * first that holds wins. The list filters and shows with it, and a decision judges with the same text, so a suggestion shown as
 * ready is the one a decision finds ready. A decision evaluates it in its own transaction in a SEPARATE statement AFTER it took its
 * locks (`judge` in `SuggestionApproval.kt` lists them), which is what makes the answer hold for the write; the rival check, and the
 * one of a rejection (another row's, which a decision does not lock), read other rows nobody locked, so they are advisory. It says
 * nothing about the suggestion's own status.
 */
internal val SUGGESTION_CONDITION = """CASE
    WHEN a.state <> 'ACTIVE' OR NOT ${inSoundDatabase("a")}
        OR (sg.target_id IS NOT NULL AND (ta.state <> 'ACTIVE' OR NOT ${inSoundDatabase("ta")})) THEN 'ASSET_REMOVED'
    WHEN sg.kind = 'CLASSIFICATION' AND c.marked_as_deleted THEN 'CLASSIFICATION_GONE'
    WHEN sg.kind = 'OWNER' AND sg.owner_id IS NOT NULL AND COALESCE(so.marked_as_deleted, TRUE) THEN 'OWNER_GONE'
    WHEN sg.kind = 'LINK' AND sg.action = 'CHANGE'
        AND NOT EXISTS (SELECT 1 FROM asset_links gl WHERE ${correctable("gl")}) THEN 'LINK_GONE'
    WHEN ($SAYS_ALREADY) THEN 'ALREADY_SO'
    WHEN ($CHANGED) THEN 'CHANGED_SINCE'
    WHEN ($REJECTED_BEFORE) THEN 'REJECTED_BEFORE'
    WHEN ($HAS_RIVAL) THEN 'RIVAL'
    ELSE 'OK'
END"""

/**
 * [SUGGESTION_CONDITION] of a pending `sg` as `cnd.said` (NULL for a decided one), appended to the joins of [SUGGESTION_JOINS], so
 * that [CONDITION_STAMP] can ask which it is without working it out again. The OFFSET keeps the planner from doing so anyway.
 */
internal val CONDITION_SAID =
    "CROSS JOIN LATERAL (SELECT CASE WHEN sg.status = 'PENDING' THEN $SUGGESTION_CONDITION END AS said OFFSET 0) cnd"

/** The conditions `force` can carry a suggestion over, and `ALREADY_SO`, which an edit of the person's can turn into one of them. */
private const val STAMPED = "'ASSET_REMOVED', 'ALREADY_SO', 'CHANGED_SINCE', 'REJECTED_BEFORE', 'RIVAL'"

/**
 * THE definition of a pending suggestion's `conditionStamp`, over the joins of [SUGGESTION_JOINS] and [CONDITION_SAID], NULL for a
 * decided one: one hash of what could keep a plain approval from applying it. The condition's name is the first that holds, so it
 * stays the same when a second reason joins it or when the same sort of thing happens again; the stamp does not. It is made of:
 * whether [CHANGED] holds; the newest rejection that still stands, by its id and when it was decided (so whether `REJECTED_BEFORE`
 * holds; a row that was reopened and rejected again is another "no"); the rivals by their ids (so whether `RIVAL` holds), not by
 * what they say, which never changes in a row; the states of the asset and of the other end of a link; how many events the asset's
 * history has since `sg.created_at` and the greatest of their ids (both, because a smaller id can commit later; an older event
 * changes no condition, and is not read); for the removal of a link whether the database has declared its edge since
 * ([DECLARED_SINCE]); and for a reference to add the entity it means now.
 * Each is asked whatever [SUGGESTION_CONDITION] stops at; only where its name already says whether [CHANGED] holds, that is not
 * asked twice. A JSON array, so that a NULL is told apart from an empty value.
 *
 * A suggestion that is `OK`, or that waits for something no `force` passes, has the hash of nothing ([STAMPED]): there is nothing
 * to have seen, and the list does not pay for the history of each such row. Once one of them is a condition `force` passes, its
 * stamp is another.
 *
 * The list sends it in the statement that judges the condition, and a forced approval reads it again, with the same text, in the
 * statement that judges under the locks (`judge`), and compares. Like the condition it is computed and never stored, and it is for
 * people only: `OwnSuggestion` has no such field.
 */
internal val CONDITION_STAMP = """CASE
    WHEN cnd.said IN ($STAMPED) THEN md5(CAST(jsonb_build_array(
        CASE WHEN cnd.said = 'CHANGED_SINCE' THEN TRUE WHEN cnd.said IN ('REJECTED_BEFORE', 'RIVAL') THEN FALSE ELSE ($CHANGED) END,
        (SELECT jsonb_build_array(rj.id, rj.decided_at) $REJECTIONS $NEWEST_FIRST),
        $RIVAL_IDS,
        a.state, ta.state,
        (SELECT jsonb_build_array(count(*), max(se.id)) FROM asset_events se
            WHERE se.asset_id = sg.asset_id AND se.created_at >= sg.created_at),
        $DECLARED_SINCE,
        $REFERENCE_ENTITY) AS text))
    WHEN cnd.said IS NOT NULL THEN md5('')
END"""

private val SORT_EXPRESSIONS = mapOf(
    "id" to "sg.id",
    "createdAt" to "sg.created_at",
    "decidedAt" to "sg.decided_at",
)
private const val PATH_SORT = "path"
val SUGGESTION_SORT_FIELDS: Set<String> = SORT_EXPRESSIONS.keys + PATH_SORT
val SUGGESTION_DEFAULT_SORT: List<SortField> = listOf(SortField(PATH_SORT, descending = false))

private fun orderBy(sort: List<SortField>): String = sort.joinToString(", ") { field ->
    when {
        field.name != PATH_SORT -> "${SORT_EXPRESSIONS.getValue(field.name)} ${if (field.descending) "DESC" else "ASC"} NULLS LAST"
        // The asset's id before the suggestion's, whichever way: names that differ only in case must not interleave an asset's rows.
        // Then the fact, so that what several keys suggest about one field stands together and can be compared.
        field.descending -> "$BY_PATH_DESC, a.id, sg.subject"
        else -> "$BY_PATH, sg.subject"
    }
}

/** One page of the suggestions matching [filter], and how many match. */
internal suspend fun suggestionPage(filter: SuggestionFilter, paging: PageRequest): Pair<List<SuggestionResponse>, Long> {
    val (rows, total) = listedPage(filter, paging, Reach.EVERYTHING)
    // All are asked here and not of every listed row: they are told to people only.
    return markToadieOwners(markOwnerEffects(markNarrowedKeys(rows.map { it.response }))) to total
}

/**
 * [rows] with `current.toadieOwner` set on each pending one about an owner: the owner that a team of Toadie gives its asset itself,
 * whether or not the asset has one set by hand, and never one from above it. In the caller's transaction: no statement when no row
 * is of that sort, else one. For people only, like `markNarrowedKeys`.
 */
private suspend fun markToadieOwners(rows: List<SuggestionResponse>): List<SuggestionResponse> {
    fun SuggestionResponse.isAsked() = status == SuggestionStatus.PENDING && kind == SuggestionKind.OWNER
    val asked = rows.filter { it.isAsked() }.mapTo(HashSet()) { it.asset.id }
    if (asked.isEmpty()) return rows
    val given = SqlText(
        "SELECT g.asset_id, o.id AS o_id, o.key AS o_key, o.name AS o_name, o.contact AS o_contact " +
            "FROM ($TOADIE_OWNED) g JOIN owners o ON o.id = g.owner_id WHERE g.asset_id = ",
    ).bindAnyId(asked).rows { it.id("asset_id") to it.ownerRef("o") }.toMap()
    return rows.map { if (it.isAsked()) it.copy(current = it.current.copy(toadieOwner = given[it.asset.id])) else it }
}

/**
 * As [suggestionPage], of those only that [reach] sees, with each row's stored subject beside it, for what words the fact itself
 * (`OwnSuggestion.fact`).
 */
internal suspend fun listedPage(filter: SuggestionFilter, paging: PageRequest, reach: Reach): Pair<List<ListedSuggestion>, Long> {
    noticeDamagedSuggestions()
    val total = SqlText("SELECT count(*) FROM assets a $SUGGESTION_JOINS WHERE ").add(filter.where(reach)).long()
    return if (total == 0L) emptyList<ListedSuggestion>() to 0L else listedRows(filter, paging, reach) to total
}

private fun SuggestionFilter.where(reach: Reach) = conditions(reach).joined(" AND ")

/** The rows of one page, found by their ids and read with everything a response needs, without counting what matches. */
private suspend fun listedRows(filter: SuggestionFilter, paging: PageRequest, reach: Reach): List<ListedSuggestion> {
    val ids = SqlText("SELECT sg.id FROM $ASSET_WITH_PARENTS $SUGGESTION_JOINS WHERE ").add(filter.where(reach))
        .sql(" ORDER BY ${orderBy(paging.sort)}").page(paging).rows { it.id("id") }
    return listed(ids)
}

/**
 * What a key may know of the pending suggestions about one asset or a link from or to it: how many of its OWN and of OTHER keys'
 * wait (two counts in one statement, judged as the list judges them), and its own newest [limit]. Of the others' only the count is
 * ever read out of the table. The counts are the whole of the pending ones the key's [Reach] sees, not of what [own] holds.
 */
internal class PendingAbout(val own: List<ListedSuggestion>, val ownTotal: Long, val ofOthers: Long)

internal suspend fun pendingAbout(clientId: UInt, assetId: UInt, limit: Int, reach: Reach): PendingAbout {
    noticeDamagedSuggestions()
    val filter = SuggestionFilter(assetId = assetId)
    val counts = SqlText("SELECT count(*) FILTER (WHERE sg.client_id = ").bind(clientId)
        .sql(") AS own, count(*) FILTER (WHERE sg.client_id <> ").bind(clientId)
        .sql(") AS others FROM assets a $SUGGESTION_JOINS WHERE ").add(filter.where(reach))
        .rows { it.long("own") to it.long("others") }.single()
    val (own, others) = counts
    if (own == 0L) return PendingAbout(emptyList(), 0L, others)
    val newestFirst = PageRequest(1, limit, listOf(SortField("id", descending = true)))
    return PendingAbout(listedRows(filter.copy(clientId = clientId), newestFirst, reach), own, others)
}

/** A suggestion as the list answers, with what `SuggestionResponse` does not carry beside it: its stored `subject` among them. */
internal class ListedSuggestion(
    val response: SuggestionResponse,
    val subject: String,
    /** The names a suggested reference was made with, which its key is told; [response] has the ones people see. */
    val asWritten: ReferenceNames? = null,
)

/** What the suggestions of a page name, found before their rows are read. [toToadie]: it is about a reference to Toadie. */
private class Ends(val assetId: UInt, val tableId: UInt?, val targetId: UInt?, val classificationId: UInt?, val toToadie: Boolean)

/** The suggestions with [ids], in that order; one whose asset left the catalog meanwhile is skipped. */
private suspend fun listed(ids: List<UInt>): List<ListedSuggestion> {
    val ends = SqlText(
        "SELECT sg.id, sg.asset_id, a.table_id, sg.target_id, sg.classification_id, sg.kind = 'REFERENCE' AS to_toadie " +
            "FROM assets a $SUGGESTION_JOINS WHERE a.state <> 'DELETED' AND sg.id = ",
    ).bindAnyId(ids).rows {
        it.id("id") to Ends(
            it.id("asset_id"), it.idOrNull("table_id"), it.idOrNull("target_id"), it.idOrNull("classification_id"), it.bool("to_toadie"),
        )
    }.toMap()
    val refs = assetRefs(ends.values.flatMapTo(HashSet()) { listOfNotNull(it.assetId, it.tableId, it.targetId) })
    val classifications = classificationRefs(ends.values.mapNotNullTo(HashSet()) { it.classificationId })
    val byId = SqlText(
        """SELECT sg.id, sg.status, sg.kind, sg.action, sg.subject, sg.asset_id, sg.asset_path, sg.target_id, sg.target_path, sg.text_value,
                  sg.origin, sg.classification_id, sg.link_kind, sg.transformation, sg.link_id, sg.client_id, sg.created_at,
                  sg.decided_at, sg.reason, sg.edited, a.table_id AS asset_table_id, a.revision AS asset_revision,
                  so.id AS so_id, so.key AS so_key, so.name AS so_name, so.contact AS so_contact,
                  co.id AS co_id, co.key AS co_key, co.name AS co_name, co.contact AS co_contact,
                  CASE sg.kind WHEN 'DESCRIPTION' THEN a.description WHEN 'ORIGIN_NOTE' THEN a.origin_note
                      WHEN 'LINK' THEN cl.note WHEN 'REFERENCE' THEN cr.note END AS current_text,
                  cl.id AS current_link_id, cl.transformation AS current_transformation,
                  CASE WHEN sg.kind = 'ORIGIN' THEN a.origin END AS current_origin,
                  cnd.said AS suggestion_condition,
                  $CONDITION_STAMP AS condition_stamp,
                  ic.name AS client_name, ic.revoked_at IS NOT NULL AS client_revoked, du.name AS decided_by_name,
                  eb.decided_at AS earlier_at, eb.reason AS earlier_reason, eu.name AS earlier_by_name
             FROM assets a $SUGGESTION_JOINS $CONDITION_SAID
             LEFT JOIN owners co ON co.id = CASE WHEN sg.kind IN ('OWNER', 'REFERENCE') THEN a.owner_id END
             LEFT JOIN asset_links cl ON sg.kind = 'LINK' AND sg.action IN ('CHANGE', 'REMOVE') AND ${correctable("cl")}
             LEFT JOIN asset_toadie_references cr ON sg.kind = 'REFERENCE' AND sg.action = 'REMOVE' AND cr.id = sg.reference_id
             JOIN integration_clients ic ON ic.id = sg.client_id
             LEFT JOIN users du ON du.id = sg.decided_by
             LEFT JOIN LATERAL (SELECT rj.decided_at, rj.reason, rj.decided_by $REJECTIONS
                 AND sg.status = 'PENDING' $NEWEST_FIRST) eb ON TRUE
             LEFT JOIN users eu ON eu.id = eb.decided_by
            WHERE a.state <> 'DELETED' AND sg.id = """,
    ).bindAnyId(ends.keys).rows {
        ListedSuggestion(it.toResponse(refs, classifications), it.text("subject"))
    }.associateBy { it.response.id }
    // Read after the statement that made the stamps, so that what is shown of Toadie is never older than the stamp beside it.
    val references = suggestedReferences(ends.filterValues { it.toToadie }.keys)
    return ids.mapNotNull(byId::get).map {
        val read = references[it.response.id]
        ListedSuggestion(it.response.copy(reference = read?.reference), it.subject, read?.written)
    }
}

private suspend fun classificationRefs(ids: Collection<UInt>): Map<UInt, ClassificationRef> {
    if (ids.isEmpty()) return emptyMap()
    return SqlText("SELECT c.* FROM classifications c WHERE c.id = ").bindAnyId(ids).rows { it.toClassificationRef() }.associateBy { it.id }
}

/**
 * The asset is in [refs] because the statement that read it saw it not DELETED and DELETED never reverts; the other end is not when
 * it is gone, and then only the path the row remembers says where it was.
 */
private fun Row.toResponse(refs: Map<UInt, AssetRef>, classifications: Map<UInt, ClassificationRef>) = SuggestionResponse(
    id = id("id"),
    status = SuggestionStatus.valueOf(text("status")),
    kind = SuggestionKind.valueOf(text("kind")),
    action = SuggestionAction.valueOf(text("action")),
    asset = refs.getValue(id("asset_id")),
    table = idOrNull("asset_table_id")?.let(refs::get),
    suggestedPath = text("asset_path"),
    suggestedTargetPath = textOrNull("target_path"),
    text = textOrNull("text_value"),
    origin = textOrNull("origin")?.let(DataOrigin::valueOf),
    classification = idOrNull("classification_id")?.let(classifications::get),
    owner = ownerRef("so"),
    linkKind = textOrNull("link_kind")?.let(LinkKind::valueOf),
    target = idOrNull("target_id")?.let(refs::get),
    transformation = textOrNull("transformation")?.let(LinkTransformation::valueOf),
    linkId = idOrNull("link_id"),
    reference = null,
    current = SuggestionCurrent(
        textOrNull("current_text"),
        optionalEnum<DataOrigin>("current_origin", StoredRow("Asset", id("asset_id"))),
        ownerRef("co"),
        idOrNull("current_link_id")?.let { optionalEnum<LinkTransformation>("current_transformation", StoredRow("Link", it)) },
    ),
    condition = textOrNull("suggestion_condition")?.let(SuggestionCondition::valueOf),
    conditionStamp = textOrNull("condition_stamp"),
    assetRevision = long("asset_revision"),
    client = SuggestionClient(id("client_id"), text("client_name"), bool("client_revoked")),
    keyNarrowed = false,
    createdAt = long("created_at"),
    earlierRejection = longOrNull("earlier_at")?.let { EarlierRejection(textOrNull("earlier_reason"), it, text("earlier_by_name")) },
    decidedByName = textOrNull("decided_by_name"),
    decidedAt = longOrNull("decided_at"),
    reason = textOrNull("reason"),
    edited = bool("edited"),
)

/**
 * The owner read under the prefix [prefix] (`so` the owner suggested, `co` the asset's own now, `o` one that Toadie gives), or
 * null where there is none. It is read whether or not the owner was deleted: the condition says that, and a page never fails for it.
 */
internal fun Row.ownerRef(prefix: String): OwnerRef? =
    idOrNull("${prefix}_id")?.let { OwnerRef(it, text("${prefix}_key"), text("${prefix}_name"), textOrNull("${prefix}_contact")) }
