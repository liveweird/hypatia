package ch.nokillswit

import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.GraphResponse
import ch.nokillswit.catalog.OverviewResponse
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.OwnerSource
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.query.QueryCode
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Finding by owner: the list, graph and query filters all judge the owner in effect, the nearest of the asset's own, its table's, its
 * schema's and its database's. The tree of most tests has two schemas, so that a schema's owner can be told from the database's:
 * `public` and `archive`, each with customers, orders and an order_totals view.
 */
class OwnerFindingTest {
    private class Tree(val db: String, val databaseId: UInt, val assets: Map<String, AssetResponse>) {
        fun path(vararg parts: String) = (listOf(db) + parts).joinToString(".")

        fun id(vararg parts: String) = assets.getValue(path(*parts)).id
    }

    private suspend fun HttpClient.tree(): Tree {
        val created = addDatabase()
        importSchemas(created.id, shopSchema(), shopSchema("archive"))
        return Tree(created.name, created.id, assetsByPath(created.id))
    }

    private suspend fun HttpClient.listed(tree: Tree, kind: AssetKind, query: String): AssetPage {
        val response = get("/api/v1/assets?kind=$kind&databaseId=${tree.databaseId}&pageSize=100&$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.paths(tree: Tree, kind: AssetKind, query: String): Set<String> =
        listed(tree, kind, query).items.map { it.path }.toSet()

    private suspend fun HttpClient.graph(tree: Tree, level: GraphLevel, query: String): GraphResponse {
        val response = get("/api/v1/graph?level=$level&databaseId=${tree.databaseId}&$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.refused(path: String): String {
        val response = get(path)
        assertEquals(HttpStatusCode.BadRequest, response.status, path)
        return response.body<ProblemDetail>().detail.orEmpty()
    }

    private fun AssetResponse.inEffect(): String? = (owner ?: toadieOwner?.owner ?: inheritedOwner?.owner)?.key

    /** The paths of [tree] by what the reads say about their owner in effect: the reference the filters are held against. */
    private suspend fun HttpClient.effective(tree: Tree): Map<String, String?> =
        assetsByPath(tree.databaseId).mapValues { it.value.inEffect() }

    private fun Map<String, String?>.ofKind(tree: Tree, kind: AssetKind) =
        filterKeys { path -> tree.assets.getValue(path).kind == kind }

    // --- The filters ----------------------------------------------------------------------------------------------------------------

    @Test
    fun `the owner filter judges the owner in effect, and the nearest one replaces those above it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val onDatabase = admin.createOwner()
        val onSchema = admin.createOwner()
        val onTable = admin.createOwner()
        admin.setOwner(tree.id(), onDatabase.id)
        admin.setOwner(tree.id("public"), onSchema.id)
        admin.setOwner(tree.id("public", "orders"), onTable.id)

        assertEquals(
            setOf(tree.path("archive", "customers"), tree.path("archive", "orders"), tree.path("archive", "order_totals")),
            admin.paths(tree, AssetKind.TABLE, "owner=${onDatabase.key}"),
            "the database's owner reaches only what no owner below it replaces",
        )
        assertEquals(
            setOf(tree.path("public", "customers"), tree.path("public", "order_totals")),
            admin.paths(tree, AssetKind.TABLE, "owner=${onSchema.key}"),
            "a schema's owner does not match a table that has another one",
        )
        assertEquals(setOf(tree.path("public", "orders")), admin.paths(tree, AssetKind.TABLE, "owner=${onTable.key}"))

        assertEquals(8L, admin.listed(tree, AssetKind.COLUMN, "owner=${onDatabase.key}").total, "every column of archive")
        assertEquals(
            setOf("orders.id", "orders.customer_id", "orders.total").map { tree.path("public", it) }.toSet(),
            admin.paths(tree, AssetKind.COLUMN, "owner=${onTable.key}"),
            "a column has the owner of its table",
        )
        assertEquals(
            setOf(tree.path("archive")),
            admin.paths(tree, AssetKind.SCHEMA, "owner=${onDatabase.key}"),
        )
        assertEquals(setOf(tree.path("public")), admin.paths(tree, AssetKind.SCHEMA, "owner=${onSchema.key}"))
        assertEquals(setOf(tree.db), admin.paths(tree, AssetKind.DATABASE, "owner=${onDatabase.key}"))
        assertEquals(emptySet(), admin.paths(tree, AssetKind.TABLE, "owner=zz-${onTable.key}"), "an unknown key matches nothing")

        assertEquals(
            setOf(tree.path("public", "orders"), tree.path("public", "customers"), tree.path("public", "order_totals")),
            admin.paths(tree, AssetKind.TABLE, "owner=${onTable.key}&owner=${onSchema.key}"),
            "any of them",
        )
        assertEquals(emptySet(), admin.paths(tree, AssetKind.TABLE, "owner=${onTable.key}&q=customers"), "with the other filters")
    }

    @Test
    fun `unowned finds what has no owner in effect, and with owner nothing can match`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val onSchema = admin.createOwner()
        val allTables = AssetKind.TABLE.let { admin.paths(tree, it, "") }

        assertEquals(allTables, admin.paths(tree, AssetKind.TABLE, "unowned=true"))
        assertEquals(6L, admin.listed(tree, AssetKind.TABLE, "unowned=true").total)

        admin.setOwner(tree.id("public"), onSchema.id)

        assertEquals(
            setOf(tree.path("archive", "customers"), tree.path("archive", "orders"), tree.path("archive", "order_totals")),
            admin.paths(tree, AssetKind.TABLE, "unowned=true"),
        )
        assertEquals(setOf(tree.path("archive")), admin.paths(tree, AssetKind.SCHEMA, "unowned=true"))
        assertEquals(setOf(tree.db), admin.paths(tree, AssetKind.DATABASE, "unowned=true"), "the schema's owner is below the database")
        assertEquals(8L, admin.listed(tree, AssetKind.COLUMN, "unowned=true").total)
        assertEquals(allTables.size.toLong(), admin.listed(tree, AssetKind.TABLE, "unowned=false").total, "false is no filter")
        assertEquals(emptySet(), admin.paths(tree, AssetKind.TABLE, "unowned=true&owner=${onSchema.key}"))
        assertEquals(emptySet(), admin.paths(tree, AssetKind.TABLE, "unowned=true&owner=zz-${onSchema.key}"))
    }

    @Test
    fun `too many owner values and a bad boolean are refused with a 400`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()

        assertEquals("Too many owner values", admin.refused("/api/v1/assets?" + (1..51).joinToString("&") { "owner=k$it" }))
        assertEquals("Too many owner values", admin.refused("/api/v1/graph?" + (1..51).joinToString("&") { "owner=k$it" }))
        assertContains(admin.refused("/api/v1/assets?unowned=1"), "unowned must be true or false")
        assertEquals(
            HttpStatusCode.OK,
            admin.get("/api/v1/assets?" + (1..50).joinToString("&") { "owner=k$it" }).status,
            "fifty is the limit",
        )
    }

    @Test
    fun `an owner that is cleared stops matching, and one that comes back is found again`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val owner = admin.createOwner()
        val table = tree.id("public", "orders")

        admin.setOwner(table, owner.id)
        assertEquals(setOf(tree.path("public", "orders")), admin.paths(tree, AssetKind.TABLE, "owner=${owner.key}"))

        admin.setOwner(table, null)
        assertEquals(emptySet(), admin.paths(tree, AssetKind.TABLE, "owner=${owner.key}"))
        assertEquals(6L, admin.listed(tree, AssetKind.TABLE, "unowned=true").total)
    }

    // --- Agreement ------------------------------------------------------------------------------------------------------------------

    private fun label(kind: AssetKind) = kind.name.lowercase().replaceFirstChar { it.uppercase() }

    private suspend fun HttpClient.asked(tree: Tree, kind: AssetKind, condition: String): Set<String> {
        val scope = if (kind == AssetKind.DATABASE) "x.name = '${tree.db}'" else "x.database = '${tree.db}'"
        return queryPage("MATCH (x:${label(kind)}) WHERE $scope AND $condition RETURN x").items.map { it.path }.toSet()
    }

    /** What the reads say of the owners, so that the test can tell that its rounds met each shape at least once. */
    private fun shapes(reads: Collection<AssetResponse>): Set<String> = reads.flatMap { asset ->
        val above = asset.inheritedOwner?.source.takeIf { asset.owner == null && asset.toadieOwner == null }
        listOfNotNull(
            "two that differ".takeIf { asset.owner != null && asset.toadieOwner != null && asset.owner != asset.toadieOwner.owner },
            "Toadie's alone".takeIf { asset.owner == null && asset.toadieOwner != null },
            "from above by hand".takeIf { above == OwnerSource.HAND },
            "from above by Toadie".takeIf { above == OwnerSource.TOADIE },
            "nobody".takeIf { asset.inEffect() == null },
        )
    }.toSet()

    @Test
    fun `the list, the graph and the query language agree with the owner in effect that the reads give, over a changing mixed tree`() =
        testApplication {
            ScheduledCopyDatabase.emptyCopy()
            val fixture = ToadieOwnerFixture()
            with(fixture) {
                readingToadie()
                val admin = administrator()
                val teams = List(3) { team("team$it") }
                val entities = teams.mapIndexed { index, team -> entity("store$index", team) }
                toadieSays(*(teams + entities).toTypedArray())
                val owners = teams.map { admin.tiedOwner(it) }
                val tree = admin.tree()
                val holders = listOf(tree.id(), tree.id("public"), tree.id("archive")) +
                    listOf("public", "archive").flatMap { schema ->
                        listOf("customers", "orders", "order_totals").map { tree.id(schema, it) }
                    }
                val references = mutableMapOf<UInt, UInt>()
                val met = mutableSetOf<String>()
                val random = Random(17)

                repeat(8) { round ->
                    val given = mutableMapOf<UInt, String>()
                    for (holder in holders) {
                        admin.setOwner(holder, (owners + null)[random.nextInt(owners.size + 1)]?.id)
                        references.remove(holder)?.let { admin.unsay(it) }
                        val said = random.nextInt(owners.size * 2)
                        if (said < owners.size) {
                            references[holder] = admin.say(holder, entities[said]).id
                            given[holder] = owners[said].key
                        }
                    }
                    val reads = admin.assetsByPath(tree.databaseId)
                    met += shapes(reads.values)
                    val effective = reads.mapValues { it.value.inEffect() }
                    val own = reads.mapValues { it.value.owner?.key }
                    val toadies = reads.mapValues { it.value.toadieOwner?.owner?.key }
                    assertEquals(
                        given,
                        reads.values.mapNotNull { asset -> asset.toadieOwner?.let { asset.id to it.owner.key } }.toMap(),
                        "round $round, Toadie gives an owner to what names an entity of its team, and to nothing else",
                    )
                    for (kind in AssetKind.entries) {
                        val ofKind = effective.ofKind(tree, kind)
                        for (key in owners.map { it.key }) {
                            val expected = ofKind.filterValues { it == key }.keys
                            assertEquals(expected, admin.paths(tree, kind, "owner=$key"), "round $round, $kind, list, owner=$key")
                            assertEquals(expected, admin.asked(tree, kind, "x.owner = '$key'"), "round $round, $kind, query, owner=$key")
                        }
                        val unowned = ofKind.filterValues { it == null }.keys
                        assertEquals(unowned, admin.paths(tree, kind, "unowned=true"), "round $round, $kind, unowned")
                        assertEquals(unowned, admin.asked(tree, kind, "x.owner IS NULL"), "round $round, $kind, query, no owner")
                        val pair = owners.take(2).map { it.key }
                        assertEquals(
                            ofKind.filterValues { it in pair }.keys,
                            admin.paths(tree, kind, pair.joinToString("&") { "owner=$it" }),
                            "round $round, $kind, any of two",
                        )
                        val parts = owners.map { admin.paths(tree, kind, "owner=${it.key}") } + listOf(unowned)
                        assertEquals(ofKind.keys, parts.flatten().toSet(), "round $round, $kind, nothing is left out")
                        assertEquals(ofKind.size, parts.sumOf { it.size }, "round $round, $kind, nothing is in two answers")
                        if (kind == AssetKind.COLUMN) continue
                        for ((property, read) in listOf("ownOwner" to own, "toadieOwner" to toadies)) {
                            val ofProperty = read.filterKeys { tree.assets.getValue(it).kind == kind }
                            for (key in owners.map { it.key }) {
                                assertEquals(
                                    ofProperty.filterValues { it == key }.keys,
                                    admin.asked(tree, kind, "x.$property = '$key'"),
                                    "round $round, $kind, query, $property=$key",
                                )
                            }
                            assertEquals(
                                ofProperty.filterValues { it == null }.keys,
                                admin.asked(tree, kind, "x.$property IS NULL"),
                                "round $round, $kind, query, no $property",
                            )
                        }
                    }
                    for (level in listOf(GraphLevel.SCHEMA, GraphLevel.TABLE)) {
                        val kind = if (level == GraphLevel.SCHEMA) AssetKind.SCHEMA else AssetKind.TABLE
                        val byId = tree.assets.values.associate { it.id to it.path }
                        val all = admin.graph(tree, level, "")
                        assertEquals(
                            all.nodes.associate { byId.getValue(it.id) to it.owner?.key },
                            effective.ofKind(tree, kind),
                            "round $round, $level, a node says the owner in effect",
                        )
                        for (key in owners.map { it.key }) {
                            assertEquals(
                                effective.ofKind(tree, kind).filterValues { it == key }.keys,
                                admin.graph(tree, level, "owner=$key").nodes.map { byId.getValue(it.id) }.toSet(),
                                "round $round, $level, graph, owner=$key",
                            )
                        }
                        assertEquals(
                            effective.ofKind(tree, kind).filterValues { it == null }.keys,
                            admin.graph(tree, level, "unowned=true").nodes.map { byId.getValue(it.id) }.toSet(),
                            "round $round, $level, graph, unowned",
                        )
                    }
                }
                assertEquals(setOf("two that differ", "Toadie's alone", "from above by hand", "from above by Toadie", "nobody"), met)
            }
        }

    // --- Toadie's owner --------------------------------------------------------------------------------------------------------------

    @Test
    fun `the owner that Toadie gives is found by owner and unowned as a hand-set one is, and columns by their table's`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val space = entity("space", payments)
            toadieSays(payments, space)
            val paid = admin.tiedOwner(payments)
            val hand = admin.createOwner()
            val tree = admin.tree()
            admin.say(tree.id("public"), space)
            admin.setOwner(tree.id("public", "orders"), hand.id)
            val public = setOf(tree.path("public", "customers"), tree.path("public", "order_totals"))
            val archive = setOf("customers", "orders", "order_totals").map { tree.path("archive", it) }.toSet()

            assertEquals(public, admin.paths(tree, AssetKind.TABLE, "owner=${paid.key}"))
            assertEquals(setOf(tree.path("public", "orders")), admin.paths(tree, AssetKind.TABLE, "owner=${hand.key}"))
            assertEquals(public + tree.path("public", "orders"), admin.paths(tree, AssetKind.TABLE, "owner=${paid.key}&owner=${hand.key}"))
            assertEquals(archive, admin.paths(tree, AssetKind.TABLE, "unowned=true"))
            assertEquals(setOf(tree.path("public")), admin.paths(tree, AssetKind.SCHEMA, "owner=${paid.key}"))
            assertEquals(setOf(tree.path("archive")), admin.paths(tree, AssetKind.SCHEMA, "unowned=true"))
            assertEquals(setOf(tree.db), admin.paths(tree, AssetKind.DATABASE, "unowned=true"), "a schema's is below the database")
            val columns = admin.paths(tree, AssetKind.COLUMN, "owner=${paid.key}")
            assertEquals(public, columns.map { it.substringBeforeLast('.') }.toSet())
            assertEquals(8L, admin.listed(tree, AssetKind.COLUMN, "unowned=true").total, "every column of archive")
        }
    }

    // --- The query language -----------------------------------------------------------------------------------------------------------

    @Test
    fun `owner and ownOwner in a query, with null, negation, the operators of text and a key that does not exist`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val onDatabase = admin.createOwner()
        val onTable = admin.createOwner()
        admin.setOwner(tree.id(), onDatabase.id)
        admin.setOwner(tree.id("public", "orders"), onTable.id)
        val orders = tree.path("public", "orders")
        val others = setOf("public.customers", "public.order_totals", "archive.customers", "archive.orders", "archive.order_totals")
            .map { "${tree.db}.$it" }.toSet()

        assertEquals(setOf(orders), admin.asked(tree, AssetKind.TABLE, "x.owner = '${onTable.key}'"))
        assertEquals(others, admin.asked(tree, AssetKind.TABLE, "x.owner = '${onDatabase.key}'"))
        assertEquals(setOf(orders), admin.asked(tree, AssetKind.TABLE, "x.ownOwner = '${onTable.key}'"))
        val ownedByDatabase = admin.asked(tree, AssetKind.TABLE, "x.ownOwner = '${onDatabase.key}'")
        assertEquals(emptySet(), ownedByDatabase, "the database's is not the table's own")
        assertEquals(others, admin.asked(tree, AssetKind.TABLE, "x.ownOwner IS NULL"))
        assertEquals(emptySet(), admin.asked(tree, AssetKind.TABLE, "x.owner IS NULL"), "the database answers for all of them")
        assertEquals(others, admin.asked(tree, AssetKind.TABLE, "NOT x.owner = '${onTable.key}'"))
        assertEquals(setOf(orders), admin.asked(tree, AssetKind.TABLE, "x.owner <> '${onDatabase.key}'"))
        assertEquals(
            others + orders,
            admin.asked(tree, AssetKind.TABLE, "x.owner IN ['${onTable.key}', '${onDatabase.key}']"),
        )
        val prefix = onTable.key.take(8)
        assertEquals(setOf(orders), admin.asked(tree, AssetKind.TABLE, "x.owner STARTS WITH '$prefix' AND x.owner = '${onTable.key}'"))
        assertEquals(
            setOf("orders.id", "orders.customer_id", "orders.total").map { tree.path("public", it) }.toSet(),
            admin.asked(tree, AssetKind.COLUMN, "x.owner = '${onTable.key}'"),
            "a column has its table's owner",
        )
        assertEquals(emptySet(), admin.asked(tree, AssetKind.COLUMN, "x.owner IS NULL"))
        assertEquals(setOf(tree.db), admin.asked(tree, AssetKind.DATABASE, "x.ownOwner = '${onDatabase.key}'"))
        assertEquals(setOf(tree.path("public"), tree.path("archive")), admin.asked(tree, AssetKind.SCHEMA, "x.owner = '${onDatabase.key}'"))

        val refused = admin.refusedQuery("MATCH (t:Table) WHERE t.owner = 'no-such-owner' RETURN t")
        assertEquals(QueryCode.UNKNOWN_VALUE.name, refused.diagnostics.single().code)
        assertContains(refused.diagnostics.single().message, "There is no owner 'no-such-owner'")
        assertEquals(
            QueryCode.UNKNOWN_PROPERTY.name,
            admin.refusedQuery("MATCH (c:Column) WHERE c.ownOwner IS NULL RETURN c").diagnostics.single().code,
            "a column has none of its own",
        )
        assertTrue(admin.checkQuery("MATCH (a:Table|Column) WHERE a.ownOwner IS NULL RETURN a").valid)
    }

    @Test
    fun `a table without an owner is in no comparison, negated or not, only in IS NULL`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val onArchive = admin.createOwner()
        val onTable = admin.createOwner()
        admin.setOwner(tree.id("archive"), onArchive.id)
        admin.setOwner(tree.id("public", "orders"), onTable.id)
        val archive = setOf("customers", "orders", "order_totals").map { tree.path("archive", it) }.toSet()
        val orders = tree.path("public", "orders")
        val nobodys = setOf(tree.path("public", "customers"), tree.path("public", "order_totals"))
        suspend fun asked(condition: String) = admin.asked(tree, AssetKind.TABLE, condition)

        assertEquals(archive, asked("x.owner <> '${onTable.key}'"))
        assertEquals(archive, asked("NOT x.owner = '${onTable.key}'"))
        assertEquals(archive, asked("NOT x.owner IN ['${onTable.key}']"))
        assertEquals(archive + nobodys, asked("(x.owner <> '${onTable.key}' OR x.owner IS NULL)"))
        assertEquals(nobodys, asked("x.owner IS NULL"))
        assertEquals(nobodys, admin.paths(tree, AssetKind.TABLE, "unowned=true"))
        assertEquals(archive + orders, asked("x.owner IS NOT NULL"))
        assertEquals(archive + orders, asked("x.owner >= 'a'"), "a range may start at a key nobody has")
    }

    @Test
    fun `what left its database is found by its owner, and its columns by its table's`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val onSchema = admin.createOwner()
        val onTable = admin.createOwner()
        admin.setOwner(tree.id("public"), onSchema.id)
        admin.setOwner(tree.id("public", "orders"), onTable.id)
        val gone = setOf(tree.path("public", "orders"))

        val left = shopSchema().let { it.copy(tables = it.tables.filter { table -> table.name == "customers" }) }
        admin.importSchemas(tree.databaseId, left, complete = true)

        assertEquals(gone, admin.paths(tree, AssetKind.TABLE, "state=REMOVED&owner=${onTable.key}"))
        assertEquals(
            setOf(tree.path("public", "order_totals")),
            admin.paths(tree, AssetKind.TABLE, "state=REMOVED&owner=${onSchema.key}"),
        )
        assertEquals(3L, admin.listed(tree, AssetKind.COLUMN, "state=REMOVED&owner=${onTable.key}").total)
        assertEquals(emptySet(), admin.paths(tree, AssetKind.TABLE, "owner=${onTable.key}"), "it is no longer active")
        assertEquals(
            setOf("customers", "orders", "order_totals").map { tree.path("archive", it) }.toSet(),
            admin.paths(tree, AssetKind.TABLE, "state=REMOVED&unowned=true"),
        )
    }

    @Test
    fun `a deleted owner's key is a typo in a query like a deleted classification's`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val owner = admin.createOwner()
        assertTrue(admin.checkQuery("MATCH (t:Table) WHERE t.owner = '${owner.key}' RETURN t").valid)

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${owner.id}").status)

        assertContains(
            admin.checkQuery("MATCH (t:Table) WHERE t.owner = '${owner.key}' RETURN t").diagnostics.single().message,
            "There is no owner '${owner.key}'",
        )
    }

    // --- The graph --------------------------------------------------------------------------------------------------------------------

    @Test
    fun `a graph node says the owner in effect, a column its table's, and nothing when there is none`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val onSchema = admin.createOwner()
        val onTable = admin.createOwner()
        admin.setOwner(tree.id("public"), onSchema.id)
        admin.setOwner(tree.id("public", "orders"), onTable.id)
        val byName = admin.graph(tree, GraphLevel.TABLE, "").nodes.associateBy { "${it.schemaName}.${it.name}" }

        assertEquals(onTable.key, byName.getValue("public.orders").owner?.key)
        assertEquals(onSchema.key, byName.getValue("public.customers").owner?.key)
        assertNull(byName.getValue("archive.customers").owner)
        val columns = admin.get("/api/v1/graph?level=COLUMN&focusId=${tree.id("public", "orders")}").body<GraphResponse>().nodes
        val ofOrders = columns.filter { it.tableName == "orders" && it.schemaName == "public" }
        assertEquals(setOf(onTable.key), ofOrders.map { it.owner?.key }.toSet())
    }

    // --- Bulk -------------------------------------------------------------------------------------------------------------------------

    private suspend fun HttpClient.bulk(request: AssetBulkMetadataRequest) = postJson("/api/v1/assets/metadata", request)

    @Test
    fun `a bulk update sets an owner on tables and schemas, clears it, and keeps it when it says nothing of it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val owner = admin.createOwner()
        val other = admin.createOwner()
        val customers = tree.id("public", "customers")
        val orders = tree.id("public", "orders")
        val schema = tree.id("archive")

        val set = admin.bulk(AssetBulkMetadataRequest(listOf(customers, orders, schema), ownerId = owner.id))

        assertEquals(HttpStatusCode.OK, set.status, set.bodyAsText())
        assertEquals("""{"changed":3,"unchanged":0}""", set.bodyAsText())
        for (id in listOf(customers, orders, schema)) assertEquals(owner.key, admin.assetDetail(id).asset.owner?.key)
        assertEquals(owner.key, admin.assetEvents(orders).first().params["owner.to"])
        assertEquals(3L, admin.owner(owner.id).assetCount)

        val again = admin.bulk(AssetBulkMetadataRequest(listOf(customers, orders), ownerId = owner.id))
        assertEquals("""{"changed":0,"unchanged":2}""", again.bodyAsText())
        val silent = admin.bulk(AssetBulkMetadataRequest(listOf(customers), origin = null))
        assertEquals("""{"changed":0,"unchanged":1}""", silent.bodyAsText())
        assertEquals(owner.key, admin.assetDetail(customers).asset.owner?.key, "absent leaves the owner alone")

        val replaced = admin.bulk(AssetBulkMetadataRequest(listOf(orders), ownerId = other.id))
        assertEquals("""{"changed":1,"unchanged":0}""", replaced.bodyAsText())
        assertEquals(owner.key to other.key, admin.assetEvents(orders).first().let { it.params["owner.from"] to it.params["owner.to"] })

        val cleared = admin.bulk(AssetBulkMetadataRequest(listOf(customers, orders, schema, tree.id("public")), clearOwner = true))
        assertEquals("""{"changed":3,"unchanged":1}""", cleared.bodyAsText())
        for (id in listOf(customers, orders, schema)) assertNull(admin.assetDetail(id).asset.owner)
        assertEquals(0L, admin.owner(owner.id).assetCount)
    }

    @Test
    fun `an owner with a clearing, an unknown owner and a column are refused, and a refusal changes nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tree = admin.tree()
        val owner = admin.createOwner()
        val orders = tree.id("public", "orders")
        val column = tree.id("public", "orders", "total")
        val before = admin.assetDetail(orders).asset.revision

        val both = admin.bulk(AssetBulkMetadataRequest(listOf(orders), ownerId = owner.id, clearOwner = true))
        assertEquals(HttpStatusCode.BadRequest, both.status)
        assertEquals("ownerId and clearOwner cannot both be given", both.body<ProblemDetail>().detail)

        val unknown = admin.bulk(AssetBulkMetadataRequest(listOf(orders), ownerId = owner.id + 999_999u))
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
        assertEquals("Unknown owner: ${owner.id + 999_999u}", unknown.body<ProblemDetail>().detail)

        val onColumn = admin.bulk(AssetBulkMetadataRequest(listOf(orders, column), ownerId = owner.id))
        assertEquals(HttpStatusCode.BadRequest, onColumn.status)
        assertEquals("A column has no owner of its own", onColumn.body<ProblemDetail>().detail)
        assertNull(admin.assetDetail(orders).asset.owner, "all or none")
        assertEquals(before, admin.assetDetail(orders).asset.revision)

        val clearing = admin.bulk(AssetBulkMetadataRequest(listOf(column), clearOwner = true))
        assertEquals(HttpStatusCode.OK, clearing.status, clearing.bodyAsText())
        assertEquals("""{"changed":0,"unchanged":1}""", clearing.bodyAsText())
    }

    // --- The overview -----------------------------------------------------------------------------------------------------------------

    private suspend fun HttpClient.overview(): OverviewResponse = get("/api/v1/overview").body()

    @Test
    fun `the overview counts the active tables that have an owner in effect, however far above it is`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val before = admin.overview()
        val tree = admin.tree()
        val owner = admin.createOwner()
        assertEquals(before.ownedTables, admin.overview().ownedTables, "a database nobody answers for adds none")

        admin.setOwner(tree.id("public"), owner.id)
        assertEquals(before.ownedTables + 3, admin.overview().ownedTables, "the three tables of the schema")

        admin.setOwner(tree.id("public", "orders"), admin.createOwner().id)
        assertEquals(before.ownedTables + 3, admin.overview().ownedTables, "a table's own owner replaces, it does not add")

        admin.setOwner(tree.id(), owner.id)
        assertEquals(before.ownedTables + 6, admin.overview().ownedTables, "the database's owner reaches the other schema")
    }

    @Test
    fun `an owner on a table that is gone from its database is not counted among the tables there are`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addDatabase()
        admin.importSchemas(created.id, shopSchema(), complete = true)
        val owner = admin.createOwner()
        admin.setOwner(admin.assetAt(created.id, "${created.name}.public.order_totals").id, owner.id)
        val before = admin.overview().ownedTables

        admin.importSchemas(created.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

        assertEquals(before - 1, admin.overview().ownedTables)
    }

    private suspend fun HttpClient.owner(id: UInt): OwnerResponse = get("/api/v1/owners/$id").body()
}
