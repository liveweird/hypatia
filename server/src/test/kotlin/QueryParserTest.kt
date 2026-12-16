package ch.nokillswit

import ch.nokillswit.query.ComparisonOp
import ch.nokillswit.query.EdgeDirection
import ch.nokillswit.query.Expr
import ch.nokillswit.query.MAX_QUERY_HOPS
import ch.nokillswit.query.MAX_QUERY_LENGTH
import ch.nokillswit.query.MAX_QUERY_LIMIT
import ch.nokillswit.query.Operand
import ch.nokillswit.query.Query
import ch.nokillswit.query.QueryCode
import ch.nokillswit.query.QueryDiagnostic
import ch.nokillswit.query.QueryException
import ch.nokillswit.query.Returns
import ch.nokillswit.query.StringOperator
import ch.nokillswit.query.parseQuery
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The parser is a pure function over the text: one case per production, every refusal with its place, and the caps. */
class QueryParserTest {

    private fun failure(text: String): QueryDiagnostic = assertFailsWith<QueryException> { parseQuery(text) }.diagnostic

    private fun where(text: String): Expr = parseQuery("MATCH (a:Column) WHERE $text RETURN a").matches.single().where!!

    private fun edge(text: String) = parseQuery("MATCH (a)${text}(b) RETURN a").matches.single().patterns.single().edges.single()

    private fun Query.firstNode() = matches.first().patterns.first().nodes.first()

    private fun QueryDiagnostic.place() = listOf(line, column, endLine, endColumn)

    // --- Patterns ------------------------------------------------------------------------------------------------------------------

    @Test
    fun `a node may hold a variable, labels and a property map, or nothing at all`() {
        val query = parseQuery("MATCH (c:Table|Column {name: 'x', n: -2, f: 1.5, b: true, z: null, l: ['a', 1, [true]]}), () RETURN c")
        val (full, empty) = query.matches.single().patterns.map { it.nodes.single() }
        assertEquals("c", full.variable)
        assertEquals(listOf("Table", "Column"), full.labels)
        assertEquals(listOf("name", "n", "f", "b", "z", "l"), full.properties.keys.toList())
        assertEquals("x", (full.properties.getValue("name").value as JsonPrimitive).content)
        assertEquals(-2L, (full.properties.getValue("n").value as JsonPrimitive).longOrNull)
        assertEquals(1.5, (full.properties.getValue("f").value as JsonPrimitive).doubleOrNull)
        assertEquals(JsonPrimitive(true), full.properties.getValue("b").value)
        assertEquals(JsonNull, full.properties.getValue("z").value)
        assertEquals(3, (full.properties.getValue("l").value as JsonArray).size)
        assertNull(empty.variable)
        assertTrue(empty.labels.isEmpty() && empty.properties.isEmpty())
    }

    @Test
    fun `the older spelling of label alternatives, backticks and an empty property map`() {
        val node = parseQuery("MATCH (c:Table|:Column {`odd key`: 'v'}) RETURN c").firstNode()
        assertEquals(listOf("Table", "Column"), node.labels)
        assertEquals(setOf("odd key"), node.properties.keys)
        assertTrue(parseQuery("MATCH (c:`Table` {}) RETURN c").firstNode().properties.isEmpty())
    }

    @Test
    fun `nodes and patterns carry their places`() {
        val pattern = parseQuery("MATCH (a)-->(b:Table)\nRETURN a").matches.single().patterns.single()
        assertEquals(listOf(1, 7, 1, 10), with(pattern.nodes[0].span) { listOf(line, column, endLine, endColumn) })
        assertEquals(listOf(1, 13, 1, 22), with(pattern.nodes[1].span) { listOf(line, column, endLine, endColumn) })
        assertEquals(listOf(1, 7, 1, 22), with(pattern.span) { listOf(line, column, endLine, endColumn) })
    }

    @Test
    fun `arrows have a direction, with or without a body`() {
        assertEquals(EdgeDirection.OUT, edge("-->").direction)
        assertEquals(EdgeDirection.IN, edge("<--").direction)
        assertEquals(EdgeDirection.UNDIRECTED, edge("--").direction)
        assertEquals(EdgeDirection.UNDIRECTED, edge("<-->").direction)
        assertEquals(EdgeDirection.OUT, edge("-[:HAS]->").direction)
        assertEquals(EdgeDirection.IN, edge("<-[:HAS]-").direction)
        assertEquals(EdgeDirection.UNDIRECTED, edge("-[:HAS]-").direction)
        assertEquals(EdgeDirection.UNDIRECTED, edge("<-[:HAS]->").direction)
        val bare = edge("-->")
        assertNull(bare.variable)
        assertNull(bare.range)
        assertTrue(bare.types.isEmpty())
    }

    @Test
    fun `an arrow body holds a variable, type alternatives and a range`() {
        val edge = edge("-[r:REFERENCES|:DUPLICATES*2..4]->")
        assertEquals("r", edge.variable)
        assertEquals(listOf("REFERENCES", "DUPLICATES"), edge.types)
        assertEquals(2..4, edge.range)
        assertEquals("r", edge("-[r]->").variable)
    }

    @Test
    fun `ranges fill in what is missing`() {
        assertEquals(1..MAX_QUERY_HOPS, edge("-[:HAS*]->").range)
        assertEquals(3..3, edge("-[:HAS*3]->").range)
        assertEquals(2..MAX_QUERY_HOPS, edge("-[:HAS*2..]->").range)
        assertEquals(1..4, edge("-[:HAS*..4]->").range)
        assertEquals(0..2, edge("-[:HAS*0..2]->").range)
        assertEquals(0..0, edge("-[:HAS*0]->").range)
        assertEquals(1..MAX_QUERY_HOPS, edge("-[:HAS*1..$MAX_QUERY_HOPS]->").range)
    }

    @Test
    fun `an empty, backwards or too long range, or one that is no whole number, is invalid`() {
        for (range in listOf("*3..1", "*..0", "*${MAX_QUERY_HOPS + 1}", "*0..${MAX_QUERY_HOPS + 1}")) {
            val diagnostic = failure("MATCH (a)-[:HAS$range]->(b) RETURN a")
            assertEquals(QueryCode.INVALID_RANGE.name, diagnostic.code, range)
            assertEquals(1, diagnostic.line)
            assertEquals(16, diagnostic.column, range)
        }
        val fraction = failure("MATCH (a)-[:HAS*1.5]->(b) RETURN a")
        assertEquals(QueryCode.INVALID_RANGE.name, fraction.code)
        assertEquals(listOf(1, 17, 1, 20), fraction.place())
        assertEquals(QueryCode.INVALID_RANGE.name, failure("MATCH (a)-[:HAS*99999999999]->(b) RETURN a").code)
    }

    @Test
    fun `an arrow with a gap in it is refused where the gap is`() {
        for (text in listOf("(a)- ->(b)", "(a)<- -(b)", "(a)-[:HAS] -(b)", "(a)-[:HAS]- >(b)")) {
            val diagnostic = failure("MATCH $text RETURN a")
            assertEquals(QueryCode.SYNTAX.name, diagnostic.code, text)
        }
        val gap = failure("MATCH (a)- ->(b) RETURN a")
        assertEquals("An arrow must not have a gap in it", gap.message)
        assertEquals(listOf(1, 12, 1, 13), gap.place())
    }

    @Test
    fun `an incomplete arrow says what it expected`() {
        assertEquals("Expected '-' but found '('", failure("MATCH (a)<-(b) RETURN a").message)
        assertEquals("Expected '-' but found '['", failure("MATCH (a)- [:HAS]-(b) RETURN a").message)
        assertEquals("Expected ']' but found '-'", failure("MATCH (a)-[:HAS-(b) RETURN a").message)
        assertEquals("Expected a relationship type but found ']'", failure("MATCH (a)-[:]-(b) RETURN a").message)
    }

    @Test
    fun `a node with two labels, a property map on an arrow, or a path variable is unsupported`() {
        val labels = failure("MATCH (a:Table:Column) RETURN a")
        assertEquals(QueryCode.UNSUPPORTED.name, labels.code)
        assertEquals("An asset has exactly one label: write :Table|Column for either", labels.message)
        assertEquals(15, labels.column)
        val map = failure("MATCH (a)-[r:REFERENCES {name: 'x'}]->(b) RETURN a")
        assertEquals(QueryCode.UNSUPPORTED.name, map.code)
        assertEquals("A property map on a relationship is not supported: use WHERE", map.message)
        val path = failure("MATCH p = (a)-->(b) RETURN a")
        assertEquals(QueryCode.UNSUPPORTED.name, path.code)
        assertEquals("Path variables are not supported", path.message)
        assertEquals(listOf(1, 7, 1, 8), path.place())
    }

    @Test
    fun `a WHERE inside a node, a missing label and a property without a value are refused`() {
        val inside = failure("MATCH (a:Table WHERE a.name = 'x') RETURN a")
        assertEquals(QueryCode.UNSUPPORTED.name, inside.code)
        assertEquals("WHERE belongs after the pattern, not inside a node", inside.message)
        assertEquals("Expected a label but found ')'", failure("MATCH (a:) RETURN a").message)
        assertEquals("Expected a property but found '}'", failure("MATCH (a {name: 'x',}) RETURN a").message)
        assertEquals("Expected ':' but found '}'", failure("MATCH (a {name}) RETURN a").message)
        assertEquals("Expected a value but found 'other'", failure("MATCH (a {name: other}) RETURN a").message)
    }

    @Test
    fun `a keyword cannot name a variable`() {
        assertEquals("Expected ')' but found 'match'", failure("MATCH (match) RETURN match").message)
        assertEquals("Expected ')' but found 'EXISTS'", failure("MATCH (EXISTS) RETURN a").message)
        assertEquals("Expected ')' but found 'create'", failure("MATCH (create) RETURN a").message)
    }

    // --- Clauses -------------------------------------------------------------------------------------------------------------------

    @Test
    fun `several MATCH clauses and comma-separated patterns, keywords in any case`() {
        val query = parseQuery("match (a:Table), (b:Column) where a.name = 'x'\nMatch (a)-[:HAS]->(c) rEtUrN a, b, c limit 5")
        assertEquals(2, query.matches.size)
        assertEquals(2, query.matches[0].patterns.size)
        assertIs<Expr.Compare>(query.matches[0].where)
        assertNull(query.matches[1].where)
        assertEquals(Returns.Variables(listOf("a", "b", "c"), (query.returns as Returns.Variables).span), query.returns)
        assertEquals(5, query.limit)
    }

    @Test
    fun `RETURN accepts a star and DISTINCT, which is dropped`() {
        assertIs<Returns.All>(parseQuery("MATCH (a) RETURN *").returns)
        assertIs<Returns.All>(parseQuery("MATCH (a) RETURN DISTINCT *").returns)
        assertEquals(listOf("a"), (parseQuery("MATCH (a) RETURN DISTINCT a").returns as Returns.Variables).names)
        assertNull(parseQuery("MATCH (a) RETURN a").limit)
    }

    @Test
    fun `comments may stand anywhere a space may`() {
        val query = parseQuery("// all\nMATCH (a) /* x */ WHERE a.name = 'x' // y\nRETURN a /* z */ LIMIT 1 // end")
        assertEquals(1, query.limit)
    }

    @Test
    fun `every refused keyword is named, wherever a clause or an operand may start`() {
        val refused = listOf(
            "OPTIONAL", "CREATE", "MERGE", "SET", "DELETE", "DETACH", "REMOVE", "CALL", "WITH", "UNWIND", "FOREACH", "LOAD", "UNION",
            "ORDER", "SKIP", "CASE", "XOR",
        )
        for (keyword in refused) {
            for (text in listOf("$keyword (a) RETURN a", "MATCH (a) $keyword x RETURN a", "MATCH (a) RETURN a $keyword x")) {
                val diagnostic = failure(text)
                assertEquals(QueryCode.UNSUPPORTED.name, diagnostic.code, text)
                assertEquals("$keyword is not supported: a query is made of MATCH, WHERE, RETURN and LIMIT", diagnostic.message, text)
            }
            assertEquals(QueryCode.UNSUPPORTED.name, failure("MATCH (a) WHERE $keyword RETURN a").code, keyword)
            assertEquals(QueryCode.UNSUPPORTED.name, failure("MATCH (a) WHERE a.x = $keyword RETURN a").code, keyword)
        }
        assertEquals(listOf(1, 1, 1, 9), failure("OPTIONAL MATCH (a) RETURN a").place())
        assertEquals(QueryCode.UNSUPPORTED.name, failure("optional match (a) return a").code)
    }

    @Test
    fun `RETURN gives whole assets only`() {
        for (item in listOf("a.name", "a AS x", "count(a)", "1", "'x'")) {
            val diagnostic = failure("MATCH (a) RETURN $item")
            assertEquals(QueryCode.UNSUPPORTED.name, diagnostic.code, item)
            assertEquals("RETURN gives whole assets: name variables, or use *", diagnostic.message, item)
            assertEquals(18, diagnostic.column, item)
        }
        assertEquals(QueryCode.UNSUPPORTED.name, failure("MATCH (a) RETURN").code)
    }

    @Test
    fun `LIMIT is a whole number from 1 up to the cap`() {
        assertEquals(1, parseQuery("MATCH (a) RETURN a LIMIT 1").limit)
        assertEquals(MAX_QUERY_LIMIT, parseQuery("MATCH (a) RETURN a LIMIT $MAX_QUERY_LIMIT").limit)
        for (limit in listOf("0", "${MAX_QUERY_LIMIT + 1}", "1.5", "x", "-1", "99999999999", "'3'")) {
            val diagnostic = failure("MATCH (a) RETURN a LIMIT $limit")
            assertEquals(QueryCode.INVALID_LIMIT.name, diagnostic.code, limit)
            assertEquals(26, diagnostic.column, limit)
        }
        assertEquals(QueryCode.INVALID_LIMIT.name, failure("MATCH (a) RETURN a LIMIT").code)
    }

    @Test
    fun `a text that is no query says what it expected and found`() {
        assertEquals("Expected 'MATCH' but found the end of the query", failure("").message)
        assertEquals("Expected 'MATCH' but found 'RETURN'", failure("RETURN a").message)
        assertEquals("Expected 'RETURN' but found the end of the query", failure("MATCH (a)").message)
        assertEquals("Expected the end of the query but found 'foo'", failure("MATCH (a) RETURN a LIMIT 1 foo").message)
        assertEquals("Expected '(' but found 'a'", failure("MATCH a RETURN a").message)
        val diagnostic = failure("MATCH (a)\nRETURN a b")
        assertEquals(listOf(2, 10, 2, 11), diagnostic.place())
    }

    @Test
    fun `a lexical error comes out of the parser unchanged`() {
        assertEquals("Unterminated string literal", failure("MATCH (a {name: 'x}) RETURN a").message)
    }

    // --- Expressions ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `OR binds loosest, then AND, then NOT`() {
        val or = assertIs<Expr.Or>(where("a.nullable OR a.generated AND NOT a.indexed"))
        assertIs<Expr.Truthy>(or.left)
        val and = assertIs<Expr.And>(or.right)
        assertIs<Expr.Not>(and.right)
        val grouped = assertIs<Expr.And>(where("(a.nullable OR a.generated) AND a.indexed"))
        assertIs<Expr.Or>(grouped.left)
        assertIs<Expr.Not>(assertIs<Expr.Not>(where("NOT NOT a.indexed")).operand)
    }

    @Test
    fun `every comparison operator, with the literal on either side`() {
        val operators = mapOf(
            "=" to ComparisonOp.EQUAL, "<>" to ComparisonOp.NOT_EQUAL, "!=" to ComparisonOp.NOT_EQUAL, "<" to ComparisonOp.LESS,
            "<=" to ComparisonOp.LESS_OR_EQUAL, ">" to ComparisonOp.GREATER, ">=" to ComparisonOp.GREATER_OR_EQUAL,
        )
        for ((text, op) in operators) {
            val compare = assertIs<Expr.Compare>(where("a.position $text 3"))
            assertEquals(op, compare.op, text)
            assertIs<Operand.Property>(compare.left)
            assertIs<Operand.Value>(compare.right)
        }
        val reversed = assertIs<Expr.Compare>(where("3 < a.position"))
        assertIs<Operand.Value>(reversed.left)
        assertIs<Operand.Property>(reversed.right)
    }

    @Test
    fun `text operators, IN and the NULL tests`() {
        assertEquals(StringOperator.CONTAINS, assertIs<Expr.StringOp>(where("a.name CONTAINS 'x'")).op)
        assertEquals(StringOperator.STARTS_WITH, assertIs<Expr.StringOp>(where("a.name STARTS WITH 'x'")).op)
        assertEquals(StringOperator.ENDS_WITH, assertIs<Expr.StringOp>(where("a.name ends with 'x'")).op)
        assertEquals(StringOperator.MATCHES, assertIs<Expr.StringOp>(where("a.name =~ 'x.*'")).op)
        val list = assertIs<Expr.In>(where("a.name IN ['a', 'b']"))
        assertEquals(2, ((list.right as Operand.Value).literal.value as JsonArray).size)
        assertIs<Operand.Property>(assertIs<Expr.In>(where("'x' IN a.classifications")).right)
        assertEquals(false, assertIs<Expr.IsNull>(where("a.name IS NULL")).negated)
        assertEquals(true, assertIs<Expr.IsNull>(where("a.name IS NOT NULL")).negated)
        assertEquals("Expected 'NULL' but found 'x'", failure("MATCH (a) WHERE a.name IS x RETURN a").message)
        assertEquals("Expected 'WITH' but found 'x'", failure("MATCH (a) WHERE a.name STARTS x RETURN a").message)
    }

    @Test
    fun `a bare operand is a condition`() {
        val truthy = assertIs<Expr.Truthy>(where("a.nullable"))
        assertEquals("nullable", (truthy.operand as Operand.Property).key)
    }

    @Test
    fun `an operand names a property with a plain or backticked key`() {
        val compare = assertIs<Expr.Compare>(where("a.`odd key` = 1"))
        assertEquals("odd key", (compare.left as Operand.Property).key)
        assertEquals("Expected '.' but found '='", failure("MATCH (a) WHERE a = 1 RETURN a").message)
        assertEquals("Expected a property but found '1'", failure("MATCH (a) WHERE a.1 = 1 RETURN a").message)
        val functions = failure("MATCH (a) WHERE size(a.name) > 1 RETURN a")
        assertEquals("Functions are not supported", functions.message)
        assertEquals(QueryCode.UNSUPPORTED.name, functions.code)
    }

    @Test
    fun `an expression has the place of everything it spans`() {
        val compare = assertIs<Expr.Compare>(where("a.position >= 3"))
        assertEquals(listOf(1, 24, 1, 39), with(compare.span) { listOf(line, column, endLine, endColumn) })
        val not = assertIs<Expr.Not>(where("NOT a.indexed"))
        assertEquals(listOf(24, 37), listOf(not.span.column, not.span.endColumn))
    }

    @Test
    fun `a pattern used as a condition has to be wrapped in EXISTS`() {
        for (text in listOf("(a)-[:HAS]->(b)", "(:Table)", "()", "(a:Table)", "(a {name: 'x'})", "(a)<-[:HAS]-(b)")) {
            val diagnostic = failure("MATCH (a) WHERE $text RETURN a")
            assertEquals(QueryCode.UNSUPPORTED.name, diagnostic.code, text)
            assertEquals("Wrap a pattern used as a condition: EXISTS { (a)-[:REFERENCES]->(b) }", diagnostic.message, text)
            assertEquals(17, diagnostic.column, text)
        }
        assertIs<Expr.Truthy>(where("(a.nullable)"))
        assertIs<Expr.And>(where("(a.nullable) AND (a.generated)"))
        assertEquals("Expected '.' but found ')'", failure("MATCH (a) WHERE (a) RETURN a").message)
    }

    @Test
    fun `EXISTS holds patterns and a WHERE of its own, MATCH being optional`() {
        val one = assertIs<Expr.Exists>(where("EXISTS { (a)-[:HAS]->(b) }"))
        assertEquals(1, one.patterns.size)
        assertNull(one.where)
        val several = assertIs<Expr.Exists>(where("exists { MATCH (a)-->(b), (b)-->(c) WHERE b.name = 'x' AND c.name = 'y' }"))
        assertEquals(2, several.patterns.size)
        assertIs<Expr.And>(several.where)
        val negated = assertIs<Expr.Not>(where("NOT EXISTS { (a)-->(b) }"))
        assertIs<Expr.Exists>(negated.operand)
        val combined = assertIs<Expr.Or>(where("a.nullable OR EXISTS { (a)-->(b) } AND a.generated"))
        assertIs<Expr.And>(combined.right)
        val nested = assertIs<Expr.Exists>(where("EXISTS { (a)-->(b) WHERE EXISTS { (b)-->(c) } }"))
        assertIs<Expr.Exists>(nested.where)
    }

    @Test
    fun `EXISTS refuses the function spelling and a block that is not one`() {
        val function = failure("MATCH (a) WHERE exists(a.name) RETURN a")
        assertEquals(QueryCode.UNSUPPORTED.name, function.code)
        assertEquals("exists(…) is not supported: use IS NOT NULL for a property, EXISTS { … } for a pattern", function.message)
        assertEquals("Expected '{' but found 'a'", failure("MATCH (a) WHERE EXISTS a RETURN a").message)
        assertEquals("Expected '}' but found 'RETURN'", failure("MATCH (a) WHERE EXISTS { (a)-->(b) RETURN a").message)
        assertEquals("Expected '(' but found '}'", failure("MATCH (a) WHERE EXISTS { } RETURN a").message)
    }

    @Test
    fun `list literals nest, hold any literal and must close`() {
        val value = assertIs<Operand.Value>(assertIs<Expr.In>(where("a.name IN [[1], ['a', null, true, -1.5], []]")).right)
        assertEquals(3, (value.literal.value as JsonArray).size)
        assertEquals("Expected ']' but found 'RETURN'", failure("MATCH (a) WHERE a.name IN ['a' RETURN a").message)
        assertEquals("Expected a value but found 'x'", failure("MATCH (a) WHERE a.name IN ['a', x] RETURN a").message)
    }

    @Test
    fun `a number outside what can be stored is a syntax error where it stands`() {
        val huge = failure("MATCH (a) WHERE a.id = 99999999999999999999 RETURN a")
        assertEquals(QueryCode.SYNTAX.name, huge.code)
        assertEquals("The number is out of range", huge.message)
        assertEquals(listOf(1, 24, 1, 44), huge.place())
        assertEquals("The number is out of range", failure("MATCH (a) WHERE a.id = -99999999999999999999 RETURN a").message)
        assertEquals("The number is out of range", failure("MATCH (a {id: 99999999999999999999}) RETURN a").message)
        assertEquals("The number is out of range", failure("MATCH (a) WHERE a.id = 1${"0".repeat(400)}.5 RETURN a").message)
        val largest = assertIs<Expr.Compare>(where("a.id = 9223372036854775807"))
        assertEquals(Long.MAX_VALUE, ((largest.right as Operand.Value).literal.value as JsonPrimitive).longOrNull)
    }

    // --- Limits --------------------------------------------------------------------------------------------------------------------

    @Test
    fun `a query of exactly the longest length parses, one character more is refused without a place`() {
        val base = "MATCH (a) RETURN a"
        val longest = base + " ".repeat(MAX_QUERY_LENGTH - base.length)
        assertEquals(MAX_QUERY_LENGTH, longest.length)
        parseQuery(longest)
        val diagnostic = failure("$longest ")
        assertEquals(QueryCode.QUERY_TOO_LONG.name, diagnostic.code)
        assertNull(diagnostic.line)
        assertNull(diagnostic.column)
        assertEquals("The query is longer than $MAX_QUERY_LENGTH characters", diagnostic.message)
    }

    @Test
    fun `parentheses nest 64 deep and no further, however long the text`() {
        parseQuery("MATCH (a) WHERE ${"(".repeat(64)}a.nullable${")".repeat(64)} RETURN a")
        val deep = failure("MATCH (a) WHERE ${"(".repeat(65)}a.nullable${")".repeat(65)} RETURN a")
        assertEquals(QueryCode.SYNTAX.name, deep.code)
        assertEquals("The expression nests deeper than 64 levels", deep.message)
        assertEquals(16 + 65, deep.column)
        assertEquals("The expression nests deeper than 64 levels", failure("MATCH (a) WHERE ${"(".repeat(1900)}a RETURN a").message)
    }

    @Test
    fun `NOT chains, list literals and EXISTS blocks count against the same depth`() {
        parseQuery("MATCH (a) WHERE ${"NOT ".repeat(64)}a.nullable RETURN a")
        assertEquals(QueryCode.SYNTAX.name, failure("MATCH (a) WHERE ${"NOT ".repeat(65)}a.nullable RETURN a").code)
        parseQuery("MATCH (a) WHERE a.name IN ${"[".repeat(64)}${"]".repeat(64)} RETURN a")
        assertEquals(QueryCode.SYNTAX.name, failure("MATCH (a) WHERE a.name IN ${"[".repeat(65)}${"]".repeat(65)} RETURN a").code)
        parseQuery("MATCH (a) WHERE ${"(".repeat(63)}EXISTS { (a)-->(b) }${")".repeat(63)} RETURN a")
        val block = failure("MATCH (a) WHERE ${"(".repeat(64)}EXISTS { (a)-->(b) }${")".repeat(64)} RETURN a")
        assertEquals("The expression nests deeper than 64 levels", block.message)
        parseQuery("MATCH (a) WHERE EXISTS { (a)-->(b) WHERE ${"(".repeat(63)}b.nullable${")".repeat(63)} } RETURN a")
        val inner = failure("MATCH (a) WHERE EXISTS { (a)-->(b) WHERE ${"(".repeat(64)}b.nullable${")".repeat(64)} } RETURN a")
        assertEquals(QueryCode.SYNTAX.name, inner.code)
    }
}
