package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageLimits
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LineageSelection
import ch.nokillswit.catalog.LineageService
import ch.nokillswit.catalog.LineageSlots
import ch.nokillswit.catalog.LineageSlotsKey
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.MAX_LINEAGE_TABLES
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.lineageLink
import ch.nokillswit.catalog.lineageWalk
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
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
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/** A flow as the tests state it, by the names of its tables: how many links between the tables, and between their columns. */
private data class Flow(val from: String, val to: String, val tableLinks: Int = 0, val columnLinks: Int = 0)

/** A link as the tests state it, by the names of its ends, from the source of the data to the result. */
private data class Told(
    val from: String,
    val to: String,
    val transformation: LinkTransformation? = null,
    val provenance: LinkProvenance = LinkProvenance.USER,
)

/** What an answer promises about itself, whatever was asked. */
private fun LineageResponse.assertSound() {
    val tableIds = tables.map { it.id }.toSet()
    assertEquals(tables.size, tableIds.size, "a table is told once")
    val columns = tables.flatMap { table -> table.columns.map { it.id to table.id } }.toMap()
    val pairs = flows.map { it.fromId to it.toId }.toSet()
    assertEquals(flows.size, pairs.size, "one flow per pair of tables")
    assertTrue(flows.all { it.fromId in tableIds && it.toId in tableIds }, "both ends of a flow are tables of the answer: $flows")
    links.forEach { link ->
        assertTrue((link.fromTableId to link.toTableId) in pairs, "the pair of a link is a flow: $link")
        listOf(link.fromId to link.fromTableId, link.toId to link.toTableId).forEach { (end, table) ->
            assertTrue(if (end == table) table in tableIds else columns[end] == table, "an end of a link is told: $link")
        }
    }
    val ends = links.flatMap { listOf(it.fromId, it.toId) }.toSet()
    assertTrue(columns.keys.all { it in ends }, "a column is listed only where a link ends")
    assertTrue(total >= tables.size)
    val owned = owners.flatMap { it.tableIds }
    assertEquals(owned.size, owned.toSet().size, "a table has one owner in effect")
    assertTrue(owners.all { it.tableIds.isNotEmpty() } && tableIds.containsAll(owned), "owners name tables of the answer: $owners")
    assertTrue(
        classifications.all { tableIds.containsAll(it.tableIds) && columns.keys.containsAll(it.columnIds) },
        "a classification names only tables and listed columns of the answer: $classifications",
    )
    assertEquals(classifications.size, classifications.map { it.classification.id }.toSet().size, "a classification is told once")
    assertTrue(classifications.all { it.tableIds.isNotEmpty() || it.columnIds.isNotEmpty() })
    assertTrue(!classificationsTruncated || classifications.isEmpty())
    assertChecksAsTheBrowserJudged()
}

/**
 * The flow of data between tables: which tables an overview or a focus lets through, which flows and links join them, told from
 * the source of the data to the result, and what the answer is cut to. The dense catalog (`DenseCatalog.kt`) is the picture;
 * fixtures of the tests' own cover what it has none of.
 */
class LineageTest {

    private val customers = "@D.public.customers"
    private val orders = "@D.public.orders"
    private val emails = "@D.public.customer_emails"
    private val dim = "@W.dw.dim_customer"
    private val facts = "@W.dw.fact_orders"

    private val toEmails = Flow(customers, emails, tableLinks = 1)
    private val toDim = Flow(customers, dim, columnLinks = 2)
    private val toFacts = Flow(dim, facts, columnLinks = 1)
    private val ordersToFacts = Flow(orders, facts, tableLinks = 1)

    private suspend fun ApplicationTestBuilder.admin(): HttpClient = seededClient("lineage", UserRole.ADMIN)

    private suspend fun ApplicationTestBuilder.catalog(): Pair<HttpClient, DenseCatalog> {
        val client = admin()
        return client to DenseCatalog.ensure(client)
    }

    private suspend fun HttpClient.lineageResponse(vararg parameters: Pair<String, Any>): HttpResponse =
        get("/api/v1/lineage") { parameters.forEach { (name, value) -> parameter(name, value) } }

    private suspend fun HttpClient.lineage(vararg parameters: Pair<String, Any>): LineageResponse {
        val response = lineageResponse(*parameters)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<LineageResponse>().also { it.assertSound() }
    }

    private fun LineageResponse.tablePaths(catalog: DenseCatalog) = tables.map { catalog.pathOf(it.id) }

    private fun LineageResponse.flowSet(catalog: DenseCatalog) =
        flows.map { Flow(catalog.pathOf(it.fromId), catalog.pathOf(it.toId), it.tableLinks, it.columnLinks) }.toSet()

    private fun LineageResponse.linkSet(catalog: DenseCatalog) =
        links.map { Told(catalog.pathOf(it.fromId), catalog.pathOf(it.toId), it.transformation, it.provenance) }.toSet()

    private fun LineageResponse.table(id: UInt) = tables.single { it.id == id }

    /** A table's counts: how many tables it is derived from, and how many it feeds. */
    private fun LineageResponse.counts(id: UInt) = table(id).let { it.derivedFrom to it.feeds }

    /** The columns of a table by name, each with how many columns it is derived from and how many it feeds. */
    private fun LineageResponse.columns(id: UInt) = table(id).columns.map { Triple(it.name, it.derivedFrom, it.feeds) }

    // --- Slots -----------------------------------------------------------------------------------------------------------------

    @Test
    fun `a read beyond those that may run is refused with a problem, after the parameters are judged`() = testApplication {
        configureApp()
        application { attributes.put(LineageSlotsKey, LineageSlots(total = 0, patience = Duration.ZERO)) }
        startApplication()
        val client = admin()
        val refused = client.lineageResponse()
        assertEquals(HttpStatusCode.TooManyRequests, refused.status, refused.bodyAsText())
        assertEquals(ContentType.Application.ProblemJson, refused.contentType()?.withoutParameters())
        assertTrue("Too many pictures of the lineage are being read" in refused.bodyAsText(), refused.bodyAsText())
        // Judged before a slot is asked for; what the read itself would say comes after it.
        assertEquals(HttpStatusCode.BadRequest, client.lineageResponse("upstream" to "x").status)
        assertEquals(HttpStatusCode.TooManyRequests, client.lineageResponse("focusId" to 999_999_999).status)
    }

    @Test
    fun `the route counts the slots for each account`() = testApplication {
        val slots = LineageSlots(total = 2, perAccount = 1, patience = Duration.ZERO)
        configureApp()
        application { attributes.put(LineageSlotsKey, slots) }
        startApplication()
        val email = uniqueEmail("lineage")
        val id = TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        val holder = authedClient(email, "pw")
        val other = seededClient("lineage")
        slots.withSlot(id) {
            val refused = holder.lineageResponse("databaseId" to 999_999_999)
            assertEquals(HttpStatusCode.TooManyRequests, refused.status, refused.bodyAsText())
            assertTrue("Your other pictures of the lineage" in refused.bodyAsText(), refused.bodyAsText())
            val answered = other.lineageResponse("databaseId" to 999_999_999)
            assertEquals(HttpStatusCode.OK, answered.status, answered.bodyAsText())
        }
    }

    // --- The overview ----------------------------------------------------------------------------------------------------------

    @Test
    fun `the overview of a database names tables, flows and links from the source of the data to the result`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val answer = client.lineage("databaseId" to catalog.databaseIds.second)

        assertNull(answer.focusId)
        assertEquals(setOf(customers, orders, dim, facts), answer.tablePaths(catalog).toSet(), "a table without lineage is not there")
        assertEquals(4, answer.total)
        assertFalse(answer.truncated)
        assertFalse(answer.linksTruncated)
        assertEquals(setOf(toDim, toFacts, ordersToFacts), answer.flowSet(catalog))
        assertEquals(
            answer.flows.map { it.fromId to it.toId },
            answer.flows.map { it.fromId to it.toId }.sortedWith(compareBy({ it.first }, { it.second })),
        )
        assertEquals(
            setOf(
                Told("$customers.id", "$dim.customer_id", LinkTransformation.COPY),
                Told("$customers.email", "$dim.email", LinkTransformation.TRANSFORMED),
                Told("$dim.customer_id", "$facts.customer_id", LinkTransformation.COPY),
                Told(orders, facts, LinkTransformation.AGGREGATED),
            ),
            answer.linkSet(catalog),
        )
        // The most flows first: the two tables of the warehouse have two each, their sources one.
        val byFlows = listOf(dim, facts).map(catalog::id).sorted() + listOf(customers, orders).map(catalog::id).sorted()
        assertEquals(byFlows, answer.tables.map { it.id })

        val table = answer.table(catalog.id(customers))
        assertEquals("customers", table.name)
        assertEquals(TableType.TABLE, table.tableType)
        assertEquals(catalog.databaseIds.first, table.databaseId)
        assertEquals(catalog.d, table.databaseName)
        assertEquals(DatabaseEngine.POSTGRESQL, table.engine)
        assertEquals(catalog.id("@D.public"), table.schemaId)
        assertEquals("public", table.schemaName)
        assertEquals(listOf("id", "email"), table.columns.map { it.name }, "the columns in lineage, in the order of the table")
        assertEquals(listOf("bigint", "character varying(255)"), table.columns.map { it.dataType })
        assertEquals(listOf(Triple("id", 0, 1), Triple("email", 0, 1)), answer.columns(catalog.id(customers)))
        assertEquals(listOf(Triple("customer_id", 1, 1), Triple("email", 1, 0)), answer.columns(catalog.id(dim)))
        assertEquals(listOf(Triple("customer_id", 1, 0)), answer.columns(catalog.id(facts)))
        assertEquals(emptyList(), answer.columns(catalog.id(orders)))
    }

    @Test
    fun `starting and end points are told by the counts of the whole catalog`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val answer = client.lineage("databaseId" to catalog.databaseIds.first)
        assertEquals(setOf(customers, orders, emails, dim, facts), answer.tablePaths(catalog).toSet())
        assertEquals(setOf(toEmails, toDim, toFacts, ordersToFacts), answer.flowSet(catalog))
        assertEquals(Told(customers, emails, provenance = LinkProvenance.DATABASE), answer.linkSet(catalog).single { it.to == emails })
        assertEquals(0 to 2, answer.counts(catalog.id(customers)))
        assertEquals(0 to 1, answer.counts(catalog.id(orders)))
        assertEquals(1 to 0, answer.counts(catalog.id(emails)))
        assertEquals(2 to 0, answer.counts(catalog.id(facts)))
        assertEquals(1 to 1, answer.counts(catalog.id(dim)))
        assertEquals(catalog.id(customers), answer.tables.first().id)
    }

    @Test
    fun `a database brings the tables of the other databases its flows touch, and a focus ignores it`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val warehouse = client.lineage("databaseId" to catalog.databaseIds.second)
        assertEquals(
            setOf(catalog.databaseIds.first, catalog.databaseIds.second),
            warehouse.tables.map { it.databaseId }.toSet(),
        )
        val focus = "focusId" to catalog.id(customers)
        val around = client.lineage(focus)
        assertEquals(around, client.lineage(focus, "databaseId" to catalog.databaseIds.second))
        assertEquals(around, client.lineage(focus, "databaseId" to 999_999_999))
        assertTrue(catalog.id(emails) in around.tables.map { it.id })
    }

    // --- A focus ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `a focus walks each side by its own number of steps`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = "focusId" to catalog.id(dim)
        suspend fun walk(upstream: Int, downstream: Int) = client.lineage(focus, "upstream" to upstream, "downstream" to downstream)

        val up = walk(1, 0)
        assertEquals(catalog.id(dim), up.focusId)
        assertEquals(listOf(dim, customers), up.tablePaths(catalog), "a sibling result of the source is not there")
        assertEquals(setOf(toDim), up.flowSet(catalog))
        assertEquals(2, up.total)

        val down = walk(0, 1)
        assertEquals(listOf(dim, facts), down.tablePaths(catalog), "nor is the other source of the result")
        assertEquals(setOf(toFacts), down.flowSet(catalog))

        val alone = walk(0, 0)
        assertEquals(listOf(dim), alone.tablePaths(catalog))
        assertEquals(1 to 1, alone.counts(catalog.id(dim)), "the counts are of the whole catalog")
        assertEquals(emptyList(), alone.flows)
        assertEquals(emptyList(), alone.links)
        assertEquals(emptyList(), alone.table(catalog.id(dim)).columns)
        assertFalse(alone.truncated)
        assertFalse(alone.linksTruncated)

        val both = walk(1, 1)
        val neighbours = listOf(customers, facts).map(catalog::id).sorted()
        assertEquals(listOf(catalog.id(dim)) + neighbours, both.tables.map { it.id }, "the focus first, then by distance and id")
        assertEquals(setOf(toDim, toFacts), both.flowSet(catalog))
        assertEquals(both, client.lineage(focus), "three steps each way by default, and nothing is further")
        assertEquals(both, walk(10, 10))
    }

    @Test
    fun `without a depth a focus walks three steps each way`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        // Four steps on each side of the middle table `t4`.
        val names = (0..8).map { "t$it" }
        val chain = client.fixture(*names.map { plain(it) }.toTypedArray())
        names.zipWithNext().forEach { (source, result) -> client.derive(chain, result, source) }

        val answer = client.lineage("focusId" to chain.id("t4"))
        assertEquals((1..7).map { chain.id("t$it") }.toSet(), answer.tables.map { it.id }.toSet())
        assertEquals(7, answer.total)
        assertEquals((1..6).map { chain.id("t$it") to chain.id("t${it + 1}") }.toSet(), answer.flows.map { it.fromId to it.toId }.toSet())
    }

    @Test
    fun `a focus that is a column answers for its table`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val ofColumn = client.lineage("focusId" to catalog.id("$dim.email"))
        assertEquals(catalog.id(dim), ofColumn.focusId)
        assertEquals(client.lineage("focusId" to catalog.id(dim)), ofColumn)
    }

    // --- Shapes ----------------------------------------------------------------------------------------------------------------

    /** A database of its own, and its tables by name and columns by `table.column`. */
    private class Fixture(val database: DatabaseResponse, private val assets: Map<String, AssetResponse>) {
        fun id(path: String): UInt = checkNotNull(assets["s.$path"]) { "no asset $path" }.id
    }

    private suspend fun HttpClient.fixture(vararg tables: TableSnapshot): Fixture {
        val database = addDatabase(uniqueDatabaseName("ln"))
        importSchemas(database.id, schema("s", *tables))
        return Fixture(database, assetsBelow(database.id))
    }

    private fun plain(name: String) = tbl(name, col("id", "bigint"), col("x", "bigint"))

    /** [result] is derived from [source]: stored the other way round from how it is told. */
    private suspend fun HttpClient.derive(fixture: Fixture, result: String, source: String) =
        link(LinkKind.DERIVED_FROM, fixture.id(result), fixture.id(source))

    @Test
    fun `a cycle ends, and each of its tables is told once`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val cycle = client.fixture(plain("a"), plain("b"))
        client.derive(cycle, "b", "a")
        client.derive(cycle, "a", "b")
        for (steps in listOf(3, 10)) {
            val answer = client.lineage("focusId" to cycle.id("a"), "upstream" to steps, "downstream" to steps)
            assertEquals(listOf(cycle.id("a"), cycle.id("b")), answer.tables.map { it.id })
            assertEquals(2, answer.total)
            assertEquals(2, answer.flows.size)
            assertEquals(2, answer.links.size)
            assertEquals(1 to 1, answer.counts(cycle.id("a")))
        }
        val overview = client.lineage("databaseId" to cycle.database.id)
        assertEquals(2, overview.tables.size)
        assertEquals(2, overview.flows.size)
    }

    @Test
    fun `a diamond gives each table once, at its nearest distance`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val diamond = client.fixture(plain("a"), plain("b"), plain("c"), plain("d"))
        listOf("b" to "a", "c" to "a", "d" to "b", "d" to "c").forEach { (result, source) -> client.derive(diamond, result, source) }
        val middle = listOf(diamond.id("b"), diamond.id("c")).sorted()

        val upstream = client.lineage("focusId" to diamond.id("d"))
        assertEquals(listOf(diamond.id("d")) + middle + diamond.id("a"), upstream.tables.map { it.id })
        assertEquals(4, upstream.total)
        assertEquals(4, upstream.flows.size)

        // A way of one step beside the way of two: the source is now as near as the middle.
        client.derive(diamond, "d", "a")
        val nearer = client.lineage("focusId" to diamond.id("d"), "upstream" to 1)
        assertEquals(listOf(diamond.id("d")) + (middle + diamond.id("a")).sorted(), nearer.tables.map { it.id })
        assertEquals(5, nearer.flows.size, "every flow between the tables shown, walked along or not")
    }

    @Test
    fun `a flow inside one table is a flow of its own, and changes neither the counts nor the walk`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val own = client.fixture(plain("t"))
        client.derive(own, "t.x", "t.id")
        val table = own.id("t")
        for (answer in listOf(client.lineage("databaseId" to own.database.id), client.lineage("focusId" to own.id("t.x")))) {
            assertEquals(listOf(table), answer.tables.map { it.id })
            assertEquals(1, answer.total)
            assertEquals(0 to 0, answer.counts(table))
            assertEquals(listOf(Flow(table.toString(), table.toString(), columnLinks = 1)), answer.flows.map {
                Flow(it.fromId.toString(), it.toId.toString(), it.tableLinks, it.columnLinks)
            })
            assertEquals(listOf(own.id("t.id") to own.id("t.x")), answer.links.map { it.fromId to it.toId })
            assertEquals(listOf(Triple("id", 0, 1), Triple("x", 1, 0)), answer.columns(table))
        }
    }

    @Test
    fun `links between two tables and between their columns are one flow with both numbers`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val fixture = client.fixture(plain("a"), plain("b"), plain("c"), plain("d"))
        client.derive(fixture, "b", "a")
        client.derive(fixture, "b.id", "a.id")
        client.derive(fixture, "b.x", "a.x")
        client.derive(fixture, "d", "c")
        val answer = client.lineage("databaseId" to fixture.database.id)
        val flows = answer.flows.associateBy { it.fromId to it.toId }
        assertEquals(2, flows.size)
        val mixed = flows.getValue(fixture.id("a") to fixture.id("b"))
        assertEquals(1 to 2, mixed.tableLinks to mixed.columnLinks)
        val tables = flows.getValue(fixture.id("c") to fixture.id("d"))
        assertEquals(1 to 0, tables.tableLinks to tables.columnLinks)
        assertEquals(emptyList(), answer.table(fixture.id("c")).columns)
        assertEquals(emptyList(), answer.table(fixture.id("d")).columns)
        assertEquals(4, answer.links.size)
        assertFalse(answer.linksTruncated)
        assertEquals(1 to 0, answer.counts(fixture.id("b")), "one other table, however many links")
    }

    @Test
    fun `two stored links of one pair are two links of one flow`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val source = tbl("a", col("id", "bigint"))
        val fixture = client.fixture(source, tbl("b", col("id", "bigint")))
        // The person first: what the database declares is refused to a person afterwards, an import adds its own beside theirs.
        client.derive(fixture, "b.id", "a.id")
        val declared = col("id", "bigint").copy(derivedFrom = listOf(ColumnSource(null, "a", "id", LinkTransformation.COPY)))
        client.importSchemas(fixture.database.id, schema("s", source, tbl("b", declared)))

        val answer = client.lineage("databaseId" to fixture.database.id)
        assertEquals(listOf(2), answer.flows.map { it.columnLinks })
        assertEquals(setOf(LinkProvenance.USER, LinkProvenance.DATABASE), answer.links.map { it.provenance }.toSet())
        assertEquals(2, answer.links.size)
        assertFalse(answer.linksTruncated)
        assertEquals(listOf(Triple("id", 0, 1)), answer.columns(fixture.id("a")), "one column, however many links say so")
        assertEquals(listOf(Triple("id", 1, 0)), answer.columns(fixture.id("b")))
    }

    @Test
    fun `a source that leaves its database takes its flows, links and counts with it`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        fun view(name: String, source: String) =
            tbl(name, col("id", "bigint"), type = TableType.VIEW, derivedFrom = listOf(TableName(table = source)))
        // What a person said about the source stays stored when it goes (inactive): an import cannot declare a source it has not got.
        val b = tbl("b", col("id", "bigint"))
        val fixture = client.fixture(tbl("a", col("id", "bigint")), b, view("c", "b"))
        client.derive(fixture, "b", "a")
        client.derive(fixture, "b.id", "a.id")
        val before = client.lineage("databaseId" to fixture.database.id)
        assertEquals(3, before.tables.size)
        assertEquals(1 to 1, before.counts(fixture.id("b")))

        client.importSchemas(fixture.database.id, schema("s", b, view("c", "b")), complete = true)
        val after = client.lineage("databaseId" to fixture.database.id)
        assertEquals(setOf(fixture.id("b"), fixture.id("c")), after.tables.map { it.id }.toSet())
        assertEquals(0 to 1, after.counts(fixture.id("b")))
        assertEquals(emptyList(), after.table(fixture.id("b")).columns)
        assertEquals(listOf(fixture.id("b") to fixture.id("c")), after.flows.map { it.fromId to it.toId })
        assertEquals(1, after.links.size)
        for (gone in listOf("a", "a.id")) {
            assertEquals(HttpStatusCode.NotFound, client.lineageResponse("focusId" to fixture.id(gone)).status, gone)
        }
        val alone = client.lineage("focusId" to fixture.id("b"), "upstream" to 0, "downstream" to 0, "upstreamOfId" to fixture.id("b"))
        assertEquals(listOf(fixture.id("b")), alone.tables.map { it.id }, "naming a table does not bring a source that left")
        assertEquals(1, alone.total)
    }

    // --- Owners and classifications --------------------------------------------------------------------------------------------

    /** A database with the tables of two schemas, `s` and `r`, and its assets by `schema.table.column`; `` is the database itself. */
    private suspend fun HttpClient.twoSchemas(s: List<TableSnapshot>, r: List<TableSnapshot>): Map<String, AssetResponse> {
        val database = addDatabase(uniqueDatabaseName("ln"))
        importSchemas(database.id, schema("s", *s.toTypedArray()), schema("r", *r.toTypedArray()))
        return assetsBelow(database.id) + ("" to databaseAsset(database))
    }

    private suspend fun HttpClient.databaseAsset(database: DatabaseResponse): AssetResponse =
        get("/api/v1/assets?kind=${AssetKind.DATABASE}&databaseId=${database.id}").body<AssetPage>().items.single()

    private suspend fun HttpClient.ownerNamed(name: String): OwnerResponse {
        val response = postJson("/api/v1/owners", OwnerRequest(freshName("own"), name, null, null))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    @Test
    fun `each table is under the owner in effect, its own before the one of its schema and that before the database's`() =
        testApplication {
            usePostgresTestcontainer()
            val client = admin()
            val assets = client.twoSchemas(listOf(plain("own"), plain("below")), listOf(plain("rest"), plain("too")))
            val elsewhere = client.fixture(plain("none"))
            fun id(path: String) = assets.getValue(path).id
            val tag = freshName("o")
            // By name whatever the case, a sort by code point would put the capital first; and not in the order they were made.
            val ofTables = client.ownerNamed("Gamma $tag")
            val ofSchema = client.ownerNamed("beta $tag")
            val ofDatabase = client.ownerNamed("alpha $tag")
            for ((result, source) in listOf("s.below" to "s.own", "r.rest" to "s.own", "r.too" to "s.own")) {
                client.link(LinkKind.DERIVED_FROM, id(result), id(source))
            }
            client.link(LinkKind.DERIVED_FROM, elsewhere.id("none"), id("s.own"))
            val database = assets.getValue("").databaseId

            assertEquals(emptyList(), client.lineage("databaseId" to database).owners, "nobody answers for anything yet")
            client.setOwner(id(""), ofDatabase.id)
            client.setOwner(id("s"), ofSchema.id)
            client.setOwner(id("s.own"), ofTables.id)
            client.setOwner(id("r.too"), ofTables.id)

            val answer = client.lineage("databaseId" to database)
            assertTrue(elsewhere.id("none") in answer.tables.map { it.id }, "a table of another database, under no owner")
            assertEquals(
                listOf(
                    ofDatabase.id to listOf(id("r.rest")),
                    ofSchema.id to listOf(id("s.below")),
                    ofTables.id to listOf(id("s.own"), id("r.too")).sorted(),
                ),
                answer.owners.map { it.owner.id to it.tableIds },
            )
            assertEquals(listOf(ofDatabase.name, ofSchema.name, ofTables.name), answer.owners.map { it.owner.name })

            val alone = client.lineage("focusId" to id("s.below"), "upstream" to 0, "downstream" to 0)
            assertEquals(listOf(ofSchema.id to listOf(id("s.below"))), alone.owners.map { it.owner.id to it.tableIds })
        }

    @Test
    fun `a table is under the owner that Toadie gives it or what is above it, where no hand-set one comes first`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie()
            val client = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val paid = client.tiedOwner(payments)
            val hand = client.createOwner()
            val assets = client.twoSchemas(listOf(plain("own"), plain("below")), listOf(plain("rest"), plain("too")))
            fun id(path: String) = assets.getValue(path).id
            for (result in listOf("s.below", "r.rest", "r.too")) client.link(LinkKind.DERIVED_FROM, id(result), id("s.own"))
            client.setOwner(id(""), hand.id)
            client.say(id("s"), store)
            client.say(id("r.too"), store)
            client.setOwner(id("s.own"), hand.id)
            client.say(id("s.own"), store)

            val owners = client.lineage("databaseId" to assets.getValue("").databaseId).owners

            assertEquals(
                mapOf(hand.id to listOf(id("s.own"), id("r.rest")).sorted(), paid.id to listOf(id("s.below"), id("r.too")).sorted()),
                owners.associate { it.owner.id to it.tableIds },
            )
        }
    }

    @Test
    fun `a classification is told for the tables it covers and for the columns that carry it themselves`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val assets = client.twoSchemas(listOf(plain("a"), plain("b"), plain("c"), plain("apart")), listOf(plain("d")))
        fun id(path: String) = assets.getValue(path).id
        for ((result, source) in listOf("s.b.id" to "s.a.id", "s.c" to "s.a", "r.d" to "s.a")) {
            client.link(LinkKind.DERIVED_FROM, id(result), id(source))
        }
        // The registry's order is by position, not in the order they were made.
        val onTable = client.addClassification(position = 4)
        val onDatabase = client.addClassification(position = 3)
        val onSchema = client.addClassification(position = 2)
        val onColumn = client.addClassification(position = 1)
        val unseen = client.addClassification()
        val marks = mapOf(
            "" to listOf(onDatabase),
            "s" to listOf(onSchema),
            "s.c" to listOf(onTable),
            // Also from its schema: told once.
            "s.a" to listOf(onSchema),
            "s.a.id" to listOf(onColumn),
            // Neither takes part in lineage: a column of a table that does, and a table that does not.
            "s.a.x" to listOf(unseen),
            "s.apart" to listOf(unseen),
        )
        marks.forEach { (path, classified) ->
            client.annotateAsset(assets.getValue(path), classificationIds = classified.map { it.id })
        }

        val answer = client.lineage("databaseId" to assets.getValue("").databaseId)
        assertFalse(answer.classificationsTruncated)
        assertEquals(
            listOf(onColumn.id, onSchema.id, onDatabase.id, onTable.id),
            answer.classifications.map { it.classification.id },
            "in the order of the registry, without the one nothing shown carries",
        )
        val told = answer.classifications.associate { it.classification.id to (it.tableIds to it.columnIds) }
        fun tables(vararg paths: String) = paths.map(::id).sorted()
        assertEquals(emptyList<UInt>() to listOf(id("s.a.id")), told[onColumn.id], "not the table of the column")
        assertEquals(tables("s.a", "s.b", "s.c") to emptyList(), told[onSchema.id])
        assertEquals(tables("s.a", "s.b", "s.c", "r.d") to emptyList(), told[onDatabase.id])
        assertEquals(tables("s.c") to emptyList(), told[onTable.id])
        val ref = answer.classifications.single { it.classification.id == onTable.id }.classification
        assertEquals(listOf(onTable.key, onTable.name, onTable.color), listOf(ref.key, ref.name, ref.color))

        // The one definition of "in effect" is the asset page's: own and inherited, the column's table included.
        val tableOfColumn = answer.tables.flatMap { table -> table.columns.map { it.id to table.id } }.toMap()
        for (path in listOf("s.a", "s.c", "r.d", "s.a.id", "s.b.id")) {
            val detail = client.assetDetail(id(path)).asset
            val said = answer.classifications
                .filter { id(path) in it.tableIds || id(path) in it.columnIds || tableOfColumn[id(path)] in it.tableIds }
                .map { it.classification.id }
            assertEquals(
                (detail.classifications + detail.inheritedClassifications).map { it.id }.toSet(),
                said.toSet(),
                path,
            )
        }
    }

    @Test
    fun `past the cap of marks no classification is listed, and the owners still are`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val fixture = client.fixture(plain("a"), plain("b"))
        client.derive(fixture, "b.id", "a.id")
        val database = client.databaseAsset(fixture.database)
        val owner = client.createOwner()
        val classification = client.addClassification()
        client.annotateAsset(database, classificationIds = listOf(classification.id))
        client.setOwner(database.id, owner.id)
        // Two tables marked from their database and two columns of their own: four marks.
        for (column in listOf("a.id", "b.id")) {
            client.annotate(fixture.id(column), classifications = listOf(classification.key))
        }
        suspend fun answer(marks: Int) =
            LineageService(sharedDatabaseForTests(), LineageLimits(marks = marks))
                .lineage(LineageSelection.Everything(fixture.database.id)).also { it.assertSound() }

        val whole = answer(4)
        assertFalse(whole.classificationsTruncated)
        assertEquals(listOf(2 to 2), whole.classifications.map { it.tableIds.size to it.columnIds.size })

        val cut = answer(3)
        assertTrue(cut.classificationsTruncated)
        assertEquals(emptyList(), cut.classifications)
        assertEquals(listOf(owner.id to whole.tables.map { it.id }.sorted()), cut.owners.map { it.owner.id to it.tableIds })
    }

    // --- Named tables ----------------------------------------------------------------------------------------------------------

    /** Each of [derivations] is a result and its source, as [derive] takes them. */
    private suspend fun HttpClient.lineageFixture(names: List<String>, derivations: List<Pair<String, String>>): Fixture {
        val fixture = fixture(*names.map { plain(it) }.toTypedArray())
        derivations.forEach { (result, source) -> derive(fixture, result, source) }
        return fixture
    }

    private fun Fixture.named(parameter: String, vararg tables: String) = tables.map { parameter to id(it) }.toTypedArray()

    private fun Fixture.ids(vararg tables: String) = tables.map(::id).toSet()

    private fun LineageResponse.pairs() = flows.map { it.fromId to it.toId }.toSet()

    @Test
    fun `a named table goes one step, and one that came this way can be named too`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val names = (0..11).map { "t$it" }
        val chain = client.lineageFixture(names, names.zipWithNext().map { (source, result) -> result to source })
        val focus = arrayOf("focusId" to chain.id("t11"), "upstream" to 1, "downstream" to 0)
        suspend fun sources(vararg tables: String) = client.lineage(*focus, *chain.named("upstreamOfId", *tables))

        val plain = sources()
        assertEquals(listOf(chain.id("t11"), chain.id("t10")), plain.tables.map { it.id })

        val one = sources("t10")
        assertEquals(listOf("t11", "t10", "t9").map(chain::id), one.tables.map { it.id })
        assertEquals(3, one.total)
        assertEquals(listOf("t11", "t10", "t9", "t8").map(chain::id), sources("t9", "t10").tables.map { it.id }, "in any order")
        assertEquals(plain, sources("t9"), "a table the answer does not hold changes nothing")
        assertEquals(one, sources("t10", "t10"), "a repeat counts once")

        // Ten named, one behind the other: the furthest table is as far as the walk with its named tables can reach.
        val ten = sources(*(1..10).map { "t$it" }.toTypedArray())
        assertEquals(names.reversed().map(chain::id), ten.tables.map { it.id }, "nearest first")
        assertEquals(12, ten.total)
        assertFalse(ten.truncated)

        // Named at the end of the steps, and one behind it: what the named tables may add counts from where the steps ended.
        val further = chain.named("upstreamOfId", "t8", "t7")
        val beyond = client.lineage("focusId" to chain.id("t11"), "upstream" to 3, "downstream" to 0, *further)
        assertEquals((11 downTo 6).map { chain.id("t$it") }, beyond.tables.map { it.id })
    }

    @Test
    fun `only the named branch grows, and every flow among the answered tables is there`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        // `b1` also feeds `c`, a flow no step of the walk takes: it is told once `b1` is.
        val fork = client.lineageFixture(
            listOf("a", "b", "c", "b1", "c1"),
            listOf("b" to "a", "c" to "a", "b1" to "b", "c1" to "c", "c" to "b1"),
        )
        val focus = arrayOf("focusId" to fork.id("a"), "upstream" to 0, "downstream" to 1)

        val grown = client.lineage(*focus, *fork.named("downstreamOfId", "b"))
        assertEquals(fork.ids("a", "b", "c", "b1"), grown.tables.map { it.id }.toSet())
        assertEquals(4, grown.total)
        assertEquals(
            setOf("a" to "b", "a" to "c", "b" to "b1", "b1" to "c").map { (from, to) -> fork.id(from) to fork.id(to) }.toSet(),
            grown.pairs(),
        )
    }

    @Test
    fun `a named table goes either way, whatever side of the focus it is on, and on both at once`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        // f feeds m; m is also derived from g and feeds h; g feeds x too.
        val zigzag = client.lineageFixture(
            listOf("f", "m", "g", "h", "x"),
            listOf("m" to "f", "m" to "g", "h" to "m", "x" to "g"),
        )
        val focus = arrayOf("focusId" to zigzag.id("f"), "upstream" to 0, "downstream" to 1)
        suspend fun answer(vararg named: Pair<String, UInt>) = client.lineage(*focus, *named).tables.map { it.id }
        val walk = listOf("f", "m").map(zigzag::id)

        assertEquals(walk, answer())
        assertEquals(walk + zigzag.id("g"), answer(*zigzag.named("upstreamOfId", "m")), "the other source of a result")
        assertEquals(
            walk + listOf("g", "h").map(zigzag::id).sorted(),
            answer(*zigzag.named("upstreamOfId", "m"), *zigzag.named("downstreamOfId", "m")),
        )
        val three = answer(*zigzag.named("upstreamOfId", "m"), *zigzag.named("downstreamOfId", "g"))
        assertEquals(walk + listOf("g", "x").map(zigzag::id), three, "a table that came one way goes the other")
    }

    @Test
    fun `a named table brings the sibling result that the walk leaves out`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = arrayOf("focusId" to catalog.id(dim), "upstream" to 1, "downstream" to 0)

        val answer = client.lineage(*focus, "downstreamOfId" to catalog.id(customers))
        assertEquals(listOf(dim, customers, emails), answer.tablePaths(catalog))
        assertEquals(setOf(toDim, toEmails), answer.flowSet(catalog))
        assertEquals(3, answer.total)
    }

    @Test
    fun `two named tables in a circle end, and each is told once`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val circle = client.lineageFixture(listOf("a", "b"), listOf("b" to "a", "a" to "b"))
        val both = arrayOf(*circle.named("upstreamOfId", "a", "b"), *circle.named("downstreamOfId", "a", "b"))

        val answer = client.lineage("focusId" to circle.id("a"), "upstream" to 0, "downstream" to 0, *both)
        assertEquals(listOf(circle.id("a"), circle.id("b")), answer.tables.map { it.id })
        assertEquals(2, answer.total)
        assertEquals(2, answer.flows.size)
    }

    @Test
    fun `an id the walk does not find changes nothing, and without a focus the named tables are ignored`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = arrayOf("focusId" to catalog.id(dim), "upstream" to 1, "downstream" to 0)
        val plain = client.lineage(*focus)
        // No asset, a column of a table that is there, and a table that is not.
        for (id in listOf(999_999_999u, catalog.id("$customers.email"), catalog.id(emails))) {
            assertEquals(plain, client.lineage(*focus, "upstreamOfId" to id, "downstreamOfId" to id), "$id")
        }
        val database = "databaseId" to catalog.databaseIds.second
        assertEquals(
            client.lineage(database),
            client.lineage(database, "upstreamOfId" to catalog.id(facts), "downstreamOfId" to catalog.id(customers)),
        )
    }

    @Test
    fun `a named table that the cap leaves out changes only the number found`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        // The focus `f` has two sources, `s1` before `s2`, and each of those one of its own.
        val fixture = client.lineageFixture(
            listOf("f", "s1", "s2", "g1", "g2"),
            listOf("f" to "s1", "f" to "s2", "s1" to "g1", "s2" to "g2"),
        )
        suspend fun answer(vararg upstreamOf: String) = LineageService(sharedDatabaseForTests(), LineageLimits(tables = 2))
            .lineage(
                LineageSelection.Around(fixture.id("f"), upstream = 1, downstream = 0, upstreamOf = upstreamOf.map(fixture::id)),
            ).also { it.assertSound() }

        val plain = answer()
        assertEquals(listOf("f", "s1").map(fixture::id), plain.tables.map { it.id })
        assertEquals(3, plain.total)
        assertEquals(plain.copy(total = 4), answer("s2"), "what only the table left out brings is left out with it")
        assertEquals(plain.copy(total = 4), answer("s1"), "and what a table kept brings lies further than the cut")
        assertEquals(plain.copy(total = 5), answer("s1", "s2"))
    }

    @Test
    fun `what the steps find is kept, and what only a named table brings is the first left out`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        // Three steps of sources behind `f`, the furthest `a3`; `d1` is derived from `f`, and `d2` and `a3` from `d1`.
        val fixture = client.lineageFixture(
            listOf("f", "a3", "u1", "u2", "d1", "d2"),
            listOf("f" to "u1", "u1" to "u2", "u2" to "a3", "d1" to "f", "d2" to "d1", "a3" to "d1"),
        )
        val selection = LineageSelection.Around(fixture.id("f"), upstream = 3, downstream = 1)
        val withD1 = selection.copy(downstreamOf = listOf(fixture.id("d1")))
        suspend fun answer(tables: Int, asked: LineageSelection) =
            LineageService(sharedDatabaseForTests(), LineageLimits(tables = tables)).lineage(asked).also { it.assertSound() }

        val plain = answer(5, selection)
        val steps = listOf("f") + listOf("u1", "d1").sortedBy(fixture::id) + "u2" + "a3"
        assertEquals(steps.map(fixture::id), plain.tables.map { it.id })
        assertFalse(plain.truncated)

        // `d2` is two steps away and `a3` three, but the steps find `a3`: it stays, and `d2` is what the cap cuts.
        val cut = answer(5, withD1)
        assertEquals(plain.tables.map { it.id }, cut.tables.map { it.id })
        assertEquals(6, cut.total)
        assertTrue(cut.truncated)

        // With room, `d2` follows all of them; `a3`, which both bring, stays at the distance of the steps, behind `u2`.
        val whole = answer(6, withD1)
        assertEquals((steps + "d2").map(fixture::id), whole.tables.map { it.id })
        assertFalse(whole.truncated)
    }

    // --- What is refused -------------------------------------------------------------------------------------------------------

    @Test
    fun `a focus that cannot be, or a depth out of range, is refused`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = "focusId" to catalog.id(customers)
        for (side in listOf("upstream", "downstream")) {
            for (steps in listOf("11", "-1", "x", "1.5", "99999999999")) {
                assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(focus, side to steps).status, "$side $steps")
                assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(side to steps).status, "judged without a focus too")
            }
            assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(focus, side to 1, side to 2).status, "$side twice")
        }
        for (bad in listOf("x", "-5")) {
            assertEquals(HttpStatusCode.BadRequest, client.lineageResponse("focusId" to bad).status, "focusId $bad")
            assertEquals(HttpStatusCode.BadRequest, client.lineageResponse("databaseId" to bad).status, "databaseId $bad")
        }
        for (name in listOf("upstreamOfId", "downstreamOfId")) {
            val eleven = Array(11) { name to it }
            assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(focus, *eleven).status, "$name 11 times")
            assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(*eleven).status, "judged without a focus too")
            assertEquals(HttpStatusCode.OK, client.lineageResponse(focus, *eleven.copyOf(10).requireNoNulls()).status, "$name 10 times")
            for (bad in listOf("x", "-1", "1.5", "99999999999")) {
                assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(focus, name to bad).status, "$name $bad")
                assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(name to 1, name to bad).status, "$name $bad")
            }
        }
        assertEquals(HttpStatusCode.BadRequest, client.lineageResponse(focus, focus).status, "a repeated focus")
        assertEquals(HttpStatusCode.BadRequest, client.lineageResponse("databaseId" to 1, "databaseId" to 2).status)
        for (asset in listOf("@D", "@D.public")) {
            val refused = client.lineageResponse("focusId" to catalog.id(asset))
            assertEquals(HttpStatusCode.BadRequest, refused.status, asset)
            assertTrue("focusId must be a table or a column" in refused.bodyAsText(), refused.bodyAsText())
        }
        assertEquals(HttpStatusCode.NotFound, client.lineageResponse("focusId" to 999_999_999).status)

        val nothing = client.lineage("databaseId" to 999_999_999)
        val none = LineageResponse(
            null, emptyList(), emptyList(), emptyList(), 0, truncated = false, linksTruncated = false,
            emptyList(), emptyList(), classificationsTruncated = false,
        )
        assertEquals(none, nothing)
    }

    // --- The caps --------------------------------------------------------------------------------------------------------------

    @Test
    fun `an answer holds at most 500 tables, 2000 flows, 5000 links, 20000 classification marks and 20000 results to check`() {
        val limits = LineageLimits()
        val caps = listOf(limits.tables, limits.flows, limits.links, limits.marks, limits.checks)
        assertEquals(listOf(500, 2_000, 5_000, 20_000, 20_000), caps)
    }

    @Test
    fun `past the cap of tables those with the most flows are kept, or the nearest to the focus`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        fun view(name: String, source: String) =
            tbl(name, col("id", "bigint"), type = TableType.VIEW, derivedFrom = listOf(TableName(table = source)))
        // `far` has the lowest id after the hub, and is two steps from it.
        val views = (1..519).map { view("v%04d".format(it), "hub") }
        val fixture = client.fixture(tbl("hub", col("id", "bigint")), view("far", "v0001"), *views.toTypedArray())
        val hub = fixture.id("hub")

        val overview = client.lineage("databaseId" to fixture.database.id)
        assertEquals(MAX_LINEAGE_TABLES, overview.tables.size)
        assertEquals(521, overview.total)
        assertTrue(overview.truncated)
        assertFalse(overview.linksTruncated)
        assertEquals(listOf(hub, fixture.id("v0001")), overview.tables.take(2).map { it.id }, "the most flows first")
        assertEquals(0 to 519, overview.counts(hub), "the counts are of the whole catalog")
        assertEquals(MAX_LINEAGE_TABLES - 1, overview.flows.size)
        assertEquals(MAX_LINEAGE_TABLES - 1, overview.links.size)

        val around = client.lineage("focusId" to hub)
        assertEquals(MAX_LINEAGE_TABLES, around.tables.size)
        assertEquals(521, around.total)
        assertTrue(around.truncated)
        assertEquals(hub, around.tables.first().id)
        assertFalse(fixture.id("far") in around.tables.map { it.id }, "the nearest are kept")

        // From the far end, two named tables bring the hub and then everything it feeds, which is what the cap cuts.
        val opened = client.lineage(
            "focusId" to fixture.id("far"),
            "upstream" to 1,
            "upstreamOfId" to fixture.id("v0001"),
            "downstreamOfId" to hub,
        )
        assertEquals(MAX_LINEAGE_TABLES, opened.tables.size)
        assertEquals(521, opened.total)
        assertTrue(opened.truncated)
        assertEquals(listOf(fixture.id("far"), fixture.id("v0001"), hub), opened.tables.take(3).map { it.id })
    }

    @Test
    fun `past the caps of flows and links whole pairs are kept first, those of the focus before the rest`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val chain = client.fixture(plain("a"), plain("b"), plain("c"), plain("d"))
        for ((result, source) in listOf("b" to "a", "c" to "b")) {
            client.derive(chain, "$result.id", "$source.id")
            client.derive(chain, "$result.x", "$source.x")
        }
        client.derive(chain, "d", "c")
        val a = chain.id("a")
        val b = chain.id("b")
        val c = chain.id("c")
        val d = chain.id("d")

        suspend fun answer(selection: LineageSelection, flows: Int = 2, links: Int = 3) =
            LineageService(sharedDatabaseForTests(), LineageLimits(tables = 50, flows = flows, links = links))
                .lineage(selection).also { it.assertSound() }

        val overview = answer(LineageSelection.Everything(chain.database.id))
        assertEquals(listOf(a to b, b to c), overview.flows.map { it.fromId to it.toId })
        assertEquals(listOf(a to b, a to b, b to c), overview.links.map { it.fromTableId to it.toTableId })
        assertTrue(overview.truncated, "a flow was left out")
        assertTrue(overview.linksTruncated, "one link of the second flow is missing")
        assertEquals(4, overview.total)
        assertEquals(4, overview.tables.size)

        val around = answer(LineageSelection.Around(d, upstream = 3, downstream = 3))
        assertEquals(listOf(c to d, a to b), around.flows.map { it.fromId to it.toId })
        assertEquals(listOf(c to d, a to b, a to b), around.links.map { it.fromTableId to it.toTableId })
        assertTrue(around.truncated)
        assertFalse(around.linksTruncated, "what is shown is whole")
        assertEquals(listOf(d, c, b, a), around.tables.map { it.id })

        val fewLinks = answer(LineageSelection.Everything(chain.database.id), flows = 10, links = 1)
        assertFalse(fewLinks.truncated)
        assertTrue(fewLinks.linksTruncated)
        assertEquals(3, fewLinks.flows.size)
        assertEquals(1, fewLinks.links.size)
        assertEquals(listOf("id"), fewLinks.tables.single { it.id == a }.columns.map { it.name })
    }

    // --- The plan --------------------------------------------------------------------------------------------------------------

    /** A walk that names no table is the walk alone: no member of the statement is there for named ones. */
    @Test
    fun `with no table named the statement of the walk is the two sides and nothing else`() {
        val link = lineageLink("l", probed = true)
        fun side(name: String, near: String, far: String) =
            "$name(id, depth) AS (SELECT a.id, 0 FROM assets a WHERE a.id = ? UNION SELECT e.b, w.depth + 1 FROM $name w " +
                "CROSS JOIN LATERAL (SELECT l.$far AS b FROM asset_links l WHERE l.$near = w.id AND $link AND l.$far <> l.$near) e " +
                "WHERE w.depth < ?)"
        val expected = "WITH RECURSIVE ${side("up", "source_table_id", "target_table_id")}, " +
            "${side("down", "target_table_id", "source_table_id")} SELECT r.id, min(r.depth) AS depth, count(*) OVER () AS total " +
            "FROM (SELECT * FROM up UNION ALL SELECT * FROM down) r GROUP BY r.id ORDER BY depth, r.id LIMIT ?"

        assertEquals(expected, lineageWalk(1u, 3, 3, MAX_LINEAGE_TABLES).toString())
        assertEquals(expected, lineageWalk(1u, 3, 3, MAX_LINEAGE_TABLES, emptyList(), emptyList()).toString())
    }

    /**
     * The walk must look its links up by table. A catalog of 2,000 tables in a chain is inserted, analyzed and ROLLED BACK in the
     * same transaction, as `SearchIndexTest` does, with sequential scans off so that what is left is what an index can do.
     */
    @Test
    fun `the walk reads the links through the indexes on the two tables of a link`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        val database = sharedDatabaseForTests()
        val databaseId = "(SELECT id FROM databases WHERE name = 'lineage-plan-test')"
        val chain = "(SELECT id, row_number() OVER (ORDER BY id) AS n FROM assets WHERE kind = 'TABLE' AND database_id = $databaseId)"
        val catalog = listOf(
            "INSERT INTO databases (name, engine, schemas, created_by, created_at) " +
                "SELECT 'lineage-plan-test', 'POSTGRESQL', '[]', min(id), 0 FROM users",
            "INSERT INTO assets (kind, database_id, name, state_changed_at, created_at) SELECT 'DATABASE', id, name, 0, 0 " +
                "FROM databases WHERE id = $databaseId",
            "INSERT INTO assets (kind, database_id, parent_id, name, state_changed_at, created_at) " +
                "SELECT 'SCHEMA', database_id, id, 'public', 0, 0 FROM assets WHERE kind = 'DATABASE' AND database_id = $databaseId",
            "INSERT INTO assets (kind, database_id, parent_id, schema_id, name, state_changed_at, created_at, table_type) " +
                "SELECT 'TABLE', s.database_id, s.id, s.id, 'table_' || g, 0, 0, 'BASE_TABLE' " +
                "FROM assets s, generate_series(1, 2000) g WHERE s.kind = 'SCHEMA' AND s.database_id = $databaseId",
            "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, created_at) " +
                "SELECT 'DERIVED_FROM', r.id, s.id, r.id, s.id, 'DATABASE', 0 FROM $chain s JOIN $chain r ON r.n = s.n + 1",
            "ANALYZE assets",
            "ANALYZE asset_links",
        )
        val (plan, named) = suspendTransaction(database) {
            catalog.forEach { exec(it) }
            exec("SET LOCAL enable_seqscan = off")
            val start = SqlText("SELECT min(id) AS id FROM assets WHERE name = 'table_1000' AND database_id = $databaseId")
                .rows { it.id("id") }.single()
            suspend fun explain(walk: SqlText) =
                SqlText("EXPLAIN ").add(walk).rows { it.get(0, String::class.java).orEmpty() }.joinToString("\n")
            val lines = explain(lineageWalk(start, 3, 3, MAX_LINEAGE_TABLES)) to
                explain(lineageWalk(start, 3, 3, MAX_LINEAGE_TABLES, listOf(start), listOf(start)))
            rollback()
            lines
        }
        // relpages and reltuples are not transactional: what the rolled-back ANALYZE left is corrected for the next test.
        suspendTransaction(database) {
            exec("ANALYZE assets")
            exec("ANALYZE asset_links")
        }
        for (index in listOf("idx_asset_links_source_table", "idx_asset_links_target_table")) {
            assertTrue(index in plan, "$index is not in the plan:\n$plan")
            // Once for the walk and once for the named table's own links.
            assertTrue(named.split(index).size > 2, "$index is not twice in the plan:\n$named")
        }
        assertFalse("Seq Scan on asset_links" in named, named)
    }
}
