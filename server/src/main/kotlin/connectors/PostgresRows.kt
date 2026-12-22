package ch.nokillswit.connectors

import java.sql.ResultSet
import java.sql.Types

/**
 * What the connector takes out of a row of PostgreSQL's, by hand. The driver would do it in ways a server can make expensive: a number
 * in the form `1e400000000` is a `BigDecimal` that `getLong` then expands (minutes of one thread, or the heap), and an array of text is
 * an object for every element and a parser of its own that nests as deep as the text does (a 4 MiB list of `a` is 155 MiB, and a
 * text of 400,000 braces took four minutes). So every column is read as the text it is, and a number or a list is read here, in one
 * pass over the text, and refused as soon as it is not what PostgreSQL writes for the columns of Hypatia's selects.
 */
private const val MAX_DIGITS = 19

/** A whole number as PostgreSQL writes it: an optional sign and at most 19 digits, and nothing else. More is no PostgreSQL. */
private fun wholeNumber(text: String): Long {
    val first = if (text.startsWith('-') || text.startsWith('+')) 1 else 0
    val digits = text.length - first
    if (digits !in 1..MAX_DIGITS || (first until text.length).any { text[it] !in '0'..'9' }) throw UnexpectedMessageException()
    return text.toLongOrNull() ?: throw UnexpectedMessageException()
}

internal fun ResultSet.readLong(column: String): Long = wholeNumber(readText(column))

/** The text of a cell that PostgreSQL never leaves null (a name, a kind, a definition that is always there): a null is no PostgreSQL. */
internal fun ResultSet.readText(column: String): String = getString(column) ?: throw UnexpectedMessageException()

/** Null where the column is null, as the select makes it for what does not apply. */
internal fun ResultSet.readLongOrNull(column: String): Long? = getString(column)?.let(::wholeNumber)

internal fun ResultSet.readInt(column: String): Int = readLong(column).let { number ->
    if (number < Int.MIN_VALUE || number > Int.MAX_VALUE) throw UnexpectedMessageException()
    number.toInt()
}

/** A boolean as PostgreSQL writes it in text form: `t` or `f`. */
internal fun ResultSet.readBoolean(column: String): Boolean = when (getString(column)) {
    "t" -> true
    "f" -> false
    else -> throw UnexpectedMessageException()
}

/**
 * The elements of the array of text in [column] (which is never null where an `ARRAY(SELECT ...)` makes it), each handed to [keep]
 * as it is split off (which counts it
 * against the limit of the import) and returned as [keep] gives it back. The column has to be described as an array: any other type of
 * those the guard lets by is a server that does not describe it as PostgreSQL does.
 */
internal fun ResultSet.readTextArray(column: String, keep: (String) -> String): List<String> {
    val text = readText(column)
    if (metaData.getColumnType(findColumn(column)) != Types.ARRAY) {
        throw UnexpectedDescriptionException(UnexpectedDescriptionException.Reason.UNKNOWN_TYPE)
    }
    return buildList { splitTextArray(text) { add(keep(it)) } }
}

/** The longest element: names of columns, which PostgreSQL cuts at 63 bytes. A server that sends more is no PostgreSQL. */
private const val MAX_ELEMENT = SchemaLimits.MAX_NAME

/** The spaces that PostgreSQL's own array parser skips, and therefore quotes an element for. */
private const val ARRAY_SPACES = " \t\n\r\u000B\u000C"

/**
 * The elements of a one-dimensional array of text as PostgreSQL writes it (`{a,"b c",d}`: an element is quoted when it has a comma,
 * a brace, a quote, a backslash or a space, with a backslash before a quote or a backslash), one pass over [text], each
 * element given to [each] when it is whole. What PostgreSQL does not write for a name is refused: nesting, a null, a dimension in front
 * of the braces, a quote, a brace or a space inside an element that is not quoted, an empty element (quoted or not), a NUL, half of a
 * surrogate pair, text after the closing brace, and an element of more than [MAX_ELEMENT] characters.
 */
internal fun splitTextArray(text: String, each: (String) -> Unit) {
    if (text.length < 2 || text.first() != '{' || text.last() != '}') throw UnexpectedMessageException()
    val end = text.length - 1
    var at = 1
    if (at == end) return
    while (true) {
        val element = StringBuilder()
        at = if (text[at] == '"') quoted(text, at + 1, end, element) else unquoted(text, at, end, element)
        each(wholeName(element))
        if (at == end) return
        // A comma, and an element after it.
        if (text[at++] != ',' || at == end) throw UnexpectedMessageException()
    }
}

/**
 * What PostgreSQL's names are made of: no empty one (an identifier has at least a character, so a quoted `""` is no name either), no NUL
 * (a text cannot hold one) and no half of a surrogate pair (its text is UTF-8, which has none).
 */
private fun wholeName(element: StringBuilder): String {
    if (element.isEmpty()) throw UnexpectedMessageException()
    var at = 0
    while (at < element.length) {
        val c = element[at++]
        val paired = c.isHighSurrogate() && at < element.length && element[at].isLowSurrogate()
        if (c == '\u0000' || (c.isSurrogate() && !paired)) throw UnexpectedMessageException()
        if (paired) at++
    }
    return element.toString()
}

/** The element that starts at [from] and is not quoted, up to the comma or the end; returns the place where it stopped. */
private fun unquoted(text: String, from: Int, end: Int, element: StringBuilder): Int {
    var at = from
    while (at < end && text[at] != ',') {
        // PostgreSQL quotes an element that has a space of any kind; one that has none is not written by it.
        if (text[at] in "{}\\\"" || text[at] in ARRAY_SPACES) throw UnexpectedMessageException()
        element.append(text[at++])
        if (element.length > MAX_ELEMENT) throw UnexpectedMessageException()
    }
    // A null is not what PostgreSQL writes for a name (a name that spells it is quoted); an empty one is refused with the others.
    if (element.toString().equals("NULL", ignoreCase = true)) throw UnexpectedMessageException()
    return at
}

/** The quoted element that starts at [from] (after its quote), up to the quote that ends it; returns the place after that quote. */
private fun quoted(text: String, from: Int, end: Int, element: StringBuilder): Int {
    var at = from
    while (at < end) {
        var c = text[at++]
        if (c == '"') return at
        if (c == '\\') {
            if (at == end) throw UnexpectedMessageException()
            c = text[at++]
        }
        element.append(c)
        if (element.length > MAX_ELEMENT) throw UnexpectedMessageException()
    }
    throw UnexpectedMessageException()
}
