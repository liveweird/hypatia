package ch.nokillswit.connectors

/*
 * Reading SQL the way MySQL and MariaDB write it themselves in `information_schema`: every name in backticks, every table with its
 * schema, every join spelled out. It is never run, and what is not recognised is passed over.
 */

private enum class Part { NAME, WORD, SIGN }

/** Calls [onPart] for each name, word and sign of [sql], which is everything but the text of strings. */
private fun eachPart(sql: String, onPart: (Part, String) -> Unit) {
    var at = 0
    while (at < sql.length) {
        val c = sql[at]
        val start = at
        when {
            c == '`' -> {
                at = endOfQuoted(sql, at, backslash = false)
                onPart(Part.NAME, sql.substring(start + 1, maxOf(start + 1, at - 1)).replace("``", "`"))
            }
            c == '\'' || c == '"' -> at = endOfQuoted(sql, at, backslash = true)
            c.isLetterOrDigit() || c == '_' -> {
                while (at < sql.length && (sql[at].isLetterOrDigit() || sql[at] == '_')) at++
                onPart(Part.WORD, sql.substring(start, at).lowercase())
            }
            else -> {
                at++
                if (!c.isWhitespace()) onPart(Part.SIGN, c.toString())
            }
        }
    }
}

/** The position after the quoted text that starts at [from]; a quote inside is doubled, or escaped with a [backslash]. */
private fun endOfQuoted(sql: String, from: Int, backslash: Boolean): Int {
    val quote = sql[from]
    var at = from + 1
    while (at < sql.length) {
        when {
            sql[at] == '\\' && backslash -> at += 2
            sql[at] != quote -> at++
            sql.getOrNull(at + 1) == quote -> at += 2
            else -> return at + 1
        }
    }
    return sql.length
}

/** Every name in [sql], in order. */
internal fun quotedNames(sql: String): List<String> = buildList { eachPart(sql) { part, text -> if (part == Part.NAME) add(text) } }

private val READS = setOf("from", "join", "straight_join")

/** The tables a view's [definition] reads: the names with a schema that follow `from` or `join`, whatever parentheses are between. */
internal fun tablesReadBy(definition: String): List<TableName> = buildList {
    var expected = false
    var schema: String? = null
    var dot = false
    eachPart(definition) { part, text ->
        when {
            part == Part.WORD -> {
                expected = text in READS
                schema = null
            }
            part == Part.SIGN && text == "(" && schema == null -> Unit
            part == Part.SIGN && text == "." && schema != null -> dot = true
            part == Part.NAME && expected && schema == null -> schema = text
            part == Part.NAME && dot -> {
                add(TableName(schema, text))
                expected = false
                schema = null
            }
            else -> {
                expected = false
                schema = null
            }
        }
        if (text != ".") dot = false
    }
}

/** Read SQL: its names, words and signs, with what stands in parentheses in one piece. */
internal sealed interface SqlPiece {
    class Name(val text: String) : SqlPiece

    class Word(val text: String) : SqlPiece

    class Sign(val text: String) : SqlPiece

    class Group(val pieces: List<SqlPiece>) : SqlPiece
}

/** Deeper than an honest query nests, and shallow enough for the stack. */
private const val MAX_NESTING = 200

internal fun sqlPieces(sql: String): List<SqlPiece> {
    val open = ArrayDeque(listOf(ArrayList<SqlPiece>()))
    eachPart(sql) { part, text ->
        when {
            part == Part.NAME -> open.last() += SqlPiece.Name(text)
            part == Part.WORD -> open.last() += SqlPiece.Word(text)
            text == "(" -> open.addLast(ArrayList())
            text == ")" && open.size > 1 -> open.removeLast().let { open.last() += SqlPiece.Group(it) }
            else -> open.last() += SqlPiece.Sign(text)
        }
        if (open.size > MAX_NESTING) throw UnreadableQueryException("nested too deeply")
    }
    if (open.size > 1) throw UnreadableQueryException("a parenthesis is not closed")
    return open.single()
}
