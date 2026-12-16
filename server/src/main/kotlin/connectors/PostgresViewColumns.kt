package ch.nokillswit.connectors

import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED
import java.util.IdentityHashMap

/** A column by the numbers of PostgreSQL's catalog: the table's oid and the column's place in it. */
internal data class CatalogColumn(val table: Long, val position: Int)

private typealias Found = Origins<CatalogColumn>

/**
 * Where the columns of a view come from, by their position, read from its [rule] (`pg_rewrite.ev_action`), the query PostgreSQL runs
 * for it. A source is a column of a table or view this one names; what only filters, joins or orders the rows is none. A rule this
 * code cannot read says nothing.
 */
internal fun postgresColumnOrigins(rule: String): Map<Int, Origins<CatalogColumn>> = readingQuery(emptyMap()) {
    parsePostgresNodes(rule).firstOrNull()?.takeIf { it.kind == "QUERY" }?.let { OriginFinder().all(it) }.orEmpty()
}

/** A query and the one around it, whose tables and common table expressions it can name. */
private class Scope(val query: PostgresNode, val outer: Scope?) {
    fun up(levels: Int): Scope? = generateSequence(this) { it.outer }.drop(levels).firstOrNull()

    fun entry(number: Int): PostgresNode? = query.list("rtable").getOrNull(number - 1) as? PostgresNode
}

/** Over nested expressions and nested queries together. */
private const val MAX_NESTING = 1_500

private class OriginFinder : OriginReader<CatalogColumn>() {
    /**
     * By query and column: a common table expression can be read many times over. An entry that is still being found is empty, which
     * ends a recursive one; what its further rounds do to a value is not seen.
     */
    private val found = IdentityHashMap<PostgresNode, HashMap<Int, Found>>()
    private var nesting = 0

    fun all(query: PostgresNode): Map<Int, Found> = query.list("targetList").filterIsInstance<PostgresNode>()
        .filter { it.text("resjunk") != "true" }.mapNotNull { it.int("resno") }
        .associateWith { output(Scope(query, null), it) }.filterValues { it.isNotEmpty() }

    /** The origins of the result column [number] of a query. */
    private fun output(scope: Scope, number: Int): Found {
        val known = found.getOrPut(scope.query) { HashMap() }
        known[number]?.let { return it }
        known[number] = emptyMap()
        val parts = scope.query.node("setOperations")
        val origins = if (parts != null) {
            leaves(parts).map { entry -> scope.entry(entry)?.node("subquery")?.let { output(Scope(it, scope), number) }.orEmpty() }.merged()
        } else {
            val target = scope.query.list("targetList").firstOrNull { it is PostgresNode && it.int("resno") == number }
            (target as? PostgresNode)?.node("expr")?.let { origins(it, scope) }.orEmpty()
        }
        known[number] = origins
        return origins
    }

    /** The queries a UNION or INTERSECT puts together; what an EXCEPT takes away is in no row. */
    private fun leaves(part: PostgresNode): List<Int> = when (part.kind) {
        "RANGETBLREF" -> listOfNotNull(part.int("rtindex"))
        else -> listOfNotNull(part.node("larg"), part.node("rarg").takeIf { part.int("op") != EXCEPT }).flatMap(::leaves)
    }

    private fun origins(part: Any, scope: Scope): Found {
        if (++nesting > MAX_NESTING) throw UnreadableQueryException("nested too deeply")
        return when (part) {
            is PostgresNode -> expression(part, scope)
            is List<*> -> part.filterNotNull().map { origins(it, scope) }.merged()
            else -> emptyMap()
        }.also { nesting-- }
    }

    private fun expression(part: PostgresNode, scope: Scope): Found = when {
        part.kind == "VAR" -> column(part, scope)
        part.kind == "SUBLINK" -> subquery(part, scope)
        // What an aggregate only orders its rows by.
        part.kind == "TARGETENTRY" && part.text("resjunk") == "true" -> emptyMap()
        part.kind in SAME_VALUE -> origins(part.children(), scope)
        part.kind in OVER_MANY_ROWS -> origins(part.children(), scope).atLeast(AGGREGATED)
        else -> origins(part.children(), scope).atLeast(TRANSFORMED)
    }

    private fun subquery(link: PostgresNode, scope: Scope): Found {
        val result = link.node("subselect")?.let { output(Scope(it, scope), 1) }.orEmpty()
        return when (link.int("subLinkType")) {
            // Whether there is a row says nothing of what is in it.
            EXISTS -> emptyMap()
            ONE_VALUE -> result
            else -> listOf(result, link.node("testexpr")?.let { origins(it, scope) }.orEmpty()).merged().atLeast(TRANSFORMED)
        }
    }

    private fun column(variable: PostgresNode, from: Scope): Found {
        val scope = from.up(variable.int("varlevelsup") ?: 0) ?: return emptyMap()
        val number = variable.int("varattno")?.takeIf { it > 0 } ?: return emptyMap()
        val entry = scope.entry(variable.int("varno") ?: 0) ?: return emptyMap()
        return when (entry.int("rtekind")) {
            TABLE -> mapOf(CatalogColumn(entry.long("relid") ?: return emptyMap(), number) to COPY)
            SUBQUERY -> entry.node("subquery")?.let { output(Scope(it, scope), number) }.orEmpty()
            JOIN -> entry.list("joinaliasvars").getOrNull(number - 1)?.let { origins(it, scope) }.orEmpty()
            GROUP -> entry.list("groupexprs").getOrNull(number - 1)?.let { origins(it, scope) }.orEmpty()
            FUNCTION -> function(entry, number)?.let { origins(it, scope) }.orEmpty().atLeast(TRANSFORMED)
            COMMON_TABLE -> commonTable(entry, scope, number)
            else -> emptyMap()
        }
    }

    /** The one of several functions side by side that gives the column [number]; behind them all stands the number of the row. */
    private fun function(entry: PostgresNode, number: Int): PostgresNode? {
        var last = 0
        return entry.list("functions").filterIsInstance<PostgresNode>().firstOrNull {
            last += it.int("funccolcount") ?: 0
            number <= last
        }
    }

    private fun commonTable(entry: PostgresNode, from: Scope, number: Int): Found {
        val scope = from.up(entry.int("ctelevelsup") ?: 0) ?: return emptyMap()
        val name = entry.text("ctename")
        val table = scope.query.list("cteList").firstOrNull { it is PostgresNode && it.text("ctename") == name } as? PostgresNode
        return table?.node("ctequery")?.let { output(Scope(it, scope), number) }.orEmpty()
    }

    private companion object {
        /** `RTEKind`, `SetOperation` and `SubLinkType` of PostgreSQL's sources. */
        const val TABLE = 0
        const val SUBQUERY = 1
        const val JOIN = 2
        const val FUNCTION = 3
        const val COMMON_TABLE = 6
        const val GROUP = 9
        const val EXCEPT = 3
        const val EXISTS = 0
        const val ONE_VALUE = 4

        /** A change of the type's name or its sort order only. */
        val SAME_VALUE = setOf("RELABELTYPE", "COLLATEEXPR", "TARGETENTRY")
        val OVER_MANY_ROWS = setOf("AGGREF", "WINDOWFUNC")
    }
}
