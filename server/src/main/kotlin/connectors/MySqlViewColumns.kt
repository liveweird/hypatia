package ch.nokillswit.connectors

import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED

/**
 * Where each column of a view comes from, in their order, read from the [definition] MySQL or MariaDB writes of it (`MySqlText.kt`
 * says how). What only filters, joins, groups or orders the rows is no source, and what is not recognised says nothing.
 */
internal fun mySqlColumnOrigins(definition: String): List<Origins<ColumnName>> = readingQuery(emptyList()) {
    MySqlQueryReader().outputs(sqlPieces(definition), null).map { it.origins }
}

/** A result column of a query: the name others read it by, and where it comes from. */
private class Output(val name: String, val origins: Origins<ColumnName>)

/** Something in a FROM clause, or a common table expression: where the column of a name comes from. */
private fun interface Source {
    fun column(name: String): Origins<ColumnName>
}

/** What a query can name: its own tables first, then those of the query around it. */
private class Names(private val outer: Names?) {
    private val tables = HashMap<String, Source>()
    private val expressions = HashMap<String, Source>()

    fun table(name: String): Source? = tables[name] ?: outer?.table(name)

    /** MariaDB writes the name of a common table expression without quotes where it is defined. */
    fun expression(name: String): Source? = expressions[name.lowercase()] ?: outer?.expression(name)

    fun addTable(name: String, source: Source) {
        tables[name] = source
    }

    fun addExpression(name: String, source: Source) {
        expressions[name.lowercase()] = source
    }
}

private val SELECT_OPTIONS = setOf(
    "distinct", "all", "distinctrow", "high_priority", "straight_join", "sql_small_result", "sql_big_result", "sql_buffer_result",
    "sql_calc_found_rows", "sql_no_cache", "sql_cache",
)
private val SET_OPERATIONS = setOf("union", "except", "intersect", "minus")
private val AFTER_FROM = setOf("where", "group", "having", "window", "order", "limit", "offset", "fetch", "procedure", "for", "into")
private val AGGREGATES = setOf(
    "avg", "bit_and", "bit_or", "bit_xor", "count", "group_concat", "json_arrayagg", "json_objectagg", "max", "min", "std", "stddev",
    "stddev_pop", "stddev_samp", "sum", "var_pop", "var_samp", "variance",
)

/** Where the values of an aggregate end and the order it takes them in begins. */
private val AFTER_VALUES = setOf("order", "separator")

private class MySqlQueryReader : OriginReader<ColumnName>() {
    /** The result columns of a query, its common table expressions and the parts of a UNION included. */
    fun outputs(pieces: List<SqlPiece>, outer: Names?): List<Output> {
        val names = Names(outer)
        val query = if (pieces.firstOrNull().isWord("with")) commonTables(pieces.drop(1), names) else pieces
        val parts = selects(query).map { part ->
            val rest = part.dropWhile { it is SqlPiece.Word && it.text in SELECT_OPTIONS }
            val nested = rest.firstOrNull() as? SqlPiece.Group
            if (nested != null) outputs(nested.pieces, names) else selected(rest, names)
        }
        // The first part names the columns.
        return parts.first().mapIndexed { index, output ->
            Output(output.name, parts.mapNotNull { it.getOrNull(index)?.origins }.merged())
        }
    }

    /** The queries a UNION or INTERSECT puts together; what an EXCEPT takes away is in no row. An INTERSECT goes before either. */
    private fun selects(query: List<SqlPiece>): List<List<SqlPiece>> {
        val between = query.mapNotNull { piece -> (piece as? SqlPiece.Word)?.text?.takeIf { it in SET_OPERATIONS } }
        var kept = true
        return query.splitAt { it is SqlPiece.Word && it.text in SET_OPERATIONS }.filterIndexed { index, _ ->
            kept = when (between.getOrNull(index - 1)) {
                "except", "minus" -> false
                "intersect" -> kept
                else -> true
            }
            kept
        }
    }

    /** Reads `name (columns) AS (query), …` into [names] and returns what follows. */
    private fun commonTables(pieces: List<SqlPiece>, names: Names): List<SqlPiece> {
        var rest = if (pieces.firstOrNull().isWord("recursive")) pieces.drop(1) else pieces
        while (true) {
            val name = when (val first = rest.firstOrNull()) {
                is SqlPiece.Name -> first.text
                is SqlPiece.Word -> first.text
                else -> unreadable()
            }
            val columns = (rest.getOrNull(1) as? SqlPiece.Group)?.pieces?.filterIsInstance<SqlPiece.Name>()?.map { it.text }
            val body = rest.drop(if (columns == null) 1 else 2)
            val query = body.getOrNull(1) as? SqlPiece.Group
            if (!body.firstOrNull().isWord("as") || query == null) unreadable()
            names.addExpression(name, QuerySource(query.pieces, names, columns))
            rest = body.drop(2)
            if (!rest.firstOrNull().isSign(",")) return rest
            rest = rest.drop(1)
        }
    }

    private fun selected(pieces: List<SqlPiece>, outer: Names): List<Output> {
        if (!pieces.firstOrNull().isWord("select")) unreadable()
        val query = pieces.drop(1).dropWhile { it is SqlPiece.Word && it.text in SELECT_OPTIONS }
        val results = query.takeWhile { !it.isWord("from") }
        val names = Names(outer)
        val from = query.drop(results.size + 1).takeWhile { it !is SqlPiece.Word || it.text !in AFTER_FROM }
        readTables(from, names)
        return results.splitAt { it.isSign(",") }.map { item ->
            // Only the columns of a subquery that is one value have no name, and need none.
            val name = (item.lastOrNull() as? SqlPiece.Name)?.takeIf { item.getOrNull(item.size - 2).isWord("as") }
            Output(name?.text.orEmpty(), value(if (name == null) item else item.dropLast(2), names))
        }
    }

    // --- FROM --------------------------------------------------------------------------------------------------------------------

    private fun readTables(pieces: List<SqlPiece>, names: Names) {
        var at = 0
        while (at < pieces.size) at = readTable(pieces, at, names)
    }

    /** Adds the table that starts at [from], if one does, to [names]; returns where to go on. */
    private fun readTable(pieces: List<SqlPiece>, from: Int, names: Names): Int {
        val piece = pieces[from]
        val next = pieces.getOrNull(from + 1)
        return when {
            piece is SqlPiece.Name -> {
                val whole = nameAt(pieces, from)
                val end = from + 2 * whole.size - 1
                val alias = aliasAt(pieces, end)
                val source = if (whole.size == 1) names.expression(whole[0]) else tableSource(whole)
                if (source != null) names.addTable(alias ?: whole.last(), source)
                if (alias == null) end else end + 1
            }
            piece is SqlPiece.Group && piece.isQuery() -> {
                aliasAt(pieces, from + 1)?.let { names.addTable(it, QuerySource(piece.pieces, names, null)) }
                from + 2
            }
            piece is SqlPiece.Group -> {
                readTables(piece.pieces, names)
                from + 1
            }
            // The condition of a join: the next table comes after the next comma or the next word that joins.
            piece.isWord("on") || piece.isWord("using") ->
                (from + 1 until pieces.size).firstOrNull { pieces[it].startsTable() } ?: pieces.size
            // A table made by a function, such as JSON_TABLE: all of it comes from what the function is given.
            piece is SqlPiece.Word && next is SqlPiece.Group && !next.isQuery() && piece.text !in JOINS &&
                aliasAt(pieces, from + 2) != null -> {
                val all = parts(next.pieces, names).atLeast(TRANSFORMED)
                names.addTable(checkNotNull(aliasAt(pieces, from + 2))) { all }
                from + 3
            }
            else -> from + 1
        }
    }

    private fun aliasAt(pieces: List<SqlPiece>, at: Int): String? = (pieces.getOrNull(at) as? SqlPiece.Name)?.text

    private fun SqlPiece.startsTable() = isSign(",") || (this is SqlPiece.Word && text in JOINS)

    private fun tableSource(name: List<String>): Source {
        val table = TableName(name[name.size - 2], name.last())
        return Source { column -> mapOf(ColumnName(table, column) to COPY) }
    }

    /** Read when the first of its columns is asked for; one that reads itself finds nothing there. */
    private inner class QuerySource(
        private val pieces: List<SqlPiece>,
        private val names: Names,
        private val columns: List<String>?,
    ) : Source {
        private var found: Map<String, Origins<ColumnName>>? = null

        override fun column(name: String): Origins<ColumnName> {
            val known = found ?: run {
                found = emptyMap()
                val outputs = outputs(pieces, names)
                outputs.mapIndexed { index, output -> (columns?.getOrNull(index) ?: output.name).lowercase() to output.origins }
                    .toMap().also { found = it }
            }
            return known[name.lowercase()].orEmpty()
        }
    }

    // --- Values ------------------------------------------------------------------------------------------------------------------

    /** Where the value of an expression comes from. */
    private fun value(pieces: List<SqlPiece>, names: Names): Origins<ColumnName> {
        val only = pieces.singleOrNull() as? SqlPiece.Group
        if (only != null && only.isQuery()) return outputs(only.pieces, names).firstOrNull()?.origins.orEmpty()
        if (only != null) return value(only.pieces, names)
        val whole = if (pieces.firstOrNull() is SqlPiece.Name) nameAt(pieces, 0) else emptyList()
        if (whole.isNotEmpty() && pieces.size == 2 * whole.size - 1) return column(whole, names)
        return parts(pieces, names).atLeast(TRANSFORMED)
    }

    private fun parts(pieces: List<SqlPiece>, names: Names): Origins<ColumnName> {
        val found = ArrayList<Origins<ColumnName>>()
        var at = 0
        while (at < pieces.size) {
            val piece = pieces[at]
            when (piece) {
                is SqlPiece.Name -> nameAt(pieces, at).let {
                    found += column(it, names)
                    at += 2 * (it.size - 1)
                }
                is SqlPiece.Group -> found += call(pieces.getOrNull(at - 1), piece, pieces.getOrNull(at + 1), names)
                else -> Unit
            }
            at++
        }
        return found.merged()
    }

    /** What stands in parentheses, by the word [before] them and the one [after]. */
    private fun call(before: SqlPiece?, group: SqlPiece.Group, after: SqlPiece?, names: Names): Origins<ColumnName> {
        val word = (before as? SqlPiece.Word)?.text
        return when {
            // Whether there is a row says nothing of what is in it, and a window only says which rows and in what order.
            word == "exists" || word == "over" -> emptyMap()
            group.isQuery() -> value(listOf(group), names)
            word in AGGREGATES || after.isWord("over") ->
                parts(group.pieces.takeWhile { it !is SqlPiece.Word || it.text !in AFTER_VALUES }, names).atLeast(AGGREGATED)
            else -> parts(group.pieces, names)
        }
    }

    private fun column(name: List<String>, names: Names): Origins<ColumnName> = when (name.size) {
        1 -> emptyMap()
        2 -> names.table(name[0])?.column(name[1]).orEmpty()
        else -> tableSource(name.dropLast(1)).column(name.last())
    }

    /** The parts of the name that starts at [from]: they are joined by dots. */
    private fun nameAt(pieces: List<SqlPiece>, from: Int): List<String> = buildList {
        add((pieces[from] as SqlPiece.Name).text)
        var at = from + 1
        while (pieces.getOrNull(at).isSign(".") && pieces.getOrNull(at + 1) is SqlPiece.Name) {
            add((pieces[at + 1] as SqlPiece.Name).text)
            at += 2
        }
    }

    private fun unreadable(): Nothing = throw UnreadableQueryException("not the form the server writes a view in")

    private companion object {
        val JOINS = setOf("join", "left", "right", "inner", "cross", "natural", "straight_join", "full")
    }
}

private fun SqlPiece?.isWord(word: String) = this is SqlPiece.Word && text == word

private fun SqlPiece?.isSign(sign: String) = this is SqlPiece.Sign && text == sign

private fun SqlPiece.Group.isQuery(): Boolean = when (val first = pieces.firstOrNull()) {
    is SqlPiece.Word -> first.text == "select" || first.text == "with"
    is SqlPiece.Group -> first.isQuery() && pieces.drop(1).all { it !is SqlPiece.Word || it.text !in NOT_IN_A_UNION }
    else -> false
}

/** After a query in parentheses: the group is a join, or a value computed from the query's. */
private val NOT_IN_A_UNION =
    setOf("join", "left", "right", "inner", "cross", "straight_join", "is", "and", "or", "not", "in", "like", "between")

private fun List<SqlPiece>.splitAt(separator: (SqlPiece) -> Boolean): List<List<SqlPiece>> {
    val parts = arrayListOf(ArrayList<SqlPiece>())
    forEach { if (separator(it)) parts += ArrayList<SqlPiece>() else parts.last() += it }
    return parts
}
