package ch.nokillswit.infra.db

import ch.nokillswit.catalog.TOADIE_OWNER_MAP
import io.r2dbc.spi.Row
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.exposed.v1.core.ArrayColumnType
import org.jetbrains.exposed.v1.core.BooleanColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager

/**
 * A `WITH` query that an expression of this codebase reads by its [name]. A statement whose text holds the name gets it at its head
 * ([SqlText.statement]), so that no caller of the expression can leave it out and it is built once however often the text names it.
 * [definition] binds no value.
 */
class SharedQuery(val name: String, private val definition: String) {
    /** [statement] with this query at its head, when it names it; before the `WITH` queries it has already. */
    fun headOf(statement: String): String {
        if (name !in statement) return statement
        val query = "$name AS MATERIALIZED ($definition)"
        val text = statement.trimStart()
        val opening = WITH_OPENING.find(text)?.value ?: return "WITH $query $text"
        return "$opening$query, ${text.removePrefix(opening)}"
    }
}

private val WITH_OPENING = Regex("^WITH\\s+(RECURSIVE\\s+)?", RegexOption.IGNORE_CASE)

private val SHARED_QUERIES = listOf(TOADIE_OWNER_MAP)

/**
 * A SQL statement under construction: text with `?` placeholders and the values bound to them, in order. It exists for the
 * catalog's reads, whose shape depends on the request (filters, the graph, the query language) and which the Exposed DSL
 * cannot express. A VALUE only ever travels through [bind] and its siblings; [sql] takes text this codebase wrote.
 */
class SqlText(text: String = "") {
    private val builder = StringBuilder(text)
    private val args = ArrayList<Pair<IColumnType<*>, Any?>>()

    fun sql(text: String): SqlText = apply { builder.append(text) }

    fun bind(value: String): SqlText = bind(TextColumnType(), value)

    fun bind(value: Long): SqlText = bind(LongColumnType(), value)

    fun bind(value: UInt): SqlText = bind(value.toLong())

    fun bind(value: Boolean): SqlText = bind(BooleanColumnType(), value)

    /** A number literal of the query language: `numeric`, so it compares exactly with any integer column. */
    fun bindNumber(value: String): SqlText = sql("CAST(").bind(value).sql(" AS numeric)")

    /**
     * `ANY(...)` over ids: one parameter whatever their number, so the statement text never depends on it. The parameter is an array
     * and not a text to cast: PostgreSQL evaluates such a cast again for every row that the condition filters (`persistence.md`).
     */
    fun bindAnyId(ids: Collection<UInt>): SqlText = sql("ANY(").bind(ID_ARRAY, ids.map { it.toLong() }).sql(")")

    /** `ANY(...)` over strings: one parameter whatever their number. */
    fun bindAnyText(values: Collection<String>): SqlText = sql("ANY(").bindTextArray(values).sql(")")

    /** A `text[]` of the strings, in their order: one parameter whatever their number. */
    fun bindTextArray(values: Collection<String>): SqlText =
        sql("ARRAY(SELECT jsonb_array_elements_text(CAST(").bind(JsonArray(values.map(::JsonPrimitive)).toString())
            .sql(" AS jsonb)))")

    /** Case- and diacritics-insensitive substring match of [expression], the raw-SQL form of [containsNormalized] (a scan). */
    fun containsNormalized(expression: String, value: String): SqlText =
        sql("LOWER(public.unaccent($expression)) LIKE public.fold_contains_pattern(")
            .bind(value.lowercaseByCodePoint()).sql(") ESCAPE '\\'")

    /**
     * As [containsNormalized], for `assets.name`, `assets.description` and `assets.db_comment` ONLY: the three texts that have a
     * trigram index over `public.fold_text(column)` (V21), which this spells so that the index applies. `fold_text` is never inlined,
     * so on a column without an index it would cost a function call per row: do not use it elsewhere. A needle without a trigram
     * ([hasTrigram]) is left to the scan spelling, and so is every needle where the indexes do not exist ([SearchIndexes]).
     */
    fun containsAssetText(expression: String, value: String): SqlText =
        if (!SearchIndexes.trigram || !hasTrigram(value)) {
            containsNormalized(expression, value)
        } else {
            sql("public.fold_text($expression) LIKE public.fold_contains_pattern(").bind(value.lowercaseByCodePoint()).sql(") ESCAPE '\\'")
        }

    fun add(other: SqlText): SqlText = apply {
        builder.append(other.builder)
        args.addAll(other.args)
    }

    private fun bind(type: IColumnType<*>, value: Any?): SqlText = apply {
        builder.append('?')
        args += type to value
    }

    /** Runs the statement in the caller's transaction and maps every row; a row [map] has no answer for (null) is left out. */
    suspend fun <T : Any> rows(map: (Row) -> T?): List<T> =
        TransactionManager.current().exec(statement(), args, StatementType.SELECT) { row -> map(row) }
            ?.toList().orEmpty().filterNotNull()

    /** The single value of a one-row, one-column statement (a `count(*)`). */
    suspend fun long(): Long = rows { it.long(0) }.single()

    /** Runs an INSERT, UPDATE or DELETE in the caller's transaction. */
    suspend fun execute() {
        val transaction = TransactionManager.current()
        transaction.exec(statement(), args, StatementType.UPDATE)
        // Exposed keeps every statement with its parameters until the commit; those of a large import would fill the heap.
        transaction.clearExecutedStatements()
    }

    /** The text as PostgreSQL gets it: what was written, with the [SharedQuery] it names at its head. */
    fun statement(): String = SHARED_QUERIES.fold(builder.toString()) { text, shared -> shared.headOf(text) }

    /** What was written: a fragment as well as a whole statement. */
    override fun toString(): String = builder.toString()
}

private val ID_ARRAY = ArrayColumnType<Long, List<Long>>(LongColumnType())

/** Joins conditions with [separator], each in parentheses; `TRUE` when there are none. */
fun List<SqlText>.joined(separator: String): SqlText {
    if (isEmpty()) return SqlText("TRUE")
    val result = SqlText()
    forEachIndexed { index, part ->
        if (index > 0) result.sql(separator)
        result.sql("(").add(part).sql(")")
    }
    return result
}

fun Row.long(index: Int): Long = checkNotNull(get(index, java.lang.Long::class.java)).toLong()

fun Row.long(name: String): Long = checkNotNull(longOrNull(name)) { "$name is NULL" }

fun Row.longOrNull(name: String): Long? = get(name, java.lang.Long::class.java)?.toLong()

fun Row.int(name: String): Int = long(name).toInt()

fun Row.intOrNull(name: String): Int? = longOrNull(name)?.toInt()

fun Row.id(name: String): UInt = long(name).toUInt()

fun Row.idOrNull(name: String): UInt? = longOrNull(name)?.toUInt()

fun Row.text(name: String): String = checkNotNull(textOrNull(name)) { "$name is NULL" }

fun Row.textOrNull(name: String): String? = get(name, String::class.java)

/** A `text[]` column, or an aggregate of texts, without NULL elements. */
fun Row.textList(name: String): List<String> = checkNotNull(get(name, Array<String>::class.java)) { "$name is NULL" }.toList()

fun Row.bool(name: String): Boolean = checkNotNull(boolOrNull(name)) { "$name is NULL" }

fun Row.boolOrNull(name: String): Boolean? = get(name, java.lang.Boolean::class.java)?.booleanValue()
