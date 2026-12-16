package ch.nokillswit.query

/*
 * The parser: recursive descent over `lex`'s tokens. Clauses and the refused keywords live here, nodes and relationships in
 * `PatternParser.kt`, WHERE expressions in `ExpressionParser.kt`; all share [TokenCursor]. Keywords are ordinary identifiers to the
 * lexer, but may not name a variable. The parser stops at its first error, unlike the binder, which reports all it finds.
 */

/** Parses [text]; throws [QueryException] on the first thing that is not a query. */
internal fun parseQuery(text: String): Query {
    if (text.length > MAX_QUERY_LENGTH) {
        throw QueryException(QueryCode.QUERY_TOO_LONG.at(null, "The query is longer than $MAX_QUERY_LENGTH characters"))
    }
    return parseQuery(TokenCursor(lex(text)))
}

/** A position in the lexed [tokens]; the grammar never needs to go back. */
internal class TokenCursor(private val tokens: List<Token>) {
    private var index = 0

    fun peek(offset: Int = 0): Token = tokens.getOrElse(index + offset) { tokens.last() }

    fun previous(): Token = tokens[maxOf(index - 1, 0)]

    fun advance(): Token = peek().also { if (index < tokens.size - 1) index++ }

    fun check(kind: TokenKind): Boolean = peek().kind == kind

    fun match(kind: TokenKind): Token? = if (check(kind)) advance() else null

    fun expect(kind: TokenKind): Token {
        if (!check(kind)) unexpected(describeKind(kind))
        return advance()
    }

    fun checkKeyword(keyword: String): Boolean = peek().isKeyword(keyword)

    fun matchKeyword(keyword: String): Boolean = checkKeyword(keyword).also { if (it) advance() }

    fun expectKeyword(keyword: String): Token {
        if (!checkKeyword(keyword)) unexpected("'$keyword'")
        return advance()
    }

    /** True when [b] follows [a] in the source text with nothing between them. */
    fun adjacent(a: Token, b: Token): Boolean = a.offset + a.text.length == b.offset

    fun unexpected(expected: String): Nothing {
        val token = peek()
        val found = if (token.kind == TokenKind.EOF) "the end of the query" else "'${token.text}'"
        throw QueryException(QueryCode.SYNTAX.at(token.span, "Expected $expected but found $found"))
    }
}

internal fun Token.isKeyword(keyword: String): Boolean = kind == TokenKind.IDENT && text.equals(keyword, ignoreCase = true)

private fun describeKind(kind: TokenKind): String = when (kind) {
    TokenKind.LPAREN -> "'('"
    TokenKind.RPAREN -> "')'"
    TokenKind.RBRACKET -> "']'"
    TokenKind.LBRACE -> "'{'"
    TokenKind.RBRACE -> "'}'"
    TokenKind.COLON -> "':'"
    TokenKind.DOT -> "'.'"
    TokenKind.MINUS -> "'-'"
    TokenKind.EOF -> "the end of the query"
    TokenKind.NUMBER -> "a number"
    else -> kind.name
}

/** Cypher this subset leaves out, refused by name wherever a clause or an operand may start. */
private val REFUSED_KEYWORDS: Set<String> = setOf(
    "OPTIONAL", "CREATE", "MERGE", "SET", "DELETE", "DETACH", "REMOVE", "CALL", "WITH", "UNWIND", "FOREACH", "LOAD", "UNION", "ORDER",
    "SKIP", "CASE", "XOR",
)
private val RESERVED_WORDS: Set<String> = REFUSED_KEYWORDS + setOf(
    "MATCH", "WHERE", "RETURN", "LIMIT", "DISTINCT", "AND", "OR", "NOT", "IN", "CONTAINS", "STARTS", "ENDS", "IS", "NULL", "TRUE",
    "FALSE", "AS", "EXISTS",
)

internal fun Token.isName(): Boolean = kind == TokenKind.IDENT && text.uppercase() !in RESERVED_WORDS

internal fun unsupported(span: Span, message: String): QueryException = QueryException(QueryCode.UNSUPPORTED.at(span, message))

internal fun rejectClauseKeyword(cursor: TokenCursor) {
    val token = cursor.peek()
    val keyword = token.text.uppercase()
    if (token.kind != TokenKind.IDENT || keyword !in REFUSED_KEYWORDS) return
    throw unsupported(token.span, "$keyword is not supported: a query is made of MATCH, WHERE, RETURN and LIMIT")
}

internal fun parseVariableName(cursor: TokenCursor): String {
    rejectClauseKeyword(cursor)
    if (!cursor.peek().isName()) cursor.unexpected("a variable name")
    return cursor.advance().text
}

private fun parseQuery(cursor: TokenCursor): Query {
    val matches = mutableListOf<MatchClause>()
    rejectClauseKeyword(cursor)
    while (cursor.matchKeyword("MATCH")) {
        matches += MatchClause(parsePatterns(cursor), parseWhere(cursor))
        rejectClauseKeyword(cursor)
    }
    if (matches.isEmpty()) cursor.unexpected("'MATCH'")
    val returns = parseReturn(cursor)
    val limit = parseLimit(cursor)
    cursor.expect(TokenKind.EOF)
    return Query(matches, returns, limit)
}

internal fun parsePatterns(cursor: TokenCursor): List<Pattern> {
    val patterns = mutableListOf(parsePattern(cursor))
    while (cursor.match(TokenKind.COMMA) != null) patterns += parsePattern(cursor)
    return patterns
}

private fun parseWhere(cursor: TokenCursor): Expr? = if (cursor.matchKeyword("WHERE")) parseExpression(cursor) else null

private fun parseReturn(cursor: TokenCursor): Returns {
    val start = cursor.expectKeyword("RETURN").span
    cursor.matchKeyword("DISTINCT")
    cursor.match(TokenKind.STAR)?.let { return Returns.All(start.until(it.span)) }
    val names = mutableListOf(parseReturnItem(cursor))
    while (cursor.match(TokenKind.COMMA) != null) names += parseReturnItem(cursor)
    return Returns.Variables(names, start.until(cursor.previous().span))
}

private fun parseReturnItem(cursor: TokenCursor): String {
    val token = cursor.peek()
    val next = cursor.peek(1)
    if (!token.isName() || next.kind == TokenKind.DOT || next.kind == TokenKind.LPAREN || next.isKeyword("AS")) {
        throw unsupported(token.span, "RETURN gives whole assets: name variables, or use *")
    }
    return cursor.advance().text
}

private fun parseLimit(cursor: TokenCursor): Int? {
    rejectClauseKeyword(cursor)
    if (!cursor.matchKeyword("LIMIT")) return null
    val token = cursor.advance()
    val limit = token.text.toIntOrNull()?.takeIf { token.kind == TokenKind.NUMBER && it in 1..MAX_QUERY_LIMIT }
    return limit ?: throw QueryException(QueryCode.INVALID_LIMIT.at(token.span, "LIMIT must be a whole number from 1 to $MAX_QUERY_LIMIT"))
}
