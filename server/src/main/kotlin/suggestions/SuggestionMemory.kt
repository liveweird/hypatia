package ch.nokillswit.suggestions

/*
 * What a person said no to, and what a later approval of the same thing does to that: the SQL that `SuggestionWrites.kt` (a repeat
 * that is refused), `SuggestionReads.kt` (the condition `REJECTED_BEFORE` and the rejection a list row carries) share. Every
 * comparison of two texts is made HERE, in SQL, by [lookAlike] on both sides, and nowhere in Kotlin, so no two places can disagree
 * about whether two texts are the same. No migration backs it: nothing is stored besides the text itself.
 */

/**
 * The characters that count as white space: the ASCII ones (`\s`) and the Unicode space separators, which are listed because what
 * `\s` says about them depends on the locale of the database. Regular-expression text for a bracket expression, written with
 * PostgreSQL's own escapes: nothing invisible stands in this file.
 */
private const val SPACES = """\s\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000"""

/**
 * THE definition of when two texts look the same, as a SQL expression over [column]: with U+200C and U+200D left out (they change
 * nothing a reader sees in most scripts), in Unicode normalization form C (so a letter with its accent combined and the same with the
 * accent apart are one), and every run of white space one space with none at either end. Compare two texts by comparing this of both.
 * `normalize` is PostgreSQL's (13 and later, for a database in UTF8); a NULL stays NULL.
 */
internal fun lookAlike(column: String): String =
    """btrim(regexp_replace(normalize(regexp_replace($column, '[\u200C\u200D]', '', 'g'), NFC), '[$SPACES]+', ' ', 'g'))"""

/**
 * Whether [left] and [right] are about one fact of their asset: the same subject, except for two references to add that both keep an
 * entity of one era, which are about that entity in that relation, under whatever names. So a rename neither frees what a person said
 * no to nor hands it to the entity that takes the old name. A row without an id (from before V33, or made while its names meant none
 * or could not be asked) and two rows of two eras go by the names, which the subject says.
 */
private fun sameFact(left: String, right: String): String =
    "(($left.toadie_ids_era = $right.toadie_ids_era AND $left.toadie_id = $right.toadie_id " +
        "AND $left.toadie_kind = $right.toadie_kind) " +
        "OR (($left.toadie_ids_era = $right.toadie_ids_era) IS NOT TRUE AND $left.subject = $right.subject))"

/** Whether [left] and [right] keep two different entities of one era: then one subject is not one fact ([sameFact]). */
internal fun otherEntities(left: String, right: String): String =
    "(($left.toadie_ids_era = $right.toadie_ids_era AND $left.toadie_id <> $right.toadie_id) IS TRUE)"

/**
 * Whether the suggestion rows [left] and [right] (SQL aliases of `suggestions`, or of a recordset with the same column names and
 * `kind`) are the same CONTENT: the same fact of the same asset (asset and [sameFact]), the same action, origin, owner and
 * transformation, and a text that looks the same ([lookAlike]). Never who suggested it. The note of a link to add or to remove is no
 * part of it: a link that was said no to does not come back with other words. Nor is that of a reference to Toadie, where the fact is
 * the relation with the entity, or with the names. The note of a correction (`CHANGE`) IS its content: what was said no to is those
 * words, and other words are another suggestion.
 */
internal fun sameContent(left: String, right: String): String =
    "$left.asset_id = $right.asset_id AND ${sameFact(left, right)} AND $left.action = $right.action " +
        "AND $left.origin IS NOT DISTINCT FROM $right.origin AND $left.transformation IS NOT DISTINCT FROM $right.transformation " +
        "AND $left.owner_id IS NOT DISTINCT FROM $right.owner_id " +
        "AND (($left.kind = 'LINK' AND $left.action <> 'CHANGE') OR ($left.kind = 'REFERENCE' AND $left.action IN ('ADD', 'REMOVE')) " +
        "OR ${lookAlike("$left.text_value")} IS NOT DISTINCT FROM ${lookAlike("$right.text_value")})"

/**
 * A person's approval, unedited, of the same content AFTER the rejection [rejected]: the newest decision wins, so the rejection no
 * longer counts. An approval is ordered after a rejection by when it was decided, and by id when both were in one millisecond. One a
 * person edited (`edited`) does not count, because they did not approve THIS content; except of a reference to Toadie, where only
 * the note can be edited and the note is no part of the content ([sameContent]).
 */
private fun approvedAfter(rejected: String): String =
    "EXISTS (SELECT 1 FROM suggestions pa WHERE pa.status = 'APPROVED' AND (NOT pa.edited OR pa.kind = 'REFERENCE') " +
        "AND ${sameContent(rejected, "pa")} " +
        "AND (pa.decided_at, pa.id) > ($rejected.decided_at, $rejected.id))"

/**
 * The condition on [rejected] (an alias of `suggestions`) that makes it a rejection of the content of [about] that still stands: a
 * rejected row of the same content, by any key, that no later approval of that content outweighs. What a person said no to stays
 * refused, whoever asks again, until a person says yes to it or reopens the rejected suggestion.
 */
internal fun standingRejection(rejected: String, about: String): String =
    "$rejected.status = 'REJECTED' AND ${sameContent(about, rejected)} AND NOT ${approvedAfter(rejected)}"
