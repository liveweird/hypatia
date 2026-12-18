package ch.nokillswit.infra.db

import org.jetbrains.exposed.v1.core.CustomFunction
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.LikeEscapeOp
import org.jetbrains.exposed.v1.core.LowerCase
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.stringParam

/**
 * Case- and diacritics-insensitive contains-match: renders
 * `LOWER(public.unaccent(col)) LIKE public.fold_contains_pattern(?) ESCAPE '\'`, so "zolw" matches "Żółw" and vice versa.
 *
 * The needle is bound unescaped and lowercased here by the JVM ([lowercaseByCodePoint]): in a database with a C ctype `lower()`
 * leaves a Cyrillic or Greek capital as it is, and `Заказ` would no longer find `заказы` (the postgres:18-alpine image is
 * `en_US.utf8`, where it works, but a deployment's database need not be). [foldContainsPattern] (V21) then folds it and only
 * AFTER that escapes `% _ \` and wraps it in wildcards, because unaccent can produce those three from other characters (a
 * fullwidth percent sign is folded to `%`): escaped before the fold, such a character would be a live wildcard or escape. Both
 * sides fold through PG's unaccent (V4), so the rules can't drift between query and stored text (ł→l, ß→ss, æ→ae, …). unaccent
 * runs BEFORE LOWER on purpose: unaccent maps to same-case ASCII base letters, which LOWER folds correctly under any DB locale,
 * while `LOWER('Ż')` alone would leave the letter uppercase in a C-locale database and uppercase-diacritic input would silently
 * stop matching.
 *
 * This is the scan spelling, for every column without a trigram index. The three texts of `assets` (`name`, `description`,
 * `db_comment`) have one (V21): they go through [SqlText.containsAssetText].
 * Every per-column substring filter MUST use one of the two — never hand-roll `lowerCase() like`.
 */
fun Expression<out String?>.containsNormalized(raw: String): Op<Boolean> = LikeEscapeOp(
    LowerCase(CustomFunction("public.unaccent", TextColumnType(), this)),
    foldContainsPattern(raw.lowercaseByCodePoint()),
    like = true,
    escapeChar = LIKE_ESCAPE,
)

private const val LIKE_ESCAPE = '\\'

private fun foldContainsPattern(raw: String): Expression<String> =
    CustomFunction("public.fold_contains_pattern", TextColumnType(), stringParam(raw))

/**
 * [this] in lower case one code point at a time, as PostgreSQL's `lower()` does. `String.lowercase()` is contextual: it turns the
 * capital sigma at the end of a word into the final sigma, which `lower()` never does, so `ΟΔΟΣ` would not find `ΟΔΟΣ`.
 */
internal fun String.lowercaseByCodePoint(): String = buildString {
    this@lowercaseByCodePoint.codePoints().forEach { appendCodePoint(Character.toLowerCase(it)) }
}

private val NOT_LETTER_OR_DIGIT = Regex("[^\\p{L}\\p{N}]+")
private const val TRIGRAM_LENGTH = 3

/**
 * Whether [raw] has a run of [TRIGRAM_LENGTH] letters or digits, so that a trigram index can narrow a search for it. Without one
 * the index would be read whole, twice as slow as the scan.
 */
internal fun hasTrigram(raw: String): Boolean =
    raw.split(NOT_LETTER_OR_DIGIT).any { it.codePointCount(0, it.length) >= TRIGRAM_LENGTH }

/**
 * Post-commit read-back guard: the create/transition already committed (Location set, audit
 * emitted), so a missing re-read is a server-side anomaly (500 via [error]), never a client
 * 404. Reads `X.read(id).orVanished("User", id)`; transitions pass a phase like
 * "after opening".
 */
fun <T> T?.orVanished(resource: String, id: Any, phase: String = "between create and re-read"): T =
    this ?: error("$resource $id vanished $phase")
