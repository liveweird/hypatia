package ch.nokillswit.query

/* Nodes, relationships, arrows, ranges and property maps. */

internal fun parsePattern(cursor: TokenCursor): Pattern {
    rejectPathVariable(cursor)
    val start = cursor.peek().span
    val nodes = mutableListOf(parseNode(cursor))
    val edges = mutableListOf<EdgePattern>()
    while (cursor.check(TokenKind.MINUS) || cursor.check(TokenKind.LT)) {
        edges += parseEdge(cursor)
        nodes += parseNode(cursor)
    }
    return Pattern(nodes, edges, start.until(cursor.previous().span))
}

private fun rejectPathVariable(cursor: TokenCursor) {
    if (cursor.peek().isName() && cursor.peek(1).kind == TokenKind.EQ) {
        throw unsupported(cursor.peek().span, "Path variables are not supported")
    }
}

private fun parseNode(cursor: TokenCursor): NodePattern {
    val open = cursor.expect(TokenKind.LPAREN)
    val variable = if (cursor.peek().isName()) parseVariableName(cursor) else null
    val labels = parseLabels(cursor)
    val properties = if (cursor.check(TokenKind.LBRACE)) parsePropertyMap(cursor) else emptyMap()
    if (cursor.checkKeyword("WHERE")) throw unsupported(cursor.peek().span, "WHERE belongs after the pattern, not inside a node")
    val close = cursor.expect(TokenKind.RPAREN)
    return NodePattern(variable, labels, properties, open.span.until(close.span))
}

private fun parseLabels(cursor: TokenCursor): List<String> {
    if (cursor.match(TokenKind.COLON) == null) return emptyList()
    val labels = parseAlternatives(cursor, "a label")
    if (cursor.check(TokenKind.COLON)) {
        throw unsupported(cursor.peek().span, "An asset has exactly one label: write :Table|Column for either")
    }
    return labels
}

private fun parseAlternatives(cursor: TokenCursor, what: String): List<String> {
    val names = mutableListOf(parseKey(cursor, what))
    while (cursor.match(TokenKind.PIPE) != null) {
        cursor.match(TokenKind.COLON) // `:A|:B` is the older spelling of `:A|B`
        names += parseKey(cursor, what)
    }
    return names
}

internal fun parseKey(cursor: TokenCursor, what: String): String {
    if (!cursor.check(TokenKind.IDENT) && !cursor.check(TokenKind.BACKTICK_IDENT)) cursor.unexpected(what)
    return cursor.advance().text
}

/**
 * `-[body]->`, `<-[body]-`, `-[body]-` and the same without a body. Every piece of an arrow touches the next: a space inside it is an
 * error rather than a guess.
 */
private fun parseEdge(cursor: TokenCursor): EdgePattern {
    val start = cursor.peek().span
    val incoming = cursor.match(TokenKind.LT)
    val dash = cursor.expect(TokenKind.MINUS)
    incoming?.let { requireAdjacent(cursor, it, dash) }
    var last = dash
    var variable: String? = null
    var types = emptyList<String>()
    var range: IntRange? = null
    if (cursor.check(TokenKind.LBRACKET) && cursor.adjacent(dash, cursor.peek())) {
        cursor.advance()
        if (cursor.peek().isName()) variable = parseVariableName(cursor)
        if (cursor.match(TokenKind.COLON) != null) types = parseAlternatives(cursor, "a relationship type")
        if (cursor.check(TokenKind.STAR)) range = parseRange(cursor)
        if (cursor.check(TokenKind.LBRACE)) {
            throw unsupported(cursor.peek().span, "A property map on a relationship is not supported: use WHERE")
        }
        last = cursor.expect(TokenKind.RBRACKET)
    }
    val closing = cursor.expect(TokenKind.MINUS)
    requireAdjacent(cursor, last, closing)
    last = closing
    val outgoing = cursor.check(TokenKind.GT) && cursor.adjacent(last, cursor.peek())
    if (outgoing) last = cursor.advance()
    val direction = when {
        outgoing && incoming != null -> EdgeDirection.UNDIRECTED
        incoming != null -> EdgeDirection.IN
        outgoing -> EdgeDirection.OUT
        else -> EdgeDirection.UNDIRECTED
    }
    return EdgePattern(variable, types, direction, range, start.until(last.span))
}

private fun requireAdjacent(cursor: TokenCursor, a: Token, b: Token) {
    if (!cursor.adjacent(a, b)) throw QueryException(QueryCode.SYNTAX.at(b.span, "An arrow must not have a gap in it"))
}

/** `*`, `*n`, `*n..`, `*..m`, `*n..m`; a missing bound is 1 or [MAX_QUERY_HOPS]. */
private fun parseRange(cursor: TokenCursor): IntRange {
    val star = cursor.expect(TokenKind.STAR).span
    val min = cursor.match(TokenKind.NUMBER)
    val range = if (cursor.match(TokenKind.DOTDOT) != null) {
        val max = cursor.match(TokenKind.NUMBER)
        bound(min, 1)..bound(max, MAX_QUERY_HOPS)
    } else {
        bound(min, 1)..bound(min, MAX_QUERY_HOPS)
    }
    if (range.isEmpty() || range.last > MAX_QUERY_HOPS) {
        val message = "A range runs from 0 to at most $MAX_QUERY_HOPS steps, smaller bound first"
        throw QueryException(QueryCode.INVALID_RANGE.at(star.until(cursor.previous().span), message))
    }
    return range
}

private fun bound(token: Token?, default: Int): Int {
    if (token == null) return default
    return token.text.toIntOrNull() ?: throw QueryException(QueryCode.INVALID_RANGE.at(token.span, "A range bound is a whole number"))
}

private fun parsePropertyMap(cursor: TokenCursor): Map<String, Literal> {
    cursor.expect(TokenKind.LBRACE)
    val map = linkedMapOf<String, Literal>()
    if (!cursor.check(TokenKind.RBRACE)) {
        do {
            val key = parseKey(cursor, "a property")
            cursor.expect(TokenKind.COLON)
            map[key] = parseLiteral(cursor)
        } while (cursor.match(TokenKind.COMMA) != null)
    }
    cursor.expect(TokenKind.RBRACE)
    return map
}
