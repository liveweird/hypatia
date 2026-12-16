package ch.nokillswit

import ch.nokillswit.query.QueryCode
import ch.nokillswit.query.QueryException
import ch.nokillswit.query.Token
import ch.nokillswit.query.TokenKind
import ch.nokillswit.query.lex
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** The lexer is a pure function over the text: tokens, their places and every lexical error. */
class QueryLexerTest {

    private fun kinds(text: String): List<TokenKind> = lex(text).map { it.kind }

    private fun single(text: String): Token {
        val tokens = lex(text)
        assertEquals(2, tokens.size, "expected one token and the end, got $tokens")
        return tokens[0]
    }

    private fun failure(text: String) = assertFailsWith<QueryException> { lex(text) }.diagnostic

    @Test
    fun `an empty text is only the end`() {
        assertEquals(listOf(TokenKind.EOF), kinds(""))
        assertEquals(listOf(TokenKind.EOF), kinds("  \t\r\n  "))
    }

    @Test
    fun `identifiers may hold digits and underscores but not start with a digit`() {
        assertEquals("match_1", single("match_1").text)
        assertEquals(TokenKind.IDENT, single("_x9").kind)
        assertEquals(listOf(TokenKind.NUMBER, TokenKind.IDENT, TokenKind.EOF), kinds("9x"))
    }

    @Test
    fun `a backtick identifier keeps every character and may be empty`() {
        val token = single("`web-service.v2 é`")
        assertEquals(TokenKind.BACKTICK_IDENT, token.kind)
        assertEquals("web-service.v2 é", token.text)
        assertEquals("", single("``").text)
    }

    @Test
    fun `strings take either quote and the same escapes`() {
        assertEquals("a\\b'c\"d\ne\tf\rg", single("""'a\\b\'c\"d\ne\tf\rg'""").text)
        assertEquals("it's", single("\"it's\"").text)
        assertEquals("say \"x\"", single("'say \"x\"'").text)
        assertEquals("", single("''").text)
    }

    @Test
    fun `a unicode escape is four hex digits of either case`() {
        assertEquals("é", single("'\\u00e9'").text)
        assertEquals("É", single("'\\u00C9'").text)
        assertEquals("😀", single("'\\ud83d\\ude00'").text)
        assertEquals("A1", single("'\\u00411'").text)
    }

    @Test
    fun `numbers are digits with an optional fraction`() {
        assertEquals("12", single("12").text)
        assertEquals("3.5", single("3.5").text)
        assertEquals(listOf(TokenKind.NUMBER, TokenKind.DOTDOT, TokenKind.NUMBER, TokenKind.EOF), kinds("1..3"))
        assertEquals(listOf(TokenKind.NUMBER, TokenKind.DOT, TokenKind.IDENT, TokenKind.EOF), kinds("1.x"))
        assertEquals(listOf(TokenKind.DOT, TokenKind.NUMBER, TokenKind.EOF), kinds(".5"))
    }

    @Test
    fun `a minus before a number is a token of its own`() {
        assertEquals(listOf(TokenKind.IDENT, TokenKind.LT, TokenKind.MINUS, TokenKind.NUMBER, TokenKind.EOF), kinds("a < -1"))
    }

    @Test
    fun `every punctuation mark has its kind`() {
        val expected = listOf(
            TokenKind.LPAREN, TokenKind.RPAREN, TokenKind.LBRACKET, TokenKind.RBRACKET, TokenKind.LBRACE, TokenKind.RBRACE,
            TokenKind.COLON, TokenKind.COMMA, TokenKind.DOT, TokenKind.PIPE, TokenKind.STAR, TokenKind.MINUS, TokenKind.EOF,
        )
        assertEquals(expected, kinds("()[]{}:,.|*-"))
    }

    @Test
    fun `operators of one and two characters`() {
        assertEquals(TokenKind.LT, single("<").kind)
        assertEquals(TokenKind.GT, single(">").kind)
        assertEquals(TokenKind.EQ, single("=").kind)
        assertEquals(TokenKind.LTE, single("<=").kind)
        assertEquals(TokenKind.GTE, single(">=").kind)
        assertEquals(TokenKind.NEQ, single("<>").kind)
        assertEquals(TokenKind.NEQ, single("!=").kind)
        assertEquals(TokenKind.MATCHES, single("=~").kind)
        assertEquals(TokenKind.DOTDOT, single("..").kind)
        assertEquals(listOf(TokenKind.EQ, TokenKind.MINUS, TokenKind.EOF), kinds("=-"))
    }

    @Test
    fun `comments are skipped and do not hide the next line`() {
        val tokens = lex("a // note\nb /* two\nlines */ c")
        assertEquals(listOf("a", "b", "c", ""), tokens.map { it.text })
        assertEquals(listOf(1, 2, 3, 3), tokens.map { it.span.line })
    }

    @Test
    fun `a slash alone is no comment`() {
        assertEquals("Illegal character '/'", failure("a / b").message)
    }

    @Test
    fun `tokens know their line and column, ends exclusive`() {
        val tokens = lex("ab\n  cd")
        assertEquals(listOf(1, 1, 1, 3), with(tokens[0].span) { listOf(line, column, endLine, endColumn) })
        assertEquals(listOf(2, 3, 2, 5), with(tokens[1].span) { listOf(line, column, endLine, endColumn) })
        assertEquals(listOf(2, 5, 2, 5), with(tokens[2].span) { listOf(line, column, endLine, endColumn) })
    }

    @Test
    fun `a string across lines ends on the line it closes`() {
        val span = single("'a\nb'").span
        assertEquals(listOf(1, 1, 2, 3), listOf(span.line, span.column, span.endLine, span.endColumn))
    }

    @Test
    fun `offsets are where arrows are told apart by`() {
        val tokens = lex("-->")
        assertEquals(listOf(0, 1, 2), tokens.take(3).map { it.offset })
        val gap = lex("- ->")
        assertEquals(listOf(0, 2, 3), gap.take(3).map { it.offset })
        assertTrue(gap[0].offset + gap[0].text.length != gap[1].offset)
    }

    @Test
    fun `an unterminated string points from its quote to the end`() {
        val diagnostic = failure("MATCH 'abc")
        assertEquals(QueryCode.SYNTAX.name, diagnostic.code)
        assertEquals("Unterminated string literal", diagnostic.message)
        assertEquals(listOf(1, 7, 1, 11), listOf(diagnostic.line, diagnostic.column, diagnostic.endLine, diagnostic.endColumn))
    }

    @Test
    fun `a string that ends on a backslash is unterminated`() {
        assertEquals("Unterminated string literal", failure("'abc\\").message)
    }

    @Test
    fun `a NUL in a text is refused, written out or as an escape`() {
        val raw = failure("'a\u0000b'")
        assertEquals(QueryCode.SYNTAX.name, raw.code)
        assertEquals("A text cannot contain the NUL character", raw.message)
        assertEquals(listOf(1, 1), listOf(raw.line, raw.column))
        val escape = failure("'ab\\u0000'")
        assertEquals("A text cannot contain the NUL character", escape.message)
        assertEquals(listOf(1, 4, 1, 10), listOf(escape.line, escape.column, escape.endLine, escape.endColumn))
        assertEquals("A text cannot contain the NUL character", failure("`a\u0000b`").message)
        assertEquals("A text cannot contain the NUL character", failure("'\\u0000'").message)
        assertEquals("\u0001", single("'\\u0001'").text)
    }

    @Test
    fun `an unterminated backtick identifier and block comment are syntax errors`() {
        val backtick = failure("a `abc")
        assertEquals(QueryCode.SYNTAX.name, backtick.code)
        assertEquals("Unterminated backtick identifier", backtick.message)
        assertEquals(3, backtick.column)
        val comment = failure("a /* never closed")
        assertEquals("Unterminated block comment", comment.message)
        assertEquals(3, comment.column)
        assertEquals("Unterminated block comment", failure("/* *").message)
    }

    @Test
    fun `an unknown escape points at the whole string so far`() {
        val diagnostic = failure("'a\\qb'")
        assertEquals("Invalid escape sequence '\\q'", diagnostic.message)
        assertEquals(listOf(1, 1, 1, 5), listOf(diagnostic.line, diagnostic.column, diagnostic.endLine, diagnostic.endColumn))
    }

    @Test
    fun `a short or non-hex unicode escape points at the escape`() {
        val short = failure("'\\u12'")
        assertEquals("Invalid unicode escape `\\u12`", short.message)
        assertEquals(listOf(2, 6), listOf(short.column, short.endColumn))
        assertEquals("Invalid unicode escape `\\u`", failure("'\\uzzzz'").message)
        assertEquals("Invalid unicode escape `\\u00`", failure("'\\u00").message)
    }

    @Test
    fun `an illegal character is named and placed`() {
        val diagnostic = failure("a # b")
        assertEquals(QueryCode.SYNTAX.name, diagnostic.code)
        assertEquals("Illegal character '#'", diagnostic.message)
        assertEquals(3, diagnostic.column)
        assertEquals("Illegal character '!'", failure("a ! b").message)
        assertEquals("Illegal character ';'", failure("MATCH (a);").message)
        assertEquals("Illegal character '@'", failure("@").message)
    }

    @Test
    fun `a dollar sign is a query parameter, which the language does not have`() {
        val diagnostic = failure("MATCH (a {name: \$x}) RETURN a")
        assertEquals(QueryCode.UNSUPPORTED.name, diagnostic.code)
        assertEquals("Query parameters are not supported", diagnostic.message)
        assertEquals(17, diagnostic.column)
    }
}
