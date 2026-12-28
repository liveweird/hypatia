package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.GraphResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.MAX_GRAPH_NODES
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.MAX_SUGGESTED_GRAPH_LINES
import ch.nokillswit.suggestions.SuggestedGraphLinks
import ch.nokillswit.suggestions.SuggestedGraphLinksRequest
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedLinkAction
import ch.nokillswit.suggestions.SuggestedLinkRemoval
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionServiceKey
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The lines the graph lays over the nodes it shows for the link suggestions that wait (`POST /api/v1/graph/suggested-links`), and
 * the list a click on a line leads to (`GET /api/v1/suggestions?linkFromId=&linkToId=&linkKind=&linkAction=`). The number on a line is
 * the `total` of that list, at every level, for every kind of link and both actions: that is what is asked of every line below. The
 * lines are rolled up as the graph rolls up confirmed links, are only between the nodes asked for, count what waits in the list's own
 * sense, and say nothing of what was suggested.
 */
class SuggestedGraphLinksTest {
    /** A line as the tests state it: by the ids of its ends. */
    private data class Line(val source: UInt, val target: UInt, val kind: LinkKind, val action: SuggestedLinkAction, val count: Int)

    private class Shop(val admin: HttpClient, val database: DatabaseResponse, val key: SuggestingKey, val other: SuggestingKey) {
        suspend fun id(path: String) = admin.assetAt(database.id, "${database.name}.$path").id

        suspend fun idsOf(kind: AssetKind): List<UInt> {
            val response = admin.get("/api/v1/assets?kind=$kind&databaseId=${database.id}&pageSize=100")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body<AssetPage>().items.map { it.id }
        }

        suspend fun ask(level: GraphLevel, ids: Collection<UInt>): HttpResponse =
            admin.postJson("/api/v1/graph/suggested-links", SuggestedGraphLinksRequest(level, ids.toList()))

        suspend fun lines(level: GraphLevel, ids: Collection<UInt>): SuggestedGraphLinks {
            val response = ask(level, ids)
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body<SuggestedGraphLinks>().also { assertEquals(level, it.level) }
        }

        /** The lines at [level] between every node of that level of the database, as ids. */
        suspend fun everyLine(level: GraphLevel): Set<Line> {
            val kind = AssetKind.valueOf(level.name)
            val answer = lines(level, idsOf(kind))
            assertFalse(answer.truncated)
            val found = answer.lines.map { Line(it.sourceId, it.targetId, it.kind, it.action, it.count) }
            assertEquals(found.size, found.toSet().size, "a line is told once")
            return found.toSet()
        }

        /** The suggestions the list leads to for [line], the way the page opens it. */
        suspend fun listFor(line: Line, reverse: Boolean = false): SuggestionPage {
            val (from, to) = if (reverse) line.target to line.source else line.source to line.target
            val response = admin.get(
                "/api/v1/suggestions?linkFromId=$from&linkToId=$to&linkKind=${line.kind}&linkAction=${line.action}&pageSize=100",
            )
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        /** Every line of every level: its number is the `total` of the list it leads to (a link without a direction, either way round). */
        suspend fun assertAgreement(label: String) {
            for (level in GraphLevel.entries) {
                for (line in everyLine(level)) {
                    val page = listFor(line)
                    assertEquals(line.count.toLong(), page.total, "$label: $level $line")
                    assertEquals(line.count, page.items.size, "$label: $level $line, the rows")
                    assertTrue(page.items.all { it.kind.name == "LINK" && it.linkKind == line.kind }, "$label: only links of the kind")
                    if (line.kind == LinkKind.DUPLICATES) {
                        assertEquals(line.count.toLong(), listFor(line, reverse = true).total, "$label: $level $line, the other way round")
                    }
                }
            }
        }
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.addDatabase()
        // Two schemas of the same three tables, so that a line can run between schemas, between tables and between columns.
        admin.importSchemas(database.id, shopSchema("public"), shopSchema("archive"))
        withSuggestingKey { key -> withSuggestingKey { other -> block(Shop(admin, database, key, other)) } }
    }

    /** What the tests of the lines suggest: see [expectedColumnLines]. The note of the first link is something that must never be told. */
    private suspend fun Shop.suggestSomething(note: String = "SECRET-NOTE") {
        val person = admin.addLink(LinkKind.DERIVED_FROM, id("archive.order_totals.total"), id("archive.orders.total"))
        key.suggest(
            SuggestedLink(LinkRequest(LinkKind.REFERENCES, id("archive.orders.customer_id"), id("public.customers.id"), note = note)),
            SuggestedLink(LinkRequest(LinkKind.REFERENCES, id("archive.orders.total"), id("public.orders.total"))),
            // Named from the larger end: a link without a direction is one fact whichever end comes first.
            SuggestedLink(LinkRequest(LinkKind.DUPLICATES, id("archive.customers.email"), id("public.customers.email"))),
            SuggestedLink(LinkRequest(LinkKind.DUPLICATES, id("public.customers.name"), id("archive.customers.name"))),
            SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, id("public.order_totals"), id("archive.customers"))),
            SuggestedLink(LinkRequest(LinkKind.REFERENCES, id("public.customers.email"), id("public.customers.id"))),
            SuggestedLinkRemoval(person.id),
        )
        // The same note: two keys that say the same are no rivals, so a person can approve both at once.
        other.suggest(
                SuggestedLink(LinkRequest(LinkKind.REFERENCES, id("archive.orders.customer_id"), id("public.customers.id"), note = note)),
            )
    }

    private suspend fun Shop.line(kind: LinkKind, source: String, target: String, action: SuggestedLinkAction, count: Int): Line {
        val ends = listOf(id(source), id(target))
        val (from, to) = if (kind == LinkKind.DUPLICATES) ends.sorted() else ends
        return Line(from, to, kind, action, count)
    }

    private suspend fun Shop.expectedColumnLines() = setOf(
        line(LinkKind.REFERENCES, "archive.orders.customer_id", "public.customers.id", SuggestedLinkAction.ADD, 2),
        line(LinkKind.REFERENCES, "archive.orders.total", "public.orders.total", SuggestedLinkAction.ADD, 1),
        line(LinkKind.DUPLICATES, "archive.customers.email", "public.customers.email", SuggestedLinkAction.ADD, 1),
        line(LinkKind.DUPLICATES, "archive.customers.name", "public.customers.name", SuggestedLinkAction.ADD, 1),
        line(LinkKind.REFERENCES, "public.customers.email", "public.customers.id", SuggestedLinkAction.ADD, 1),
        line(LinkKind.DERIVED_FROM, "archive.order_totals.total", "archive.orders.total", SuggestedLinkAction.REMOVE, 1),
    )

    private suspend fun Shop.expectedTableLines() = setOf(
        line(LinkKind.REFERENCES, "archive.orders", "public.customers", SuggestedLinkAction.ADD, 2),
        line(LinkKind.REFERENCES, "archive.orders", "public.orders", SuggestedLinkAction.ADD, 1),
        line(LinkKind.DUPLICATES, "archive.customers", "public.customers", SuggestedLinkAction.ADD, 2),
        line(LinkKind.DERIVED_FROM, "public.order_totals", "archive.customers", SuggestedLinkAction.ADD, 1),
        line(LinkKind.DERIVED_FROM, "archive.order_totals", "archive.orders", SuggestedLinkAction.REMOVE, 1),
    )

    private suspend fun Shop.expectedSchemaLines() = setOf(
        line(LinkKind.REFERENCES, "archive", "public", SuggestedLinkAction.ADD, 3),
        line(LinkKind.DUPLICATES, "archive", "public", SuggestedLinkAction.ADD, 2),
        line(LinkKind.DERIVED_FROM, "public", "archive", SuggestedLinkAction.ADD, 1),
    )

    @Test
    fun `a waiting correction of a link draws no line, breaks no answer, and is found by the list of links and not by an action`() =
        testApplication {
            shop { shop ->
                val link = shop.admin.addLink(LinkKind.DERIVED_FROM, shop.id("archive.orders.total"), shop.id("public.orders.total"))
                settle()
                val id = shop.key.correct(link, "SECRET-NOTE", LinkTransformation.COPY)
                for (level in GraphLevel.entries) {
                    assertEquals(emptySet(), shop.everyLine(level), "a correction neither adds nor removes: $level")
                }

                // Beside one that does draw a line, the number is that one's alone, and so is the list the line leads to.
                shop.other.suggest(SuggestedLinkRemoval(link.id))
                val line = shop.line(
                    LinkKind.DERIVED_FROM, "archive.orders.total", "public.orders.total", SuggestedLinkAction.REMOVE, 1,
                )
                assertEquals(setOf(line), shop.everyLine(GraphLevel.COLUMN))
                shop.assertAgreement("beside a correction")

                val links = shop.admin.get("/api/v1/suggestions?linkFromId=${line.source}&linkToId=${line.target}")
                assertEquals(HttpStatusCode.OK, links.status, links.bodyAsText())
                assertEquals(2L, links.body<SuggestionPage>().total, "without an action, every suggestion about the link")
                assertTrue(links.body<SuggestionPage>().items.any { it.id == id })
            }
        }

    @Test
    fun `a line is rolled up as the graph rolls up links, and its number is the total of the list it leads to, at every level`() =
        testApplication {
            shop { shop ->
                assertEquals(emptySet(), shop.everyLine(GraphLevel.TABLE), "nothing waits yet")
                shop.suggestSomething()

                // A link between columns of one table is no line between tables, nor schemas; inside one schema none between schemas.
                assertEquals(shop.expectedColumnLines(), shop.everyLine(GraphLevel.COLUMN))
                assertEquals(shop.expectedTableLines(), shop.everyLine(GraphLevel.TABLE))
                assertEquals(shop.expectedSchemaLines(), shop.everyLine(GraphLevel.SCHEMA))
                shop.assertAgreement("everything waiting")
            }
        }

    @Test
    fun `more lines than the limit are cut, the busiest first, and the answer says so`() = testApplication {
        shop { shop ->
            shop.suggestSomething()
            val service = application.attributes[SuggestionServiceKey]
            val columns = shop.idsOf(AssetKind.COLUMN)
            val all = service.graphLinks(GraphLevel.COLUMN, columns)
            assertFalse(all.truncated)
            assertEquals(6, all.lines.size)
            assertEquals(all.lines.map { it.count }.sortedDescending(), all.lines.map { it.count }, "the busiest first")
            assertEquals(2, all.lines.first().count, "the line two keys stand behind comes first")
            for (limit in 1 until all.lines.size) {
                val cut = service.graphLinks(GraphLevel.COLUMN, columns, limit)
                assertTrue(cut.truncated, "limit $limit leaves some out")
                assertEquals(all.lines.take(limit), cut.lines, "limit $limit keeps the busiest, in the same order")
            }
            val exact = service.graphLinks(GraphLevel.COLUMN, columns, all.lines.size)
            assertFalse(exact.truncated, "as many as there are is not too many")
            assertEquals(all.lines, exact.lines)
            assertEquals(1_000, MAX_SUGGESTED_GRAPH_LINES, "the contract says 1000")
        }
    }

    @Test
    fun `only the lines between the nodes asked for, each node once, and a node that is none draws nothing`() = testApplication {
        shop { shop ->
            shop.suggestSomething()
            val archiveOrders = shop.id("archive.orders")
            val publicCustomers = shop.id("public.customers")
            val publicOrders = shop.id("public.orders")
            val both = shop.lines(GraphLevel.TABLE, listOf(archiveOrders, publicCustomers, archiveOrders)).lines
            assertEquals(
                listOf(Line(archiveOrders, publicCustomers, LinkKind.REFERENCES, SuggestedLinkAction.ADD, 2)),
                both.map { Line(it.sourceId, it.targetId, it.kind, it.action, it.count) },
                "the line to a table that is not shown is not drawn",
            )
            assertEquals(2, shop.lines(GraphLevel.TABLE, listOf(archiveOrders, publicCustomers, publicOrders)).lines.size)
            assertEquals(emptyList(), shop.lines(GraphLevel.TABLE, listOf(publicOrders)).lines, "a node alone has no line")
            assertEquals(emptyList(), shop.lines(GraphLevel.TABLE, listOf(0u, 999_999_999u)).lines, "an id that is no node is no error")
            // The ids are nodes of a level: tables asked for as schemas are no schemas, and a column is no table.
            assertEquals(emptyList(), shop.lines(GraphLevel.SCHEMA, listOf(archiveOrders, publicCustomers)).lines)
            assertEquals(emptyList(), shop.lines(GraphLevel.TABLE, shop.idsOf(AssetKind.COLUMN)).lines)
        }
    }

    @Test
    fun `a decided suggestion, a rejected one and a damaged row stop counting, and the lines follow the list`() = testApplication {
        shop { shop ->
            shop.suggestSomething()
            shop.assertAgreement("before")

            // Rejecting one of the two suggestions of one line lowers the number, and the last one takes the line away.
            val total =
                shop.listFor(shop.line(LinkKind.REFERENCES, "archive.orders.total", "public.orders.total", SuggestedLinkAction.ADD, 1))
            val rejected = shop.admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(total.items.map { it.id }, null))
            assertEquals(HttpStatusCode.OK, rejected.status, rejected.bodyAsText())
            assertEquals(
                setOf(shop.line(LinkKind.REFERENCES, "archive.orders", "public.customers", SuggestedLinkAction.ADD, 2)),
                shop.everyLine(GraphLevel.TABLE).filter { it.kind == LinkKind.REFERENCES }.toSet(),
                "the line of the rejected one is gone",
            )

            // Approving makes the link a confirmed one: the graph has it, the overlay no longer does.
            val line = shop.line(LinkKind.REFERENCES, "archive.orders.customer_id", "public.customers.id", SuggestedLinkAction.ADD, 2)
            val ids = shop.listFor(line).items.map { it.id }
            val approved = shop.admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))
            assertEquals(HttpStatusCode.OK, approved.status, approved.bodyAsText())
            assertTrue(shop.everyLine(GraphLevel.COLUMN).none { it.source == line.source && it.kind == LinkKind.REFERENCES })
            val graph = shop.admin.get("/api/v1/graph?level=TABLE&databaseId=${shop.database.id}").body<GraphResponse>()
            assertTrue(graph.edges.any { it.sourceId == shop.id("archive.orders") && it.targetId == shop.id("public.customers") })

            // A row whose link kind is none of ours is left out of the list, the counts and the lines alike.
            val duplicate = shop.line(LinkKind.DUPLICATES, "archive.customers.email", "public.customers.email", SuggestedLinkAction.ADD, 1)
            val damaged = shop.listFor(duplicate).items.single().id
            executeSql("UPDATE suggestions SET link_kind = 'NOT-A-KIND' WHERE id = $damaged")
            assertTrue(shop.everyLine(GraphLevel.COLUMN).none { it.kind == LinkKind.DUPLICATES && it.source == duplicate.source })
            assertEquals(
                setOf(shop.line(LinkKind.DUPLICATES, "archive.customers", "public.customers", SuggestedLinkAction.ADD, 1)),
                shop.everyLine(GraphLevel.TABLE).filter { it.kind == LinkKind.DUPLICATES }.toSet(),
            )
            shop.assertAgreement("after")
        }
    }

    @Test
    fun `a suggestion of a database that is deleted is in no line, as it is in no list`() = testApplication {
        shop { shop ->
            shop.suggestSomething()
            // A database that is deleted leaves the catalog: its suggestions are in no answer.
            val other = shop.admin.addDatabase()
            shop.admin.importSchemas(other.id, shopSchema("public"))
            val from = shop.admin.assetAt(other.id, "${other.name}.public.orders.customer_id").id
            val to = shop.admin.assetAt(other.id, "${other.name}.public.customers.id").id
            shop.key.suggest(SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, from, to)))
            val tables =
                shop.admin.get("/api/v1/assets?kind=TABLE&databaseId=${other.id}&pageSize=100").body<AssetPage>().items.map { it.id }
            val before = shop.lines(GraphLevel.TABLE, tables).lines
            assertEquals(1, before.size)
            val only = before.single()
            assertEquals(only.count.toLong(), shop.listFor(Line(only.sourceId, only.targetId, only.kind, only.action, only.count)).total)
            assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${other.id}").status)
            assertEquals(emptyList(), shop.lines(GraphLevel.TABLE, tables).lines)
        }
    }

    @Test
    fun `the answer tells where a line runs and how many stand behind it, and nothing of what was suggested`() = testApplication {
        shop { shop ->
            shop.suggestSomething(note = "SECRET-NOTE")
            val text = StringBuilder()
            for (level in GraphLevel.entries) {
                val response = shop.ask(level, shop.idsOf(AssetKind.valueOf(level.name)))
                text.append(response.bodyAsText())
            }
            val said = text.toString()
            assertTrue("\"count\"" in said)
            assertFalse("SECRET-NOTE" in said, "no note")
            assertFalse(shop.key.name in said || shop.other.name in said, "no key")
            assertFalse(Regex("\"(text|note|client|reason|path|name)\"").containsMatchIn(said), "no field that could carry a word: $said")
        }
    }

    @Test
    fun `the list filters take both ends within an asset, either way for an undirected link, and find links only`() = testApplication {
        shop { shop ->
            shop.suggestSomething()
            suspend fun total(query: String): Long {
                val response = shop.admin.get("/api/v1/suggestions?$query&pageSize=1")
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                return response.body<SuggestionPage>().total
            }
            val archive = shop.id("archive")
            val public = shop.id("public")
            // A schema is each of its tables and columns: two ends make a line, one end makes everything that leaves or reaches it.
            assertEquals(3, total("linkFromId=$archive&linkToId=$public&linkKind=REFERENCES"))
            assertEquals(0, total("linkFromId=$public&linkToId=$archive&linkKind=REFERENCES"), "a directed link has a direction")
            assertEquals(2, total("linkFromId=$archive&linkToId=$public&linkKind=DUPLICATES"))
            assertEquals(2, total("linkFromId=$public&linkToId=$archive&linkKind=DUPLICATES"), "a link without one, either way")
            assertEquals(3, total("linkFromId=$archive&linkKind=REFERENCES"), "from the schema, to anywhere")
            assertEquals(1, total("linkToId=$archive&linkKind=DERIVED_FROM&linkAction=ADD"))
            assertEquals(1, total("databaseId=${shop.database.id}&linkAction=REMOVE"), "the action alone finds links to remove")
            val perKind = listOf("REFERENCES", "DUPLICATES", "DERIVED_FROM").map { total("databaseId=${shop.database.id}&linkKind=$it") }
            assertEquals(listOf(4L, 2L, 2L), perKind, "eight in all")
            assertEquals(
                0,
                total("linkFromId=$archive&kind=DESCRIPTION"),
                "a link filter finds link suggestions, never another kind",
            )
            assertEquals(HttpStatusCode.BadRequest, shop.admin.get("/api/v1/suggestions?linkAction=SET").status)
            assertEquals(HttpStatusCode.BadRequest, shop.admin.get("/api/v1/suggestions?linkKind=NOPE").status)
            assertEquals(HttpStatusCode.BadRequest, shop.admin.get("/api/v1/suggestions?linkFromId=-1").status)
        }
    }

    @Test
    fun `a request that is wrong is refused, and an integration key never reads the lines`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val admin = catalogAdmin()
        val bare = jsonClient()
        suspend fun HttpClient.send(body: String): HttpResponse = post("/api/v1/graph/suggested-links") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.Unauthorized, bare.send("""{"level":"TABLE","nodeIds":[1]}""").status)
        assertEquals(HttpStatusCode.BadRequest, admin.send("""{"level":"TABLE","nodeIds":[]}""").status, "none")
        val many = (1..MAX_GRAPH_NODES + 1).joinToString(",")
        assertEquals(
            HttpStatusCode.BadRequest,
            admin.send("""{"level":"TABLE","nodeIds":[$many]}""").status,
            "more than the graph ever shows",
        )
        assertEquals(HttpStatusCode.BadRequest, admin.send("""{"level":"DATABASE","nodeIds":[1]}""").status, "a level that is none")
        assertEquals(HttpStatusCode.BadRequest, admin.send("""{"nodeIds":[1]}""").status, "no level")
        assertEquals(HttpStatusCode.BadRequest, admin.send("""{"level":"TABLE","nodeIds":[-1]}""").status, "a negative id")
        assertEquals(HttpStatusCode.OK, admin.send("""{"level":"TABLE","nodeIds":[${(1..MAX_GRAPH_NODES).joinToString(",")}]}""").status)

        val owner = TestUsers.seed(uniqueEmail("graph-lines"), "pw")
        for (scope in IntegrationScope.entries) {
            val (id, key) = TestIntegrationClients.service.create("Graph lines probe ${scope.name}", owner, scope)
            try {
                val denied = bare.post("/api/v1/graph/suggested-links") {
                    header(HttpHeaders.Authorization, "Bearer $key")
                    contentType(ContentType.Application.Json)
                    setBody("""{"level":"TABLE","nodeIds":[1]}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, denied.status, "$scope")
            } finally {
                TestIntegrationClients.service.revoke(id)
            }
        }
    }
}
