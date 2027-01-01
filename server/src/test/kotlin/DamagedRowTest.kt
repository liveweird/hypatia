package ch.nokillswit

import ch.nokillswit.catalog.AssetEventResponse
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.GraphResponse
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LineagePathsResponse
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.OverviewResponse
import ch.nokillswit.catalog.TableType
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.query.QueryRequest
import ch.nokillswit.query.QueryVisibility
import ch.nokillswit.query.SavedQueryPage
import ch.nokillswit.query.SavedQueryRequest
import ch.nokillswit.savedfilters.FilterParam
import ch.nokillswit.savedfilters.FilterView
import ch.nokillswit.savedfilters.FilterVisibility
import ch.nokillswit.savedfilters.SavedFilterPage
import ch.nokillswit.savedfilters.SavedFilterRequest
import ch.nokillswit.savedfilters.SavedFilterResponse
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.sync.SyncRunResponse
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * A row somebody wrote past the application, with a name that is none of ours in a column that is a closed vocabulary without a
 * CHECK (`.claude/docs/persistence.md` "A damaged row"). One such row stops nothing it was not asked about: every answer is what it
 * is without that row, its totals count what its pages list, and the log says which row it was and never what it held. Each column
 * that can be damaged is damaged here with SQL, as a person with a console would.
 */
class DamagedRowTest {
    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp()
        startApplication()
    }

    /** Text that must never reach a log or an answer: every damaged column holds it. */
    private val leaked = "LEAKED"

    private suspend fun HttpClient.databases(tag: String, page: Int = 1, pageSize: Int = 100): DatabasePage =
        ok("/api/v1/databases?q=$tag&page=$page&pageSize=$pageSize").body()

    private suspend fun HttpClient.overview(): OverviewResponse = ok("/api/v1/overview").body()

    private suspend fun HttpClient.graph(query: String): GraphResponse = ok("/api/v1/graph?$query").body()

    private suspend fun HttpClient.query(text: String, pageSize: Int = 100): AssetPage {
        val response = postJson("/api/v1/query", QueryRequest(text, 1, pageSize))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText().take(300))
        return response.body()
    }

    /** What the catalog shows of the two databases, in numbers: one reading, so that before, during and after compare as a whole. */
    private data class Seen(
        val databases: Int,
        val databaseAssets: Int,
        val tables: Int,
        val columns: Int,
        val linksOfAmount: Int,
        val nodes: Int,
        val edges: Int,
        val foundTables: Int,
        val foundDerived: Int,
    )

    private suspend fun Shops.seen(): Seen {
        val graph = client.graph("level=TABLE&q=$tag")
        assertEquals(graph.nodes.size, graph.total, "the graph says how many nodes there are as it shows them")
        return Seen(
            databases = client.databases(tag).total.toInt(),
            databaseAssets = client.assets("DATABASE", tag).total.toInt(),
            tables = client.assets("TABLE", tag).total.toInt(),
            columns = client.assets("COLUMN", tag).total.toInt(),
            linksOfAmount = client.linksOf(goodAmount.id).items.size,
            nodes = graph.nodes.size,
            edges = graph.edges.size,
            foundTables = client.query("MATCH (t:Table) WHERE t.name CONTAINS '$tag' RETURN t").total.toInt(),
            foundDerived = client.query("MATCH (x:Column)-[:DERIVED_FROM]->(y:Column) WHERE y.name = 'amount_$tag' RETURN x").total.toInt(),
        )
    }

    private val everything = Seen(2, 2, 4, 2, 1, 4, 3, 4, 1)
    private val withoutBad = Seen(1, 1, 2, 1, 0, 2, 1, 2, 0)

    private fun assertNoLeak(logs: LogCapture) {
        assertFalse(leaked in logs.text(), "a log never holds what a damaged column held: ${logs.text()}")
    }

    /** Everything that reads the catalog, asked about [s] while its database [Shops.bad] is damaged. */
    private suspend fun ApplicationTestBuilder.assertBadIsLeftOut(s: Shops, overviewBefore: OverviewResponse) {
        val client = s.client
        assertEquals(withoutBad, s.seen())

        // The list of databases and its pages.
        assertEquals(listOf(s.good.id), client.databases(s.tag).items.map { it.id })
        assertEquals(1, client.databases(s.tag, page = 1, pageSize = 1).items.size)
        assertEquals(0, client.databases(s.tag, page = 2, pageSize = 1).items.size)
        assertEquals(HttpStatusCode.OK, client.get("/api/v1/databases/${s.good.id}").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/databases/${s.bad.id}").status)

        // A search, whose pages add up to its total.
        for (kind in listOf("TABLE", "COLUMN", "DATABASE")) {
            val all = client.assets(kind, s.tag)
            assertTrue(all.items.all { it.databaseId == s.good.id }, "$kind: ${all.items.map { it.path }}")
            var listed = 0
            while (client.assets(kind, s.tag, listed + 1, pageSize = 1).items.isNotEmpty()) listed++
            assertEquals(all.total.toInt(), listed, "$kind: the total is the number of rows the pages give")
        }

        // An asset page, its links and what it counts.
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/assets/${s.badOrders.id}").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/assets/${s.badAmount.id}/links").status)
        assertEquals(0, client.detail(s.goodAmount.id).linkCounts.let { it.derivedFrom + it.feeds + it.references + it.referencedBy })

        // The graph around an asset that is there, and around one that is not.
        assertEquals(listOf(s.goodAmount.id), client.graph("level=COLUMN&focusId=${s.goodAmount.id}&depth=3").nodes.map { it.id })
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/graph?level=TABLE&focusId=${s.badOrders.id}").status)

        // Lineage leaves it out too: no flow into the database, and nothing counted.
        val lineage = client.ok("/api/v1/lineage?focusId=${s.goodAmount.id}").body<LineageResponse>()
        assertEquals(listOf(Triple(s.goodAmount.tableId, 0, 0)), lineage.tables.map { Triple(it.id, it.derivedFrom, it.feeds) })
        assertTrue(lineage.flows.isEmpty() && lineage.links.isEmpty())
        assertEquals(1, lineage.total, "the walk does not reach into the damaged database")
        assertFalse(lineage.truncated)
        val table = s.goodAmount.tableId
        assertEquals(lineage, client.ok("/api/v1/lineage?focusId=$table&upstreamOfId=$table&downstreamOfId=$table").body())
        // The healthy database's only lineage crosses into the damaged one, so its overview has nothing to say.
        val overview = client.ok("/api/v1/lineage?databaseId=${s.good.id}").body<LineageResponse>()
        val none = LineageResponse(
            null, emptyList(), emptyList(), emptyList(), 0, truncated = false, linksTruncated = false,
            emptyList(), emptyList(), classificationsTruncated = false,
        )
        assertEquals(none, overview)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/lineage?focusId=${s.badOrders.id}").status)
        // So does the list of paths: the damaged database has none, and neither end can be in it.
        for (query in listOf("databaseId=${s.bad.id}", "databaseId=${s.good.id}", "fromId=${s.goodAmount.id}&level=COLUMN")) {
            val paths = client.ok("/api/v1/lineage/paths?$query").body<LineagePathsResponse>()
            assertEquals(emptyList(), paths.paths, query)
            assertFalse(paths.truncated, query)
        }
        for (query in listOf("fromId=${s.badOrders.id}", "toId=${s.badAmount.id}&level=COLUMN")) {
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/lineage/paths?$query").status, query)
        }

        // The overview counts what is there.
        val after = client.overview()
        assertEquals(1, overviewBefore.databases - after.databases)
        assertEquals(1, overviewBefore.counts.schemas - after.counts.schemas)
        assertEquals(2, overviewBefore.counts.tables - after.counts.tables)
        assertEquals(5, overviewBefore.counts.columns - after.counts.columns)
        assertEquals(1, overviewBefore.references - after.references)
        assertEquals(1, overviewBefore.lineage - after.lineage)

        // An agent reads the same.
        withMcpAgent(IntegrationScope.READ) { agent ->
            val tables = agent.call("search_assets", mcpArgs("kind" to "TABLE", "q" to s.tag))
            assertFalse(tables.isError, tables.message)
            assertEquals(2, tables.int("total"))
            assertTrue(tables.items.all { it["path"]!!.jsonPrimitive.content.startsWith("${s.good.name}.") })
            assertFalse(agent.call("list_databases", mcpArgs("pageSize" to 100)).isError)
            assertFalse(agent.call("list_classifications").isError)
            val found = agent.call("run_query", mcpArgs("query" to "MATCH (t:Table) WHERE t.name CONTAINS '${s.tag}' RETURN t"))
            assertEquals(2, found.int("total"), found.message)
            val good = agent.call("get_asset", mcpArgs("path" to s.goodAmount.path))
            assertFalse(good.isError, good.message)
            assertFalse("links" in good.data, "the link to the left-out database is not shown: ${good.data}")
            agent.call("get_asset", mcpArgs("path" to s.badOrders.path)).assertFailed("NOT_FOUND")
        }

        // Nothing is made of it here, and the answer says why.
        val put = client.putJson("/api/v1/databases/${s.bad.id}", DatabaseRequest(s.bad.name, DatabaseEngine.POSTGRESQL, null))
        assertEquals(HttpStatusCode.Conflict, put.status, put.bodyAsText())
    }

    private suspend fun ApplicationTestBuilder.damagedDatabase(breakage: String, column: String) {
        enabled()
        val s = shops()
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            val before = s.client.overview()
            assertEquals(everything, s.seen())
            DamagedRows.forget()
            damage("databases", breakage, s.bad.id)
            try {
                assertBadIsLeftOut(s, before)
                // Once, with its id, whatever the number of requests that met it.
                val told = logs.events.map { it.formattedMessage }.filter { "Database ${s.bad.id} " in it }
                assertEquals(listOf("Database ${s.bad.id} is left out: its $column was damaged outside the app"), told)
                assertNoLeak(logs)
            } finally {
                damage("databases", "engine = 'POSTGRESQL', tls = NULL", s.bad.id)
            }
            assertEquals(everything, s.seen(), "mended, it is there again with everything it had")
            assertEquals(s.bad.id, s.client.databases(s.tag).items.single { it.id == s.bad.id }.id)
        } finally {
            logs.detach()
            s.drop()
        }
    }

    @Test
    fun `a database whose engine was overwritten is left out of every answer, told once, and the rest is as it was`() = testApplication {
        damagedDatabase("engine = '${leaked}_ENGINE'", "engine")
    }

    @Test
    fun `a database whose TLS mode was overwritten is left out of every answer, told once, and the rest is as it was`() = testApplication {
        damagedDatabase("tls = '${leaked}_TLS'", "tls")
    }

    @Test
    fun `a damaged database can still be deleted, which is the way out for somebody without a console`() = testApplication {
        enabled()
        val s = shops()
        try {
            damage("databases", "engine = '${leaked}_ENGINE'", s.bad.id)
            val deleted = s.client.delete("/api/v1/databases/${s.bad.id}")
            assertEquals(HttpStatusCode.NoContent, deleted.status, deleted.bodyAsText())
            assertEquals(Seen(1, 1, 2, 1, 0, 2, 1, 2, 0), s.seen())
        } finally {
            s.drop()
        }
    }

    @Test
    fun `an origin, a table type, a transformation, a category and a key kind nobody knows are read as none, the row stays`() =
        testApplication {
            enabled()
            val s = shops()
            val client = s.client
            val logs = LogCapture(DamagedRows::class.java.name)
            val classification = client.addClassification()
            try {
                val orders = client.orders(s)
                assertEquals(listOf(LinkTransformation.COPY), client.linksOf(s.goodAmount.id).items.map { it.transformation })
                assertEquals(TableType.TABLE, client.detail(orders.id).asset.tableType)
                assertEquals(listOf(KeyKind.PRIMARY_KEY), client.detail(orders.id).keys.map { it.kind })
                client.annotateAsset(
                    s.goodAmount,
                    description = "What was paid",
                    origin = DataOrigin.MANUAL_INPUT,
                    classificationIds = listOf(classification.id),
                )
                val link = s.across.id
                val key = suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("SELECT id FROM table_keys WHERE table_id = ").bind(orders.id).rows { it.id("id") }.single()
                }
                DamagedRows.forget()
                damage("assets", "origin = '${leaked}_ORIGIN'", s.goodAmount.id)
                damage("assets", "table_type = '${leaked}_TYPE'", orders.id)
                damage("asset_links", "transformation = '${leaked}_TRANS'", link)
                damage("classifications", "category = '${leaked}_CAT'", classification.id)
                damage("table_keys", "kind = '${leaked}_KEY'", key)

                // Read twice: what is read as none is the same both times, and told once.
                repeat(2) {
                    val column = client.detail(s.goodAmount.id).asset
                    assertNull(column.origin)
                    assertEquals("What was paid", column.description)
                    assertTrue(column.classifications.isEmpty(), "the classification that cannot be told is left out of the page")
                    val table = client.detail(orders.id)
                    assertNull(table.asset.tableType)
                    assertEquals(emptyList(), table.keys, "the table had one key, and it cannot be told")
                    assertEquals(listOf(null), client.linksOf(s.goodAmount.id).items.map { it.transformation }, "the link is still there")
                    assertEquals(4L, client.assets("TABLE", s.tag).total)
                    val lineage = client.ok("/api/v1/lineage?focusId=${s.goodAmount.id}").body<LineageResponse>()
                    assertTrue(lineage.links.any { s.goodAmount.id == it.fromId || s.goodAmount.id == it.toId }, "the column is listed")
                    assertEquals(emptyList(), lineage.classifications, "lineage leaves it out, with its marks")
                    assertFalse(lineage.classificationsTruncated)
                }
                assertTrue(client.ok("/api/v1/classifications").bodyAsText().let { classification.key !in it })
                assertTrue(client.overview().classifications.none { it.classification.id == classification.id })
                assertEquals(1, client.assets("COLUMN", s.tag).items.count { it.databaseId == s.good.id && it.origin == null })
                withMcpAgent(IntegrationScope.READ) { agent ->
                    val asset = agent.call("get_asset", mcpArgs("path" to s.goodAmount.path))
                    assertFalse(asset.isError, asset.message)
                    assertNull(asset.text("origin"))
                    assertFalse(agent.call("list_classifications").isError)
                }

                val told = logs.events.map { it.formattedMessage }
                for (line in listOf(
                    "Asset ${s.goodAmount.id} is read without its origin: it was damaged outside the app",
                    "Asset ${orders.id} is read without its table_type: it was damaged outside the app",
                    "Link $link is read without its transformation: it was damaged outside the app",
                    "Classification ${classification.id} is left out: its category was damaged outside the app",
                    "Table key $key is left out: its kind was damaged outside the app",
                )) {
                    assertEquals(1, told.count { it == line }, "$line, once: $told")
                }
                assertNoLeak(logs)

                // An edit that does not touch the origin does not write it, and one that does mends it.
                val current = client.detail(s.goodAmount.id).asset
                val edit = client.putJson(
                    "/api/v1/assets/${s.goodAmount.id}/metadata",
                    AssetMetadataRequest("What was paid, again", null, null, emptyList(), current.revision, null),
                )
                assertEquals(HttpStatusCode.NoContent, edit.status, edit.bodyAsText())
                assertEquals("${leaked}_ORIGIN", stored("assets", "origin", s.goodAmount.id))
                client.annotateAsset(s.goodAmount, description = "What was paid, again", origin = DataOrigin.CALCULATED)
                assertEquals("CALCULATED", stored("assets", "origin", s.goodAmount.id))
                assertEquals(DataOrigin.CALCULATED, client.detail(s.goodAmount.id).asset.origin)

                // An import owns the structure, so it writes what it knows over what it could not read.
                client.importSchemas(s.good.id, schemaOf(s.tag))
                assertEquals(TableType.TABLE, client.detail(orders.id).asset.tableType)
                assertEquals("TABLE", stored("assets", "table_type", orders.id))
                assertEquals(listOf(KeyKind.PRIMARY_KEY), client.detail(orders.id).keys.map { it.kind })
            } finally {
                logs.detach()
                // The registry holds at most a hundred of them and counts this one, so it must not stay behind damaged.
                damage("classifications", "category = 'OTHER'", classification.id)
                client.delete("/api/v1/classifications/${classification.id}")
                s.drop()
            }
        }

    @Test
    fun `an event of a type nobody knows is in neither the history nor its total`() = testApplication {
        enabled()
        val s = shops()
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            val client = s.client
            client.annotateAsset(s.goodAmount, description = "one")
            client.annotateAsset(s.goodAmount, description = "two")
            val events = client.assetEvents(s.goodAmount.id)
            assertTrue(events.size >= 2)
            DamagedRows.forget()
            val victim = events.first().id
            damage("asset_events", "event_type = '${leaked}_EVENT'", victim)
            val page = client.ok("/api/v1/assets/${s.goodAmount.id}/events?pageSize=100").body<PageResponse<AssetEventResponse>>()
            assertEquals(events.size - 1, page.items.size)
            assertEquals(events.size.toLong() - 1, page.total)
            assertFalse(victim in page.items.map { it.id })
            val told = logs.events.map { it.formattedMessage }
            assertEquals(1, told.count { it == "Asset event $victim is left out: its event_type was damaged outside the app" }, "$told")
            assertNoLeak(logs)
        } finally {
            logs.detach()
            s.drop()
        }
    }

    @Test
    fun `an import run whose status nobody knows is in no list, and the databases and the overview still answer`() = testApplication {
        enabled()
        val s = shops()
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            val client = s.client
            client.importSchemas(s.good.id, schemaOf(s.tag))
            val runs = client.ok("/api/v1/databases/${s.good.id}/sync-runs?pageSize=100").body<PageResponse<SyncRunResponse>>()
            assertEquals(2, runs.items.size)
            DamagedRows.forget()
            val newest = runs.items.maxOf { it.id }
            damage("sync_runs", "status = '${leaked}_STAT'", newest)
            val after = client.ok("/api/v1/databases/${s.good.id}/sync-runs?pageSize=100").body<PageResponse<SyncRunResponse>>()
            assertEquals(listOf(runs.items.minOf { it.id }), after.items.map { it.id })
            assertEquals(1L, after.total)
            assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/databases/${s.good.id}/sync-runs/$newest").status)
            // The latest run that can be told is the one the list of databases shows.
            assertEquals(runs.items.minOf { it.id }, client.databases(s.tag).items.single { it.id == s.good.id }.lastSync?.id)
            client.overview()
            val told = logs.events.map { it.formattedMessage }
            assertEquals(1, told.count { it == "Sync run $newest is left out: its source or status was damaged outside the app" }, "$told")
            assertNoLeak(logs)
        } finally {
            logs.detach()
            s.drop()
        }
    }

    @Test
    fun `a suggestion with a name nobody knows is in no list, no total and no approval, and is told once`() = testApplication {
        enabled()
        val s = shops()
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            val client = s.client
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                val made = agent.call(
                    "annotate_assets",
                    mcpArgs(
                        "items" to listOf(
                            mapOf("path" to s.goodAmount.path, "description" to "an agent says"),
                            mapOf("path" to client.orders(s).path, "description" to "and says more"),
                        ),
                    ),
                )
                assertFalse(made.isError, made.message)
                val path = "/api/v1/suggestions?clientId=${agent.clientId}&status=PENDING&sort=id&pageSize=100"
                val waiting = client.ok(path).body<SuggestionPage>()
                assertEquals(2, waiting.items.size)
                DamagedRows.forget()
                val victim = waiting.items.first().id
                damage("suggestions", "kind = '${leaked}_KIND'", victim)
                val after = client.ok(path).body<SuggestionPage>()
                assertEquals(listOf(waiting.items.last().id), after.items.map { it.id })
                assertEquals(1L, after.total)
                val listed = agent.call("list_suggestions")
                assertFalse(listed.isError, listed.message)
                assertEquals(1, listed.items.size)
                assertFalse(agent.call("get_asset", mcpArgs("path" to s.goodAmount.path)).isError)
                val approved = client.postJson("/api/v1/suggestions/$victim/approve", SuggestionApproveOneRequest())
                assertEquals(HttpStatusCode.NotFound, approved.status, approved.bodyAsText())
                // The agent says it again: what it said before is replaced, and nothing stops it.
                val saysAgain = mapOf("path" to s.goodAmount.path, "description" to "an agent says")
                val again = agent.call("annotate_assets", mcpArgs("items" to listOf(saysAgain)))
                assertFalse(again.isError, again.message)
                val told = logs.events.map { it.formattedMessage }
                assertEquals(1, told.count { it == "Suggestion $victim is left out: its content was damaged outside the app" }, "$told")
                assertNoLeak(logs)
            }
        } finally {
            logs.detach()
            s.drop()
        }
    }

    @Test
    fun `a saved query whose visibility nobody knows is private to its creator`() = testApplication {
        enabled()
        val creator = catalogAdminAndId()
        val other = catalogUser()
        val logs = LogCapture(DamagedRows::class.java.name)
        val name = freshName("dmg-query")
        val request = SavedQueryRequest(name, QueryVisibility.PUBLIC, "MATCH (t:Table) RETURN t")
        val created = creator.first.postJson("/api/v1/saved-queries", request)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val id = created.headers["Location"]!!.substringAfterLast('/').toUInt()
        try {
            DamagedRows.forget()
            damage("saved_queries", "visibility = '${leaked}_VIS'", id)
            val seenByCreator = creator.first.ok("/api/v1/saved-queries?pageSize=100").body<SavedQueryPage>().items.single { it.id == id }
            assertEquals(QueryVisibility.PRIVATE, seenByCreator.visibility)
            assertTrue(other.ok("/api/v1/saved-queries?pageSize=100").body<SavedQueryPage>().items.none { it.id == id })
            assertEquals(HttpStatusCode.NotFound, other.get("/api/v1/saved-queries/$id").status)
            val line = "Saved query $id is read without its visibility: it was damaged outside the app"
            assertEquals(1, logs.events.count { it.formattedMessage == line })
            assertNoLeak(logs)
        } finally {
            logs.detach()
            creator.first.delete("/api/v1/saved-queries/$id")
        }
    }

    /** A PUBLIC saved filter of Tables by [creator], damaged by [set], with the log watched; it is deleted afterwards. */
    private suspend fun ApplicationTestBuilder.damagedFilter(
        set: String,
        then: suspend (creator: HttpClient, other: HttpClient, id: UInt, logs: LogCapture) -> Unit,
    ) {
        enabled()
        val creator = catalogUser()
        val other = catalogUser()
        val request = SavedFilterRequest(
            freshName("dmg-filter"),
            FilterVisibility.PUBLIC,
            FilterView.TABLES,
            listOf(FilterParam("q", "email")),
        )
        val created = creator.postJson("/api/v1/saved-filters", request)
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val id = created.body<SavedFilterResponse>().id
        val logs = LogCapture(DamagedRows::class.java.name)
        try {
            DamagedRows.forget()
            damage("saved_filters", set, id)
            then(creator, other, id, logs)
            assertNoLeak(logs)
        } finally {
            logs.detach()
            // The row whose page nobody knows is not found, so it is put out of the way with SQL.
            damage("saved_filters", "marked_as_deleted = TRUE", id)
        }
    }

    private suspend fun HttpClient.savedFilters(): List<SavedFilterResponse> =
        ok("/api/v1/saved-filters?view=TABLES&pageSize=100&sort=-id").body<SavedFilterPage>().items

    @Test
    fun `a saved filter whose visibility nobody knows is private to its creator`() = testApplication {
        damagedFilter("visibility = '${leaked}_VIS'") { creator, other, id, logs ->
            assertEquals(FilterVisibility.PRIVATE, creator.savedFilters().single { it.id == id }.visibility)
            assertTrue(other.savedFilters().none { it.id == id })
            assertEquals(HttpStatusCode.NotFound, other.get("/api/v1/saved-filters/$id").status)
            val line = "Saved filter $id is read without its visibility: it was damaged outside the app"
            assertEquals(1, logs.events.count { it.formattedMessage == line })
        }
    }

    @Test
    fun `a saved filter whose page nobody knows is not there for anybody, its creator included`() = testApplication {
        damagedFilter("view = '${leaked}_VIEW'") { creator, other, id, logs ->
            assertTrue(creator.savedFilters().none { it.id == id })
            val line = "Saved filter $id is left out: its view was damaged outside the app"
            assertEquals(1, logs.events.count { it.formattedMessage == line }, "the list, which never reads the row, names it")
            DamagedRows.forget()
            val replacement = SavedFilterRequest("again", FilterVisibility.PUBLIC, FilterView.TABLES, emptyList())
            for (client in listOf(creator, other)) {
                assertEquals(HttpStatusCode.NotFound, client.get("/api/v1/saved-filters/$id").status)
                assertEquals(HttpStatusCode.NotFound, client.putJson("/api/v1/saved-filters/$id", replacement).status)
                assertEquals(HttpStatusCode.NotFound, client.delete("/api/v1/saved-filters/$id").status)
            }
            assertEquals(2, logs.events.count { it.formattedMessage == line })
        }
    }

    @Test
    fun `saved filters whose parameters do not decode are read as having none`() = testApplication {
        damagedFilter("params = '[{${leaked}'") { creator, other, id, logs ->
            assertEquals(emptyList(), creator.savedFilters().single { it.id == id }.params)
            assertEquals(emptyList(), other.ok("/api/v1/saved-filters/$id").body<SavedFilterResponse>().params)
            val line = "Saved filter $id is read without its params: it was damaged outside the app"
            assertEquals(1, logs.events.count { it.formattedMessage == line })
        }
    }
}
