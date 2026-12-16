package ch.nokillswit.query

import kotlinx.serialization.json.JsonElement

/**
 * The query language's abstract syntax: what `parseQuery` produces and `QueryBinder` gives meaning to. Grammar and semantics:
 * `.claude/docs/query-language.md`. Every node carries a [Span] into the source text so a diagnostic can point at it.
 *
 * Positions are 1-based; [endLine] and [endColumn] are exclusive.
 */
data class Span(val line: Int, val column: Int, val endLine: Int, val endColumn: Int) {
    /** The smallest span covering both. */
    fun until(other: Span): Span = Span(line, column, other.endLine, other.endColumn)
}

/** The whole query: `MATCH…+ RETURN… (LIMIT n)?`. */
data class Query(val matches: List<MatchClause>, val returns: Returns, val limit: Int?)

data class MatchClause(val patterns: List<Pattern>, val where: Expr?)

/** A chain `node (edge node)*`: [edges] has exactly `nodes.size - 1` entries. */
data class Pattern(val nodes: List<NodePattern>, val edges: List<EdgePattern>, val span: Span)

/** `(v:Label|Label2 {key: literal, …})`, every part optional. Names are as written. */
data class NodePattern(
    val variable: String?,
    val labels: List<String>,
    val properties: Map<String, Literal>,
    val span: Span,
)

enum class EdgeDirection { OUT, IN, UNDIRECTED }

/** `-[r:TYPE|TYPE2 *min..max]->`. [range] is null for a single hop; `*` alone parses to `1..MAX_QUERY_HOPS`. */
data class EdgePattern(
    val variable: String?,
    val types: List<String>,
    val direction: EdgeDirection,
    val range: IntRange?,
    val span: Span,
)

/** `RETURN *` or `RETURN v1, v2`. `DISTINCT` is accepted and dropped: a result is a set anyway. */
sealed interface Returns {
    val span: Span

    data class All(override val span: Span) : Returns

    data class Variables(val names: List<String>, override val span: Span) : Returns
}

sealed interface Expr {
    val span: Span

    data class And(val left: Expr, val right: Expr, override val span: Span) : Expr

    data class Or(val left: Expr, val right: Expr, override val span: Span) : Expr

    data class Not(val operand: Expr, override val span: Span) : Expr

    data class Compare(val op: ComparisonOp, val left: Operand, val right: Operand, override val span: Span) : Expr

    /** `left IN right`: a literal list, or a list property on the right. */
    data class In(val left: Operand, val right: Operand, override val span: Span) : Expr

    data class StringOp(val op: StringOperator, val left: Operand, val right: Operand, override val span: Span) : Expr

    data class IsNull(val operand: Operand, val negated: Boolean, override val span: Span) : Expr

    /** A bare operand as a predicate. */
    data class Truthy(val operand: Operand, override val span: Span) : Expr

    /** `EXISTS { pattern (, pattern)* (WHERE expr)? }`: whether the patterns match anything, given the outer variables. */
    data class Exists(val patterns: List<Pattern>, val where: Expr?, override val span: Span) : Expr
}

/** The expressions directly below this one; an `EXISTS` block is a scope of its own and not entered. */
internal fun Expr.children(): List<Expr> = when (this) {
    is Expr.And -> listOf(left, right)
    is Expr.Or -> listOf(left, right)
    is Expr.Not -> listOf(operand)
    else -> emptyList()
}

internal fun Expr.operands(): List<Operand> = when (this) {
    is Expr.Compare -> listOf(left, right)
    is Expr.In -> listOf(left, right)
    is Expr.StringOp -> listOf(left, right)
    is Expr.IsNull -> listOf(operand)
    is Expr.Truthy -> listOf(operand)
    else -> emptyList()
}

/** This expression and everything below it, `EXISTS` blocks themselves included but not entered. */
internal fun Expr.walk(): Sequence<Expr> = sequence {
    yield(this@walk)
    children().forEach { yieldAll(it.walk()) }
}

enum class ComparisonOp(val sql: String) {
    EQUAL("="), NOT_EQUAL("<>"), LESS("<"), LESS_OR_EQUAL("<="), GREATER(">"), GREATER_OR_EQUAL(">=")
}

enum class StringOperator(val text: String) {
    CONTAINS("CONTAINS"), STARTS_WITH("STARTS WITH"), ENDS_WITH("ENDS WITH"), MATCHES("=~")
}

sealed interface Operand {
    val span: Span

    /** `variable.key`. */
    data class Property(val variable: String, val key: String, override val span: Span) : Operand

    data class Value(val literal: Literal, override val span: Span) : Operand
}

/** A string, number, boolean, `null`, or a list of those. */
data class Literal(val value: JsonElement, val span: Span)
