package ch.nokillswit

import ch.nokillswit.catalog.AssetEventResponse
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.Reach
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.sync.SyncRequest
import ch.nokillswit.sync.SyncRunPage
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.SyncTestPatienceKey
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import java.util.concurrent.CountDownLatch
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private typealias Outcome = McpOutcome
private typealias Agent = McpAgent

/** The catalog's MCP tools over the real endpoint: what an agent with a read key and with a trusted key can ask and change. */
class McpCatalogToolsTest {
    private suspend fun ApplicationTestBuilder.agent(scope: IntegrationScope, block: suspend (Agent) -> Unit) = withMcpAgent(scope, block)

    /** A trusted key: what it enters applies at once. What a write key does is `McpSuggestionToolsTest`'s. */
    private suspend fun ApplicationTestBuilder.trusted(block: suspend (Agent) -> Unit) = agent(IntegrationScope.TRUSTED, block)

    private suspend fun ApplicationTestBuilder.reader(block: suspend (Agent) -> Unit) = agent(IntegrationScope.READ, block)

    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private fun args(vararg pairs: Pair<String, Any?>): JsonObject = mcpArgs(*pairs)

    private fun annotation(path: String, vararg fields: Pair<String, Any?>): Map<String, Any?> = mapOf("path" to path) + fields

    private suspend fun Agent.annotate(vararg items: Map<String, Any?>) = call("annotate_assets", args("items" to items.toList()))

    private fun link(kind: String, source: String, target: String, vararg fields: Pair<String, Any?>): Map<String, Any?> =
        mapOf("kind" to kind, "source" to source, "target" to target) + fields

    private suspend fun Agent.link(vararg links: Map<String, Any?>) = call("add_links", args("links" to links.toList()))

    private suspend fun HttpClient.linksOf(assetId: UInt): List<LinkResponse> = get("/api/v1/assets/$assetId/links").body<LinkList>().items

    // --- the catalogue and the read tools ------------------------------------------------------------------------------

    @Test
    fun `every key sees the same nineteen tools`() = testApplication {
        enabled()
        reader { agent ->
            val response = agent.http.post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer ${agent.key}")
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""")
            }
            val names = Json.parseToJsonElement(response.bodyAsText()).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
                .map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
            assertEquals(
                setOf(
                    "list_databases", "list_classifications", "list_owners", "search_assets", "get_asset", "run_query",
                    "describe_query_language", "list_duplicate_candidates", "list_suggestions", "annotate_assets", "add_links",
                    "remove_link", "import_schema", "withdraw_suggestions", "list_links", "update_links", "describe_lineage_method",
                    "add_toadie_references", "remove_toadie_reference",
                ),
                names,
            )
        }
    }

    @Test
    fun `list_databases shows the size and the latest import of each database, and pages`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        reader { agent ->
            var found: JsonObject? = null
            var page = 1
            while (found == null) {
                val outcome = agent.call("list_databases", args("page" to page, "pageSize" to 100))
                assertFalse(outcome.isError, outcome.message)
                found = outcome.items.firstOrNull { it["name"]!!.jsonPrimitive.content == db.name }
                if (outcome.items.isEmpty()) break
                page++
            }
            val shown = checkNotNull(found)
            assertEquals(db.name, shown["path"]!!.jsonPrimitive.content)
            assertEquals("POSTGRESQL", shown["engine"]!!.jsonPrimitive.content)
            assertEquals(1, shown["schemas"]!!.jsonPrimitive.int)
            assertEquals(3, shown["tables"]!!.jsonPrimitive.int)
            assertEquals(8, shown["columns"]!!.jsonPrimitive.int)
            assertEquals(false, shown["importedOverConnection"]!!.jsonPrimitive.boolean)
            assertEquals("SUCCEEDED", shown["lastImportStatus"]!!.jsonPrimitive.content)
            assertNotNull(shown["lastImportAt"])

            val one = agent.call("list_databases", args("pageSize" to 1))
            assertEquals(1, one.items.size)
            assertEquals(1, one.data["pageSize"]!!.jsonPrimitive.int)
            assertTrue(one.data["total"]!!.jsonPrimitive.int >= 1)
            agent.call("list_databases", args("pageSize" to 101)).assertFailed("BAD_REQUEST", "pageSize must be between")
            agent.call("list_databases", args("page" to 0)).assertFailed("BAD_REQUEST", "page must be between")
        }
    }

    @Test
    fun `list_classifications gives the keys other tools take and how many assets carry each`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        admin.annotateAsset(admin.assetAt(db.id, "${db.name}.public.orders.total"), classificationIds = listOf(classification.id))
        reader { agent ->
            val outcome = agent.call("list_classifications")

            val items = outcome.items.associateBy { it["key"]!!.jsonPrimitive.content }
            assertTrue("confidential" in items && "gdpr-personal" in items)
            val ours = items.getValue(classification.key)
            assertEquals(classification.name, ours["name"]!!.jsonPrimitive.content)
            assertEquals("OTHER", ours["category"]!!.jsonPrimitive.content)
            assertEquals(1, ours["assets"]!!.jsonPrimitive.int)
            assertNull(ours["description"], "an empty description is left out")
        }
    }

    @Test
    fun `search_assets finds assets by words, place and what is known about them, in a compact shape`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        admin.annotateAsset(total, "Gross total", DataOrigin.CALCULATED, "nightly", listOf(classification.id))
        reader { agent ->
            suspend fun paths(vararg arguments: Pair<String, Any?>): List<String> {
                val outcome = agent.call("search_assets", args(*arguments))
                assertFalse(outcome.isError, outcome.message)
                return outcome.items.map { it["path"]!!.jsonPrimitive.content }
            }

            assertEquals(
                setOf("${db.name}.public.customers", "${db.name}.public.orders", "${db.name}.public.order_totals"),
                paths("within" to db.name).toSet(),
            )
            assertEquals(listOf("${db.name}.public.customers"), paths("within" to db.name, "q" to "people"))
            assertEquals(listOf("${db.name}.public"), paths("kind" to "SCHEMA", "within" to db.name))
            assertEquals(3, paths("kind" to "TABLE", "within" to "${db.name}.public").size)
            assertEquals(
                listOf("${db.name}.public.orders.id", "${db.name}.public.orders.customer_id", "${db.name}.public.orders.total"),
                paths("kind" to "COLUMN", "within" to "${db.name}.public.orders"),
            )
            assertEquals(
                listOf("${db.name}.public.orders.total"),
                paths("kind" to "COLUMN", "within" to db.name, "classification" to classification.key),
            )
            assertEquals(listOf("${db.name}.public.orders.total"), paths("kind" to "COLUMN", "within" to db.name, "origin" to "CALCULATED"))
            assertEquals(listOf("${db.name}.public.orders.total"), paths("kind" to "COLUMN", "within" to db.name, "described" to true))
            assertEquals(7, paths("kind" to "COLUMN", "within" to db.name, "described" to false).size)
            assertEquals(7, paths("kind" to "COLUMN", "within" to db.name, "unclassified" to true).size)
            assertEquals(1, paths("kind" to "DATABASE", "q" to db.name).size)
            assertEquals(2, paths("within" to db.name, "pageSize" to 2).size)

            val column = agent.call(
                "search_assets",
                args("kind" to "COLUMN", "within" to "${db.name}.public.orders", "q" to "total"),
            ).items.single()
            assertEquals("COLUMN", column["kind"]!!.jsonPrimitive.content)
            assertEquals("Gross total", column["description"]!!.jsonPrimitive.content)
            assertEquals("CALCULATED", column["origin"]!!.jsonPrimitive.content)
            assertEquals("nightly", column["originNote"]!!.jsonPrimitive.content)
            assertEquals(listOf(classification.key), column["classifications"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals("numeric(10,2)", column["dataType"]!!.jsonPrimitive.content)
            assertEquals(true, column["nullable"]!!.jsonPrimitive.boolean)
            assertNull(column["children"])
            assertNull(column["primaryKey"], "a flag that is false is left out")
            val table = agent.call("search_assets", args("within" to db.name, "q" to "people")).items.single()
            assertEquals(3, table["children"]!!.jsonPrimitive.int)
            assertEquals("People who buy", table["comment"]!!.jsonPrimitive.content)
            assertEquals("TABLE", table["tableType"]!!.jsonPrimitive.content)
            assertEquals(1_000, table["rowEstimate"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `search_assets refuses what it cannot read`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        reader { agent ->
            agent.call("search_assets", args("kind" to "VIEW")).assertFailed("BAD_REQUEST", "kind must be one of")
            agent.call("search_assets", args("origin" to "SOMEWHERE")).assertFailed("BAD_REQUEST", "origin must be one of")
            agent.call("search_assets", args("unclassified" to "maybe")).assertFailed("BAD_REQUEST", "unclassified must be a boolean")
            agent.call("search_assets", args("q" to 5)).assertFailed("BAD_REQUEST", "q must be a string")
            agent.call(
                "search_assets",
                args("within" to "${db.name}.public.orders.id"),
            ).assertFailed("BAD_REQUEST", "within must be a database")
            agent.call("search_assets", args("within" to "${db.name}.nowhere")).assertFailed("NOT_FOUND", "No asset at")
            agent.call("search_assets", args("within" to "a.b.c.d.e")).assertFailed("BAD_REQUEST")
            assertFalse(agent.call("search_assets", args("q" to "   ")).isError, "blank words filter nothing")
        }
    }

    @Test
    fun `get_asset describes a table with its columns, keys and links, a column without children`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        admin.annotateAsset(
            admin.assetAt(db.id, "${db.name}.public.customers"),
            "Our customers",
            classificationIds = listOf(classification.id),
        )
        reader { agent ->
            val table = agent.call("get_asset", args("path" to "${db.name}.public.orders"))

            assertFalse(table.isError, table.message)
            assertEquals("TABLE", table.text("kind"))
            assertEquals(
                listOf("id", "customer_id", "total"),
                table.data["contains"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content.substringAfterLast('.') },
            )
            assertNull(table.data["containsTotal"])
            assertEquals(listOf("PRIMARY_KEY"), table.data["keys"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content })
            val links = table.data["links"]!!.jsonArray.map { it.jsonObject }
            assertEquals(setOf("REFERENCES", "DERIVED_FROM"), links.map { it["kind"]!!.jsonPrimitive.content }.toSet())
            assertTrue(links.all { it["provenance"]!!.jsonPrimitive.content == "DATABASE" && it["linkId"] != null })
            assertEquals(
                "orders_customer_fk",
                links.single { it["kind"]!!.jsonPrimitive.content == "REFERENCES" }["constraint"]!!.jsonPrimitive.content,
            )

            val customers = agent.call("get_asset", args("path" to "${db.name}.public.customers"))
            assertEquals("Our customers", customers.text("description"))
            assertEquals(listOf(classification.key), customers.data["classifications"]!!.jsonArray.map { it.jsonPrimitive.content })
            val inherited = agent.call("get_asset", args("path" to "${db.name}.public.customers.email"))
            assertEquals(
                listOf(classification.key),
                inherited.data["inheritedClassifications"]!!.jsonArray.map { it.jsonPrimitive.content },
            )
            assertEquals("character varying(200)", inherited.text("dataType"))
            assertEquals(true, inherited.data["unique"]!!.jsonPrimitive.boolean)
            assertNull(inherited.data["contains"])
            assertNull(inherited.data["keys"])

            val database = agent.call("get_asset", args("path" to db.name))
            assertEquals(
                listOf("${db.name}.public"),
                database.data["contains"]!!.jsonArray.map { it.jsonObject["path"]!!.jsonPrimitive.content },
            )
        }
    }

    @Test
    fun `get_asset refuses a missing path and says when an asset is gone or a path is wrong`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        reader { agent ->
            agent.call("get_asset").assertFailed("BAD_REQUEST", "path is required")
            agent.call("get_asset", args("path" to 7)).assertFailed("BAD_REQUEST", "path must be a string")
            agent.call("get_asset", args("path" to "${db.name}.public.missing")).assertFailed("NOT_FOUND", "No asset at")
            agent.call("get_asset", args("path" to "")).assertFailed("BAD_REQUEST")
            agent.call("get_asset", args("path" to "\"unterminated")).assertFailed("BAD_REQUEST")
            val withDifferentCase = agent.call("get_asset", args("path" to "${db.name.uppercase()}.PUBLIC.Orders"))
            assertEquals(
                "${db.name}.public.orders",
                withDifferentCase.text("path"),
                "a path is read ignoring case when nothing matches exactly",
            )
        }
    }

    @Test
    fun `a table with more columns than get_asset lists says how many there are, and an answer too big is refused`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val wide = TableSnapshot("wide", columns = (1..501).map { columnOf("c%03d".format(it), "text") })
        admin.importSchemas(db.id, SchemaSnapshot("public", tables = listOf(wide)))
        trusted { agent ->
            val first = agent.call("get_asset", args("path" to "${db.name}.public.wide"))
            assertEquals(500, first.data["contains"]!!.jsonArray.size)
            assertEquals(501, first.data["containsTotal"]!!.jsonPrimitive.int)

            val essay = "x".repeat(9_500)
            for (batch in (1..500).chunked(100)) {
                val items = batch.map { annotation("${db.name}.public.wide.c%03d".format(it), "description" to essay) }
                val outcome = agent.annotate(*items.toTypedArray())
                assertFalse(outcome.isError, outcome.message)
            }

            agent.call("get_asset", args("path" to "${db.name}.public.wide")).assertFailed("RESULT_TOO_LARGE", "smaller page")
            val paged = agent.call(
                "search_assets",
                args("kind" to "COLUMN", "within" to "${db.name}.public.wide", "pageSize" to 10, "page" to 2),
            )
            assertFalse(paged.isError)
            assertEquals(10, paged.items.size)
            assertEquals(501, paged.data["total"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `run_query runs a graph query over the metadata and describe_query_language teaches its syntax`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val owner = admin.createOwner()
        reader { agent ->
            val query = "MATCH (d:Database {name: '${db.name}'})-[:HAS*]->(c:Column) WHERE c.name = 'total' RETURN c"
            val outcome = agent.call("run_query", args("query" to query))

            assertFalse(outcome.isError, outcome.message)
            assertEquals(
                setOf("${db.name}.public.orders.total", "${db.name}.public.order_totals.total"),
                outcome.items.map { it["path"]!!.jsonPrimitive.content }.toSet(),
            )
            assertEquals(2, outcome.data["total"]!!.jsonPrimitive.int)
            agent.call("run_query", args("query" to "MATCH (", "pageSize" to 5)).assertFailed("BAD_REQUEST")
            agent.call("run_query").assertFailed("BAD_REQUEST", "query is required")

            val language = agent.call("describe_query_language")
            assertFalse(language.isError, language.message)
            assertTrue(language.data["syntax"]!!.jsonArray.size >= 5)
            assertContains(language.data["syntax"]!!.jsonArray.first().jsonPrimitive.content, "MATCH")
            assertTrue(language.data.size > 1, "the vocabulary follows the syntax")
            val properties = language.data["labels"]!!.jsonArray.flatMap { it.jsonObject["properties"]!!.jsonArray }.map { it.jsonObject }
            val owners = properties.filter { it["name"]!!.jsonPrimitive.content in setOf("owner", "ownOwner", "toadieOwner") }
            assertEquals(10, owners.size, "owner on four labels, ownOwner and toadieOwner on three")
            assertTrue(owners.all { "values" !in it }, "the keys of up to 500 owners are for list_owners, not for this text: $owners")
            assertFalse(owner.key in language.data.toString())
        }
    }

    @Test
    fun `list_duplicate_candidates groups columns that look alike until each of them is linked`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val tag = UUID.randomUUID().toString().take(8).filter { it.isLetterOrDigit() }.lowercase()
        val name = "dup$tag"
        fun table(table: String) = TableSnapshot(
            table,
            columns = listOf(columnOf(name, "text"), columnOf("id", "integer", false)),
            keys = listOf(pkOf(table, "id")),
        )
        admin.importSchemas(db.id, SchemaSnapshot("public", tables = listOf(table("a"), table("b"), table("c"))))
        trusted { agent ->
            val groups = agent.call("list_duplicate_candidates", args("q" to name))

            val group = groups.items.single()
            assertEquals(name, group["name"]!!.jsonPrimitive.content)
            assertEquals("text", group["dataType"]!!.jsonPrimitive.content)
            assertEquals(3, group["count"]!!.jsonPrimitive.int)
            assertEquals(
                setOf("${db.name}.public.a.$name", "${db.name}.public.b.$name", "${db.name}.public.c.$name"),
                group["columns"]!!.jsonArray.map { it.jsonPrimitive.content }.toSet(),
            )

            assertEquals(
                1,
                agent.link(link("DUPLICATES", "${db.name}.public.a.$name", "${db.name}.public.b.$name")).data["added"]!!.jsonPrimitive.int,
            )
            val open = agent.call("list_duplicate_candidates", args("q" to name)).items.single()
            assertEquals(listOf("${db.name}.public.c.$name"), open["unlinked"]!!.jsonArray.map { it.jsonPrimitive.content })
            assertEquals(3, open["columns"]!!.jsonArray.size)
            agent.link(link("DUPLICATES", "${db.name}.public.c.$name", "${db.name}.public.b.$name"))
            assertEquals(0, agent.call("list_duplicate_candidates", args("q" to name)).items.size)
            agent.call("list_duplicate_candidates", args("page" to 0)).assertFailed("BAD_REQUEST")
        }
    }

    // --- writing ------------------------------------------------------------------------------------------------------

    @Test
    fun `annotate_assets describes and classifies in one call, as the agent, leaving what it omits as it was`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val one = admin.addClassification()
        val two = admin.addClassification()
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        admin.annotateAsset(email, "By a person", DataOrigin.MANUAL_INPUT, "the form", listOf(two.id))
        trusted { agent ->
            val outcome = agent.annotate(
                annotation("${db.name}.public.customers", "description" to "  The people  ", "addClassifications" to listOf(one.key)),
                annotation(
                    "${db.name}.public.customers.email",
                    "addClassifications" to listOf(one.key),
                    "removeClassifications" to listOf(two.key),
                ),
            )

            assertFalse(outcome.isError, outcome.message)
            assertEquals("applied", outcome.text("mode"))
            assertEquals(2, outcome.data["changed"]!!.jsonPrimitive.int)
            assertEquals(0, outcome.data["unchanged"]!!.jsonPrimitive.int)
            val table = admin.assetDetail(customers.id).asset
            assertEquals("The people", table.description)
            assertEquals(listOf(one.key), table.classifications.map { it.key })
            val column = admin.assetDetail(email.id).asset
            assertEquals("By a person", column.description, "omitted: unchanged")
            assertEquals(DataOrigin.MANUAL_INPUT, column.origin)
            assertEquals("the form", column.originNote)
            assertEquals(listOf(one.key), column.classifications.map { it.key })
            val event: AssetEventResponse = admin.assetEvents(customers.id).first()
            assertTrue(event.byAgent)
            assertEquals(agent.name, event.userName)
            assertEquals(agent.serviceUserId, event.userId)
            assertEquals("Test", admin.assetEvents(email.id).last().userName, "the earlier edit by a person is still there")
            assertFalse(admin.assetEvents(email.id).last().byAgent)

            val again = agent.annotate(annotation("${db.name}.public.customers", "description" to "The people"))
            assertEquals(0, again.data["changed"]!!.jsonPrimitive.int)
            assertEquals(1, again.data["unchanged"]!!.jsonPrimitive.int)
        }
    }

    @Test
    fun `annotate_assets keeps the owner of an asset, which the read tools name by its key, as inherited below it`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.customers")
        val owner = admin.createOwner()
        admin.setOwner(table.id, owner.id)
        val path = "${db.name}.public.customers"
        trusted { agent ->
            val outcome = agent.annotate(annotation(path, "description" to "The people"))

            assertFalse(outcome.isError, outcome.message)
            val after = admin.assetDetail(table.id).asset
            assertEquals(listOf("The people", owner.key), listOf(after.description, after.owner?.key))

            val shown = agent.call("get_asset", args("path" to path))
            assertEquals(owner.key, shown.text("owner"))
            assertNull(shown.data["inheritedOwner"])
            val email = agent.call("get_asset", args("path" to "$path.email"))
            assertNull(email.data["owner"])
            assertEquals(owner.key, email.text("inheritedOwner"))
            assertFalse(checkNotNull(owner.contact) in shown.data.toString(), "the contact is for list_owners")

            suspend fun paths(vararg arguments: Pair<String, Any?>) =
                agent.call("search_assets", args("within" to db.name, *arguments)).items.map { it["path"]!!.jsonPrimitive.content }
            assertEquals(listOf(path), paths("owner" to owner.key))
            assertEquals(setOf("${db.name}.public.orders", "${db.name}.public.order_totals"), paths("unowned" to true).toSet())
            val columns = paths("kind" to "COLUMN", "owner" to owner.key)
            assertTrue(columns.isNotEmpty() && columns.all { it.startsWith("$path.") }, "$columns")
            assertEquals(emptyList(), paths("owner" to "no-such-owner"))
            assertEquals(emptyList(), paths("owner" to owner.key, "unowned" to true))

            val above = admin.createOwner()
            admin.setOwner(admin.assetAt(db.id, "${db.name}.public").id, above.id)
            val tables = agent.call("search_assets", args("within" to db.name)).items
                .associate { it["path"]!!.jsonPrimitive.content to (it["owner"] to it["inheritedOwner"]) }
            assertEquals(JsonPrimitive(owner.key) to null, tables[path], "its own replaces the schema's")
            assertEquals(null to JsonPrimitive(above.key), tables["${db.name}.public.orders"])
            assertEquals(listOf(path), paths("owner" to owner.key))
            assertFalse(path in paths("owner" to above.key))
            val asked = agent.call("run_query", args("query" to "MATCH (t:Table) WHERE t.owner = '${owner.key}' RETURN t")).items.single()
            assertEquals(JsonPrimitive(owner.key), asked["owner"])
        }
    }

    @Test
    fun `the read tools name the hand-set owner and Toadie's by their keys, and one above only where an asset has neither`() =
        testApplication {
            ScheduledCopyDatabase.emptyCopy()
            val fixture = ToadieOwnerFixture()
            with(fixture) {
                readingToadie("integration.enabled" to "true")
                val (admin, adminId) = administratorAndId()
                val payments = team("payments")
                val store = entity("store", payments)
                toadieSays(payments, store)
                val paid = admin.tiedOwner(payments)
                val hand = admin.createOwner()
                val db = admin.shopDatabase()
                val both = "${db.name}.public.customers"
                val toadies = "${db.name}.public.orders"
                val neither = "${db.name}.public.order_totals"
                val ids = admin.assetsByPath(db.id).mapValues { it.value.id }
                for (path in listOf(db.name, both, toadies)) admin.say(ids.getValue(path), store)
                admin.setOwner(ids.getValue(both), hand.id)
                val agent = agent(adminId, KeyAccess.toEverything(IntegrationScope.TRUSTED))
                val expected = mapOf(
                    both to Triple(hand.key, paid.key, null),
                    toadies to Triple(null, paid.key, null),
                    neither to Triple(null, null, paid.key),
                )

                fun JsonObject.owners() =
                    Triple(get("owner"), get("toadieOwner"), get("inheritedOwner")).toList().map { it?.jsonPrimitive?.content }
                val searched = agent.call("search_assets", args("within" to db.name)).items
                val queried = agent.call("run_query", args("query" to "MATCH (t:Table) WHERE t.database = '${db.name}' RETURN t")).items
                for ((path, owners) in expected) {
                    val shown = agent.call("get_asset", args("path" to path)).data
                    for (answer in listOf(shown, searched.one(path), queried.one(path))) {
                        assertEquals(owners.toList(), answer.owners(), path)
                        for (hidden in listOf(payments.identifier, "The payments", "ownerQuestion")) {
                            assertFalse(hidden in answer.toString(), "$path says $hidden: $answer")
                        }
                        // The reference stands in a list of its own, of get_asset only, and no owner says it comes from it.
                        val rest = JsonObject(answer - "toadieReferences")
                        assertEquals(answer === shown, rest != answer, "$path: $answer")
                        assertFalse(store.identifier in rest.toString(), "$path says the reference: $rest")
                    }
                }

                val cleared = agent.call("annotate_assets", args("items" to listOf(annotation(both, "owner" to ""))))
                assertFalse(cleared.isError, cleared.data.toString())
                val after = agent.call("get_asset", args("path" to both)).data
                assertEquals(listOf(null, paid.key, null), after.owners(), "without its own it has Toadie's")

                val told = agent.tools().associate {
                    it["name"]!!.jsonPrimitive.content to it["description"]!!.jsonPrimitive.content
                }
                for (tool in listOf("list_owners", "get_asset", "annotate_assets")) {
                    assertContains(told.getValue(tool), "where both are there, owner counts until a person decides", message = tool)
                }
            }
        }

    private fun List<JsonObject>.one(path: String) = single { it["path"]!!.jsonPrimitive.content == path }

    @Test
    fun `list_owners gives the keys other tools take, the contact and how many assets each has, and pages`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val owner = admin.createOwner()
        admin.createOwner()
        admin.setOwner(admin.assetAt(db.id, "${db.name}.public").id, owner.id)
        reader { agent ->
            // Other tests add owners meanwhile, so only this test's own are looked for and no whole list is compared.
            var ours: JsonObject? = null
            var page = 1
            while (ours == null) {
                val items = agent.call("list_owners", args("page" to page++, "pageSize" to 100)).items
                if (items.isEmpty()) break
                ours = items.firstOrNull { it["key"]!!.jsonPrimitive.content == owner.key }
            }
            checkNotNull(ours) { "our owner is on one of the pages" }
            assertEquals(owner.name, ours["name"]!!.jsonPrimitive.content)
            assertEquals(owner.contact, ours["contact"]!!.jsonPrimitive.content)
            assertEquals(1, ours["assets"]!!.jsonPrimitive.int, "the schema it is set on, not what inherits it")

            val second = agent.call("list_owners", args("page" to 2, "pageSize" to 1))
            assertEquals(1, second.items.size)
            assertEquals(2, second.data["page"]!!.jsonPrimitive.int)
            assertTrue(second.data["total"]!!.jsonPrimitive.int >= 2)
            assertEquals(emptyList(), agent.call("list_owners", args("page" to Int.MAX_VALUE, "pageSize" to 100)).items)
            agent.call("list_owners", args("pageSize" to 101)).assertFailed("BAD_REQUEST", "pageSize must be between")
        }
    }

    @Test
    fun `annotate_assets clears with empty text and an empty origin, and annotates a database itself`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        admin.annotateAsset(total, "Gross", DataOrigin.CALCULATED, "job")
        trusted { agent ->
            val cleared = agent.annotate(
                annotation("${db.name}.public.orders.total", "description" to "", "origin" to "", "originNote" to "  "),
            )
            assertFalse(cleared.isError, cleared.message)
            val after = admin.assetDetail(total.id).asset
            assertNull(after.description)
            assertNull(after.origin)
            assertNull(after.originNote)

            val root = agent.annotate(annotation(db.name, "description" to "The whole shop", "origin" to "API_IMPORT"))
            assertFalse(root.isError, root.message)
            val rootAsset = admin.assetDetail(db.assetId).asset
            assertEquals("The whole shop", rootAsset.description)
            assertEquals(DataOrigin.API_IMPORT, rootAsset.origin)
        }
    }

    @Test
    fun `annotate_assets applies every item or none, and says which one was wrong`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val good = admin.assetAt(db.id, "${db.name}.public.orders.total")
        trusted { agent ->
            val valid = annotation("${db.name}.public.orders.total", "description" to "Would be fine")
            agent.annotate(valid, annotation("${db.name}.public.nowhere", "description" to "x")).assertFailed("NOT_FOUND", "No asset at")
            agent.annotate(valid, annotation("${db.name}.public.orders.id", "addClassifications" to listOf("no-such-key")))
                .assertFailed("BAD_REQUEST", "There is no classification 'no-such-key'")
            agent.annotate(
                valid,
                annotation("${db.name}.public.orders.id", "origin" to "SOMEWHERE"),
            ).assertFailed("BAD_REQUEST", "origin must be one of")
            agent.annotate(valid, annotation("${db.name}.public.orders.id", "description" to "d".repeat(10_001)))
                .assertFailed("BAD_REQUEST", "description must be at most 10000")
            agent.annotate(valid, annotation("${db.name}.public.orders.id", "unknownField" to 1)).assertFailed("BAD_REQUEST", "items[1]")
            agent.annotate(valid, mapOf("description" to "no path")).assertFailed("BAD_REQUEST", "items[1]")
            val both = arrayOf("addClassifications" to listOf("public"), "removeClassifications" to listOf("public"))
            agent.annotate(valid, annotation("${db.name}.public.orders.id", *both))
                .assertFailed("BAD_REQUEST", "orders.id: 'public' is in addClassifications and in removeClassifications")
            agent.call("annotate_assets", args("items" to emptyList<Any>())).assertFailed("BAD_REQUEST", "between 1 and 100 items")
            agent.call("annotate_assets", args("items" to List(101) { valid })).assertFailed("BAD_REQUEST", "between 1 and 100 items")
            agent.call("annotate_assets", args("items" to listOf("a string"))).assertFailed("BAD_REQUEST", "items must be objects")
            agent.call("annotate_assets").assertFailed("BAD_REQUEST", "items is required")
            agent.call("annotate_assets", args("items" to "nope")).assertFailed("BAD_REQUEST", "items must be an array")

            assertNull(admin.assetDetail(good.id).asset.description, "no item of a refused call was applied")
            assertEquals(0, admin.assetEvents(good.id).size)
        }
    }

    @Test
    fun `annotate_assets applies several edits of one asset in order and counts it once`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val classification = admin.addClassification()
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        trusted { agent ->
            val outcome = agent.annotate(
                annotation("${db.name}.public.orders.total", "addClassifications" to listOf(classification.key)),
                annotation(
                    "${db.name}.public.orders.total",
                    "removeClassifications" to listOf(classification.key),
                    "description" to "Final",
                ),
            )

            assertEquals(1, outcome.data["changed"]!!.jsonPrimitive.int)
            assertEquals(0, outcome.data["unchanged"]!!.jsonPrimitive.int)
            val after = admin.assetDetail(total.id).asset
            assertEquals("Final", after.description)
            assertEquals(emptyList(), after.classifications)
            assertEquals(1, admin.assetEvents(total.id).size)
        }
    }

    @Test
    fun `add_links records links as the agent and leaves ones that exist as they are`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val source = assets.getValue("${db.name}.public.order_totals.total")
        val target = assets.getValue("${db.name}.public.orders.total")
        trusted { agent ->
            val outcome = agent.link(
                link("DERIVED_FROM", source.path, target.path, "transformation" to "AGGREGATED", "note" to "  sum per customer "),
                link("DUPLICATES", "${db.name}.public.customers.email", "${db.name}.public.customers.name"),
            )

            assertFalse(outcome.isError, outcome.message)
            assertEquals("applied", outcome.text("mode"))
            assertEquals(2, outcome.data["added"]!!.jsonPrimitive.int)
            assertEquals(0, outcome.data["alreadyThere"]!!.jsonPrimitive.int)
            val stored = admin.linksOf(source.id).single()
            assertEquals(LinkProvenance.AGENT, stored.provenance)
            assertEquals(LinkTransformation.AGGREGATED, stored.transformation)
            assertEquals("sum per customer", stored.note)
            assertEquals(agent.name, stored.createdByName)
            val event = admin.assetEvents(source.id).single()
            assertTrue(event.byAgent)
            assertEquals(agent.name, event.userName)

            val repeated = agent.link(
                link("DERIVED_FROM", source.path, target.path),
                link("DUPLICATES", "${db.name}.public.customers.name", "${db.name}.public.customers.email"),
                link("REFERENCES", "${db.name}.public.orders.customer_id", "${db.name}.public.customers.id"),
                link("REFERENCES", "${db.name}.public.orders.total", "${db.name}.public.customers.id"),
            )
            assertEquals(1, repeated.data["added"]!!.jsonPrimitive.int, "only the reference nobody had stated")
            assertEquals(3, repeated.data["alreadyThere"]!!.jsonPrimitive.int, "the database's own foreign key counts as there")
            assertEquals(1, admin.linksOf(source.id).size)
        }
    }

    @Test
    fun `add_links stores every link or none`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")
        trusted { agent ->
            val good = link("DUPLICATES", email.path, "${db.name}.public.customers.name")
            agent.link(
                good,
                link("DUPLICATES", email.path, "${db.name}.public.customers"),
            ).assertFailed("BAD_REQUEST", "two tables or two columns")
            agent.link(good, link("DUPLICATES", email.path, email.path)).assertFailed("BAD_REQUEST", "two different ends")
            agent.link(good, link("DUPLICATES", email.path, "${db.name}.public.nowhere.x")).assertFailed("NOT_FOUND", "No asset at")
            agent.link(good, link("REFERENCES", email.path, "${db.name}.public.orders.total", "transformation" to "COPY"))
                .assertFailed("BAD_REQUEST", "transformation is only for DERIVED_FROM")
            agent.link(good, link("KNOWS", email.path, "${db.name}.public.orders.total")).assertFailed("BAD_REQUEST", "links[1]")
            agent.link(good, link("a.".repeat(20_000), email.path, email.path)).assertFailed("BAD_REQUEST", "links[1]")
            agent.link(good, link("DUPLICATES", email.path, "${db.name}.public.orders.total", "note" to "n".repeat(2_001)))
                .assertFailed("BAD_REQUEST", "note must be at most 2000")
            agent.call("add_links", args("links" to emptyList<Any>())).assertFailed("BAD_REQUEST", "between 1 and 100 items")
            agent.call("add_links").assertFailed("BAD_REQUEST", "links is required")

            assertEquals(emptyList(), admin.linksOf(email.id).filter { it.provenance == LinkProvenance.AGENT })
            assertEquals(emptyList(), admin.assetEvents(email.id))
        }
    }

    @Test
    fun `remove_link removes what a person or an agent added and never what the database declares`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val byPerson = admin.addLink(
            LinkKind.DUPLICATES,
            assets.getValue("${db.name}.public.customers.email").id,
            assets.getValue("${db.name}.public.customers.name").id,
        )
        val declared = admin.linksOf(assets.getValue("${db.name}.public.orders").id).first { it.provenance == LinkProvenance.DATABASE }
        trusted { agent ->
            agent.link(link("REFERENCES", "${db.name}.public.orders.total", "${db.name}.public.customers.id"))
            val byAgent = admin.linksOf(assets.getValue("${db.name}.public.orders.total").id)
                .single { it.provenance == LinkProvenance.AGENT }

            val removedAtOnce = agent.call("remove_link", args("linkId" to byAgent.id.toInt()))
            assertEquals("applied", removedAtOnce.text("mode"))
            assertEquals(true, removedAtOnce.data["removed"]!!.jsonPrimitive.boolean)
            assertEquals(true, agent.call("remove_link", args("linkId" to byPerson.id.toInt())).data["removed"]!!.jsonPrimitive.boolean)
            assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/links/${byAgent.id}").status)
            assertEquals(AssetKind.COLUMN, byAgent.source.kind)
            val history = admin.assetEvents(assets.getValue("${db.name}.public.orders.total").id)
            assertEquals("LINK_REMOVED", history.first().type.name)
            assertTrue(history.first().byAgent)

            agent.call("remove_link", args("linkId" to declared.id.toInt())).assertFailed("CONFLICT", "comes from the database")
            agent.call("remove_link", args("linkId" to byAgent.id.toInt())).assertFailed("NOT_FOUND", "Link not found")
            agent.call("remove_link").assertFailed("BAD_REQUEST", "linkId is required")
            agent.call("remove_link", args("linkId" to 0)).assertFailed("BAD_REQUEST", "linkId must be between")
            agent.call("remove_link", args("linkId" to "x")).assertFailed("BAD_REQUEST", "linkId must be an integer")
            assertEquals(HttpStatusCode.OK, admin.get("/api/v1/links/${declared.id}").status)
        }
    }

    @Test
    fun `import_schema creates the database when it is new, previews, imports and reports the changes`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val name = freshName("redis")
        val keyPattern = mapOf(
            "name" to "default",
            "tables" to listOf(
                mapOf(
                    "name" to "session:{id}",
                    "type" to "KEY_PATTERN",
                    "columns" to listOf(mapOf("name" to "user", "dataType" to "string", "nullable" to false)),
                ),
            ),
        )
        trusted { agent ->
            agent.call("import_schema", args("database" to name, "engine" to "REDIS", "schemas" to listOf(keyPattern), "preview" to true))
                .assertFailed("BAD_REQUEST", "There is no database '$name' yet")
            agent.call("import_schema", args("database" to name, "schemas" to listOf(keyPattern)))
                .assertFailed("BAD_REQUEST", "give its engine to create it")
            assertEquals(0L, admin.get("/api/v1/databases?q=$name").body<DatabasePage>().total)

            val imported = agent.call("import_schema", args("database" to name, "engine" to "REDIS", "schemas" to listOf(keyPattern)))

            assertFalse(imported.isError, imported.message)
            assertEquals("SUCCEEDED", imported.text("status"))
            assertEquals(false, imported.data["preview"]!!.jsonPrimitive.boolean)
            assertEquals(1, imported.data["summary"]!!.jsonObject["added"]!!.jsonObject["tables"]!!.jsonPrimitive.int)
            assertEquals(1, imported.data["changesTotal"]!!.jsonPrimitive.int)
            assertEquals("ADDED", imported.data["changes"]!!.jsonArray.single().jsonObject["action"]!!.jsonPrimitive.content)
            val db = admin.get("/api/v1/databases?q=$name").body<DatabasePage>().items.single()
            assertEquals(DatabaseEngine.REDIS, db.engine)
            assertFalse(db.hasConnection)
            val run = checkNotNull(db.lastSync)
            assertTrue(run.startedByAgent)
            assertEquals(agent.name, run.startedByName)
            assertEquals(1, db.counts.tables)
            assertEquals(AssetState.ACTIVE, admin.assetsByPath(db.id).values.single { it.kind == AssetKind.TABLE }.state)

            val preview = agent.call(
                "import_schema",
                args(
                    "database" to name.uppercase(),
                    "preview" to true,
                    "complete" to true,
                    "schemas" to listOf(mapOf("name" to "default")),
                ),
            )
            assertFalse(preview.isError, preview.message)
            assertEquals(true, preview.data["preview"]!!.jsonPrimitive.boolean)
            assertEquals(1, preview.data["summary"]!!.jsonObject["removed"]!!.jsonObject["tables"]!!.jsonPrimitive.int)
            assertEquals(1, admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().counts.tables, "a preview writes nothing")

            val applied = agent.call(
                "import_schema",
                args("database" to name, "complete" to true, "schemas" to listOf(mapOf("name" to "default"))),
            )
            assertEquals(1, applied.data["summary"]!!.jsonObject["removed"]!!.jsonObject["tables"]!!.jsonPrimitive.int)
            assertEquals(0, admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().counts.tables)
            assertEquals(3L, admin.get("/api/v1/databases/${db.id}/sync-runs").body<SyncRunPage>().total, "the refused calls left no run")
        }
    }

    @Test
    fun `import_schema refuses a wrong engine, an invalid document, a database that is already importing`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val (_, adminId) = catalogAdminAndId()
        val db = admin.addDatabase(engine = DatabaseEngine.MONGODB)
        trusted { agent ->
            val table = mapOf("name" to "t", "columns" to listOf(mapOf("name" to "c", "dataType" to "string")))
            val schema = mapOf("name" to "default", "tables" to listOf(table))
            agent.call("import_schema", args("database" to db.name, "engine" to "REDIS", "schemas" to listOf(schema)))
                .assertFailed("BAD_REQUEST", "The engine of ${db.name} is MONGODB")
            agent.call(
                "import_schema",
                args("database" to db.name, "engine" to "NOSQL", "schemas" to listOf(schema)),
            ).assertFailed("BAD_REQUEST", "engine must be one of")
            agent.call(
                "import_schema",
                args("database" to db.name, "schemas" to listOf(schema, schema)),
            ).assertFailed("BAD_REQUEST", "Duplicate schema")
            agent.call(
                "import_schema",
                args("database" to db.name, "schemas" to listOf(mapOf("name" to "x", "tables" to listOf(table, table)))),
            )
                .assertFailed("BAD_REQUEST", "Duplicate table")
            agent.call(
                "import_schema",
                args("database" to db.name, "schemas" to listOf(mapOf("tables" to emptyList<Any>()))),
            ).assertFailed("BAD_REQUEST", "schemas[0]")
            agent.call(
                "import_schema",
                args("database" to db.name, "schemas" to emptyList<Any>()),
            ).assertFailed("BAD_REQUEST", "between 1 and 100 items")
            agent.call("import_schema", args("schemas" to listOf(schema))).assertFailed("BAD_REQUEST", "database is required")
            agent.call("import_schema", args("database" to db.name)).assertFailed("BAD_REQUEST", "schemas is required")
            agent.call(
                "import_schema",
                args("database" to db.name, "preview" to "yes", "schemas" to listOf(schema)),
            ).assertFailed("BAD_REQUEST", "preview must be a boolean")
            assertEquals(setOf(db.name), admin.assetsByPath(db.id).keys, "nothing was imported")

            insertRunningRun(db.id, adminId)
            agent.call(
                "import_schema",
                args("database" to db.name, "schemas" to listOf(schema)),
            ).assertFailed("CONFLICT", "already running")
        }
    }

    @Test
    fun `import_schema leaves a connected database alone and creates none for a document it cannot read`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", "pw"))
        val column = mapOf("name" to "c", "dataType" to "string")
        val reference = mapOf("columns" to listOf("c"), "targetTable" to "nowhere", "targetColumns" to listOf("c"))
        fun schemas(vararg extra: Pair<String, Any>) =
            listOf(mapOf("name" to "app", "tables" to listOf(mapOf("name" to "t", "columns" to listOf(column), *extra))))
        trusted { agent ->
            for (preview in listOf(true, false)) {
                agent.call("import_schema", args("database" to db.name, "preview" to preview, "schemas" to schemas()))
                    .assertFailed("CONFLICT", "${db.name} is imported over its connection")
            }
            assertEquals(setOf(db.name), admin.assetsByPath(db.id).keys)

            val name = freshName("unread")
            agent.call(
                "import_schema",
                args("database" to name, "engine" to "REDIS", "schemas" to schemas("references" to listOf(reference))),
            ).assertFailed("BAD_REQUEST", "$name.app.t refers to an unknown table: nowhere")
            assertEquals(0, admin.get("/api/v1/databases?q=$name").body<PageResponse<DatabaseResponse>>().total)
        }
    }

    @Test
    fun `import_schema judges the connection under the lock of the database, so one added meanwhile is seen`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val schemas = listOf(
            mapOf(
                "name" to "app",
                "tables" to listOf(mapOf("name" to "t", "columns" to listOf(mapOf("name" to "c", "dataType" to "string")))),
            ),
        )
        trusted { agent ->
            // An administrator's save holds the database's row: the key's call reads "no connection" before it, and has to wait for it.
            val save = holdLocks("SELECT id FROM databases WHERE id = ${db.id} FOR UPDATE")
            try {
                coroutineScope {
                    val call = async { agent.call("import_schema", args("database" to db.name, "schemas" to schemas)) }
                    try {
                        awaitBlockedBy(save.pid)
                        withContext(Dispatchers.IO) {
                            save.connection.createStatement().use {
                                it.executeUpdate(
                                    "UPDATE databases SET host = 'db.example.test', port = 5432, database_name = 'x', username = 'u', " +
                                        "tls = 'DISABLED' WHERE id = ${db.id}",
                                )
                            }
                            save.connection.commit()
                        }
                    } finally {
                        save.release()
                    }
                    call.await().assertFailed("CONFLICT", "${db.name} is imported over its connection: ask an administrator to import it")
                }
            } finally {
                save.release()
            }
            assertEquals(setOf(db.name), admin.assetsByPath(db.id).keys, "nothing was imported")
            assertEquals(0, admin.get("/api/v1/databases/${db.id}/sync-runs").body<SyncRunPage>().total, "and no run was left")
        }
    }

    /** One look, with a connection of its own: whether the backend [pid] waits for a lock, and whether some backend waits for [pid]. */
    private suspend fun lockState(pid: Int): Pair<Boolean, Boolean> = withContext(Dispatchers.IO) {
        java.sql.DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use {
            it.prepareStatement(
                "SELECT cardinality(pg_blocking_pids(?)) > 0, EXISTS (SELECT 1 FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)))",
            ).use { query ->
                query.setInt(1, pid)
                query.setInt(2, pid)
                query.executeQuery().use { row ->
                    row.next()
                    row.getBoolean(1) to row.getBoolean(2)
                }
            }
        }
    }

    private suspend fun ddl(statement: String) = withContext(Dispatchers.IO) {
        java.sql.DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use {
            it.createStatement().use { run -> run.execute(statement) }
        }
    }

    private suspend fun runsOf(databaseId: UInt): Long = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) FROM sync_runs WHERE database_id = ").bind(databaseId).long()
    }

    @Test
    fun `the claim of a database for an agent's document does not deadlock with a run that is inserted without its row lock`() =
        testApplication {
            enabled()
            val (admin, adminId) = catalogAdminAndId()
            val db = admin.addDatabase()
            val schemas = listOf(mapOf("name" to "app", "tables" to listOf(mapOf("name" to "t", "columns" to emptyList<Any>()))))
            val pause = 7_700_000_000L + db.id.toLong()
            val function = "pause_claim_${db.id}"
            ddl(
                "CREATE FUNCTION $function() RETURNS trigger LANGUAGE plpgsql AS " +
                    "\$\$ BEGIN PERFORM pg_advisory_xact_lock($pause); RETURN NEW; END \$\$",
            )
            trusted { agent ->
                try {
                    // Only the agent's own insert stops at the trigger, after the claim has taken the row of the database.
                    ddl(
                        "CREATE TRIGGER $function BEFORE INSERT ON sync_runs FOR EACH ROW " +
                            "WHEN (NEW.database_id = ${db.id} AND NEW.started_by = ${agent.serviceUserId}) EXECUTE FUNCTION $function()",
                    )
                    val stopper = holdLocks("SELECT pg_advisory_xact_lock($pause)")
                    // What every other import does: inserts its run with no lock on the database's row, and the foreign key shares it.
                    val other = holdLocks()
                    try {
                        coroutineScope {
                            val call = async { agent.call("import_schema", args("database" to db.name, "schemas" to schemas)) }
                            awaitBlockedBy(stopper.pid)
                            val insert = async(Dispatchers.IO) {
                                runCatching {
                                    other.connection.createStatement().use {
                                        it.executeUpdate(
                                            "INSERT INTO sync_runs (database_id, source, status, started_by, started_at) VALUES " +
                                                "(${db.id}, 'DOCUMENT', 'RUNNING', $adminId, ${System.currentTimeMillis()})",
                                        )
                                    }
                                }
                            }
                            // It has either got through (the claim only takes what it needs) or waits for the row the claim holds.
                            withTimeout(15_000) { while (!insert.isCompleted && !lockState(other.pid).first) delay(25) }
                            stopper.release()
                            var committed = false
                            withTimeout(30_000) {
                                while (!call.isCompleted) {
                                    // The claim's insert waits for the other's, which is the one the claim has to find: let it commit.
                                    if (!committed && insert.isCompleted && lockState(other.pid).second) {
                                        committed = true
                                        withContext(Dispatchers.IO) { other.connection.commit() }
                                    }
                                    delay(25)
                                }
                            }
                            call.await().assertFailed("CONFLICT", "already running")
                            assertTrue(insert.await().isSuccess, "the other insert was not chosen as the victim of a deadlock")
                        }
                    } finally {
                        stopper.release()
                        other.release()
                    }
                } finally {
                    ddl("DROP TRIGGER IF EXISTS $function ON sync_runs")
                    ddl("DROP FUNCTION IF EXISTS $function()")
                }
            }
            assertEquals(setOf(db.name), admin.assetsByPath(db.id).keys, "nothing was imported")
        }

    @Test
    fun `import_schema for a database deleted while its claim waited is not found, and leaves no run`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val schemas = listOf(mapOf("name" to "app", "tables" to listOf(mapOf("name" to "t", "columns" to emptyList<Any>()))))
        trusted { agent ->
            val deleter = holdLocks("SELECT id FROM databases WHERE id = ${db.id} FOR UPDATE")
            try {
                coroutineScope {
                    val call = async { agent.call("import_schema", args("database" to db.name, "schemas" to schemas)) }
                    try {
                        awaitBlockedBy(deleter.pid)
                        withContext(Dispatchers.IO) {
                            deleter.connection.createStatement().use {
                                it.executeUpdate("UPDATE databases SET marked_as_deleted = TRUE WHERE id = ${db.id}")
                            }
                            deleter.connection.commit()
                        }
                    } finally {
                        deleter.release()
                    }
                    call.await().assertFailed("NOT_FOUND", "Database not found")
                }
            } finally {
                deleter.release()
            }
            assertEquals(0L, runsOf(db.id), "no run was inserted for a database that is gone")
        }
    }

    @Test
    fun `import_schema for a new database is busy while an import runs, and creates none`() = testApplication {
        configureApp("integration.enabled" to "true")
        application { attributes.put(SyncTestPatienceKey, 200.milliseconds) }
        startApplication()
        val admin = catalogAdmin()
        val release = CountDownLatch(1)
        ClickHouseStub().use { stub ->
            val holds = StubFault.Holds(release)
            stub.fault = holds
            val connection = connectionTo("127.0.0.1", stub.port, "shop", "reader", "ch-secret", passwordToUnverifiedServer = true)
            val running = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = connection)
            val name = freshName("busy")
            val document = args("database" to name, "engine" to "OTHER", "schemas" to listOf(mapOf("name" to "default")))
            val databases = application.attributes[DatabaseServiceKey]
            trusted { agent ->
                try {
                    val started = admin.postJson("/api/v1/databases/${running.id}/sync-runs", SyncRequest(preview = false))
                    assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
                    withTimeout(30_000) { while (holds.held.get() < 1) delay(25) }
                    withAuditCapture { capture ->
                        fun created() = capture.events.any {
                            it.message == "database.created" && it.hasKeyValue("clientId", agent.clientId.toLong())
                        }

                        agent.call("import_schema", document).assertFailed("BUSY", "imports")
                        assertNull(databases.findByName(name, Reach.EVERYTHING))
                        assertFalse(created())

                        release.countDown()
                        admin.awaitRun(running.id, started.body<SyncRunResponse>().id)
                        assertFalse(agent.call("import_schema", document).isError)
                        assertNotNull(databases.findByName(name, Reach.EVERYTHING), "the same call creates it once there is room")
                        assertTrue(created())
                    }
                } finally {
                    release.countDown()
                }
            }
        }
    }

    // --- scope and audit ----------------------------------------------------------------------------------------------

    @Test
    fun `a read key may read but every write tool is refused and audited, and nothing changes`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        reader { agent ->
            withAuditCapture { capture ->
                val refused = listOf(
                    "annotate_assets" to args("items" to listOf(annotation(total.path, "description" to "no"))),
                    "add_links" to args("links" to listOf(link("DUPLICATES", total.path, "${db.name}.public.customers.id"))),
                    "remove_link" to args("linkId" to 1),
                    "update_links" to args("links" to listOf(mapOf("linkId" to 1, "note" to "no"))),
                    "import_schema" to args("database" to db.name, "schemas" to listOf(mapOf("name" to "x"))),
                    "add_toadie_references" to args(
                        "items" to listOf(
                            mapOf("path" to "${db.name}.public.orders", "kind" to "SAME", "blueprint" to "resource", "identifier" to "x"),
                        ),
                    ),
                    "remove_toadie_reference" to args("referenceId" to 1),
                )
                for ((tool, arguments) in refused) {
                    val outcome = agent.call(tool, arguments)
                    outcome.assertFailed("FORBIDDEN", "read scope", tool, "write-scope key")
                    assertNotNull(
                        capture.awaitEvent {
                            it.message == "integration.scope_denied" && it.hasKeyValue("tool", tool) &&
                                it.hasKeyValue("clientId", agent.clientId.toLong()) && it.hasKeyValue("needs", "write")
                        },
                        tool,
                    )
                }
                assertFalse(agent.call("get_asset", args("path" to total.path)).isError)
            }
            assertNull(admin.assetDetail(total.id).asset.description)
            assertEquals(emptyList(), admin.assetEvents(total.id))
            assertEquals(1, admin.get("/api/v1/databases/${db.id}/sync-runs").body<SyncRunPage>().total.toInt())
        }
    }

    @Test
    fun `every call is audited with its client, and writes with the account they were made under`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        trusted { agent ->
            withAuditCapture { capture ->
                agent.call("get_asset", args("path" to total.path))
                agent.call("get_asset", args("path" to "${db.name}.nowhere"))
                agent.annotate(annotation(total.path, "description" to "Audited"))
                agent.link(link("DUPLICATES", total.path, "${db.name}.public.customers.email"))
                val linkId = admin.linksOf(total.id).single { it.provenance == LinkProvenance.AGENT }.id
                agent.call("remove_link", args("linkId" to linkId.toInt()))
                agent.call(
                    "import_schema",
                    args("database" to freshName("new"), "engine" to "OTHER", "schemas" to listOf(mapOf("name" to "default"))),
                )

                fun mcpCall(tool: String, ok: Boolean) = capture.events.any {
                    it.message == "integration.mcp_call" && it.hasKeyValue("tool", tool) && it.hasKeyValue("ok", ok) &&
                        it.hasKeyValue("clientId", agent.clientId.toLong()) && it.hasKeyValue("clientName", agent.name)
                }
                assertTrue(mcpCall("get_asset", true))
                assertTrue(mcpCall("get_asset", false))
                for (tool in listOf("annotate_assets", "add_links", "remove_link", "import_schema")) assertTrue(mcpCall(tool, true), tool)

                fun written(event: String, vararg extra: Pair<String, Any?>) = capture.events.any { logged ->
                    logged.message == event && logged.hasKeyValue("clientId", agent.clientId.toLong()) &&
                        logged.hasKeyValue(
                            "byUserId",
                            agent.serviceUserId.toLong(),
                        ) && extra.all { logged.hasKeyValue(it.first, it.second) }
                }
                assertTrue(written("asset.metadata_bulk_updated", "assets" to 1, "changed" to 1))
                assertTrue(written("link.created", "linkId" to linkId.toLong()))
                assertTrue(written("link.deleted", "linkId" to linkId.toLong()))
                assertTrue(written("database.created"))
                assertTrue(written("database.schema_import_started", "preview" to false, "source" to "DOCUMENT", "scheduled" to false))
            }
        }
    }

    @Test
    fun `an agent's changes show beside a person's, told apart by the agent flag and the key's name`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        trusted { agent ->
            admin.annotateAsset(total, "By a person")
            agent.annotate(annotation(total.path, "description" to "By an agent"))

            val history: List<AssetEventResponse> = admin.assetEvents(total.id)

            assertEquals(listOf(true, false), history.map { it.byAgent })
            assertEquals(agent.name, history.first().userName)
            val shown: AssetResponse = admin.assetDetail(total.id).asset
            assertEquals("By an agent", shown.description)
            assertEquals(agent.name, shown.annotatedByName)
        }
    }
}
