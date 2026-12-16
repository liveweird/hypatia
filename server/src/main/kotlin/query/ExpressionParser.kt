package ch.nokillswit.query

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/* WHERE: `OR` binds loosest, then `AND`, `NOT`, and the predicates. Literals are shared with property maps. */

/** Deeper nesting than this is refused rather than followed: the parser and the compiler recurse. */
internal const val MAX_EXPRESSION_DEPTH = 64

internal fun parseExpression(cursor: TokenCursor): Expr = parseOr(cursor, 0)

private fun parseOr(cursor: TokenCursor, depth: Int): Expr {
    var left = parseAnd(cursor, depth)
    while (cursor.matchKeyword("OR")) {
        val right = parseAnd(cursor, depth)
        left = Expr.Or(left, right, left.span.until(right.span))
    }
    return left
}

private fun parseAnd(cursor: TokenCursor, depth: Int): Expr {
    var left = parseNot(cursor, depth)
    while (cursor.matchKeyword("AND")) {
        val right = parseNot(cursor, depth)
        left = Expr.And(left, right, left.span.until(right.span))
    }
    return left
}

private fun parseNot(cursor: TokenCursor, depth: Int): Expr {
    if (!cursor.checkKeyword("NOT")) return parsePredicate(cursor, depth)
    val not = cursor.advance()
    val operand = parseNot(cursor, deeper(depth, not))
    return Expr.Not(operand, not.span.until(operand.span))
}

private fun deeper(depth: Int, at: Token): Int {
    if (depth >= MAX_EXPRESSION_DEPTH) {
        throw QueryException(QueryCode.SYNTAX.at(at.span, "The expression nests deeper than $MAX_EXPRESSION_DEPTH levels"))
    }
    return depth + 1
}

private fun parsePredicate(cursor: TokenCursor, depth: Int): Expr {
    rejectClauseKeyword(cursor)
    if (cursor.checkKeyword("EXISTS")) return parseExists(cursor, depth)
    if (cursor.check(TokenKind.LPAREN)) {
        if (startsNodePattern(cursor)) {
            throw unsupported(cursor.peek().span, "Wrap a pattern used as a condition: EXISTS { (a)-[:REFERENCES]->(b) }")
        }
        val inner = deeper(depth, cursor.advance())
        return parseOr(cursor, inner).also { cursor.expect(TokenKind.RPAREN) }
    }
    return parseComparison(cursor, parseOperand(cursor))
}

private fun parseExists(cursor: TokenCursor, depth: Int): Expr {
    val exists = cursor.advance()
    if (cursor.check(TokenKind.LPAREN)) {
        throw unsupported(exists.span, "exists(…) is not supported: use IS NOT NULL for a property, EXISTS { … } for a pattern")
    }
    val inner = deeper(depth, cursor.expect(TokenKind.LBRACE))
    cursor.matchKeyword("MATCH")
    val patterns = parsePatterns(cursor)
    val where = if (cursor.matchKeyword("WHERE")) parseOr(cursor, inner) else null
    val close = cursor.expect(TokenKind.RBRACE)
    return Expr.Exists(patterns, where, exists.span.until(close.span))
}

/** Whether the `(` here opens a node rather than a group: `(:`, `()`, `(a:`, `(a {`, `(a)-` or `(a)<-`. */
private fun startsNodePattern(cursor: TokenCursor): Boolean {
    val first = cursor.peek(1)
    if (first.kind == TokenKind.COLON || first.kind == TokenKind.RPAREN) return true
    if (!first.isName()) return false
    return when (cursor.peek(2).kind) {
        TokenKind.COLON, TokenKind.LBRACE -> true
        TokenKind.RPAREN -> cursor.peek(3).kind == TokenKind.MINUS || cursor.peek(3).kind == TokenKind.LT
        else -> false
    }
}

private val COMPARISONS = mapOf(
    TokenKind.EQ to ComparisonOp.EQUAL,
    TokenKind.NEQ to ComparisonOp.NOT_EQUAL,
    TokenKind.LT to ComparisonOp.LESS,
    TokenKind.LTE to ComparisonOp.LESS_OR_EQUAL,
    TokenKind.GT to ComparisonOp.GREATER,
    TokenKind.GTE to ComparisonOp.GREATER_OR_EQUAL,
)

private fun parseComparison(cursor: TokenCursor, left: Operand): Expr {
    COMPARISONS[cursor.peek().kind]?.let { op ->
        cursor.advance()
        val right = parseOperand(cursor)
        return Expr.Compare(op, left, right, left.span.until(right.span))
    }
    stringOperator(cursor)?.let { op ->
        val right = parseOperand(cursor)
        return Expr.StringOp(op, left, right, left.span.until(right.span))
    }
    if (cursor.matchKeyword("IN")) {
        val right = parseOperand(cursor)
        return Expr.In(left, right, left.span.until(right.span))
    }
    if (cursor.matchKeyword("IS")) {
        val negated = cursor.matchKeyword("NOT")
        return Expr.IsNull(left, negated, left.span.until(cursor.expectKeyword("NULL").span))
    }
    return Expr.Truthy(left, left.span)
}

private fun stringOperator(cursor: TokenCursor): StringOperator? = when {
    cursor.match(TokenKind.MATCHES) != null -> StringOperator.MATCHES
    cursor.matchKeyword("CONTAINS") -> StringOperator.CONTAINS
    cursor.matchKeyword("STARTS") -> StringOperator.STARTS_WITH.also { cursor.expectKeyword("WITH") }
    cursor.matchKeyword("ENDS") -> StringOperator.ENDS_WITH.also { cursor.expectKeyword("WITH") }
    else -> null
}

private fun parseOperand(cursor: TokenCursor): Operand {
    rejectClauseKeyword(cursor)
    val token = cursor.peek()
    if (!token.isName()) return parseLiteral(cursor).let { Operand.Value(it, it.span) }
    if (cursor.peek(1).kind == TokenKind.LPAREN) throw unsupported(token.span, "Functions are not supported")
    val variable = cursor.advance().text
    cursor.expect(TokenKind.DOT)
    val key = parseKey(cursor, "a property")
    return Operand.Property(variable, key, token.span.until(cursor.previous().span))
}

internal fun parseLiteral(cursor: TokenCursor, depth: Int = 0): Literal {
    val token = cursor.peek()
    val value = when {
        token.kind == TokenKind.STRING -> JsonPrimitive(token.text)
        token.kind == TokenKind.NUMBER -> number(token, negative = false)
        token.kind == TokenKind.MINUS && cursor.peek(1).kind == TokenKind.NUMBER -> {
            cursor.advance()
            number(cursor.peek(), negative = true)
        }
        token.isKeyword("TRUE") -> JsonPrimitive(true)
        token.isKeyword("FALSE") -> JsonPrimitive(false)
        token.isKeyword("NULL") -> JsonNull
        token.kind == TokenKind.LBRACKET -> return parseList(cursor, depth)
        else -> cursor.unexpected("a value")
    }
    return Literal(value, token.span.until(cursor.advance().span))
}

private fun number(token: Token, negative: Boolean): JsonPrimitive {
    val sign = if (negative) -1 else 1
    val value: Number? = if ('.' in token.text) {
        token.text.toDoubleOrNull()?.takeIf { it.isFinite() }?.times(sign)
    } else {
        token.text.toLongOrNull()?.times(sign)
    }
    return JsonPrimitive(value ?: throw QueryException(QueryCode.SYNTAX.at(token.span, "The number is out of range")))
}

private fun parseList(cursor: TokenCursor, depth: Int): Literal {
    val open = cursor.advance()
    val inner = deeper(depth, open)
    val items = mutableListOf<JsonElement>()
    if (!cursor.check(TokenKind.RBRACKET)) {
        do items += parseLiteral(cursor, inner).value while (cursor.match(TokenKind.COMMA) != null)
    }
    return Literal(JsonArray(items), open.span.until(cursor.expect(TokenKind.RBRACKET).span))
}
