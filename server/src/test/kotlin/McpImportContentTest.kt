package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * What `import_schema` brings (`ImportContent`): a `write` key's import brings the structure and the foreign keys, never a comment or
 * `derivedFrom` lineage, since those wait for a person when an agent enters them anywhere else; what the catalog has of both is left
 * alone and the answer says what was left out. A `trusted` key's import, and an administrator's over REST, bring everything.
 * `SyncStructureOnlyTest` covers the planner, including a table renamed in the database, which a document cannot say.
 */
class McpImportContentTest {
    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    private fun args(vararg pairs: Pair<String, Any?>): JsonObject = mcpArgs(*pairs)

    /** The shop of the fixtures with comments you choose, and the view's lineage as columns and as a table. */
    private fun document(
        schema: String? = "Main schema",
        customers: String? = "People who buy",
        total: String? = null,
        lineage: Boolean = true,
    ): SchemaSnapshot {
        fun sources(how: LinkTransformation, column: String) =
            if (lineage) listOf(ColumnSource(null, "orders", column, how)) else emptyList()
        return shopSchema().copy(
            comment = schema,
            tables = listOf(
                CUSTOMERS_TABLE.copy(comment = customers),
                ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.map { if (it.name == "total") it.copy(comment = total) else it }),
                ORDER_TOTALS_VIEW.copy(
                    derivedFrom = if (lineage) listOf(TableName(null, "orders")) else emptyList(),
                    columns = listOf(
                        columnOf("customer_id", "integer").copy(derivedFrom = sources(LinkTransformation.COPY, "customer_id")),
                        columnOf("total", "numeric").copy(derivedFrom = sources(LinkTransformation.AGGREGATED, "total")),
                    ),
                ),
            ),
        )
    }

    private suspend fun McpAgent.import(
        database: String,
        schema: SchemaSnapshot,
        preview: Boolean = false,
        engine: String? = null,
    ): McpOutcome = call(
        "import_schema",
        args(
            *listOfNotNull(
                "database" to database,
                engine?.let { "engine" to it },
                "preview" to preview,
                "schemas" to Json.encodeToJsonElement(listOf(schema)),
            ).toTypedArray(),
        ),
    )

    private fun McpOutcome.leftOut(): Pair<Int, Int> = data["leftOut"]!!.jsonObject.let {
        it["comments"]!!.jsonPrimitive.content.toInt() to it["derivedFrom"]!!.jsonPrimitive.content.toInt()
    }

    /** [this] with the comment of the email column of customers set. */
    private fun SchemaSnapshot.withEmailComment(comment: String?) = copy(
        tables = tables.map { table ->
            if (table.name != "customers") table
            else table.copy(columns = table.columns.map { if (it.name == "email") it.copy(comment = comment) else it })
        },
    )

    /** [this] with a view that reads a table that is not there. */
    private fun SchemaSnapshot.withBrokenView() = copy(
        tables = tables.map { if (it.name == "order_totals") it.copy(derivedFrom = listOf(TableName(null, "nowhere"))) else it },
    )

    private suspend fun HttpClient.databaseNamed(name: String): DatabaseResponse =
        get("/api/v1/databases?q=$name").body<DatabasePage>().items.single { it.name == name }

    /** The comments of the assets of [database] that have one, by path. */
    private suspend fun HttpClient.commentsOf(database: DatabaseResponse): Map<String, String> =
        assetsByPath(database.id).values.filter { it.comment != null }.associate { it.path to it.comment.orEmpty() }

    /** Every link of the tables of [database], by id: the DERIVED_FROM ones and the others. */
    private suspend fun HttpClient.linksOf(database: DatabaseResponse): List<LinkResponse> =
        assetsByPath(database.id).values.filter { it.kind == AssetKind.TABLE }
            .flatMap { get("/api/v1/assets/${it.id}/links").body<LinkList>().items }.distinctBy { it.id }

    private suspend fun HttpClient.lineageOf(database: DatabaseResponse) = linksOf(database).filter { it.kind == LinkKind.DERIVED_FROM }

    @Test
    fun `a write key's import of a new database brings structure and foreign keys, and says what it left out`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val name = freshName("docs")
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            val outcome = agent.import(name, document(total = "Gross, before tax"), engine = "POSTGRESQL")

            assertFalse(outcome.isError, outcome.message)
            assertEquals("SUCCEEDED", outcome.text("status"))
            assertEquals(3 to 3, outcome.leftOut(), "three comments, and the view's source with those of its two columns")
            assertContains(outcome.message, "3 comments and 3 derivedFrom links were not imported")
            assertContains(outcome.message, "annotate_assets")
            assertContains(outcome.message, "add_links")
            assertFalse("Gross" in outcome.data.toString() || "People who buy" in outcome.data.toString(), "no comment in the answer")
            val db = admin.databaseNamed(name)
            assertEquals(3, db.counts.tables)
            assertEquals(emptyMap(), admin.commentsOf(db), "no asset has a comment")
            val links = admin.linksOf(db)
            assertEquals(listOf(LinkKind.REFERENCES), links.map { it.kind }, "the foreign key is structure, the lineage is not")
            assertEquals(1, outcome.data["summary"]!!.jsonObject["linksAdded"]!!.jsonPrimitive.content.toInt())
        }
    }

    @Test
    fun `what the catalog has of comments and lineage stays through a write key's import, whatever the document says`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val commentsBefore = admin.commentsOf(db)
        val lineageBefore = admin.lineageOf(db).map { it.id }
        assertEquals("People who buy", commentsBefore["${db.name}.public.customers"], "the administrator's document brings comments")
        assertEquals(1, lineageBefore.size, "and lineage")
        val eventsBefore = admin.assetEvents(customers.id).size
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            val other = agent.import(db.name, document(schema = "Other schema", customers = "Else", total = "Net", lineage = false))

            assertFalse(other.isError, other.message)
            assertEquals(3 to 0, other.leftOut(), "three comments differ; the lineage the document does not speak of is not counted")
            assertEquals(0, other.data["changesTotal"]!!.jsonPrimitive.content.toInt(), "no CHANGED: ${other.data["changes"]}")
            assertNull(other.data["summary"]!!.jsonObject["linksRemoved"], "none removed: the summary leaves a zero out")
            assertEquals(commentsBefore, admin.commentsOf(db))
            assertEquals(lineageBefore, admin.lineageOf(db).map { it.id }, "the stored lineage is still there")
            assertEquals(eventsBefore, admin.assetEvents(customers.id).size, "and nothing is in the history")

            val none = agent.import(db.name, document(schema = null, customers = null, total = null, lineage = false))

            assertFalse(none.isError, none.message)
            assertEquals(0 to 0, none.leftOut())
            assertNull(none.data["message"], "nothing was left out, so nothing to say")
            assertEquals(0, none.data["changesTotal"]!!.jsonPrimitive.content.toInt())
            assertEquals(commentsBefore, admin.commentsOf(db))
            assertEquals(lineageBefore, admin.lineageOf(db).map { it.id })
        }
    }

    @Test
    fun `a rerun is quiet once the catalog says what the document says, and a preview counts the same as the import`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            val same = agent.import(db.name, document(lineage = false))
            assertEquals(0 to 0, same.leftOut(), "the comments the catalog has, the lineage the document leaves out")

            val asked = document(customers = "Buyers", total = "Gross")
            val preview = agent.import(db.name, asked, preview = true)
            val applied = agent.import(db.name, asked)
            assertEquals(2 to 2, preview.leftOut(), "the changed comment and the new one; the two column sources, the view's own is there")
            assertEquals(preview.leftOut(), applied.leftOut(), "a preview counts what the import would")
            assertEquals(true, preview.data["preview"]!!.jsonPrimitive.content.toBoolean())
            assertContains(preview.message, "would not be imported")
            assertFalse("structure was imported" in preview.message, "a preview imports nothing")
            assertContains(applied.message, "were not imported")
            assertContains(applied.message, "The structure was imported")
            assertContains(applied.message, "annotate_assets")
            assertContains(applied.message, "add_links")
            assertContains(applied.message, "need not be sent again")

            admin.annotateAsset(customers, description = "Buyers")
            admin.annotateAsset(total, description = "Gross")
            admin.addLink(LinkKind.DERIVED_FROM, admin.assetAt(db.id, "${db.name}.public.order_totals.total").id, total.id)
            val quieter = agent.import(db.name, asked)
            assertEquals(0 to 1, quieter.leftOut(), "the descriptions are the comments now, and one edge is there")
            assertContains(quieter.message, "1 derivedFrom link was not imported")
            assertContains(quieter.message, "add_links")
            assertFalse("annotate_assets" in quieter.message, "no comment was left out, so no advice about comments")
            admin.addLink(LinkKind.DERIVED_FROM, admin.assetAt(db.id, "${db.name}.public.order_totals.customer_id").id,
                admin.assetAt(db.id, "${db.name}.public.orders.customer_id").id)
            val quiet = agent.import(db.name, asked)
            assertEquals(0 to 0, quiet.leftOut())
            assertNull(quiet.data["message"])
        }
    }

    @Test
    fun `a person's rejection of a derived-from link stands, and the same key's import neither brings it nor changes what waits`() =
        testApplication {
            enabled()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val columnOf = { path: String -> "${db.name}.public.$path" }
            val query = "MATCH (d:Database {name: '${db.name}'})-[:HAS*]->(c:Column) WHERE c.description = 'Sneaky' RETURN c"
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                fun link(column: String) = mapOf(
                    "kind" to "DERIVED_FROM", "source" to columnOf("order_totals.$column"), "target" to columnOf("orders.$column"),
                )
                assertEquals(2, agent.call("add_links", args("links" to listOf(link("customer_id"), link("total")))).int("suggested"))
                val waiting = admin.get("/api/v1/suggestions?databaseId=${db.id}&clientId=${agent.clientId}&sort=id&pageSize=100")
                    .body<SuggestionPage>().items.filter { it.kind == SuggestionKind.LINK }
                val rejected = waiting.single { it.suggestedPath.endsWith("customer_id") }
                val rejection = SuggestionRejectRequest(listOf(rejected.id), "It is a copy of nothing")
                assertEquals(HttpStatusCode.OK, admin.postJson("/api/v1/suggestions/reject", rejection).status)

                val outcome = agent.import(db.name, document(customers = null).withEmailComment("Sneaky"))

                assertFalse(outcome.isError, outcome.message)
                assertEquals(1 to 2, outcome.leftOut(), "the comment, and two edges more than the view's own the catalog has")
                assertEquals(
                    listOf(columnOf("order_totals")),
                    admin.lineageOf(db).map { it.source.path }.filter { it.count { c -> c == '.' } == 2 },
                    "the view's own link, entered by the administrator, and no other",
                )
                assertEquals(1, admin.lineageOf(db).size, "no column-level lineage appeared")
                val pending = "databaseId=${db.id}&clientId=${agent.clientId}&status=${SuggestionStatus.PENDING}"
                val stillWaiting = admin.get("/api/v1/suggestions?$pending").body<SuggestionPage>().items
                    .single { it.kind == SuggestionKind.LINK }
                assertEquals(SuggestionCondition.OK, stillWaiting.condition, "the edge is not there, so approving it is not 'already so'")
                assertTrue(stillWaiting.suggestedPath.endsWith("total"))
                assertEquals(0, agent.call("run_query", args("query" to query)).items.size, "the comment is no description")
                assertEquals(emptyMap(), admin.commentsOf(db).filterKeys { it.endsWith("email") })
                val again = agent.call("add_links", args("links" to listOf(link("customer_id"))))
                assertEquals(1, again.data["refused"]!!.jsonArray.size, "what a person rejected is not stored again")
            }
            withMcpAgent(IntegrationScope.TRUSTED) { agent ->
                val control = agent.import(db.name, document(customers = null).withEmailComment("Sneaky"))
                assertEquals(0 to 0, control.leftOut())
                assertEquals(1, agent.call("run_query", args("query" to query)).items.size, "the same document from a trusted key does")
            }
        }

    @Test
    fun `a trusted key's import brings comments and lineage, and the answer says nothing was left out`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val name = freshName("docs")
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            val outcome = agent.import(name, document(total = "Gross"), engine = "POSTGRESQL")

            assertFalse(outcome.isError, outcome.message)
            assertEquals(0 to 0, outcome.leftOut())
            assertNull(outcome.data["message"])
            val db = admin.databaseNamed(name)
            assertEquals(setOf("Main schema", "People who buy", "Gross"), admin.commentsOf(db).values.toSet())
            val links = admin.linksOf(db)
            assertEquals(3, links.count { it.kind == LinkKind.DERIVED_FROM })
            assertTrue(links.all { it.provenance == LinkProvenance.DATABASE })
            assertEquals(AssetState.ACTIVE, admin.assetAt(db.id, "${db.name}.public.orders.total").state)

            val changed = agent.import(name, document(schema = "Renamed", total = "Net", lineage = false))
            assertEquals(0 to 0, changed.leftOut())
            assertEquals(setOf("Renamed", "People who buy", "Net"), admin.commentsOf(db).values.toSet())
            assertEquals(0, admin.lineageOf(db).size, "a trusted import's document is the whole truth about its lineage")
        }
    }

    @Test
    fun `a document that leads nowhere is refused for a write key as for a trusted key, in the same words`() = testApplication {
        enabled()
        val db = catalogAdmin().shopDatabase()
        val broken = document().withBrokenView()
        val words = mutableListOf<String>()
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            withMcpAgent(scope) { agent ->
                val outcome = agent.import(db.name, broken)
                outcome.assertFailed("BAD_REQUEST", "nowhere")
                words += outcome.message
            }
        }
        assertEquals(1, words.toSet().size, "the same 400: $words")
    }
}
