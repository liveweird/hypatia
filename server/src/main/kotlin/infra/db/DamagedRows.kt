package ch.nokillswit.infra.db

import io.r2dbc.spi.Row
import java.util.Collections
import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ResultRow
import org.slf4j.LoggerFactory

/*
 * A stored name that no value of its enumeration has: somebody wrote it past this application (an UPDATE in a console, a restore
 * from an older or newer version). Nothing here writes such a row, and `.claude/docs/persistence.md` ("A damaged row") says which
 * columns can hold one: the closed vocabularies that carry no CHECK.
 *
 * ONE way of reading them, so that a request never fails for one row it did not ask about:
 *  - an OPTIONAL attribute (an origin, a transformation, a table type) is read as not set, and the row stays;
 *  - a REQUIRED one (an engine, a category) means the row cannot be told at all: the read returns null, and the caller leaves the
 *    row out of its answer, where a statement over many rows drops it (`SqlText.rows` skips nulls) and where it counts them, counts
 *    them the same way ([known]).
 * Either way the log names the row, once, and never its content: the text found may be anything.
 */

/** What a damaged row is called in the log: [kind] ("Asset", "Database") and its [id]. */
class StoredRow(val kind: String, val id: UInt)

/** The log line, and what it remembers so that a row read by every request is told once and not again for an hour. */
object DamagedRows {
    private val logger = LoggerFactory.getLogger("ch.nokillswit.infra.db.DamagedRows")
    private const val REMEMBERED = 1_000
    private const val TOLD_AGAIN_AFTER_MILLIS = 60L * 60 * 1000

    /** What was told and when; bounded, the oldest forgotten first, so that a table of damaged rows cannot fill the heap. */
    private val told: MutableMap<String, Long> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Long>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>) = size > REMEMBERED
        },
    )

    /**
     * Says that [row] has a [column] that is no value of its enumeration, [leftOut] where the row is left out of the answer for it
     * and else where it is read without that attribute. Never the text that was found.
     */
    fun report(row: StoredRow, column: String, leftOut: Boolean, now: Long = System.currentTimeMillis()) {
        val key = "${row.kind}/${row.id}/$column"
        synchronized(told) {
            val before = told[key]
            if (before != null && now - before < TOLD_AGAIN_AFTER_MILLIS) return
            told[key] = now
        }
        if (leftOut) {
            logger.warn("{} {} is left out: its {} was damaged outside the app", row.kind, row.id, column)
        } else {
            logger.warn("{} {} is read without its {}: it was damaged outside the app", row.kind, row.id, column)
        }
    }

    private val asked = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /**
     * Whether a census named [census] is due: none was asked in the last [everyMillis]. For the reads that ask the database which rows
     * are damaged, so that no request pays for it. True for the first to ask after [now] passes the time; the others see false.
     */
    fun due(census: String, everyMillis: Long, now: Long = System.currentTimeMillis()): Boolean {
        var due = false
        if (asked.size > REMEMBERED) asked.clear() // a census per owner would otherwise be remembered for every owner ever looked at
        asked.compute(census) { _, last ->
            if (last == null || now - last >= everyMillis) {
                due = true
                now
            } else {
                last
            }
        }
        return due
    }

    /** For tests, which damage a row, look at the log and restore it: what was told is told again, and every census is due. */
    fun forget() {
        told.clear()
        asked.clear()
    }
}

/** How many rows one census names at most: a table full of damage is told by its first rows and by the ones the reads meet. */
private const val CENSUS_LIMIT = 50

/**
 * Names in the log the rows of [table] (seen as `t`) that [damaged], a SQL condition over `t`, picks out: for the lists that leave
 * them out in SQL, which therefore never read them. Asked in the caller's transaction at most once in [everyMillis] for the same
 * [census] (a name that says which question, and about which scope), so that a request does not pay for it. [column] names what is
 * damaged, for the line.
 */
suspend fun noticeDamaged(
    census: String,
    kind: String,
    table: String,
    column: String,
    damaged: String,
    scope: SqlText? = null,
    everyMillis: Long = 10_000L,
) {
    if (!DamagedRows.due(census, everyMillis)) return
    val query = SqlText("SELECT t.id FROM $table t WHERE ($damaged)")
    scope?.let { query.sql(" AND ").add(it) }
    query.sql(" ORDER BY t.id LIMIT $CENSUS_LIMIT").rows { it.id("id") }
        .forEach { DamagedRows.report(StoredRow(kind, it), column, leftOut = true) }
}

/** The names of each enumeration, found once: an import reads a million rows through [enumNamed], and `values()` copies its array. */
private val NAMES = object : ClassValue<Map<String, Any>>() {
    override fun computeValue(type: Class<*>): Map<String, Any> = type.enumConstants.associateBy { (it as Enum<*>).name }
}

/** The constant of [type] with the name [text]; null for no text and for a name that none has (which says nothing of it). */
fun <E : Enum<E>> enumNamed(type: Class<E>, text: String?): E? = text?.let { type.cast(NAMES.get(type)[it]) }

/** [enumNamed] of [E]. */
inline fun <reified E : Enum<E>> enumNamed(text: String?): E? = enumNamed(E::class.java, text)

/**
 * The value of [column] as an [E]; null when the row cannot be told because of it: the text is none of [E]'s names (reported as
 * [StoredRow] left out), or there is none, which a column that is required never has.
 */
inline fun <reified E : Enum<E>> Row.requiredEnum(column: String, of: StoredRow): E? =
    enumNamed<E>(textOrNull(column)).also { if (it == null) DamagedRows.report(of, column, leftOut = true) }

/** The value of [column] as an [E]; null when there is none, and null again, reported, when the text is none of [E]'s names. */
inline fun <reified E : Enum<E>> Row.optionalEnum(column: String, of: StoredRow): E? {
    val text = textOrNull(column) ?: return null
    return enumNamed<E>(text).also { if (it == null) DamagedRows.report(of, column, leftOut = false) }
}

/** [optionalEnum] for a name that was read already, with no [Row] to read it from. */
inline fun <reified E : Enum<E>> optionalEnumNamed(text: String?, column: String, of: StoredRow): E? {
    if (text == null) return null
    return enumNamed<E>(text).also { if (it == null) DamagedRows.report(of, column, leftOut = false) }
}

/**
 * Whether [column] of an Exposed row can be read: Exposed throws for a name that is no value of its enumeration, and this is the one
 * place that says what that means. False for such a name, reported as the [of] row that is [leftOut], or else read without it.
 */
fun <T> ResultRow.isReadable(column: Column<T>, of: StoredRow, columnName: String, leftOut: Boolean): Boolean = try {
    this[column]
    true
} catch (_: IllegalStateException) { // Exposed: a text that is no value of the enumeration; its message holds that text
    DamagedRows.report(of, columnName, leftOut)
    false
}

/** [column] of an Exposed row; null for no value, and null again, reported, for a name that is none ([isReadable]). */
fun <E : Enum<E>> ResultRow.enumOrNull(column: Column<out E?>, of: StoredRow, columnName: String, leftOut: Boolean = false): E? =
    if (isReadable(column, of, columnName, leftOut)) this[column] else null

/**
 * SQL for "[column] holds one of the names of [E]": the statements that count and the ones that list agree on which rows count when
 * both ask this. The names are the code's own constants, never a value of a request. With [nullable] a NULL passes, for a column
 * that may be unset.
 */
inline fun <reified E : Enum<E>> known(column: String, nullable: Boolean = false): String {
    val names = enumValues<E>().joinToString(", ") { "'${it.name}'" }
    return if (nullable) "($column IS NULL OR $column IN ($names))" else "$column IN ($names)"
}
