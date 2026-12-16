package ch.nokillswit.connectors

import ch.nokillswit.catalog.DatabaseEngine
import kotlinx.serialization.json.Json

/**
 * What a column type says about its values: the bare type name and the sizes people ask about. [byteLength] is the most bytes
 * one value can take, null when unbounded or unknown.
 */
data class TypeFacts(
    val typeName: String,
    val byteLength: Long? = null,
    val charLength: Int? = null,
    val precision: Int? = null,
    val scale: Int? = null,
    /** The values of an enumeration as [jsonTexts]; null for every other type. */
    val allowedValues: String? = null,
)

private const val MAX_BYTES_PER_CHAR = 4L
private const val MAX_TYPE_NAME = 200

/** Fixed-size types, by the lower-cased names the common engines use. */
private val FIXED_BYTES: Map<String, Long> = mapOf(
    "boolean" to 1, "bool" to 1, "tinyint" to 1, "int1" to 1,
    "smallint" to 2, "int2" to 2, "smallserial" to 2,
    "mediumint" to 3,
    "integer" to 4, "int" to 4, "int4" to 4, "serial" to 4, "real" to 4, "float4" to 4,
    "date" to 4,
    "bigint" to 8, "int8" to 8, "bigserial" to 8, "double precision" to 8, "double" to 8, "float8" to 8, "money" to 8,
    "timestamp" to 8, "timestamptz" to 8, "timestamp without time zone" to 8, "timestamp with time zone" to 8,
    "time" to 8, "time without time zone" to 8, "datetime" to 8,
    "timetz" to 12, "time with time zone" to 12,
    "uuid" to 16, "uniqueidentifier" to 16, "interval" to 16,
)

private val CHARACTER_TYPES =
    setOf("character varying", "varchar", "character", "char", "bpchar", "nvarchar", "nchar", "varchar2", "nvarchar2")
private val BINARY_TYPES = setOf("binary", "varbinary", "raw")
private val DECIMAL_TYPES = setOf("numeric", "decimal", "number")
private val MODIFIERS = Regex("""^([^(]+?)\s*\(\s*(\d+)\s*(?:,\s*(-?\d+)\s*)?\)\s*(.*)$""")

/**
 * The facts a type's own text carries, for a schema that arrives as a document: `character varying(64)`, `numeric(10,2)`,
 * `timestamp(3) without time zone`. A type it does not know keeps its name and has no sizes. ClickHouse spells its types
 * differently (its `Int8` is one byte, PostgreSQL's `int8` is eight), so it has its own reading.
 */
fun deriveTypeFacts(engine: DatabaseEngine, dataType: String): TypeFacts =
    if (engine == DatabaseEngine.CLICKHOUSE) clickHouseTypeFacts(dataType) else sqlTypeFacts(dataType)

private fun sqlTypeFacts(dataType: String): TypeFacts {
    declaredValues(dataType, backslash = false)?.let { return TypeFacts(dataType.trim().substringBefore('(').trim(), allowedValues = it) }
    val match = MODIFIERS.matchEntire(dataType.trim())
    if (match == null) {
        val name = dataType.trim()
        return TypeFacts(name.take(MAX_TYPE_NAME), byteLength = FIXED_BYTES[name.lowercase()])
    }
    val (base, first, second) = match.destructured
    val rest = match.groupValues.last()
    val name = if (rest.isEmpty()) base else "$base $rest"
    val size = first.toIntOrNull() ?: return TypeFacts(name.take(MAX_TYPE_NAME))
    val bare = TypeFacts(name.take(MAX_TYPE_NAME))
    // An array or a nested type only looks parameterised: its sizes say nothing about the whole value.
    if (name.endsWith("[]")) return bare
    return when (name.lowercase()) {
        in CHARACTER_TYPES -> bare.copy(byteLength = size * MAX_BYTES_PER_CHAR, charLength = size)
        in BINARY_TYPES -> bare.copy(byteLength = size.toLong())
        in DECIMAL_TYPES -> bare.copy(byteLength = numericBytes(size), precision = size, scale = second.toIntOrNull() ?: 0)
        else -> bare.copy(byteLength = FIXED_BYTES[name.lowercase()])
    }
}

private const val DIGITS_PER_GROUP = 4
private const val GROUP_BYTES = 2L
private const val NUMERIC_HEADER_BYTES = 8L

/** PostgreSQL's storage of a `numeric(precision)`: two bytes per four digits, one more partial group, and the header. */
fun numericBytes(precision: Int): Long = ((precision + DIGITS_PER_GROUP - 1) / DIGITS_PER_GROUP + 1) * GROUP_BYTES + NUMERIC_HEADER_BYTES

private val CLICKHOUSE_BYTES: Map<String, Long> = mapOf(
    "Bool" to 1, "Int8" to 1, "UInt8" to 1, "Int16" to 2, "UInt16" to 2, "Int32" to 4, "UInt32" to 4, "Int64" to 8, "UInt64" to 8,
    "Int128" to 16, "UInt128" to 16, "Int256" to 32, "UInt256" to 32, "BFloat16" to 2, "Float32" to 4, "Float64" to 8,
    "Date" to 2, "Date32" to 4, "DateTime" to 4, "DateTime64" to 8, "Enum8" to 1, "Enum16" to 2,
    "UUID" to 16, "IPv4" to 4, "IPv6" to 16,
)
private val CLICKHOUSE_WRAPPERS = listOf("Nullable(", "LowCardinality(")
private val CLICKHOUSE_DECIMAL_BYTES = listOf(9 to 4L, 18 to 8L, 38 to 16L, 76 to 32L)

/** The type inside `Nullable(...)` and `LowCardinality(...)`, which change how a value is stored and not what it is. */
private fun unwrapClickHouseType(dataType: String): String {
    val type = dataType.trim()
    val wrapper = CLICKHOUSE_WRAPPERS.firstOrNull { type.startsWith(it) && type.endsWith(")") } ?: return type
    return unwrapClickHouseType(type.substring(wrapper.length, type.length - 1))
}

fun isNullableClickHouseType(dataType: String): Boolean =
    dataType.startsWith("Nullable(") || dataType.startsWith("LowCardinality(Nullable(")

fun clickHouseTypeFacts(dataType: String): TypeFacts {
    val type = unwrapClickHouseType(dataType)
    val name = type.substringBefore('(').take(MAX_TYPE_NAME)
    val arguments = if ('(' in type) type.substringAfter('(').dropLast(1).split(',').map { it.trim().toIntOrNull() } else emptyList()
    val first = arguments.firstOrNull()
    return when {
        name == "FixedString" -> TypeFacts(name, byteLength = first?.toLong())
        name == "Decimal" && first != null ->
            TypeFacts(
                name,
                byteLength = CLICKHOUSE_DECIMAL_BYTES.firstOrNull { (digits, _) -> first <= digits }?.second,
                precision = first,
                scale = arguments.getOrNull(1) ?: 0,
            )
        else -> TypeFacts(
            name, byteLength = CLICKHOUSE_BYTES[name], allowedValues = declaredValues(innermost(type), backslash = true),
        )
    }
}

/** What an array is made of, however deep. */
private fun innermost(type: String): String =
    if (type.startsWith("Array(") && type.endsWith(")")) innermost(unwrapClickHouseType(type.removePrefix("Array(").dropLast(1))) else type

private val ENUMERATION = Regex("""^\s*(enum8|enum16|enum|set)\s*\(""", RegexOption.IGNORE_CASE)

/**
 * The values in the text of a type that lists them, `enum('a','b')` or `Enum8('a' = 1, 'b' = 2)`, as [jsonTexts]. A quote inside a
 * value is doubled, or escaped with a backslash when [backslash].
 */
private fun declaredValues(dataType: String, backslash: Boolean): String? {
    val start = ENUMERATION.find(dataType) ?: return null
    val values = ArrayList<String>()
    var at = start.range.last + 1
    while (at < dataType.length) {
        val next = dataType[at++]
        if (next == ')') break // whatever follows, a default or a collation, is no value
        if (next != QUOTE) continue
        val value = StringBuilder()
        while (at < dataType.length) {
            val c = dataType[at++]
            val escapes = c == QUOTE && dataType.getOrNull(at) == QUOTE || c == '\\' && backslash
            if (c == QUOTE && !escapes) break
            value.append(if (escapes) unescaped(dataType.getOrElse(at++) { c }) else c)
        }
        values += value.toString()
    }
    return values.takeIf { it.isNotEmpty() }?.let(::jsonTexts)
}

private fun unescaped(c: Char): Char = when (c) {
    'n' -> '\n'
    't' -> '\t'
    'r' -> '\r'
    'b' -> '\b'
    'f' -> '\u000C'
    '0' -> '\u0000'
    else -> c
}

private const val QUOTE = '\''

/**
 * An enumeration's values as they are stored: a JSON array, cut at the limits of [SchemaLimits] and marked when it is. Without NUL,
 * which PostgreSQL's JSON functions refuse.
 */
internal fun jsonTexts(values: List<String>): String {
    var room = SchemaLimits.MAX_ALLOWED_TEXT
    val kept = values.asSequence().take(SchemaLimits.MAX_ALLOWED_VALUES)
        .map { it.replace("\u0000", "").capped(SchemaLimits.MAX_ALLOWED_VALUE) }
        .takeWhile { room -= it.length; room >= 0 }
        .toList()
    return Json.encodeToString((if (kept.size < values.size) kept + "…" else kept).distinct())
}
