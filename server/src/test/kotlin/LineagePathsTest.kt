package ch.nokillswit

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineagePathLevel
import ch.nokillswit.catalog.LineagePathLimits
import ch.nokillswit.catalog.LineagePathService
import ch.nokillswit.catalog.LineagePathServiceKey
import ch.nokillswit.catalog.LineagePathStep
import ch.nokillswit.catalog.LineagePathsResponse
import ch.nokillswit.catalog.LineageService
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What an answer promises about itself, whatever was asked. */
private fun LineagePathsResponse.assertSound() {
    val tableIds = tables.map { it.id }
    assertEquals(tableIds.sorted().distinct(), tableIds, "each table once, by id")
    val columnIds = tables.flatMap { table -> table.columns.map { it.id } }.toSet()
    val nodes = if (level == LineagePathLevel.TABLE) tableIds.toSet() else columnIds
    val pairs = steps.map { it.fromId to it.toId }
    assertEquals(pairs.sortedWith(compareBy<Pair<UInt, UInt>> { it.first }.thenBy { it.second }).distinct(), pairs, "one step per pair")
    for (path in paths) {
        assertTrue(path.nodeIds.size in 2..11 && path.nodeIds.toSet().size == path.nodeIds.size, "$path")
        assertTrue(nodes.containsAll(path.nodeIds), "every node is named: $path")
        assertTrue(pairs.containsAll(path.nodeIds.zipWithNext()), "every step is told: $path")
        assertTrue(path.ways >= 1, "$path")
    }
    assertEquals(paths.flatMap { it.nodeIds.zipWithNext() }.toSet(), pairs.toSet(), "and no step but those of a path")
}

/**
 * The paths data takes, over the whole application: which pairs of the catalog a question reads, what a step says, what the flags
 * of a path mean and what is refused. The search itself is `LineagePathSearchTest`.
 */
class LineagePathsTest {

    private val customers = "@D.public.customers"
    private val orders = "@D.public.orders"
    private val emails = "@D.public.customer_emails"
    private val dim = "@W.dw.dim_customer"
    private val facts = "@W.dw.fact_orders"

    private suspend fun ApplicationTestBuilder.admin(): HttpClient = seededClient("paths", UserRole.ADMIN)

    private suspend fun ApplicationTestBuilder.catalog(): Pair<HttpClient, DenseCatalog> {
        val client = admin()
        return client to DenseCatalog.ensure(client)
    }

    private suspend fun HttpClient.pathsResponse(vararg parameters: Pair<String, Any>): HttpResponse =
        get("/api/v1/lineage/paths") { parameters.forEach { (name, value) -> parameter(name, value) } }

    private suspend fun HttpClient.paths(vararg parameters: Pair<String, Any>): LineagePathsResponse {
        val response = pathsResponse(*parameters)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<LineagePathsResponse>().also { it.assertSound() }
    }

    private fun LineagePathsResponse.told(catalog: DenseCatalog) = paths.map { path -> path.nodeIds.map(catalog::pathOf) }

    private fun LineagePathsResponse.step(from: UInt, to: UInt): LineagePathStep = steps.single { it.fromId == from && it.toId == to }

    private fun LineagePathsResponse.columnsOf(table: UInt) = tables.single { it.id == table }.columns.map { it.name }

    /** The flags of each path: something more feeds its first node, and its last feeds something more. */
    private fun LineagePathsResponse.more() = paths.map { it.moreUpstream to it.moreDownstream }

    // --- The overview ----------------------------------------------------------------------------------------------------------

    @Test
    fun `the overview of a database lists each start with each end, across databases, with the facts of each step`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val answer = client.paths("databaseId" to catalog.databaseIds.second)

        assertEquals(LineagePathLevel.TABLE, answer.level)
        assertNull(answer.fromId)
        assertNull(answer.toId)
        assertEquals(false, answer.truncated)
        assertEquals(listOf(listOf(customers, dim, facts), listOf(orders, facts)), answer.told(catalog), "by the names of their ends")
        assertEquals(listOf(1, 1), answer.paths.map { it.ways })
        assertEquals(listOf(false to false, false to false), answer.more())
        assertEquals(setOf(customers, orders, dim, facts), answer.tables.map { catalog.pathOf(it.id) }.toSet())
        assertEquals(setOf(catalog.databaseIds.first, catalog.databaseIds.second), answer.tables.map { it.databaseId }.toSet())
        assertTrue(answer.tables.all { it.columns.isEmpty() }, "a path of tables has no columns")

        val toDim = answer.step(catalog.id(customers), catalog.id(dim))
        assertEquals(0 to 2, toDim.tableLinks to toDim.columnLinks)
        assertEquals(listOf(LinkTransformation.COPY, LinkTransformation.TRANSFORMED), toDim.transformations)
        assertEquals(false, toDim.unstated)
        assertEquals(listOf(LinkProvenance.USER), toDim.provenances)
        val fromOrders = answer.step(catalog.id(orders), catalog.id(facts))
        assertEquals(1 to 0, fromOrders.tableLinks to fromOrders.columnLinks)
        assertEquals(listOf(LinkTransformation.AGGREGATED), fromOrders.transformations)
    }

    @Test
    fun `a database ends a path where its flows end, and says that the data goes on`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val answer = client.paths("databaseId" to catalog.databaseIds.first)

        assertEquals(listOf(listOf(customers, emails), listOf(customers, dim), listOf(orders, facts)), answer.told(catalog))
        assertEquals(listOf(false to false, false to true, false to false), answer.more())
        val toEmails = answer.step(catalog.id(customers), catalog.id(emails))
        assertEquals(listOf(LinkProvenance.DATABASE), toEmails.provenances)
        assertEquals(emptyList(), toEmails.transformations)
        assertTrue(toEmails.unstated)

        val nothing = client.paths("databaseId" to 999_999_999)
        val empty = LineagePathsResponse(
            LineagePathLevel.TABLE, null, null, emptyList(), emptyList(), emptyList(), false, emptyList(), checksLeftOut = false,
        )
        assertEquals(empty, nothing)
    }

    @Test
    fun `a path of columns follows the links between columns only`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val answer = client.paths("level" to "COLUMN", "databaseId" to catalog.databaseIds.second)

        assertEquals(
            listOf(
                listOf("$customers.email", "$dim.email"),
                listOf("$customers.id", "$dim.customer_id", "$facts.customer_id"),
            ),
            answer.told(catalog),
            "the link from the table orders to the table fact_orders is no step",
        )
        assertEquals(listOf("id", "email"), answer.columnsOf(catalog.id(customers)), "in the order of the table")
        val step = answer.step(catalog.id("$customers.email"), catalog.id("$dim.email"))
        assertEquals(0 to 1, step.tableLinks to step.columnLinks)
        assertEquals(listOf(LinkTransformation.TRANSFORMED), step.transformations)
    }

    // --- An end ----------------------------------------------------------------------------------------------------------------

    @Test
    fun `from an end, into an end, and between the two, whatever the database filter says`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val from = "fromId" to catalog.id(customers)
        val to = "toId" to catalog.id(facts)

        val down = client.paths(from)
        assertEquals(catalog.id(customers), down.fromId)
        assertEquals(listOf(listOf(customers, emails), listOf(customers, dim, facts)), down.told(catalog))
        assertEquals(down, client.paths(from, "databaseId" to catalog.databaseIds.second))
        assertEquals(down, client.paths(from, "databaseId" to 999_999_999))

        val up = client.paths(to)
        assertEquals(catalog.id(facts), up.toId)
        assertEquals(listOf(listOf(customers, dim, facts), listOf(orders, facts)), up.told(catalog))
        assertEquals(up, client.paths(to, "databaseId" to catalog.databaseIds.first))

        val between = client.paths(from, to)
        assertEquals(listOf(listOf(customers, dim, facts)), between.told(catalog))
        assertEquals(listOf(false to false), between.more())

        // Nothing is found against the flow, and both ends are still named.
        val back = client.paths("fromId" to catalog.id(facts), "toId" to catalog.id(customers))
        assertEquals(emptyList(), back.paths)
        assertEquals(setOf(customers, facts), back.tables.map { catalog.pathOf(it.id) }.toSet())
        val same = client.paths("fromId" to catalog.id(dim), "toId" to catalog.id(dim))
        assertEquals(emptyList(), same.paths)
        assertEquals(listOf(catalog.id(dim)), same.tables.map { it.id })
        assertEquals(false, same.truncated)
    }

    @Test
    fun `a column stands for its table among tables, and a table for its columns among columns`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val email = catalog.id("$customers.email")

        val asTable = client.paths("fromId" to email)
        assertEquals(catalog.id(customers), asTable.fromId)
        assertEquals(client.paths("fromId" to catalog.id(customers)).paths, asTable.paths)
        assertEquals(listOf("email"), asTable.columnsOf(catalog.id(customers)), "the column that was asked for is named")

        val column = client.paths("level" to "COLUMN", "fromId" to email)
        assertEquals(email, column.fromId)
        assertEquals(listOf(listOf("$customers.email", "$dim.email")), column.told(catalog))

        val columns = client.paths("level" to "COLUMN", "fromId" to catalog.id(customers))
        assertEquals(catalog.id(customers), columns.fromId, "the table is what was asked for")
        assertEquals(
            listOf(listOf("$customers.email", "$dim.email"), listOf("$customers.id", "$dim.customer_id", "$facts.customer_id")),
            columns.told(catalog),
        )
        val into = client.paths("level" to "COLUMN", "toId" to catalog.id(facts))
        assertEquals(listOf(listOf("$customers.id", "$dim.customer_id", "$facts.customer_id")), into.told(catalog))
        val between = client.paths("level" to "COLUMN", "fromId" to catalog.id(customers), "toId" to catalog.id(dim))
        assertEquals(listOf(listOf("$customers.email", "$dim.email"), listOf("$customers.id", "$dim.customer_id")), between.told(catalog))

        // A column nothing flows from or into is still named, with its table.
        val none = client.paths("level" to "COLUMN", "fromId" to catalog.id("$customers.ssn"))
        assertEquals(emptyList(), none.paths)
        assertEquals(listOf("ssn"), none.columnsOf(catalog.id(customers)))
    }

    // --- Shapes ----------------------------------------------------------------------------------------------------------------

    /** A database of its own, and its tables by name and columns by `table.column`. */
    private class Fixture(val database: DatabaseResponse, private val assets: Map<String, AssetResponse>) {
        fun id(path: String): UInt = checkNotNull(assets["s.$path"]) { "no asset $path" }.id

        fun ids(vararg paths: String): List<UInt> = paths.map(::id)
    }

    private suspend fun HttpClient.fixture(vararg tables: TableSnapshot): Fixture {
        val database = addDatabase(uniqueDatabaseName("lp"))
        importSchemas(database.id, schema("s", *tables))
        return Fixture(database, assetsBelow(database.id))
    }

    private fun plain(name: String) = tbl(name, col("id", "bigint"), col("x", "bigint"))

    /** A fixture of the plain tables [names], of which [flows] says which data goes from where to where. */
    private suspend fun HttpClient.flows(vararg names: String, flows: List<Pair<String, String>>): Fixture {
        val fixture = fixture(*names.map(::plain).toTypedArray())
        // Stored from the result to its source.
        flows.forEach { (from, to) -> link(LinkKind.DERIVED_FROM, fixture.id(to), fixture.id(from)) }
        return fixture
    }

    private suspend fun HttpClient.chain(length: Int): Pair<Fixture, List<String>> {
        val names = (0 until length).map { "t%02d".format(it) }
        return flows(*names.toTypedArray(), flows = names.zipWithNext()) to names
    }

    @Test
    fun `a column fed inside its own table is a path of columns and no path of tables`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val own = client.flows("t", flows = listOf("t.id" to "t.x"))
        val database = "databaseId" to own.database.id
        assertEquals(emptyList(), client.paths(database).paths)
        val columns = client.paths(database, "level" to "COLUMN")
        assertEquals(listOf(own.ids("t.id", "t.x")), columns.paths.map { it.nodeIds })
        assertEquals(listOf("id", "x"), columns.columnsOf(own.id("t")))
    }

    @Test
    fun `ways are counted in the overview and listed between two ends, the shortest first`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val flows = listOf("a" to "b", "a" to "c", "b" to "d", "c" to "d", "a" to "d")
        val diamond = client.flows("a", "b", "c", "d", flows = flows)

        val overview = client.paths("databaseId" to diamond.database.id)
        assertEquals(listOf(diamond.ids("a", "d")), overview.paths.map { it.nodeIds })
        assertEquals(listOf(3 to false), overview.paths.map { it.ways to it.waysCut })

        val between = client.paths("fromId" to diamond.id("a"), "toId" to diamond.id("d"))
        val expected = listOf(diamond.ids("a", "d"), diamond.ids("a", "b", "d"), diamond.ids("a", "c", "d"))
        assertEquals(expected, between.paths.map { it.nodeIds })
        assertEquals(listOf(1, 1, 1), between.paths.map { it.ways })
        assertEquals(5, between.steps.size)
    }

    @Test
    fun `between the columns of two tables the shortest way comes first, whatever the names`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val ways = client.flows("a", "b", "m", flows = listOf("a.x" to "b.x", "a.id" to "m.id", "m.id" to "b.id"))
        val answer = client.paths("level" to "COLUMN", "fromId" to ways.id("a"), "toId" to ways.id("b"))
        assertEquals(listOf(ways.ids("a.x", "b.x"), ways.ids("a.id", "m.id", "b.id")), answer.paths.map { it.nodeIds })
    }

    @Test
    fun `a start that is fed from outside the database says so, a column by its own links`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val (first, second, third) = List(3) { client.fixture(plain("t")) }
        suspend fun flow(from: UInt, to: UInt) = client.link(LinkKind.DERIVED_FROM, to, from)
        flow(first.id("t.x"), second.id("t.x"))
        flow(second.id("t.x"), third.id("t.x"))
        flow(second.id("t.id"), third.id("t.id"))
        val database = "databaseId" to third.database.id

        assertEquals(listOf(true to false), client.paths(database).more())
        val columns = client.paths(database, "level" to "COLUMN")
        assertEquals(listOf(second.id("t.id"), second.id("t.x")), columns.paths.map { it.nodeIds.first() })
        assertEquals(listOf(false to false, true to false), columns.more())
        val onwards = client.paths("databaseId" to first.database.id, "level" to "COLUMN")
        assertEquals(listOf(false to true), onwards.more())
    }

    @Test
    fun `a path has ten steps at most, and says when the data goes on or comes from further`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val (chain, names) = client.chain(12)
        fun ids(from: Int, to: Int) = names.subList(from, to + 1).map(chain::id)
        val first = "fromId" to chain.id("t00")
        val last = "toId" to chain.id("t11")

        for (answer in listOf(client.paths("databaseId" to chain.database.id), client.paths(first))) {
            assertEquals(listOf(ids(0, 10)), answer.paths.map { it.nodeIds })
            assertEquals(listOf(false to true), answer.more())
            assertEquals(false, answer.truncated)
        }
        val up = client.paths(last)
        assertEquals(listOf(ids(1, 11)), up.paths.map { it.nodeIds })
        assertEquals(listOf(true to false), up.more())
        // Five levels from each end hold every link of a path of ten steps, and of nine.
        for (end in listOf(9, 10)) {
            val between = client.paths(first, "toId" to chain.id(names[end]))
            assertEquals(listOf(ids(0, end)), between.paths.map { it.nodeIds }, "$end steps")
            assertEquals(false, between.truncated)
        }
        assertEquals(emptyList(), client.paths(first, last).paths, "eleven steps are no path")
    }

    @Test
    fun `a circle of two tables starts the flow out of it, and no path holds a table twice`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val circle = client.flows("a", "b", "c", flows = listOf("a" to "b", "b" to "a", "b" to "c"))
        val answer = client.paths("databaseId" to circle.database.id)
        assertEquals(listOf(circle.ids("a", "b", "c"), circle.ids("b", "c")), answer.paths.map { it.nodeIds })
        assertEquals(listOf(false to false, false to false), answer.more())
    }

    @Test
    fun `a link whose end is removed is not followed`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val chain = client.flows("a", "b", "c", flows = listOf("a" to "b", "b" to "c"))
        client.importSchemas(chain.database.id, schema("s", plain("a"), plain("b")), complete = true)

        val answer = client.paths("databaseId" to chain.database.id)
        assertEquals(listOf(chain.ids("a", "b")), answer.paths.map { it.nodeIds })
        assertEquals(listOf(false to false), answer.more(), "nothing is counted for what is gone")
        assertEquals(HttpStatusCode.NotFound, client.pathsResponse("fromId" to chain.id("c")).status)
        assertEquals(HttpStatusCode.NotFound, client.pathsResponse("toId" to chain.id("c.id"), "level" to "COLUMN").status)
    }

    // --- The bounds ------------------------------------------------------------------------------------------------------------

    @Test
    fun `a search reads and lists up to its stated bounds, two at once`() {
        val limits = LineagePathLimits()
        assertEquals(
            listOf(500, 10, 50_000, 2_000_000, 200_000, 2, 20_000),
            listOf(limits.paths, limits.steps, limits.pairs, limits.work, limits.waysWork, limits.searches, limits.checks),
        )
    }

    private fun service(limits: LineagePathLimits) =
        LineagePathService(sharedDatabaseForTests(), LineageService(sharedDatabaseForTests()), limits)

    @Test
    fun `past the cap of pairs an overview lists nothing, and a walk from an end stops a level early`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val (chain, _) = client.chain(4)
        val tables = chain.ids("t00", "t01", "t02", "t03")
        val (first, second, third) = tables
        val last = tables.last()
        val two = service(LineagePathLimits(pairs = 2))
        suspend fun ask(fromId: UInt? = null, toId: UInt? = null, pairs: LineagePathService = two) =
            pairs.paths(LineagePathLevel.TABLE, fromId, toId, chain.database.id).also { it.assertSound() }

        val overview = ask()
        assertEquals(emptyList(), overview.paths)
        assertEquals(emptyList(), overview.tables)
        assertTrue(overview.truncated, "three pairs are more than two")
        val whole = ask(pairs = service(LineagePathLimits(pairs = 3)))
        assertEquals(listOf(tables), whole.paths.map { it.nodeIds })
        assertEquals(false, whole.truncated)

        val down = ask(fromId = first)
        assertEquals(listOf(listOf(first, second, third)), down.paths.map { it.nodeIds })
        assertEquals(listOf(false to true), down.more())
        assertTrue(down.truncated)
        assertEquals(listOf(true), down.paths.map { it.waysCut }, "a way over a pair that was not read is not counted")
        val up = ask(toId = last)
        assertEquals(listOf(listOf(second, third, last)), up.paths.map { it.nodeIds })
        assertEquals(listOf(true to false), up.more())
        assertTrue(up.truncated)
        // Half of the pairs for each side: one level from each, which do not meet.
        val between = ask(fromId = first, toId = last)
        assertEquals(emptyList(), between.paths)
        assertTrue(between.truncated)
    }

    @Test
    fun `no more searches run than there are permits, and a failed one gives its permit back`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val one = service(LineagePathLimits(searches = 1))
        assertFailsWith<NotFoundException> { one.paths(LineagePathLevel.TABLE, 999_999_999u, null, null) }
        assertEquals(2, one.paths(LineagePathLevel.TABLE, null, null, catalog.databaseIds.second).paths.size)
        assertEquals(HttpStatusCode.OK, client.pathsResponse("databaseId" to catalog.databaseIds.second).status)
    }

    @Test
    fun `a search beyond those that may run is refused with a problem`() = testApplication {
        configureApp()
        application { attributes.put(LineagePathServiceKey, service(LineagePathLimits(searches = 0))) }
        startApplication()
        val response = admin().pathsResponse()
        assertEquals(HttpStatusCode.TooManyRequests, response.status, response.bodyAsText())
        assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
        assertTrue("Too many path searches are running" in response.bodyAsText(), response.bodyAsText())
    }

    // --- What is refused -------------------------------------------------------------------------------------------------------

    @Test
    fun `a level or an end that cannot be is refused, and nobody asks without signing in`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        for (level in listOf("table", "DATABASE", "x")) {
            assertEquals(HttpStatusCode.BadRequest, client.pathsResponse("level" to level).status, "level $level")
        }
        for (name in listOf("fromId", "toId", "databaseId")) {
            for (bad in listOf("x", "-5", "1.5")) {
                assertEquals(HttpStatusCode.BadRequest, client.pathsResponse(name to bad).status, "$name $bad")
            }
            assertEquals(HttpStatusCode.BadRequest, client.pathsResponse(name to 1, name to 2).status, "$name twice")
        }
        for (name in listOf("fromId", "toId")) {
            for (asset in listOf("@D", "@D.public")) {
                val refused = client.pathsResponse(name to catalog.id(asset))
                assertEquals(HttpStatusCode.BadRequest, refused.status, "$name $asset")
                assertTrue("$name must be a table or a column" in refused.bodyAsText(), refused.bodyAsText())
            }
            val unknown = client.pathsResponse(name to 999_999_999)
            assertEquals(HttpStatusCode.NotFound, unknown.status)
            assertTrue("Asset not found" in unknown.bodyAsText(), unknown.bodyAsText())
        }
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/lineage/paths?level=x").status, "before anything is judged")
    }
}
