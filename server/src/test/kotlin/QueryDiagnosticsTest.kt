package ch.nokillswit

import ch.nokillswit.query.QueryCode
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What a query that cannot run is told, as the editor and the API see it: the check endpoint and the run endpoint agree, every
 * [QueryCode] but `TIMEOUT` and `TOO_MUCH_SPACE` (see `QuerySafetyTest`) is provoked, and each finding is placed on the text it is about.
 */
class QueryDiagnosticsTest {

    /** A query and what it must be told: [code] at [fragment] (the `occurrence`th one); with a null [fragment] the place is not pinned. */
    private data class Case(val code: QueryCode, val query: String, val fragment: String?, val occurrence: Int = 0)

    private val cases = listOf(
        Case(QueryCode.SYNTAX, "MATCH (a:Table RETURN a", "RETURN"),
        Case(QueryCode.SYNTAX, "MATCH (a:Table) RETURN a RETURN a", "RETURN", 1),
        Case(QueryCode.SYNTAX, "MATCH (a:Table) WHERE a.name = 'x RETURN a", "'x RETURN a"),
        Case(QueryCode.SYNTAX, "", null),
        Case(QueryCode.UNSUPPORTED, "MATCH (a:Table)-->(b:Table) RETURN a", "-->"),
        Case(QueryCode.UNSUPPORTED, "MATCH (a:Table) DELETE a", "DELETE"),
        Case(QueryCode.UNSUPPORTED, "OPTIONAL MATCH (a:Table) RETURN a", "OPTIONAL"),
        Case(QueryCode.UNKNOWN_LABEL, "MATCH (a:Tabel) RETURN a", "(a:Tabel)"),
        Case(QueryCode.UNKNOWN_RELATIONSHIP, "MATCH (a:Table)-[:CONTAINS]->(b:Column) RETURN a", "-[:CONTAINS]->"),
        Case(QueryCode.UNKNOWN_PROPERTY, "MATCH (a:Column) WHERE a.lenght > 3 RETURN a", "a.lenght"),
        Case(QueryCode.UNKNOWN_VARIABLE, "MATCH (a:Column) RETURN b", "RETURN b"),
        Case(QueryCode.DUPLICATE_VARIABLE, "MATCH (a:Table), (a:Column) RETURN a", "(a:Column)"),
        Case(QueryCode.RELATIONSHIP_VARIABLE, "MATCH (a:Table)-[r:HAS]->(b:Column) RETURN r", "RETURN r"),
        Case(QueryCode.KIND_MISMATCH, "MATCH (a:Column)-[:HAS]->(b:Table) RETURN a", "-[:HAS]->"),
        Case(QueryCode.AMBIGUOUS_KIND, "MATCH (a:Table)-[:REFERENCES]->(b) RETURN a", "(b)"),
        Case(QueryCode.TYPE_MISMATCH, "MATCH (a:Column) WHERE a.byteLength = 'wide' RETURN a", "a.byteLength = 'wide'"),
        Case(QueryCode.TYPE_MISMATCH, "MATCH (a:Table) WHERE ['x'] CONTAINS 'x' RETURN a", "['x']"),
        Case(QueryCode.UNKNOWN_VALUE, "MATCH (a:Table {tableType: 'VIEWS'}) RETURN a", "'VIEWS'"),
        Case(
            QueryCode.UNKNOWN_VALUE,
            "MATCH (a:Column) WHERE 'no-such-classification' IN a.classifications RETURN a",
            "'no-such-classification'",
        ),
        Case(QueryCode.INVALID_REGEX, "MATCH (a:Column) WHERE a.name =~ '(' RETURN a", "'('"),
        Case(QueryCode.INVALID_REGEX, "MATCH (a:Column) WHERE a.name =~ 'ok' OR a.name =~ '[z-a]' RETURN a", "'[z-a]'"),
        Case(QueryCode.INVALID_REGEX, "MATCH (a:Column) WHERE a.name =~ '*x' RETURN a", "'*x'"),
        Case(
            QueryCode.INVALID_REGEX,
            "MATCH (a:Table) WHERE EXISTS { (a)-[:HAS]->(c:Column) WHERE c.name =~ 'a{2,1}' } RETURN a",
            "'a{2,1}'",
        ),
        Case(QueryCode.INVALID_REGEX, "MATCH (a:Column) WHERE a.name =~ 'x(?i)y' RETURN a", "'x(?i)y'"),
        Case(QueryCode.INVALID_RANGE, "MATCH (a:Column)-[:DERIVED_FROM*3..1]->(b:Column) RETURN a", "*3..1"),
        Case(QueryCode.INVALID_RANGE, "MATCH (a:Column)-[:DERIVED_FROM*11]->(b:Column) RETURN a", "*11"),
        Case(QueryCode.INVALID_LIMIT, "MATCH (a:Column) RETURN a LIMIT 0", "0"),
        Case(QueryCode.INVALID_LIMIT, "MATCH (a:Column) RETURN a LIMIT 1000001", "1000001"),
        Case(QueryCode.DISCONNECTED_PATTERN, "MATCH (a:Column), (b:Column) RETURN a", "(b:Column)"),
        Case(QueryCode.TOO_MANY_PATTERNS, "MATCH (x:Column)" + "-[:DUPLICATES]-(:Column)".repeat(32) + " RETURN x", null),
        Case(QueryCode.TOO_MANY_VARIABLES, tooManyVariables(), null),
        Case(QueryCode.QUERY_TOO_LONG, "MATCH (a:Column) WHERE a.name = '" + "x".repeat(2000) + "' RETURN a", null),
    )

    private companion object {
        fun tooManyVariables(): String {
            val text = StringBuilder("MATCH (n0:Column)")
            for (i in 1..32) text.append("-[:DUPLICATES]-(n$i:Column)")
            return text.append(" RETURN n0").toString()
        }
    }

    private suspend fun HttpClient.assertRefused(case: Case) {
        val check = checkQuery(case.query)
        val found = check.diagnostics.firstOrNull { it.code == case.code.name }
        assertTrue(!check.valid && found != null, "${case.code} is found in `${case.query.take(80)}`: ${check.diagnostics}")
        if (case.fragment == null) {
            if (case.code == QueryCode.QUERY_TOO_LONG) assertNull(found.line, "a whole query has no place")
        } else {
            assertEquals(placeOf(case.query, case.fragment, case.occurrence), found.place(), "${case.code} in `${case.query.take(80)}`")
        }
        assertTrue(found.message.isNotBlank())

        val problem = refusedQuery(case.query)
        assertEquals(400, problem.status)
        assertEquals(check.diagnostics, problem.diagnostics, "run says what check says: ${case.query.take(80)}")
    }

    @Test
    fun `every code but those of a query that ran is provoked, and check and run say the same of it`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("diagnostics", UserRole.USER)
        val provoked = cases.map { it.code }.toSet()
        assertEquals(QueryCode.entries.toSet() - setOf(QueryCode.TIMEOUT, QueryCode.TOO_MUCH_SPACE), provoked)
        cases.forEach { client.assertRefused(it) }
    }

    @Test
    fun `a query that is right is valid, and has nothing to say`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("diagnostics-valid", UserRole.USER)
        for (text in listOf(
            "MATCH (a:Column) RETURN a",
            "match (a:column) where a.name =~ '(?i)x.*' return a limit 5",
            "MATCH (a:Column)-[:DERIVED_FROM*1..10]->(b:Column) RETURN a, b",
            "MATCH (a:Table) WHERE NOT EXISTS { (a)-[:HAS]->(c:Column) WHERE c.primaryKey } RETURN a // note",
            "// first\nMATCH (a:Table)\n/* second */ RETURN a",
            "MATCH (a:Column) WHERE a.name = '" + "x".repeat(1900) + "' RETURN a",
        )) {
            val check = client.checkQuery(text)
            assertTrue(check.valid, "$text: ${check.diagnostics}")
            assertEquals(emptyList(), check.diagnostics)
        }
    }

    @Test
    fun `everything wrong with a query that parses is reported at once, in order of appearance`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("diagnostics-many", UserRole.USER)
        val text = "MATCH (a:Tabel)-[:HAS]->(b:Column)\nWHERE b.nam = 'x' AND zz.name = 'y' AND b.name = 7\nRETURN a, q"
        val check = client.checkQuery(text)
        assertEquals(
            listOf("UNKNOWN_LABEL", "UNKNOWN_PROPERTY", "UNKNOWN_VARIABLE", "TYPE_MISMATCH", "UNKNOWN_VARIABLE"),
            check.diagnostics.map { it.code },
        )
        val lines = check.diagnostics.map { it.line }
        assertEquals(lines.sortedBy { it }, lines)
        assertEquals(check.diagnostics, client.refusedQuery(text).diagnostics)
    }

    @Test
    fun `a syntax error is the only thing said, since nothing past it is understood`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("diagnostics-syntax", UserRole.USER)
        val check = client.checkQuery("MATCH (a:Tabel) WHERE a.nope = ) RETURN a")
        assertEquals(listOf("SYNTAX"), check.diagnostics.map { it.code })
    }

    @Test
    fun `the diagnostic names what was meant, where there is a near miss`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("diagnostics-hint", UserRole.USER)
        assertEquals(
            "Unknown label `Tabel`. Did you mean `Table`?",
            client.checkQuery("MATCH (a:Tabel) RETURN a").diagnostics.single().message,
        )
        val property = client.checkQuery("MATCH (a:Column) WHERE a.byteLenght < 4 RETURN a").diagnostics.single().message
        assertTrue("byteLength" in property, property)
        val value = client.checkQuery("MATCH (a:Table) WHERE a.origin = 'manual' RETURN a").diagnostics.single().message
        assertTrue("MANUAL_INPUT" in value, value)
    }

    @Test
    fun `an endpoint that is asked for a body it cannot read answers like any other, with no diagnostics to give`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("diagnostics-body", UserRole.USER)
        val zero = client.runQuery("MATCH (a:Table) RETURN a", pageSize = 0)
        assertEquals(HttpStatusCode.BadRequest, zero.status, zero.bodyAsText())
        val large = client.runQuery("MATCH (a:Table) RETURN a", pageSize = 101)
        assertEquals(HttpStatusCode.BadRequest, large.status, large.bodyAsText())
        val first = client.runQuery("MATCH (a:Table) RETURN a", page = 0)
        assertEquals(HttpStatusCode.BadRequest, first.status, first.bodyAsText())
    }
}
