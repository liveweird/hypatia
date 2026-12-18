package ch.nokillswit.connectors

/** A node of a query as PostgreSQL stores it: its kind and those of its fields that [parsePostgresNodes] keeps. */
internal class PostgresNode(val kind: String, private val fields: Map<String, Any>) {
    fun node(field: String): PostgresNode? = fields[field] as? PostgresNode

    /** The items of a list, also those that are no node, so that positions stay right. */
    fun list(field: String): List<Any> = (fields[field] as? List<*>).orEmpty().filterNotNull()

    fun int(field: String): Int? = (fields[field] as? String)?.toIntOrNull()

    fun long(field: String): Long? = (fields[field] as? String)?.toLongOrNull()

    fun text(field: String): String? = fields[field] as? String

    /** Every node or list among the fields. */
    fun children(): List<Any> = fields.values.filter { it !is String }
}

/**
 * Reads the text of a `pg_node_tree`, such as `({QUERY :rtable ({RANGETBLENTRY :relid 16384 …}) …})`: nodes in braces, lists in
 * parentheses, a backslash before a character that would mean something. What the fields are called changes little between versions,
 * which ones there are and their order do, so a field that is not known is passed over.
 */
internal fun parsePostgresNodes(text: String): List<PostgresNode> =
    (PostgresNodeParser(text).value(keep = true) as? List<*>).orEmpty().filterIsInstance<PostgresNode>()

/**
 * What a rule of [MAX_RULE] characters can hold at the most: a node takes three characters (`{A}`), and `(1)` holds two items (itself
 * and the word in it) in three. The server decides how long the text is, and a text of four million characters is 1.4 million nodes,
 * some 170 MiB. Past these a rule is not read, whatever its length.
 */
private const val MAX_NODES = MAX_RULE / 3
private const val MAX_ITEMS = MAX_RULE * 2 / 3

/** Deeper than an honest query nests, and shallow enough for the stack. */
private const val MAX_DEPTH = 800

/** The fields whose plain values say where a column comes from. */
private val KEPT_VALUES = setOf(
    "varno", "varattno", "varlevelsup", "rtekind", "relid", "resno", "resjunk", "ctename", "ctelevelsup", "rtindex", "subLinkType",
    "op", "funccolcount",
)

/** Parts of a query that filter, group and order its rows, or say how it was written: none of them is where a value comes from. */
private val PASSED_OVER = setOf(
    "jointree", "eref", "alias", "groupClause", "groupingSets", "havingQual", "windowClause", "distinctClause", "sortClause", "rowMarks",
    "rteperminfos", "returningList", "mergeActionList", "constraintDeps", "withCheckOptions", "securityQuals", "limitOffset", "limitCount",
    "ctecolnames", "aliascolnames", "constvalue", "aggorder", "aggdistinct", "aggfilter", "varnullingrels", "joinleftcols", "joinrightcols",
)

private class PostgresNodeParser(private val text: String) {
    private var at = 0
    private var depth = 0
    private var nodes = 0
    private var items = 0

    /** A node, a list or a plain value; null when it is not to be kept. */
    fun value(keep: Boolean): Any? {
        skipBlanks()
        return when (peek()) {
            '{' -> nested { node(keep) }
            '(' -> nested { list(keep) }
            else -> word(keep)
        }
    }

    private fun <T> nested(read: () -> T): T {
        if (++depth > MAX_DEPTH) throw UnreadableQueryException("nested too deeply")
        at++
        return read().also { depth-- }
    }

    private fun node(keep: Boolean): PostgresNode? {
        if (keep && ++nodes > MAX_NODES) throw UnreadableQueryException("more nodes than a rule of $MAX_RULE characters can hold")
        val kind = word(keep).orEmpty()
        val fields = if (keep) HashMap<String, Any>() else null
        while (true) {
            skipBlanks()
            when (peek()) {
                '}' -> {
                    at++
                    return fields?.let { PostgresNode(kind, it) }
                }
                ':' -> {
                    at++
                    field(checkNotNull(word(keep = true)), fields)
                }
                // The rest of a value in several words, like the bytes of a constant.
                else -> value(keep = false)
            }
        }
    }

    private fun field(name: String, fields: HashMap<String, Any>?) {
        val value = value(keep = fields != null && name !in PASSED_OVER) ?: return
        if (value !is String || name in KEPT_VALUES) fields?.put(name, value)
    }

    private fun list(keep: Boolean): List<Any>? {
        val kept = if (keep) ArrayList<Any>() else null
        while (true) {
            skipBlanks()
            if (peek() == ')') {
                at++
                return kept
            }
            value(keep)?.let {
                if (kept != null && ++items > MAX_ITEMS) {
                    throw UnreadableQueryException("more items than a rule of $MAX_RULE characters can hold")
                }
                kept?.add(it)
            }
        }
    }

    private fun word(keep: Boolean): String? {
        val start = at
        var escaped = false
        while (at < text.length && !text[at].endsWord()) {
            if (text[at] == '\\') {
                escaped = true
                at++
            }
            at++
        }
        if (at == start) throw UnreadableQueryException("a value is missing at $at")
        at = minOf(at, text.length)
        if (!keep) return null
        val word = text.substring(start, at)
        return if (escaped) word.replace(ESCAPE, "$1") else word
    }

    private fun Char.endsWord() = this == ' ' || this == '\n' || this == '\t' || this in "(){}"

    private fun skipBlanks() {
        while (at < text.length && (text[at] == ' ' || text[at] == '\n' || text[at] == '\t')) at++
    }

    private fun peek(): Char = text.getOrNull(at) ?: throw UnreadableQueryException("it ends too early")

    private companion object {
        val ESCAPE = Regex("""\\(.)""", RegexOption.DOT_MATCHES_ALL)
    }
}
