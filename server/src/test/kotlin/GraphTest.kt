package ch.nokillswit

import ch.nokillswit.catalog.GraphEdge
import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.GraphNode
import ch.nokillswit.catalog.GraphResponse
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.MAX_GRAPH_NODES
import ch.nokillswit.catalog.TableType
import ch.nokillswit.query.QueryCode
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * An edge as the tests state it, by the names of its ends: how many links it stands for and its labels, in no particular order.
 * A DUPLICATES edge has no direction, so its ends are put in alphabetical order.
 */
private data class Edge(val source: String, val target: String, val kind: LinkKind, val count: Int, val labels: List<String> = emptyList())

private fun edge(kind: LinkKind, source: String, target: String, count: Int = 1, vararg labels: String) =
    if (kind == LinkKind.DUPLICATES) {
        Edge(minOf(source, target), maxOf(source, target), kind, count, labels.sorted())
    } else {
        Edge(source, target, kind, count, labels.sorted())
    }

private fun references(source: String, target: String, label: String? = null) =
    edge(LinkKind.REFERENCES, source, target, 1, *listOfNotNull(label).toTypedArray())

private fun derived(source: String, target: String, count: Int = 1, vararg labels: String) =
    edge(LinkKind.DERIVED_FROM, source, target, count, *labels)

private fun duplicates(a: String, b: String, count: Int = 1, vararg labels: String) = edge(LinkKind.DUPLICATES, a, b, count, *labels)

/**
 * The catalog as a graph: which nodes a level, a filter, a query or a focus lets through, and which edges join them. The dense
 * catalog (`DenseCatalog.kt`) is the picture; fixtures of the tests' own cover what it has none of.
 */
class GraphTest {

    private val customers = "@D.public.customers"
    private val orders = "@D.public.orders"
    private val items = "@D.public.order_items"
    private val products = "@D.public.products"
    private val emails = "@D.public.customer_emails"
    private val logins = "@D.audit.login_events"
    private val copy = "@D.audit.customers_copy"
    private val dim = "@W.dw.dim_customer"
    private val facts = "@W.dw.fact_orders"
    private val tablesOfD = setOf(customers, orders, items, products, emails, logins, copy)

    private val referencesOfD = setOf(
        references(orders, customers, "customer_id → id"),
        references(items, orders, "order_id → id"),
        references(items, products, "product_id → id"),
        references(logins, customers, "customer_id → id"),
    )
    private val derivedOfD = setOf(derived(emails, customers))
    private val duplicatesOfD = setOf(
        duplicates(customers, copy, 3, "email → email", "id → id"),
        duplicates(copy, logins, 1, "email → email"),
    )
    private val edgesOfD = referencesOfD + derivedOfD + duplicatesOfD
    private val edgesOfW = setOf(references(facts, dim), derived(facts, dim, 1, "customer_id → customer_id"))
    private val edgesBetween = setOf(derived(dim, customers, 2, "customer_id → id", "email → email"), derived(facts, orders))

    private suspend fun ApplicationTestBuilder.catalog(): Pair<HttpClient, DenseCatalog> {
        val client = seededClient("graph", UserRole.ADMIN)
        return client to DenseCatalog.ensure(client)
    }

    private suspend fun HttpClient.graphResponse(vararg parameters: Pair<String, Any>): HttpResponse =
        get("/api/v1/graph") { parameters.forEach { (name, value) -> parameter(name, value) } }

    private suspend fun HttpClient.graph(vararg parameters: Pair<String, Any>): GraphResponse {
        val response = graphResponse(*parameters)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private fun GraphResponse.paths(catalog: DenseCatalog) = nodes.map { catalog.pathOf(it.id) }.toSet()

    private fun GraphResponse.edgeSet(catalog: DenseCatalog): Set<Edge> {
        val found = edges.map { it.toEdge { id -> catalog.pathOf(id) } }
        assertEquals(found.size, found.toSet().size, "an edge is told once")
        return found.toSet()
    }

    private fun GraphEdge.toEdge(name: (UInt) -> String): Edge {
        if (kind == LinkKind.DUPLICATES) assertTrue(sourceId < targetId, "a link without a direction is drawn the same way round: $this")
        return edge(kind, name(sourceId), name(targetId), count, *labels.toTypedArray())
    }

    private fun shop(catalog: DenseCatalog) = "databaseId" to catalog.databaseIds.first
    private fun warehouse(catalog: DenseCatalog) = "databaseId" to catalog.databaseIds.second

    private suspend fun HttpClient.assertGraph(
        catalog: DenseCatalog,
        nodes: Set<String>,
        edges: Set<Edge>,
        vararg parameters: Pair<String, Any>,
    ): GraphResponse {
        val graph = graph(*parameters)
        assertEquals(nodes, graph.paths(catalog), parameters.joinToString())
        assertEquals(edges, graph.edgeSet(catalog), parameters.joinToString())
        assertEquals(nodes.size, graph.total, parameters.joinToString())
        assertFalse(graph.truncated)
        return graph
    }

    // --- Levels and filters ----------------------------------------------------------------------------------------------------

    @Test
    fun `the table level is the default, and shows the tables of a database with the links between them`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val graph = client.assertGraph(catalog, tablesOfD, edgesOfD, shop(catalog))
        assertEquals(GraphLevel.TABLE, graph.level)
        assertEquals(graph.edges, client.graph("level" to "TABLE", shop(catalog)).edges)
        client.assertGraph(catalog, setOf(dim, facts), edgesOfW, warehouse(catalog))
    }

    @Test
    fun `a link between columns is an edge between their tables, counted and labelled`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val graph = client.graph(shop(catalog))
        val duplicates = graph.edges.single { it.kind == LinkKind.DUPLICATES && it.count == 3 }
        assertEquals(3, duplicates.count, "two columns and the tables themselves")
        assertEquals(2, duplicates.labels.size, "only a link between two columns has a label")
        val derived = graph.edges.single { it.kind == LinkKind.DERIVED_FROM }
        assertEquals(emptyList(), derived.labels, "a link between tables has none")
    }

    @Test
    fun `the schema level shows schemas, and a link between tables of two schemas is an edge between them`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val schemas = setOf("@D.public", "@D.audit", "@D.empty")
        val graph = client.assertGraph(
            catalog,
            schemas,
            setOf(
                references("@D.audit", "@D.public"),
                duplicates("@D.public", "@D.audit", 3),
            ),
            "level" to "SCHEMA",
            shop(catalog),
        )
        assertEquals(GraphLevel.SCHEMA, graph.level)
        assertTrue(graph.edges.all { it.labels.isEmpty() }, "a schema has no columns to name")
        client.assertGraph(catalog, setOf("@W.dw"), emptySet(), "level" to "SCHEMA", warehouse(catalog))
    }

    @Test
    fun `a graph of columns needs a column to start from`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        for (extra in listOf(emptyList(), listOf(shop(catalog)), listOf("query" to catalog.q("MATCH (c:Column) RETURN c")))) {
            val response = client.graphResponse(*(listOf<Pair<String, Any>>("level" to "COLUMN") + extra).toTypedArray())
            assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        }
    }

    @Test
    fun `the filters of the asset list choose the nodes`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        suspend fun among(vararg parameters: Pair<String, Any>): Set<String> =
            client.graph(shop(catalog), *parameters).paths(catalog)

        assertEquals(setOf(logins, copy), among("schemaId" to catalog.id("@D.audit")))
        assertEquals(setOf(emails), among("tableType" to TableType.VIEW))
        assertEquals(tablesOfD - emails, among("tableType" to TableType.TABLE))
        assertEquals(setOf(emails), among("q" to "customer_emails"))
        assertEquals(setOf(customers, orders, copy), among("q" to "customers"))
        assertEquals(setOf(customers), among("classification" to "gdpr-personal"))
        assertEquals(
            setOf(customers, orders, logins, copy),
            among("classification" to "restricted") + among("classification" to "confidential"),
        )
        assertEquals(setOf(items, products, emails), among("unclassified" to true))
        assertEquals(setOf(customers, orders), among("origin" to "MANUAL_INPUT"))
        assertEquals(setOf(customers, orders), among("described" to true))
        assertEquals(setOf(items, products, emails, logins, copy), among("described" to false))
        assertEquals(setOf(logins, copy), among("schemaId" to catalog.id("@D.audit"), "described" to false))
        val none = client.graph(shop(catalog), "q" to "no such table at all")
        assertEquals(GraphResponse(GraphLevel.TABLE, emptyList(), emptyList(), 0, false), none)
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse("level" to "ROW").status)
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse("databaseId" to "x").status)
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse("tableType" to "SHEET").status)
    }

    @Test
    fun `the owner and unowned filters choose the nodes by the owner that Toadie gives too`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val paid = admin.tiedOwner(payments)
            val hand = admin.createOwner()
            val db = admin.shopDatabase()
            val assets = admin.assetsByPath(db.id).mapValues { it.value.id }
            fun id(path: String) = assets.getValue("${db.name}.$path")
            suspend fun nodes(filter: String) =
                admin.graph("databaseId" to db.id, filter.substringBefore('=') to filter.substringAfter('=')).nodes.map { it.id }.toSet()
            val tables = setOf(id("public.customers"), id("public.orders"), id("public.order_totals"))
            assertEquals(tables, nodes("unowned=true"))

            admin.say(assets.getValue(db.name), store)
            admin.setOwner(id("public.orders"), hand.id)

            assertEquals(tables - id("public.orders"), nodes("owner=${paid.key}"))
            assertEquals(setOf(id("public.orders")), nodes("owner=${hand.key}"))
            assertEquals(emptySet(), nodes("unowned=true"))

            suspend fun owners() = admin.graph("databaseId" to db.id).nodes.associate { it.id to it.owner?.key }
            val below = mapOf(id("public.customers") to paid.key, id("public.orders") to hand.key, id("public.order_totals") to paid.key)
            assertEquals(below, owners(), "from Toadie's owner above, and a hand-set one before it")
            admin.say(id("public.orders"), store)
            assertEquals(below, owners(), "on the table itself the hand-set one counts")
            admin.setOwner(id("public.orders"), null)
            assertEquals(below + (id("public.orders") to paid.key), owners(), "Toadie's own of the table")
        }
    }

    @Test
    fun `a filter that leaves two tables shows only the links between them`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertGraph(
            catalog,
            setOf(logins, copy),
            setOf(duplicates(copy, logins, 1, "email → email")),
            shop(catalog),
            "schemaId" to catalog.id("@D.audit"),
        )
        client.assertGraph(
            catalog,
            setOf(customers, orders, emails, copy),
            setOf(
                references(orders, customers, "customer_id → id"),
                derived(emails, customers),
                duplicates(customers, copy, 3, "email → email", "id → id"),
            ),
            shop(catalog),
            "q" to "custom",
        )
    }

    // --- Link kinds ------------------------------------------------------------------------------------------------------------

    @Test
    fun `only the chosen kinds of link are drawn, and every kind by default`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertGraph(catalog, tablesOfD, referencesOfD, shop(catalog), "linkKind" to "REFERENCES")
        client.assertGraph(catalog, tablesOfD, derivedOfD, shop(catalog), "linkKind" to "DERIVED_FROM")
        client.assertGraph(catalog, tablesOfD, duplicatesOfD, shop(catalog), "linkKind" to "DUPLICATES")
        client.assertGraph(
            catalog,
            tablesOfD,
            referencesOfD + derivedOfD,
            shop(catalog),
            "linkKind" to "REFERENCES",
            "linkKind" to "DERIVED_FROM",
        )
        client.assertGraph(
            catalog,
            tablesOfD,
            edgesOfD,
            shop(catalog),
            "linkKind" to "REFERENCES",
            "linkKind" to "DERIVED_FROM",
            "linkKind" to "DUPLICATES",
        )
        client.assertGraph(
            catalog,
            tablesOfD,
            edgesOfD,
            shop(catalog),
            "linkKind" to "DUPLICATES",
            "linkKind" to "DUPLICATES",
            "linkKind" to "REFERENCES",
            "linkKind" to "DERIVED_FROM",
        )
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse(shop(catalog), "linkKind" to "HAS").status)
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse(shop(catalog), "linkKind" to "references").status)
        client.assertGraph(catalog, tablesOfD, referencesOfD, shop(catalog), "linkKind" to "REFERENCES", "linkKind" to "")
    }

    @Test
    fun `linkedOnly leaves out what has no link to another node that is shown`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertGraph(catalog, tablesOfD, edgesOfD, shop(catalog), "linkedOnly" to true)
        client.assertGraph(
            catalog,
            setOf(customers, orders, items, products, logins),
            referencesOfD,
            shop(catalog),
            "linkKind" to "REFERENCES",
            "linkedOnly" to true,
        )
        client.assertGraph(catalog, setOf(customers, emails), derivedOfD, shop(catalog), "linkKind" to "DERIVED_FROM", "linkedOnly" to true)
        client.assertGraph(
            catalog,
            setOf(customers, copy, logins),
            duplicatesOfD,
            shop(catalog),
            "linkKind" to "DUPLICATES",
            "linkedOnly" to true,
        )
        client.assertGraph(catalog, tablesOfD, referencesOfD, shop(catalog), "linkKind" to "REFERENCES", "linkedOnly" to false)
        client.assertGraph(
            catalog,
            emptySet(),
            emptySet(),
            shop(catalog),
            "q" to "products",
            "linkedOnly" to true,
            "linkKind" to "DUPLICATES",
        )
        client.assertGraph(
            catalog,
            setOf(logins, copy),
            setOf(duplicates(copy, logins, 1, "email → email")),
            shop(catalog),
            "schemaId" to catalog.id("@D.audit"),
            "linkedOnly" to true,
        )
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse("linkedOnly" to "sometimes").status)
    }

    // --- A query as the selection ----------------------------------------------------------------------------------------------

    @Test
    fun `a query chooses the nodes, a table by itself or because one of its columns was found`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val query = "query" to catalog.q("MATCH (c:Column) WHERE c.database = '@D' AND c.name = 'email' RETURN c")
        client.assertGraph(
            catalog,
            setOf(customers, emails, logins, copy),
            setOf(
                derived(emails, customers),
                references(logins, customers, "customer_id → id"),
                duplicates(customers, copy, 3, "email → email", "id → id"),
                duplicates(copy, logins, 1, "email → email"),
            ),
            query,
        )
        assertEquals(client.graph(query).edges, client.graph(query, shop(catalog)).edges)
        client.assertGraph(
            catalog,
            setOf(orders, customers),
            setOf(references(orders, customers, "customer_id → id")),
            "query" to catalog.q("MATCH (t:Table) WHERE t.database = '@D' AND t.name IN ['orders', 'customers'] RETURN t"),
        )
        client.assertGraph(
            catalog,
            setOf(logins, copy),
            setOf(duplicates(copy, logins, 1, "email → email")),
            query,
            "schemaId" to catalog.id("@D.audit"),
        )
        client.assertGraph(catalog, emptySet(), emptySet(), query, warehouse(catalog))
        client.assertGraph(
            catalog,
            setOf(customers),
            emptySet(),
            "query" to catalog.q("MATCH (c:Column {name: 'ssn', database: '@D'}) RETURN c"),
        )
    }

    @Test
    fun `a query that finds a schema or a database finds no table`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        client.assertGraph(
            catalog,
            emptySet(),
            emptySet(),
            "query" to catalog.q("MATCH (s:Schema {name: 'public', database: '@D'}) RETURN s"),
        )
        client.assertGraph(
            catalog,
            emptySet(),
            emptySet(),
            "query" to catalog.q("MATCH (d:Database {name: '@D'}) RETURN d"),
            "level" to "SCHEMA",
        )
    }

    @Test
    fun `at the schema level a query stands for the schemas of what it finds`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val both = "query" to catalog.q("MATCH (t:Table) WHERE t.database = '@D' OR t.database = '@W' RETURN t")
        client.assertGraph(
            catalog,
            setOf("@D.public", "@D.audit", "@W.dw"),
            setOf(references("@D.audit", "@D.public"), duplicates("@D.public", "@D.audit", 3), derived("@W.dw", "@D.public", 3)),
            both,
            "level" to "SCHEMA",
        )
        client.assertGraph(
            catalog,
            setOf("@D.public"),
            emptySet(),
            "query" to catalog.q("MATCH (c:Column {name: 'sku', database: '@D'}) RETURN c"),
            "level" to "SCHEMA",
        )
        client.assertGraph(
            catalog,
            setOf("@D.public"),
            emptySet(),
            "query" to catalog.q("MATCH (s:Schema {name: 'public', database: '@D'}) RETURN s"),
            "level" to "SCHEMA",
        )
    }

    @Test
    fun `a query can reach across databases, and its links come with it`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val both = "query" to catalog.q("MATCH (t:Table) WHERE t.database = '@D' OR t.database = '@W' RETURN t")
        client.assertGraph(catalog, tablesOfD + setOf(dim, facts), edgesOfD + edgesOfW + edgesBetween, both)
        client.assertGraph(
            catalog,
            tablesOfD + setOf(dim, facts),
            derivedOfD + edgesBetween + derived(facts, dim, 1, "customer_id → customer_id"),
            both,
            "linkKind" to "DERIVED_FROM",
            "q" to "",
        )
    }

    @Test
    fun `a query that is refused is a bad request that says why, and so is one that is too slow to be asked`() = testApplication {
        usePostgresTestcontainer()
        val (client, _) = catalog()
        for ((query, code) in listOf(
            "MATCH (t:Tabel) RETURN t" to QueryCode.UNKNOWN_LABEL,
            "MATCH (t:Table RETURN t" to QueryCode.SYNTAX,
            "MATCH (t:Table) WHERE t.name =~ '(' RETURN t" to QueryCode.INVALID_REGEX,
            "MATCH (a:Table), (b:Table) RETURN a" to QueryCode.DISCONNECTED_PATTERN,
        )) {
            val response = client.graphResponse("query" to query)
            assertEquals(HttpStatusCode.BadRequest, response.status, query)
            val body = response.bodyAsText()
            assertTrue(code.name in body && "diagnostics" in body, "$query: $body")
        }
    }

    @Test
    fun `a blank query is no query`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        assertEquals(tablesOfD, client.graph(shop(catalog), "query" to "").paths(catalog))
        assertEquals(tablesOfD, client.graph(shop(catalog), "query" to "   ").paths(catalog))
    }

    // --- A focus ---------------------------------------------------------------------------------------------------------------

    @Test
    fun `a focus walks out along the links, as far as the depth says, in both directions`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = "focusId" to catalog.id(customers)
        client.assertGraph(
            catalog,
            setOf(customers, orders, logins, emails, copy, dim),
            setOf(
                references(orders, customers, "customer_id → id"),
                references(logins, customers, "customer_id → id"),
                derived(emails, customers),
                duplicates(customers, copy, 3, "email → email", "id → id"),
                duplicates(copy, logins, 1, "email → email"),
                derived(dim, customers, 2, "customer_id → id", "email → email"),
            ),
            focus,
        )
        assertEquals(client.graph(focus).edges, client.graph(focus, "depth" to 1).edges)
        client.assertGraph(
            catalog,
            setOf(customers, orders, logins, emails, copy, dim, items, facts),
            edgesOfD - references(items, products, "product_id → id") + edgesOfW + edgesBetween,
            focus,
            "depth" to 2,
        )
        val everything = tablesOfD + setOf(dim, facts)
        assertEquals(everything, client.graph(focus, "depth" to 3).paths(catalog))
        assertEquals(everything, client.graph(focus, "depth" to 5).paths(catalog))
    }

    @Test
    fun `a focus on the end of a link finds the link from either side`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val ofOrders = client.graph("focusId" to catalog.id(orders)).paths(catalog)
        assertEquals(setOf(orders, customers, items, facts), ofOrders)
        val ofItems = client.graph("focusId" to catalog.id(items)).paths(catalog)
        assertEquals(setOf(items, orders, products), ofItems)
        val sources = client.graph("focusId" to catalog.id(emails), "linkKind" to "DERIVED_FROM").paths(catalog)
        assertEquals(setOf(emails, customers), sources)
    }

    @Test
    fun `a focus ignores the filters and the query, and the link kinds still count`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = "focusId" to catalog.id(customers)
        val plain = client.graph(focus).paths(catalog)
        assertEquals(plain, client.graph(focus, "q" to "nothing of that name", "tableType" to "VIEW", warehouse(catalog)).paths(catalog))
        assertEquals(plain, client.graph(focus, "query" to "this is not even a query", "linkedOnly" to true).paths(catalog))
        assertEquals(setOf(customers, orders, logins), client.graph(focus, "linkKind" to "REFERENCES").paths(catalog))
        assertEquals(setOf(customers, copy), client.graph(focus, "linkKind" to "DUPLICATES").paths(catalog))
    }

    @Test
    fun `a focus on another level stands for what holds the asset, or for what it holds`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val email = catalog.id("@D.public.customers.email")
        val ofColumn = client.graph("focusId" to email)
        assertEquals(
            client.graph("focusId" to catalog.id(customers)).paths(catalog),
            ofColumn.paths(catalog),
            "a column stands for its table",
        )

        val schemas = client.graph("focusId" to email, "level" to "SCHEMA")
        assertEquals(setOf("@D.public", "@D.audit", "@W.dw"), schemas.paths(catalog))

        val columns = client.graph("focusId" to catalog.id(customers), "level" to "COLUMN")
        assertEquals(
            setOf(
                "$customers.id", "$customers.email", "$customers.full_name", "$customers.birth_date", "$customers.ssn",
                "$customers.created_at",
                "$orders.customer_id", "$logins.customer_id", "$dim.customer_id", "$dim.email", "$copy.id", "$copy.email",
            ),
            columns.paths(catalog),
        )
        client.assertGraph(
            catalog,
            setOf(logins, copy, customers),
            setOf(
                references(logins, customers, "customer_id → id"),
                duplicates(customers, copy, 3, "email → email", "id → id"),
                duplicates(copy, logins, 1, "email → email"),
            ),
            "focusId" to catalog.id("@D.audit"),
        )
        assertEquals(tablesOfD + setOf(dim, facts), client.graph("focusId" to catalog.id("@D"), "level" to "TABLE").paths(catalog))
        assertEquals(
            setOf("@D.public", "@D.audit", "@D.empty", "@W.dw"),
            client.graph("focusId" to catalog.id("@D"), "level" to "SCHEMA").paths(catalog),
        )
    }

    @Test
    fun `columns around a column, one link out, then two`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = "focusId" to catalog.id("$customers.id")
        client.assertGraph(
            catalog,
            setOf("$customers.id", "$orders.customer_id", "$logins.customer_id", "$dim.customer_id", "$copy.id"),
            setOf(
                references("$orders.customer_id", "$customers.id", "customer_id → id"),
                references("$logins.customer_id", "$customers.id", "customer_id → id"),
                derived("$dim.customer_id", "$customers.id", 1, "customer_id → id"),
                duplicates("$customers.id", "$copy.id", 1, "id → id"),
            ),
            focus,
            "level" to "COLUMN",
        )
        val deeper = client.graph(focus, "level" to "COLUMN", "depth" to 2)
        assertEquals(
            setOf("$customers.id", "$orders.customer_id", "$logins.customer_id", "$dim.customer_id", "$copy.id", "$facts.customer_id"),
            deeper.paths(catalog),
        )
        assertEquals(deeper.paths(catalog), client.graph(focus, "level" to "COLUMN", "depth" to 5).paths(catalog))
        val reached = deeper.edgeSet(catalog)
        assertTrue(derived("$facts.customer_id", "$dim.customer_id", 1, "customer_id → customer_id") in reached)
    }

    @Test
    fun `a focus that cannot be, or a depth out of range, is refused before anything else`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val focus = "focusId" to catalog.id(customers)
        assertEquals(HttpStatusCode.NotFound, client.graphResponse("focusId" to 999_999_999).status)
        assertEquals(HttpStatusCode.NotFound, client.graphResponse("focusId" to 999_999_999, "level" to "COLUMN").status)
        for (depth in listOf("0", "6", "-1", "x", "1.5", "99999999999")) {
            assertEquals(HttpStatusCode.BadRequest, client.graphResponse(focus, "depth" to depth).status, "depth $depth")
        }
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse(focus, "depth" to "7", "level" to "COLUMN").status)
        assertEquals(
            HttpStatusCode.BadRequest,
            client.graphResponse("depth" to "0").status,
            "a depth is judged even with nothing to walk from",
        )
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse("focusId" to "abc").status)
        assertEquals(HttpStatusCode.BadRequest, client.graphResponse("focusId" to "-5").status)
        assertEquals(HttpStatusCode.OK, client.graphResponse(focus, "depth" to 5).status)
        assertEquals(HttpStatusCode.OK, client.graphResponse(focus, "depth" to 1).status)
    }

    // --- What a node says ------------------------------------------------------------------------------------------------------

    @Test
    fun `a node says what it is and where it lives, with every classification that bears on it`() = testApplication {
        usePostgresTestcontainer()
        val (client, catalog) = catalog()
        val graph = client.graph(shop(catalog))
        fun node(path: String): GraphNode = graph.nodes.single { it.id == catalog.id(path) }

        val table = node(customers)
        assertEquals(AssetKind.TABLE, table.kind)
        assertEquals("customers", table.name)
        assertEquals(catalog.d, table.databaseName)
        assertEquals(catalog.databaseIds.first, table.databaseId)
        assertEquals(DatabaseEngine.POSTGRESQL, table.engine)
        assertEquals("public", table.schemaName)
        assertEquals(catalog.id("@D.public"), table.schemaId)
        assertEquals(TableType.TABLE, table.tableType)
        assertNull(table.dataType)
        assertEquals(6, table.childCount)
        assertEquals(setOf("internal", "gdpr-personal", "gdpr-special", "restricted"), table.classifications.map { it.key }.toSet())
        assertEquals(table.classifications.size, table.classifications.map { it.id }.toSet().size, "each once")

        assertEquals(TableType.VIEW, node(emails).tableType)
        assertEquals(emptyList(), node(items).classifications)
        assertEquals(listOf("restricted"), node(logins).classifications.map { it.key }, "inherited from its schema")
        assertEquals(listOf("confidential"), node(orders).classifications.map { it.key }, "found on one of its columns")

        val column = client.graph(
            "focusId" to catalog.id("$customers.email"),
            "level" to "COLUMN",
        ).nodes.single { it.id == catalog.id("$customers.email") }
        assertEquals(AssetKind.COLUMN, column.kind)
        assertEquals("character varying(255)", column.dataType)
        assertEquals("customers", column.tableName)
        assertEquals(catalog.id(customers), column.tableId)
        assertEquals("public", column.schemaName)
        assertNull(column.tableType)
        assertEquals(0, column.childCount)
        assertEquals(setOf("gdpr-personal", "internal"), column.classifications.map { it.key }.toSet())

        val schema = client.graph("level" to "SCHEMA", shop(catalog)).nodes.single { it.id == catalog.id("@D.audit") }
        assertEquals(AssetKind.SCHEMA, schema.kind)
        assertNull(schema.tableId)
        assertNull(schema.schemaId)
        assertEquals(2, schema.childCount)
        assertEquals(listOf("restricted"), schema.classifications.map { it.key })

        val warehouse = client.graph(warehouse(catalog)).nodes.first()
        assertEquals(DatabaseEngine.MYSQL, warehouse.engine)
    }

    // --- Shapes the dense catalog has none of ----------------------------------------------------------------------------------

    private class Shapes(val client: HttpClient, val databaseId: UInt, val byPath: Map<String, UInt>) {
        private val byId = byPath.entries.associate { it.value to it.key }
        fun id(path: String): UInt = byPath[path] ?: error("no $path")
        fun name(id: UInt): String = byId[id] ?: error("no asset $id")
        fun paths(graph: GraphResponse): Set<String> = graph.nodes.map { name(it.id) }.toSet()
        fun edges(graph: GraphResponse): Set<Edge> = graph.edges.map { edge ->
            edge(edge.kind, name(edge.sourceId), name(edge.targetId), edge.count, *edge.labels.toTypedArray()).also {
                if (edge.kind == LinkKind.DUPLICATES) assertTrue(edge.sourceId < edge.targetId)
            }
        }.toSet()
    }

    private suspend fun ApplicationTestBuilder.shapes(): Shapes {
        val client = seededClient("graph-shapes", UserRole.ADMIN)
        val created = client.addDatabase(uniqueDatabaseName("gs"))
        fun cols(vararg names: String) = names.map { col(it, "integer") }.toTypedArray()
        client.importSchemas(
            created.id,
            schema(
                "s",
                tbl("a", *cols("c1", "c2", "c3", "c4", "c5", "c6", "c7")),
                tbl("b", *cols("c1", "c2", "c3", "c4", "c5", "c6", "c7")),
                tbl("x", *cols("k")),
                tbl("y", *cols("k", "m")),
                tbl("z", *cols("lonely")),
                tbl("e", *cols("id", "boss_id"), references = listOf(fk("fk_boss", "boss_id", "e", "id"))),
            ),
        )
        val ids = client.assetsBelow(created.id).mapValues { it.value.id }
        for (i in 1..7) client.link(LinkKind.DUPLICATES, ids.getValue("s.a.c$i"), ids.getValue("s.b.c$i"))
        client.link(LinkKind.DUPLICATES, ids.getValue("s.x.k"), ids.getValue("s.y.k"))
        client.link(LinkKind.DUPLICATES, ids.getValue("s.y.m"), ids.getValue("s.x.k"))
        return Shapes(client, created.id, ids)
    }

    @Test
    fun `an edge names the first five of its links, and counts them all`() = testApplication {
        usePostgresTestcontainer()
        val shapes = shapes()
        val graph = shapes.client.graph("databaseId" to shapes.databaseId)
        val dup = graph.edges.single { it.count == 7 }
        assertEquals(LinkKind.DUPLICATES, dup.kind)
        assertEquals(listOf("c1 → c1", "c2 → c2", "c3 → c3", "c4 → c4", "c5 → c5"), dup.labels)
    }

    @Test
    fun `links in opposite directions are one edge, and a table that points at itself is an edge to itself`() = testApplication {
        usePostgresTestcontainer()
        val shapes = shapes()
        val graph = shapes.client.graph("databaseId" to shapes.databaseId)
        assertEquals(setOf("s.a", "s.b", "s.x", "s.y", "s.z", "s.e"), shapes.paths(graph))
        assertEquals(
            setOf(
                duplicates("s.a", "s.b", 7, "c1 → c1", "c2 → c2", "c3 → c3", "c4 → c4", "c5 → c5"),
                duplicates("s.x", "s.y", 2, "k → k", "k → m"),
                references("s.e", "s.e", "boss_id → id"),
            ),
            shapes.edges(graph),
        )
    }

    @Test
    fun `a table that only points at itself is not linked to another node`() = testApplication {
        usePostgresTestcontainer()
        val shapes = shapes()
        val graph = shapes.client.graph("databaseId" to shapes.databaseId, "linkedOnly" to true)
        assertEquals(setOf("s.a", "s.b", "s.x", "s.y"), shapes.paths(graph))
        assertFalse(shapes.edges(graph).any { it.source == it.target })
        val onlyReferences = shapes.client.graph("databaseId" to shapes.databaseId, "linkKind" to "REFERENCES")
        assertEquals(setOf(references("s.e", "s.e", "boss_id → id")), shapes.edges(onlyReferences))
        assertEquals(6, onlyReferences.nodes.size)
    }

    @Test
    fun `around an isolated table there is the table alone, and around a column its table's other end`() = testApplication {
        usePostgresTestcontainer()
        val shapes = shapes()
        val alone = shapes.client.graph("focusId" to shapes.id("s.z"))
        assertEquals(setOf("s.z"), shapes.paths(alone))
        assertEquals(emptyList(), alone.edges)
        assertEquals(setOf("s.z.lonely"), shapes.paths(shapes.client.graph("focusId" to shapes.id("s.z"), "level" to "COLUMN")))
        val self = shapes.client.graph("focusId" to shapes.id("s.e.id"), "level" to "COLUMN")
        assertEquals(setOf("s.e.id", "s.e.boss_id"), shapes.paths(self))
        assertEquals(setOf(references("s.e.boss_id", "s.e.id", "boss_id → id")), shapes.edges(self))
        val pair = shapes.client.graph("focusId" to shapes.id("s.a.c1"), "level" to "COLUMN")
        assertEquals(setOf("s.a.c1", "s.b.c1"), shapes.paths(pair))
        assertEquals(setOf(duplicates("s.a.c1", "s.b.c1", 1, "c1 → c1")), shapes.edges(pair))
    }

    @Test
    fun `a table that was dropped is not a node, has no links and cannot be a focus`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("graph-dropped", UserRole.ADMIN)
        val created = client.addDatabase(uniqueDatabaseName("gd"))
        client.importSchemas(
            created.id,
            schema("s", tbl("keep", col("id", "integer")), tbl("drop", col("id", "integer"), col("keep_id", "integer"))),
        )
        val ids = client.assetsBelow(created.id).mapValues { it.value.id }
        client.link(LinkKind.REFERENCES, ids.getValue("s.drop.keep_id"), ids.getValue("s.keep.id"))
        client.importSchemas(created.id, schema("s", tbl("keep", col("id", "integer"))))

        val graph = client.graph("databaseId" to created.id)
        assertEquals(listOf(ids.getValue("s.keep")), graph.nodes.map { it.id })
        assertEquals(emptyList(), graph.edges)
        assertEquals(HttpStatusCode.NotFound, client.graphResponse("focusId" to ids.getValue("s.drop")).status)
        val around = client.graph("focusId" to ids.getValue("s.keep"))
        assertEquals(listOf(ids.getValue("s.keep")), around.nodes.map { it.id })
        assertEquals(emptyList(), around.edges)
    }

    // --- Too many nodes --------------------------------------------------------------------------------------------------------

    private suspend fun ApplicationTestBuilder.crowd(): Triple<HttpClient, UInt, Map<String, UInt>> {
        val client = seededClient("graph-crowd", UserRole.ADMIN)
        val created = client.addDatabase(uniqueDatabaseName("gc"))
        fun table(name: String, pointsAtHub: Boolean) = tbl(
            name,
            col("id", "bigint", nullable = false),
            col("hub_id", "bigint"),
            references = if (pointsAtHub) listOf(fk("fk_${name}_hub", "hub_id", "big0001", "id")) else emptyList(),
        )
        val tables = (1..500).map { table("big%04d".format(it), it > 1) } + (1..20).map { table("sml%04d".format(it), true) }
        client.importSchemas(created.id, schema("s", *tables.toTypedArray()))
        val tablesByName = client.assetsBelow(created.id).filterKeys { it.count { c -> c == '.' } == 1 }.mapValues { it.value.id }
        return Triple(client, created.id, tablesByName)
    }

    @Test
    fun `past the cap the nodes with the most links are kept, and the graph says it was cut`() = testApplication {
        usePostgresTestcontainer()
        val (client, databaseId, tables) = crowd()
        val hub = tables.getValue("s.big0001")
        val graph = client.graph("databaseId" to databaseId)
        assertEquals(MAX_GRAPH_NODES, graph.nodes.size)
        assertEquals(520, graph.total)
        assertTrue(graph.truncated)
        assertTrue(graph.nodes.any { it.id == hub }, "the table everything points at is the first to stay")
        val shown = graph.nodes.map { it.id }.toSet()
        assertEquals(MAX_GRAPH_NODES - 1, graph.edges.size, "an edge for every other node shown, none to a node that is not")
        assertTrue(graph.edges.all { it.targetId == hub && it.sourceId in shown && it.count == 1 && it.kind == LinkKind.REFERENCES })
        assertTrue(graph.edges.all { it.labels == listOf("hub_id → id") })

        val viaQuery = client.graph("query" to "MATCH (t:Table) WHERE t.database = '${graph.nodes.first().databaseName}' RETURN t")
        assertEquals(MAX_GRAPH_NODES, viaQuery.nodes.size)
        assertEquals(520, viaQuery.total)
        assertTrue(viaQuery.truncated)
        assertTrue(viaQuery.nodes.any { it.id == hub })
    }

    @Test
    fun `exactly as many nodes as the cap allows is not too many`() = testApplication {
        usePostgresTestcontainer()
        val (client, databaseId, tables) = crowd()
        val exact = client.graph("databaseId" to databaseId, "q" to "big")
        assertEquals(MAX_GRAPH_NODES, exact.nodes.size)
        assertEquals(MAX_GRAPH_NODES, exact.total)
        assertFalse(exact.truncated)
        assertEquals(MAX_GRAPH_NODES - 1, exact.edges.size)
        assertEquals(tables.filterKeys { it.startsWith("s.big") }.values.toSet(), exact.nodes.map { it.id }.toSet())

        val few = client.graph("databaseId" to databaseId, "q" to "sml")
        assertEquals(20, few.nodes.size)
        assertEquals(emptyList(), few.edges, "the hub they point at is not among them")
        assertFalse(few.truncated)
        val linked = client.graph("databaseId" to databaseId, "q" to "sml", "linkedOnly" to true)
        assertEquals(GraphResponse(GraphLevel.TABLE, emptyList(), emptyList(), 0, false), linked)
    }

    @Test
    fun `a focus past the cap keeps the nearest nodes`() = testApplication {
        usePostgresTestcontainer()
        val (client, _, tables) = crowd()
        val hub = tables.getValue("s.big0001")
        val small = tables.getValue("s.sml0001")
        val ofHub = client.graph("focusId" to hub)
        assertEquals(MAX_GRAPH_NODES, ofHub.nodes.size)
        assertEquals(520, ofHub.total)
        assertTrue(ofHub.truncated)
        assertTrue(ofHub.nodes.any { it.id == hub })

        val ofSmall = client.graph("focusId" to small)
        assertEquals(setOf(small, hub), ofSmall.nodes.map { it.id }.toSet())
        assertEquals(2, ofSmall.total)
        assertFalse(ofSmall.truncated)
        assertEquals(1, ofSmall.edges.size)

        val further = client.graph("focusId" to small, "depth" to 2)
        assertEquals(MAX_GRAPH_NODES, further.nodes.size)
        assertEquals(520, further.total)
        assertTrue(further.truncated)
        assertTrue(further.nodes.any { it.id == small } && further.nodes.any { it.id == hub }, "the nearest are kept")
    }

    @Test
    fun `the graph needs a session`() = testApplication {
        usePostgresTestcontainer()
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/graph").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/overview").status)
    }
}
