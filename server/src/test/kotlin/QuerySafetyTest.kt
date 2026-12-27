package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.query.QueryCode
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * What a query may never do: turn its text into SQL, take the server down, or hold it for long. Every literal position is tried with
 * the characters SQL gives a meaning to, against assets that are called by them.
 */
class QuerySafetyTest {

    /** Names that mean something to SQL, LIKE, a regular expression or a shell: each is a column of one table. */
    private val nasty = listOf(
        "it's",
        "back\\slash",
        "100%",
        "a_b",
        "aXb",
        "say \"hi\"",
        "x'); DROP TABLE assets; --",
        "--",
        "/* c */",
        "\\\\",
        "'",
        "%",
        "_",
        "plain",
        "snow\u2603man",
        "(",
        ".*",
    )

    /** A query-language literal that reads back as [text]. */
    private fun lit(text: String): String = "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'"

    private class Fixture(val client: HttpClient, val database: String)

    private suspend fun ApplicationTestBuilder.nastyCatalog(): Fixture {
        val admin = seededClient("safety", UserRole.ADMIN)
        val database = uniqueDatabaseName("it's")
        val created = admin.addDatabase(database, DatabaseEngine.POSTGRESQL)
        admin.importSchemas(created.id, schema("s", tbl("t", *nasty.map { col(it, "text") }.toTypedArray())))
        return Fixture(admin, database)
    }

    private suspend fun Fixture.names(query: String): Set<String> = client.queryPage(
        query.replace("@", lit(database))
    ).items.map { it.name }.toSet()

    @Test
    fun `a name is data wherever a query puts a literal`() = testApplication {
        usePostgresTestcontainer()
        val fixture = nastyCatalog()
        for (name in nasty) {
            val expected = setOf(name)
            assertEquals(expected, fixture.names("MATCH (c:Column {name: ${lit(name)}, database: @}) RETURN c"), "map $name")
            assertEquals(expected, fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name = ${lit(name)} RETURN c"), "= $name")
            assertEquals(
                expected,
                fixture.names("MATCH (c:Column) WHERE c.database = @ AND ${lit(name)} = c.name RETURN c"),
                "reversed $name",
            )
            assertEquals(
                expected,
                fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name IN ['absent', ${lit(name)}] RETURN c"),
                "IN $name",
            )
            assertEquals(
                expected,
                fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name IN [${lit(name)}, ${lit(name)}] RETURN c"),
                "IN twice $name",
            )
            assertEquals(
                expected,
                fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.table = 't' AND NOT c.name <> ${lit(name)} RETURN c"),
                "NOT <> $name",
            )
            assertEquals(
                setOf("t"),
                fixture.names("MATCH (t:Table {database: @}) WHERE EXISTS { (t)-[:HAS]->(c:Column) WHERE c.name = ${lit(name)} } RETURN t"),
                "EXISTS $name",
            )
        }
    }

    @Test
    fun `text operators search for the characters they are given, not for a pattern`() = testApplication {
        usePostgresTestcontainer()
        val fixture = nastyCatalog()
        suspend fun contains(part: String) = fixture.names(
            "MATCH (c:Column) WHERE c.database = @ AND c.name CONTAINS ${lit(part)} RETURN c"
        )
        suspend fun starts(part: String) = fixture.names(
            "MATCH (c:Column) WHERE c.database = @ AND c.name STARTS WITH ${lit(part)} RETURN c"
        )
        suspend fun ends(part: String) = fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name ENDS WITH ${lit(part)} RETURN c")

        assertEquals(setOf("100%", "%"), contains("%"))
        assertEquals(setOf("a_b", "_"), contains("_"))
        assertEquals(setOf("it's", "'", "x'); DROP TABLE assets; --"), contains("'"))
        assertEquals(setOf("back\\slash", "\\\\"), contains("\\"))
        assertEquals(setOf("\\\\"), contains("\\\\"))
        assertEquals(setOf(".*"), contains(".*"))
        assertEquals(setOf("("), contains("("))
        assertEquals(setOf("100%", "%"), ends("%"))
        assertEquals(setOf("_"), starts("_"))
        assertEquals(setOf("a_b"), starts("a_"))
        assertEquals(setOf("aXb"), starts("aX"))
        assertEquals(setOf("--", "x'); DROP TABLE assets; --"), ends("--"))
        assertEquals(setOf("/* c */"), starts("/*"))
        assertEquals(setOf("snow\u2603man"), contains("\u2603"))
        assertEquals(setOf("snow\u2603man"), fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name CONTAINS '\\u2603' RETURN c"))
        assertEquals(setOf("it's"), fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name = 'it\\u0027s' RETURN c"))
        assertEquals(nasty.size, fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name CONTAINS '' RETURN c").size)
    }

    @Test
    fun `a regular expression is a regular expression, and nothing else gets through it`() = testApplication {
        usePostgresTestcontainer()
        val fixture = nastyCatalog()
        suspend fun matching(regex: String) = fixture.names("MATCH (c:Column) WHERE c.database = @ AND c.name =~ ${lit(regex)} RETURN c")

        assertEquals(setOf("it's"), matching("it's"))
        assertEquals(setOf("'"), matching(".*'"))
        assertEquals(setOf("it's", "'", "x'); DROP TABLE assets; --"), matching(".*'.*"))
        assertEquals(setOf("100%"), matching("100%"))
        assertEquals(setOf("a_b"), matching("a_b"))
        assertEquals(setOf("a_b", "aXb"), matching("a.b"))
        assertEquals(setOf("a_b", "aXb"), matching("a[_X]b"))
        assertEquals(setOf("\\\\"), matching("\\\\\\\\"))
        assertEquals(setOf("back\\slash"), matching("back\\\\slash"))
        assertEquals(setOf("("), matching("\\("))
        assertEquals(setOf("--"), matching("--"))
        assertEquals(setOf("aXb"), matching("(?i)AXB"))
        assertEquals(emptySet(), matching("AXB"))
        assertEquals(setOf("x'); DROP TABLE assets; --"), matching("x'\\); DROP TABLE assets; --"))
        assertEquals(setOf("plain"), matching("pl(a|e)in"))
        assertEquals(setOf("plain"), matching("plain|nothing"))
        assertEquals(emptySet(), matching("plai"))
        assertEquals(emptySet(), matching("lain"))
        assertEquals(setOf("plain"), matching("(?i)PLAIN"))
    }

    @Test
    fun `a database and its schema are named by literals too, and the catalog is still there afterwards`() = testApplication {
        usePostgresTestcontainer()
        val fixture = nastyCatalog()
        assertEquals(setOf(fixture.database), fixture.names("MATCH (d:Database {name: @}) RETURN d"))
        assertEquals(setOf("s"), fixture.names("MATCH (d:Database {name: @})-[:HAS]->(s:Schema) RETURN s"))
        assertEquals(setOf("t"), fixture.names("MATCH (c:Column {database: @, name: 'plain'})<-[:HAS]-(t:Table) RETURN t"))
        assertEquals(
            emptySet(),
            fixture.names("MATCH (c:Column {database: @, name: ${lit("plain' OR '1'='1")}}) RETURN c"),
        )
        assertEquals(emptySet(), fixture.names("MATCH (c:Column {database: @, name: ${lit("%")}, table: ${lit("%")}}) RETURN c"))
        assertEquals(nasty.toSet(), fixture.names("MATCH (c:Column {database: @}) RETURN c"))
        val count = fixture.client.queryPage("MATCH (c:Column {database: ${lit(fixture.database)}}) RETURN c", pageSize = 1)
        assertEquals(nasty.size.toLong(), count.total)
    }

    @Test
    fun `the NUL character is refused as a problem with the query, never as a server error`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("safety-nul", UserRole.USER)
        for (text in listOf(
            "MATCH (c:Column) WHERE c.name = 'a\\u0000b' RETURN c",
            "MATCH (c:Column) WHERE c.name = 'a\u0000b' RETURN c",
            "MATCH (c:Column {name: 'a\\u0000b'}) RETURN c",
            "MATCH (c:Column) WHERE c.name CONTAINS 'a\\u0000b' RETURN c",
            "MATCH (c:Column) WHERE c.name IN ['a\\u0000b'] RETURN c",
            "MATCH (c:Column) WHERE c.name =~ 'a\\u0000b' RETURN c",
        )) {
            val check = client.checkQuery(text)
            assertTrue(!check.valid, "check refuses: $text")
            assertEquals(listOf(QueryCode.SYNTAX.name), check.diagnostics.map { it.code }, text)
            val problem = client.refusedQuery(text)
            assertEquals(check.diagnostics, problem.diagnostics)
        }
    }

    @Test
    fun `an invalid regular expression is told as such, and the server carries on`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("safety-regex", UserRole.USER)
        for (regex in listOf("(", ")", "[a-", "[z-a]", "*x", "+", "a{2,1}", "x(?i)y", "\\", "(?<n>a)", "a**", "[[:nope:]]")) {
            val text = "MATCH (c:Column) WHERE c.name =~ ${lit(regex)} RETURN c"
            val problem = client.refusedQuery(text)
            assertEquals(listOf(QueryCode.INVALID_REGEX.name), problem.diagnostics.map { it.code }, regex)
            assertEquals(placeOf(text, lit(regex)), problem.diagnostics.single().place(), regex)
            assertEquals(problem.diagnostics, client.checkQuery(text).diagnostics, regex)
            client.queryPage("MATCH (c:Column) RETURN c LIMIT 1")
        }
    }

    // --- Time and numbers --------------------------------------------------------------------------------------------------------

    /**
     * Stores 360 columns of a type of their own and answers with a query that pairs six of them, each with every other: no plan can
     * answer it in time. The type keeps the columns of other tests out: with a hundred thousand of them PostgreSQL joins in parallel
     * and runs out of room (`53100`) on a small machine before it runs out of time.
     */
    private suspend fun ApplicationTestBuilder.everythingWithEverything(client: HttpClient): String {
        val name = uniqueDatabaseName("busy")
        val created = client.addDatabase(name)
        val columns = (1..120).map { col("column_$it", name) }.toTypedArray()
        client.importSchemas(created.id, schema("s", *(1..3).map { tbl("wide_$it", *columns) }.toTypedArray()))
        val nodes = listOf("a", "b", "c", "d", "e", "f")
        val conditions = nodes.map { "$it.typeName = '$name'" } + nodes.zipWithNext { one, next -> "$one.typeName = $next.typeName" }
        return "MATCH ${nodes.joinToString { "($it:Column)" }} WHERE ${conditions.joinToString(" AND ")} RETURN a, f"
    }

    @Test
    fun `a query that takes too long is stopped and answers a timeout, and the connection is fine afterwards`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("safety-time", UserRole.ADMIN)
        val query = everythingWithEverything(client)
        val started = System.nanoTime()
        val problem = client.refusedQuery(query)
        val seconds = (System.nanoTime() - started) / NANOS_PER_SECOND
        assertEquals(listOf(QueryCode.TIMEOUT.name), problem.diagnostics.map { it.code })
        assertEquals(null, problem.diagnostics.single().line)
        assertTrue(seconds in 4..30, "the budget is five seconds, it took $seconds")
        repeat(3) { assertTrue(client.queryPage("MATCH (c:Column) RETURN c LIMIT 1").items.size == 1) }
        assertTrue(client.checkQuery(query).valid, "a slow query is still a valid one")
    }

    @Test
    fun `a query that needs more temporary space than the database gives it is told so, and the connection is fine afterwards`() {
        val name = uniqueDatabaseName("roomy")
        val query = "MATCH (c:Column) WHERE c.typeName = '$name' RETURN c"
        // An application without the limit fills the catalog: an import sorts too.
        testApplication {
            usePostgresTestcontainer()
            val client = seededClient("safety-space", UserRole.ADMIN)
            val columns = (1..200).map { col("column_${it}_${"x".repeat(200)}", name) }.toTypedArray()
            client.importSchemas(client.addDatabase(name).id, schema("s", *(1..5).map { tbl("wide_$it", *columns) }.toTypedArray()))
        }
        testApplication {
            // For the connections of this application alone: no room for a temporary file, and memory for a few hundred names at most.
            configureApp("postgres.r2dbcUrl" to "${PostgresTestSupport.r2dbcUrl}?options=temp_file_limit%3D0%3Bwork_mem%3D64kB")
            val client = seededClient("safety-space", UserRole.USER)

            val problem = client.refusedQuery(query)

            assertEquals(listOf(QueryCode.TOO_MUCH_SPACE.name), problem.diagnostics.map { it.code })
            assertEquals(null, problem.diagnostics.single().line)
            val narrower = "MATCH (c:Column) WHERE c.typeName = '$name' AND c.position = 1 RETURN c"
            repeat(3) { assertEquals(5, client.queryPage(narrower).items.size) }
            assertTrue(client.checkQuery(query).valid, "a query that needs much space is still a valid one")
        }
    }

    @Test
    fun `more queries at once than the server allows get a 429, and the ones it took on still end in a timeout`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("safety-many", UserRole.ADMIN)
        val query = everythingWithEverything(client)
        val statuses = coroutineScope {
            (1..8).map { async { client.runQuery(query).status } }.awaitAll()
        }
        assertTrue(statuses.any { it == HttpStatusCode.TooManyRequests }, "some are turned away: $statuses")
        assertTrue(statuses.any { it == HttpStatusCode.BadRequest }, "some run into their budget: $statuses")
        assertEquals(emptyList(), statuses.filter { it != HttpStatusCode.TooManyRequests && it != HttpStatusCode.BadRequest }, "$statuses")
        val after = client.runQuery("MATCH (c:Column) RETURN c LIMIT 1")
        assertEquals(HttpStatusCode.OK, after.status, after.bodyAsText())
    }

    @Test
    fun `the numbers a query carries cannot overflow anything`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("safety-numbers", UserRole.USER)
        for (
            number in listOf("9223372036854775807", "-9223372036854775808", "0.000000000000000001", "1e3", "123456789012345678901234567890")
        ) {
            val text = "MATCH (c:Column) WHERE c.byteLength < $number RETURN c LIMIT 1"
            val response = client.runQuery(text)
            assertTrue(response.status == HttpStatusCode.OK || response.status == HttpStatusCode.BadRequest, "$number: ${response.status}")
        }
        val problem = client.refusedQuery("MATCH (c:Column) RETURN c LIMIT 99999999999999999999")
        assertEquals(listOf(QueryCode.INVALID_LIMIT.name), problem.diagnostics.map { it.code })
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
