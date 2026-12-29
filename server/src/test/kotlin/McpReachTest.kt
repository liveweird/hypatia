package ch.nokillswit

import ch.nokillswit.catalog.ASSET_DEFAULT_SORT
import ch.nokillswit.catalog.AssetFilter
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetService
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkService
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedLinkRemoval
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionResponse
import ch.nokillswit.toadie.ToadieRelationEnd
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What a key that does not see a database is told of it: nothing. Every text of the hidden database holds a canary, and no answer of
 * a tool may. A new tool gets a case here.
 */
class McpReachTest {

    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    /** A hidden database with a [canary] in all its texts, a seen one, and links of all three kinds across the two, both ways. */
    private class Boundary(
        val canary: String,
        val admin: HttpClient,
        val hidden: DatabaseResponse,
        val seen: DatabaseResponse,
        val seenAssets: Map<String, AssetResponse>,
        val hiddenAssets: Map<String, AssetResponse>,
        val classification: String,
        val owner: String,
    ) {
        val schema = "$canary-schema"
        val table = "$canary-table"
        val column = "$canary-id"

        /** The hidden database, its schema, a table and a column of it. */
        val hiddenPaths = listOf(
            listOf(hidden.name),
            listOf(hidden.name, schema),
            listOf(hidden.name, schema, table),
            listOf(hidden.name, schema, table, column),
        )

        fun asset(path: String): AssetResponse = checkNotNull(seenAssets["${seen.name}.$path"] ?: hiddenAssets["${hidden.name}.$path"])

        fun seesOnly(scope: IntegrationScope) =
            KeyAccess(scope, seesAll = false, seesDatabaseIds = listOf(seen.id), changesAll = true, changesDatabaseIds = emptyList())
    }

    private suspend fun ApplicationTestBuilder.boundary(): Boundary {
        val (admin, _) = catalogAdminAndId()
        // Sorts first among the databases of the shared catalog, so that the first page of `list_databases` has it.
        val canary = "00zq" + UUID.randomUUID().toString().take(8)
        val seen = admin.addDatabase(freshName("seen"))
        admin.importSchemas(seen.id, shopSchema())
        val hidden = admin.addDatabase("$canary-db")
        admin.importSchemas(hidden.id, hiddenSchema(canary))
        // Imported after the hidden one: a duplicate is stored from the lower id, so this gives one that starts in the hidden database.
        admin.importSchemas(seen.id, SchemaSnapshot("late", tables = listOf(TableSnapshot("notes", columns = listOf(note())))))
        val boundary = Boundary(
            canary, admin, hidden, seen, admin.assetsByPath(seen.id), admin.assetsByPath(hidden.id),
            admin.addClassification().key, admin.createOwner().key,
        )
        admin.describe(boundary)
        admin.linkAcross(boundary)
        return boundary
    }

    private fun note() = columnOf("body", "text")

    private fun hiddenSchema(canary: String) = SchemaSnapshot(
        "$canary-schema",
        "$canary schema comment",
        listOf(
            TableSnapshot(
                name = "$canary-table",
                comment = "$canary table comment",
                columns = listOf(
                    columnOf(
                        "$canary-id",
                        "integer",
                        nullable = false,
                        comment = "$canary column comment",
                        defaultExpression = "'$canary default'",
                        allowedValues = listOf("$canary value"),
                    ),
                    columnOf("$canary-other", "integer"),
                    columnOf("$canary-typed", "$canary type"),
                ),
                keys = listOf(pkOf(canary, "$canary-id"), KeySnapshot(KeyKind.UNIQUE, "$canary-unique", listOf("$canary-other"))),
            ),
            TableSnapshot(
                name = "$canary-child",
                // With the column of the same name above, a group of possible duplicates that is all hidden.
                columns = listOf(columnOf("$canary-parent", "integer"), columnOf("$canary-other", "integer")),
                references = listOf(fkOf("$canary-fk", "$canary-parent", "$canary-table", "$canary-id")),
            ),
        ),
    )

    private suspend fun HttpClient.describe(b: Boundary) {
        val classification = classificationId(b.classification)
        val owner = ownerId(b.owner)
        val hiddenTable = "${b.schema}.${b.table}"
        for (path in listOf(b.schema, hiddenTable, "$hiddenTable.${b.column}")) {
            val note = "${b.canary} origin note"
            annotateAsset(b.asset(path), "${b.canary} described", DataOrigin.MANUAL_INPUT, note, listOf(classification))
        }
        annotateAsset(checkNotNull(b.hiddenAssets[b.hidden.name]), "${b.canary} database described")
        setOwner(b.asset(hiddenTable).id, owner)
        // The same classification and owner in the seen database, so that a filtered total has something to count.
        annotateAsset(b.asset("public.customers.name"), classificationIds = listOf(classification))
        setOwner(b.asset("public.orders").id, owner)
        for (hidden in listOf(checkNotNull(b.hiddenAssets[b.hidden.name]), b.asset(b.schema), b.asset(hiddenTable))) {
            refer(hidden, "${b.canary}-blueprint", "${b.canary}-entity", "${b.canary} reference note")
        }
        refer(checkNotNull(b.seenAssets[b.seen.name]), "resource", "seen-store", "a seen reference")
    }

    private suspend fun HttpClient.refer(asset: AssetResponse, blueprint: String, identifier: String, note: String) {
        val request = ToadieReferenceRequest(ToadieReferenceKind.SAME, blueprint, identifier, note)
        val response = postJson("/api/v1/assets/${asset.id}/toadie-references", request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.classificationId(key: String): UInt = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT id FROM classifications WHERE key = ").bind(key).long().toUInt()
    }

    private suspend fun HttpClient.ownerId(key: String): UInt = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT id FROM owners WHERE key = ").bind(key).long().toUInt()
    }

    private suspend fun HttpClient.linkAcross(b: Boundary) {
        suspend fun link(kind: LinkKind, source: String, target: String, note: String = "${b.canary} link note") {
            val request = LinkRequest(kind, b.asset(source).id, b.asset(target).id, note = note)
            val response = postJson("/api/v1/links", request)
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        }
        val table = "${b.schema}.${b.table}"
        val id = "$table.${b.column}"
        val other = "$table.${b.canary}-other"
        val typed = "$table.${b.canary}-typed"
        link(LinkKind.REFERENCES, "public.orders.total", id)
        link(LinkKind.REFERENCES, other, "public.customers.id")
        link(LinkKind.DERIVED_FROM, "public.orders.total", other)
        link(LinkKind.DERIVED_FROM, id, "public.orders.total")
        link(LinkKind.DUPLICATES, "public.customers.email", typed)
        link(LinkKind.DUPLICATES, "late.notes.body", typed)
        link(LinkKind.DERIVED_FROM, "public.orders", table)
        link(LinkKind.DERIVED_FROM, table, "public.customers")
        // The only lineage of the late schema leads into the hidden database.
        link(LinkKind.DERIVED_FROM, "late.notes.body", other)
        // Both ends seen: the one note a key that does not see the hidden database is told.
        link(LinkKind.DUPLICATES, "public.customers.email", "late.notes.body", note = "a seen note")
        link(LinkKind.DUPLICATES, id, other)
    }

    // --- What waits for a person ------------------------------------------------------------------------------------------------

    /**
     * Suggests, as [agent]'s key and whatever it reaches (as a key may have done before it was limited), links across the boundary
     * both ways, to add and to remove, a description of a hidden column, and two suggestions that name seen assets only. The
     * [words] of those across carry the canary.
     */
    private suspend fun Boundary.suggest(agent: McpAgent) {
        val words = "$canary suggested"
        val hiddenTable = "$schema.$table"
        val id = asset("$hiddenTable.$column").id
        val typed = asset("$hiddenTable.$canary-typed").id
        fun link(source: UInt, target: UInt, note: String) = SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, source, target, note = note))
        val name = asset("public.customers.name").id
        val facts = listOf(
            link(asset("public.orders.id").id, id, words),
            link(typed, name, words),
            SuggestedLinkRemoval(linkId("public.orders.total", LinkKind.REFERENCES)),
            SuggestedLinkRemoval(linkId("public.customers.id", LinkKind.REFERENCES)),
            SuggestedDescription(id, words),
            SuggestedDescription(asset("public.customers.email").id, "a seen suggestion"),
            link(name, asset("late.notes.body").id, "a seen suggested note"),
        )
        assertEquals(facts.size, TestSuggestions.service.suggest(agent.clientId, agent.serviceUserId, facts, Reach.EVERYTHING).suggested)
    }

    /** The one link of [kind] that a person entered at the asset [path]. */
    private suspend fun Boundary.linkId(path: String, kind: LinkKind): UInt =
        admin.get("/api/v1/assets/${asset(path).id}/links").body<LinkList>().items
            .single { it.kind == kind && it.provenance == LinkProvenance.USER }.id

    private suspend fun Boundary.waitingOf(agent: McpAgent): List<SuggestionResponse> =
        admin.get("/api/v1/suggestions?clientId=${agent.clientId}&pageSize=100").body<SuggestionPage>().items

    /** A person rejects, with a reason, a link across the boundary and one between seen assets that each of [agents] suggested. */
    private suspend fun Boundary.reject(vararg agents: McpAgent, transformation: LinkTransformation? = null) {
        val from = asset("public.orders.customer_id").id
        val other = asset("$schema.$table.$canary-other").id
        for ((target, reason) in listOf(other to "$canary reason", asset("late.notes.body").id to "a seen reason")) {
            // Every key suggests before any is decided: what a person rejected is not stored again.
            for (agent in agents) {
                val fact = SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, from, target, transformation))
                val stored = TestSuggestions.service.suggest(agent.clientId, agent.serviceUserId, listOf(fact), Reach.EVERYTHING)
                assertEquals(1, stored.suggested)
            }
            val ids = agents.flatMap { waitingOf(it) }.filter { it.asset.id == from }.map { it.id }
            val response = admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(ids, reason))
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        }
    }

    @Test
    fun `the numbers of what waits are those of the suggestions that name seen assets only`() = testApplication {
        enabled()
        val b = boundary()
        withMcpAgent(IntegrationScope.WRITE) { other ->
            b.suggest(other)
            withMcpAgent(IntegrationScope.WRITE) { whole ->
                withMcpAgent(b.seesOnly(IntegrationScope.WRITE)) { limited ->
                    for (agent in listOf(whole, limited)) b.suggest(agent)
                    b.reject(whole, limited)

                    suspend fun McpAgent.total(status: String) = call("list_suggestions", mcpArgs("status" to status)).int("total")
                    assertEquals(listOf(7, 2), listOf(whole.total("PENDING"), whole.total("REJECTED")))
                    assertEquals(listOf(2, 1), listOf(limited.total("PENDING"), limited.total("REJECTED")))

                    /** Its own waiting suggestions about the asset at [path] and the number of the other keys', absent as 0. */
                    suspend fun McpAgent.about(path: String): Pair<Int, Int> {
                        val data = call("get_asset", mcpArgs("path" to "${b.seen.name}.$path")).data
                        val others = data["suggestionsOfOthers"]?.jsonPrimitive?.content?.toInt() ?: 0
                        return (data["suggestions"]?.jsonArray?.size ?: 0) to others
                    }
                    // Of the others: `other` and the second probing key.
                    val expected = mapOf(
                        "public.orders.id" to ((1 to 2) to (0 to 0)),
                        "public.orders.total" to ((1 to 2) to (0 to 0)),
                        "public.customers.id" to ((1 to 2) to (0 to 0)),
                        "public.customers.name" to ((2 to 4) to (1 to 2)),
                        "public.customers.email" to ((1 to 2) to (1 to 2)),
                        "late.notes.body" to ((1 to 2) to (1 to 2)),
                        "public.orders.customer_id" to ((0 to 0) to (0 to 0)),
                    )
                    for ((path, numbers) in expected) {
                        assertEquals(numbers.first, whole.about(path), "everything: $path")
                        assertEquals(numbers.second, limited.about(path), "limited: $path")
                    }
                }
            }
        }
    }

    // --- The sweep -------------------------------------------------------------------------------------------------------------

    /** The calls of one tool that could tell of the hidden database, as whole answers. */
    private val cases: Map<String, suspend (McpAgent, Boundary) -> List<String>> = mapOf(
        "list_databases" to { agent, _ -> listOf(agent.answer("list_databases", mcpArgs("pageSize" to 100))) },
        "search_assets" to { agent, b -> searches(b).map { agent.answer("search_assets", it) } },
        "get_asset" to { agent, b -> b.seenAssets.keys.map { agent.answer("get_asset", mcpArgs("path" to it)) } },
        "list_links" to { agent, b ->
            val everywhere = b.seenAssets.keys.map { mcpArgs("within" to it, "pageSize" to 100) }
            val narrowed = listOf(
                mcpArgs("within" to b.seen.name, "noteContains" to b.canary),
                mcpArgs("within" to b.seen.name, "end" to "TARGET", "provenance" to "USER"),
            )
            (everywhere + narrowed).map { agent.answer("list_links", it) }
        },
        "describe_query_language" to { agent, _ -> listOf(agent.answer("describe_query_language")) },
        "describe_lineage_method" to { agent, _ -> listOf(agent.answer("describe_lineage_method")) },
        // It names the seen database: a hidden name would be echoed by its own refusal, which `McpImportReachTest` holds.
        "import_schema" to { agent, b ->
            val document = arrayOf("preview" to true, "complete" to true, "schemas" to listOf(mapOf("name" to "fresh")))
            val answer = agent.answer("import_schema", mcpArgs("database" to b.seen.name, *document))
            assertTrue("\"status\":\"SUCCEEDED\"" in answer, answer)
            listOf(answer)
        },
        // It names only what the key sees: a hidden path would be echoed by its own refusal, which the test of the paths below holds.
        "annotate_assets" to { agent, b ->
            val answer = agent.answer("annotate_assets", mcpArgs("items" to b.seenAssets.keys.map(::annotation)))
            // A refusal would hold no canary either: only a call that did its work says anything.
            assertTrue("\"mode\":\"suggested\"" in answer, answer)
            listOf(answer)
        },
        "list_classifications" to { agent, _ -> listOf(agent.answer("list_classifications")) },
        "list_owners" to { agent, _ -> listOf(agent.answer("list_owners", mcpArgs("pageSize" to 100))) },
        "list_duplicate_candidates" to { agent, b ->
            val calls = listOf(mcpArgs("pageSize" to 100), mcpArgs("q" to b.canary))
            calls.map { agent.answer("list_duplicate_candidates", it) }
        },
        "list_suggestions" to { agent, b ->
            listOf("PENDING", "APPROVED", "REJECTED").map {
                agent.answer("list_suggestions", mcpArgs("status" to it, "pageSize" to 100))
            } + agent.answer("list_suggestions", mcpArgs("within" to b.seen.name, "pageSize" to 100))
        },
        // Every waiting id of the key, those about the hidden database among them.
        "withdraw_suggestions" to { agent, b ->
            listOf(agent.answer("withdraw_suggestions", mcpArgs("ids" to b.waitingOf(agent).map { it.id.toInt() })))
        },
        "run_query" to { agent, b -> queries(b).map { agent.answer("run_query", mcpArgs("query" to it, "pageSize" to 100)) } },
        "add_links" to { agent, b ->
            val link = duplicate("${b.seen.name}.public.customers.name", "${b.seen.name}.public.orders.total")
            listOf(agent.answer("add_links", mcpArgs("links" to listOf(link))))
        },
        // Every link of the two databases by its id, those across the boundary and the hidden one's own too.
        "remove_link" to { agent, b -> linkIds(b).map { agent.answer("remove_link", mcpArgs("linkId" to it)) } },
        "add_toadie_references" to { agent, b ->
            val answer = agent.answer("add_toadie_references", mcpArgs("items" to listOf(sameAs("${b.seen.name}.public.orders", "orders"))))
            assertTrue("\"mode\":\"suggested\"" in answer, answer)
            listOf(answer)
        },
        // One said in each of the two databases, the hidden one's among them.
        "remove_toadie_reference" to { agent, b ->
            listOf(b.table.let { "${b.schema}.$it" }, "public.orders").map {
                val id = b.say(it, "${b.canary}-entity").id
                agent.answer("remove_toadie_reference", mcpArgs("referenceId" to id.toLong()))
            }
        },
        "update_links" to { agent, b ->
            linkIds(b).map {
                agent.answer("update_links", mcpArgs("links" to listOf(mapOf("linkId" to it, "note" to "corrected"))))
            }
        },
    )

    private fun queries(b: Boundary): List<String> = listOf(
        "MATCH (d:Database) RETURN d",
        "MATCH (c:Column) RETURN c",
        "MATCH (t:Table) WHERE t.name =~ '.*' RETURN t",
        "MATCH (a:Column)-[:REFERENCES|DERIVED_FROM|DUPLICATES]-(c:Column) RETURN a, c",
        "MATCH (a:Table)-[:REFERENCES|DERIVED_FROM|DUPLICATES*]-(c:Table) RETURN a, c",
        "MATCH (a:Column)-[:DERIVED_FROM*]-(c:Column) RETURN a, c",
        "MATCH (c:Column) WHERE '${b.classification}' IN c.classifications RETURN c",
        "MATCH (t:Table) WHERE t.owner = '${b.owner}' RETURN t",
        "MATCH (c:Column) WHERE c.database CONTAINS '${b.canary}' RETURN c",
    )

    private fun sameAs(path: String, identifier: String) =
        mapOf("path" to path, "kind" to "SAME", "blueprint" to "resource", "identifier" to identifier)

    /** A person says that the asset at [path] is the entity [identifier]. */
    private suspend fun Boundary.say(path: String, identifier: String): ToadieReferenceResponse {
        val request = ToadieReferenceRequest(ToadieReferenceKind.SAME, "resource", identifier)
        return admin.postJson("/api/v1/assets/${asset(path).id}/toadie-references", request).body()
    }

    private suspend fun linkIds(b: Boundary): List<Long> = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT l.id FROM asset_links l JOIN assets s ON s.id = l.source_id JOIN assets t ON t.id = l.target_id WHERE ")
            .sql("s.database_id IN (").bind(b.seen.id).sql(", ").bind(b.hidden.id).sql(") ORDER BY l.id").rows { it.long(0) }
    }

    private fun searches(b: Boundary): List<JsonObject> = listOf(AssetKind.SCHEMA, AssetKind.TABLE, AssetKind.COLUMN).flatMap { kind ->
        listOf(
            mcpArgs("kind" to kind.name, "pageSize" to 100),
            mcpArgs("kind" to kind.name, "q" to b.canary),
            mcpArgs("kind" to kind.name, "within" to b.seen.name),
            mcpArgs("kind" to kind.name, "classification" to b.classification),
            mcpArgs("kind" to kind.name, "owner" to b.owner),
            mcpArgs("kind" to kind.name, "described" to true, "origin" to DataOrigin.MANUAL_INPUT.name),
        )
    }

    private fun assertNoCanary(b: Boundary, tool: String, answers: List<String>) {
        answers.forEach { assertFalse(it.contains(b.canary, ignoreCase = true), "$tool told of the hidden database: $it") }
    }

    @Test
    fun `every tool has a case here`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { agent ->
            assertEquals(agent.toolNames(), cases.keys)
        }
    }

    @Test
    fun `no answer of a limited tool says anything of a database the key does not see`() = testApplication {
        enabled()
        val b = boundary()
        // The fixture can be seen: a key without a reach is told the canary by every case that could tell it. A withdrawal answers
        // with ids and numbers only, so no canary can show what it leaves (`McpSuggestionReadTest` does).
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            b.suggest(agent)
            b.reject(agent)
            for ((tool, case) in cases - TELL_NOTHING) {
                assertTrue(case(agent, b).any { b.canary in it }, "$tool never shows the hidden database, even to who sees it")
            }
        }
        withMcpAgent(b.seesOnly(IntegrationScope.WRITE)) { agent ->
            // Another key's wait beside its own.
            withMcpAgent(IntegrationScope.WRITE) { other -> b.suggest(other) }
            b.suggest(agent)
            // Another content than what was rejected above, which would not be stored again.
            b.reject(agent, transformation = LinkTransformation.AGGREGATED)
            for ((tool, case) in cases) {
                // A search for the canary itself echoes nothing of the request, so nothing is left out of the check.
                assertNoCanary(b, tool, case(agent, b))
            }
            val databases = agent.call("list_databases", mcpArgs("pageSize" to 100))
            assertEquals(listOf(b.seen.name), databases.items.map { it["name"]!!.jsonPrimitive.content })
            assertEquals(1, databases.int("total"))

            suspend fun total(vararg args: Pair<String, Any?>) = agent.call("search_assets", mcpArgs(*args)).int("total")
            assertEquals(2, total("kind" to "SCHEMA"))
            assertEquals(4, total("kind" to "TABLE"))
            assertEquals(9, total("kind" to "COLUMN"))
            assertEquals(9, total("kind" to "COLUMN", "within" to b.seen.name))
            assertEquals(0, total("kind" to "COLUMN", "q" to b.canary))
            assertEquals(1, total("kind" to "COLUMN", "classification" to b.classification))
            assertEquals(1, total("kind" to "TABLE", "owner" to b.owner))
            assertEquals(3, total("kind" to "COLUMN", "owner" to b.owner), "the columns of the one seen table it owns")
            assertEquals(0, agent.call("list_duplicate_candidates").int("total"))
        }
    }

    @Test
    fun `by the owner that Toadie gives a key finds only what it sees`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie("integration.enabled" to "true")
            val (admin, adminId) = administratorAndId()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val paid = admin.tiedOwner(payments)
            val seen = admin.shopDatabase()
            val hidden = admin.shopDatabase()
            for (database in listOf(seen, hidden)) admin.say(admin.assetAt(database.id, database.name).id, store)
            val only = KeyAccess(
                IntegrationScope.READ, seesAll = false, seesDatabaseIds = listOf(seen.id), changesAll = true,
                changesDatabaseIds = emptyList(),
            )
            val agent = agent(adminId, only)

            val found = agent.call("search_assets", mcpArgs("kind" to "TABLE", "owner" to paid.key))

            assertEquals(3, found.int("total"))
            val paths = found.items.map { it["path"]!!.jsonPrimitive.content }
            assertTrue(paths.all { it.startsWith("${seen.name}.") }, "$paths")
            val shown = agent.call("get_asset", mcpArgs("path" to "${seen.name}.public.orders"))
            assertEquals(paid.key, shown.text("inheritedOwner"))
            val unseen = "${hidden.name}.public.orders"
            agent.call("get_asset", mcpArgs("path" to unseen)).assertFailed("NOT_FOUND", "No asset at $unseen")
        }
    }

    @Test
    fun `get_asset tells a limited key what is said in the database it sees and only how many use it`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie("integration.enabled" to "true")
            val (admin, adminId) = administratorAndId()
            val ours = entity("ours")
            val theirs = entity("theirs")
            // The one user is what Toadie calls the hidden database, whose reference says so.
            val user = theirs.copy(relations = listOf(ToadieRelationEnd("uses", ours.blueprint, ours.identifier)))
            toadieSays(ours, user)
            val seen = admin.shopDatabase()
            val hidden = admin.shopDatabase()
            admin.say(admin.assetAt(seen.id, seen.name).id, ours)
            admin.say(admin.assetAt(hidden.id, hidden.name).id, user)
            admin.say(admin.assetAt(hidden.id, "${hidden.name}.public.orders").id, user, ToadieReferenceKind.USED_BY)
            suspend fun McpAgent.said(path: String): JsonObject {
                val answer = call("get_asset", mcpArgs("path" to path)).data
                return answer.getValue("toadieReferences").jsonArray.single().jsonObject
            }
            val paths = listOf("", ".public", ".public.orders", ".public.orders.total").map { seen.name + it }
            val seesAll = KeyAccess(
                IntegrationScope.WRITE, seesAll = true, seesDatabaseIds = emptyList(), changesAll = false,
                changesDatabaseIds = listOf(seen.id),
            )
            val whole = agent(adminId, seesAll)
            for (path in paths) {
                val used = whole.said(path)
                assertEquals(1, used["usedBy"]!!.jsonArray.size, "what a key may change plays no part: $path")
                assertEquals("1", used["usedByTotal"]!!.jsonPrimitive.content, path)
            }

            val only = KeyAccess(
                IntegrationScope.READ, seesAll = false, seesDatabaseIds = listOf(seen.id), changesAll = true,
                changesDatabaseIds = emptyList(),
            )
            val limited = agent(adminId, only)
            for (path in paths) {
                assertEquals(JsonObject(whole.said(path) - "usedBy"), limited.said(path), path)
                val answer = limited.answer("get_asset", mcpArgs("path" to path))
                assertFalse(theirs.identifier in answer, "$path tells who uses it: $answer")
            }
            for (path in listOf(hidden.name, "${hidden.name}.public.orders")) {
                limited.call("get_asset", mcpArgs("path" to path)).assertFailed("NOT_FOUND", "No asset at $path")
                assertFalse(theirs.identifier in limited.answer("get_asset", mcpArgs("path" to path)))
            }
        }
    }

    @Test
    fun `get_asset lists the links with both ends seen and only counts those into a hidden database`() = testApplication {
        enabled()
        val b = boundary()
        val whole = linkedMapOf<String, JsonObject>()
        withMcpAgent(IntegrationScope.READ) { agent ->
            for (path in b.seenAssets.keys) whole[path] = agent.call("get_asset", mcpArgs("path" to path)).data
        }
        fun JsonObject.links() = get("links")?.jsonArray?.map { it.jsonObject }.orEmpty()
        fun JsonObject.crosses() = listOf("source", "target").any { get(it)!!.jsonPrimitive.content.startsWith(b.hidden.name) }
        fun JsonObject.outside() = get("linksOutside")?.jsonPrimitive?.content?.toInt()
        withMcpAgent(b.seesOnly(IntegrationScope.READ)) { agent ->
            for ((path, everything) in whole) {
                val limited = agent.call("get_asset", mcpArgs("path" to path)).data
                val (hidden, seen) = everything.links().partition { it.crosses() }
                assertEquals(seen, limited.links(), path)
                assertEquals(hidden.size.takeIf { it > 0 }, limited.outside(), "absent when nothing is hidden: $path")
                assertNull(everything.outside(), "a key that sees everything is told no such number: $path")
                assertNull(limited["linksTruncated"], path)
            }
            suspend fun outside(path: String) = agent.call("get_asset", mcpArgs("path" to "${b.seen.name}.$path")).data.outside()
            // All three kinds and both directions count; a table's number covers its columns.
            assertEquals(3, outside("public.orders.total"))
            assertEquals(1, outside("public.customers.id"))
            assertEquals(1, outside("public.customers.email"))
            assertEquals(2, outside("late.notes.body"))
            assertEquals(4, outside("public.orders"))
            assertEquals(3, outside("public.customers"))
            assertNull(outside("public.order_totals"))
        }
    }

    @Test
    fun `the cut of a long list of links is made among the links a key sees`() = testApplication {
        enabled()
        val (admin, adminId) = catalogAdminAndId()
        val seen = admin.shopDatabase()
        val hidden = admin.addDatabase()
        val wide = TableSnapshot("wide", columns = (1..1001).map { columnOf("c$it", "integer") })
        admin.importSchemas(hidden.id, SchemaSnapshot("public", tables = listOf(wide)))
        val path = "${seen.name}.public.orders.customer_id"
        val column = admin.assetAt(seen.id, path)
        // 1,001 lineage links into the hidden database, which sort before the foreign key inside the seen one.
        suspendTransaction(sharedDatabaseForTests()) {
            SqlText(
                "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, " +
                    "created_by, created_at) SELECT 'DERIVED_FROM', v.id, h.id, v.table_id, h.table_id, 'USER', ",
            ).bind(adminId).sql(", 0 FROM assets v, assets h WHERE v.id = ").bind(column.id)
                .sql(" AND h.kind = 'COLUMN' AND h.database_id = ").bind(hidden.id).execute()
        }
        suspend fun asset(access: KeyAccess): JsonObject {
            var data: JsonObject? = null
            withMcpAgent(access) { data = it.call("get_asset", mcpArgs("path" to path)).data }
            return checkNotNull(data)
        }
        fun kinds(data: JsonObject) = data["links"]!!.jsonArray.map { it.jsonObject["kind"]!!.jsonPrimitive.content }
        fun only(ids: List<UInt>) =
            KeyAccess(IntegrationScope.READ, seesAll = false, seesDatabaseIds = ids, changesAll = true, emptyList())

        val limited = asset(only(listOf(seen.id)))
        assertEquals(listOf("REFERENCES"), kinds(limited))
        assertNull(limited["linksTruncated"])
        assertEquals("1001", limited["linksOutside"]!!.jsonPrimitive.content)
        for (access in listOf(KeyAccess.toEverything(IntegrationScope.READ), only(listOf(seen.id, hidden.id)))) {
            val whole = asset(access)
            assertEquals(List(1000) { "DERIVED_FROM" }, kinds(whole))
            assertEquals("true", whole["linksTruncated"]!!.jsonPrimitive.content)
            assertNull(whole["linksOutside"])
        }
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${hidden.id}").status)
    }

    @Test
    fun `a path into a hidden database is answered to the byte as a path that leads nowhere`() = testApplication {
        enabled()
        val b = boundary()
        val visible = "${b.seen.name}.public.customers.email"
        val nowhere = "${b.seen.name}.public.nowhere"
        val probes = buildList {
            for (names in b.hiddenPaths) {
                val exact = names.joinToString(".")
                // As spelled, in another case, and quoted: each is answered with what was asked for.
                for (path in listOf(exact, exact.uppercase(), names.joinToString(".") { "\"$it\"" })) {
                    add("get_asset" to mcpArgs("path" to path))
                    add("search_assets" to mcpArgs("within" to path))
                }
                add("list_suggestions" to mcpArgs("within" to exact))
                // Once for each hidden path: a spelling more for it too would take the key over its 120 calls a minute.
                add("list_links" to mcpArgs("within" to exact))
                add("annotate_assets" to mcpArgs("items" to listOf(annotation(visible), annotation(exact))))
                add("add_toadie_references" to mcpArgs("items" to listOf(sameAs(b.seen.name, "shop"), sameAs(exact, "shop"))))
                add("add_links" to mcpArgs("links" to listOf(duplicate(exact, visible))))
                add("add_links" to mcpArgs("links" to listOf(duplicate(visible, exact))))
                // Beside one that leads nowhere, the first of the two is named, whichever it is.
                add("annotate_assets" to mcpArgs("items" to listOf(annotation(exact), annotation(nowhere))))
                add("annotate_assets" to mcpArgs("items" to listOf(annotation(nowhere), annotation(exact))))
            }
        }
        withAuditCapture { capture ->
            withMcpAgent(b.seesOnly(IntegrationScope.WRITE)) { agent ->
                fun denials() = capture.events.filter {
                    it.message == "integration.limit_denied" && it.hasKeyValue("clientId", agent.clientId.toLong())
                }
                agent.call("get_asset", mcpArgs("path" to nowhere)).assertFailed("NOT_FOUND", "No asset at $nowhere")
                assertEquals(emptyList(), denials(), "a path that leads nowhere is no denial")

                val whileHidden = probes.map { (tool, args) -> agent.answer(tool, args) }
                whileHidden.zip(probes).forEach { (answer, probe) -> assertTrue("NOT_FOUND" in answer, "$probe: $answer") }
                val denied = denials()
                val hiddenFirst = probes.filterIndexed { index, _ -> nowhere !in whileHidden[index] }
                assertEquals(probes.size - b.hiddenPaths.size, hiddenFirst.size)
                assertEquals(hiddenFirst.map { it.first }, denied.map { event -> event.keyValuePairs.single { it.key == "tool" }.value })
                assertTrue(denied.all { it.hasKeyValue("limit", "sees") && it.hasKeyValue("databaseId", b.hidden.id.toLong()) })
                assertTrue(denied.all { it.hasKeyValue("clientName", agent.name) })

                // Now the paths really lead nowhere: the key cannot tell the two apart.
                assertEquals(HttpStatusCode.NoContent, b.admin.delete("/api/v1/databases/${b.hidden.id}").status)
                assertEquals(probes.map { (tool, args) -> agent.answer(tool, args) }, whileHidden)
                assertEquals(hiddenFirst.size, denials().size)
            }
        }
    }

    @Test
    fun `a reference to Toadie is judged by its database, a hidden one as one that is not there`() = testApplication {
        enabled()
        val b = boundary()
        val readOnly = b.admin.shopDatabase()
        val table = b.admin.assetAt(readOnly.id, "${readOnly.name}.public.orders")
        val hidden = b.say("${b.schema}.${b.table}", "hidden")
        val request = ToadieReferenceRequest(ToadieReferenceKind.SAME, "resource", "seen")
        val seen = b.admin.postJson("/api/v1/assets/${table.id}/toadie-references", request).body<ToadieReferenceResponse>()
        val ours = b.say("public.orders", "ours")
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            val access = KeyAccess(scope, seesAll = false, listOf(b.seen.id, readOnly.id), changesAll = false, listOf(b.seen.id))
            withAuditCapture { capture ->
                withMcpAgent(access) { agent ->
                    fun denied() = capture.events.filter {
                        it.message == "integration.limit_denied" && it.hasKeyValue("clientId", agent.clientId.toLong())
                    }
                    suspend fun remove(id: Any) = agent.answer("remove_toadie_reference", mcpArgs("referenceId" to id))
                    suspend fun add(vararg paths: String) =
                        agent.call("add_toadie_references", mcpArgs("items" to paths.map { sameAs(it, "added") }))

                    val nowhere = remove(2_000_000_000)
                    assertTrue("NOT_FOUND" in nowhere, nowhere)
                    assertEquals(emptyList(), denied(), "what is not there is no denial")
                    assertEquals(nowhere, remove(hidden.id.toLong()), "$scope: to the byte")
                    assertTrue(denied().single().hasKeyValue("databaseId", b.hidden.id.toLong()))
                    agent.call("remove_toadie_reference", mcpArgs("referenceId" to seen.id.toLong())).assertFailed("FORBIDDEN", table.path)
                    add("${b.seen.name}.public.orders", table.path).assertFailed("FORBIDDEN", table.path)
                    // What is hidden comes before what is only seen, and before any value.
                    val unseen = "${b.hidden.name}.${b.schema}"
                    add(table.path, unseen).assertFailed("NOT_FOUND", "No asset at $unseen")
                    val unfit = listOf(sameAs(table.path, "not an identifier"))
                    agent.call("add_toadie_references", mcpArgs("items" to unfit)).assertFailed("FORBIDDEN")
                    assertEquals(listOf("sees", "changes", "changes", "sees", "changes"), denied().map { event ->
                        event.keyValuePairs.single { it.key == "limit" }.value
                    })
                    assertEquals(0, agent.call("list_suggestions").int("total"))
                    for (kept in listOf(hidden, seen, ours)) {
                        assertEquals(HttpStatusCode.OK, b.admin.get("/api/v1/toadie-references/${kept.id}").status, "$scope")
                    }

                    // The control: in its own database it may.
                    assertFalse(add("${b.seen.name}.public.orders").isError)
                    assertFalse(agent.call("remove_toadie_reference", mcpArgs("referenceId" to ours.id.toLong())).isError)
                }
            }
        }
    }

    private fun annotation(path: String) = mapOf("path" to path, "description" to "Said by an agent")

    private fun duplicate(source: String, target: String) = mapOf("kind" to "DUPLICATES", "source" to source, "target" to target)

    @Test
    fun `a key whose chosen list was emptied sees nothing`() = testApplication {
        enabled()
        val b = boundary()
        val gone = b.admin.addDatabase()
        val access = KeyAccess(IntegrationScope.READ, seesAll = false, listOf(gone.id), changesAll = true, emptyList())
        withMcpAgent(access) { agent ->
            assertEquals(HttpStatusCode.NoContent, b.admin.delete("/api/v1/databases/${gone.id}").status)
            assertNoCanary(b, "list_databases", cases.getValue("list_databases")(agent, b))
            assertEquals(0, agent.call("list_databases").int("total"))
            assertEquals(0, agent.call("list_duplicate_candidates").int("total"))
            assertEquals(0, agent.assetsCarrying("list_classifications", b.classification))
            assertEquals(0, agent.assetsCarrying("list_owners", b.owner))
            for (kind in AssetKind.entries) {
                assertEquals(0, agent.call("search_assets", mcpArgs("kind" to kind.name)).int("total"), kind.name)
            }
            for (path in b.seenAssets.keys) {
                agent.call("get_asset", mcpArgs("path" to path)).assertFailed("NOT_FOUND", "No asset at $path")
            }
            agent.call("search_assets", mcpArgs("within" to b.seen.name)).assertFailed("NOT_FOUND")
        }
    }

    // --- Registries, vocabulary and duplicates ---------------------------------------------------------------------------------

    /** Every entry of a registry tool, from all its pages. `list_classifications` has none and no total: one answer holds it all. */
    private suspend fun McpAgent.entries(tool: String): List<JsonObject> {
        val first = call(tool, mcpArgs("pageSize" to 100))
        val total = first.data["total"]?.jsonPrimitive?.content?.toInt() ?: return first.items
        val all = first.items + (2..(total + 99) / 100).flatMap { call(tool, mcpArgs("page" to it, "pageSize" to 100)).items }
        assertEquals(total, all.size, "$tool: the pages hold what the total says")
        return all
    }

    /** The `assets` count of the entry [key] of a registry tool. */
    private suspend fun McpAgent.assetsCarrying(tool: String, key: String): Int =
        entries(tool).single { it["key"]!!.jsonPrimitive.content == key }["assets"]!!.jsonPrimitive.content.toInt()

    private suspend fun McpAgent.keys(tool: String): List<String> = entries(tool).map { it["key"]!!.jsonPrimitive.content }

    @Test
    fun `the registries are whole for a limited key, and count only what it sees`() = testApplication {
        enabled()
        val b = boundary()
        val onlyHidden = b.admin.createOwner()
        b.admin.setOwner(b.asset(b.schema).id, onlyHidden.id)
        val listed = linkedMapOf<String, List<String>>()
        var vocabulary = ""
        withMcpAgent(IntegrationScope.READ) { agent ->
            // Carried by the hidden schema, table and column and by one seen column; owned: the hidden table and one seen table.
            assertEquals(4, agent.assetsCarrying("list_classifications", b.classification))
            assertEquals(2, agent.assetsCarrying("list_owners", b.owner))
            assertEquals(1, agent.assetsCarrying("list_owners", onlyHidden.key))
            for (tool in listOf("list_classifications", "list_owners")) listed[tool] = agent.keys(tool)
            vocabulary = agent.answer("describe_query_language")
        }
        withMcpAgent(b.seesOnly(IntegrationScope.READ)) { agent ->
            assertEquals(1, agent.assetsCarrying("list_classifications", b.classification))
            assertEquals(1, agent.assetsCarrying("list_owners", b.owner))
            assertEquals(0, agent.assetsCarrying("list_owners", onlyHidden.key))
            for ((tool, keys) in listed) assertEquals(keys, agent.keys(tool), "$tool leaves no entry out")
            // The vocabulary has nothing of any database in it, so it is one text for every key.
            val own = agent.answer("describe_query_language")
            assertEquals(vocabulary, own)
            for (name in listOf(b.seen.name, b.hidden.name, b.canary)) assertFalse(own.contains(name, ignoreCase = true), name)
        }
    }

    @Test
    fun `duplicates are judged among the columns a key sees, as if the hidden database did not exist`() = testApplication {
        enabled()
        val (admin, _) = catalogAdminAndId()
        val tag = "dup" + UUID.randomUUID().toString().take(8)
        val seen = admin.addDatabase()
        val hidden = admin.addDatabase()
        fun table(name: String, vararg columns: String) = TableSnapshot(name, columns = columns.map { columnOf("${it}_$tag", "text") })
        admin.importSchemas(
            seen.id,
            SchemaSnapshot(
                "public",
                tables = listOf(
                    table("a", "alone", "pair", "through", "partly", "settled", "one_t", "onet"),
                    table("b", "pair", "through", "partly", "settled"),
                    table("c", "partly"),
                ),
            ),
        )
        admin.importSchemas(
            hidden.id,
            SchemaSnapshot("public", tables = listOf(table("h", "alone", "pair", "through", "partly", "settled", "onet"))),
        )
        val assets = admin.assetsByPath(seen.id) + admin.assetsByPath(hidden.id)
        fun path(database: DatabaseResponse, table: String, column: String) = "${database.name}.public.$table.${column}_$tag"
        fun id(database: DatabaseResponse, table: String, column: String) = checkNotNull(assets[path(database, table, column)]).id
        // Two seen columns that relate only through the hidden one, by two kinds of link.
        admin.addLink(LinkKind.DERIVED_FROM, id(seen, "a", "through"), id(hidden, "h", "through"))
        admin.addLink(LinkKind.DUPLICATES, id(hidden, "h", "through"), id(seen, "b", "through"))
        // One seen column linked to the hidden one only, the two others to each other.
        admin.addLink(LinkKind.DUPLICATES, id(seen, "a", "partly"), id(hidden, "h", "partly"))
        admin.addLink(LinkKind.DUPLICATES, id(seen, "b", "partly"), id(seen, "c", "partly"))
        // The two seen ones linked to each other, the hidden one to none.
        admin.addLink(LinkKind.DUPLICATES, id(seen, "a", "settled"), id(seen, "b", "settled"))

        /** A group as its number of columns, the columns listed and those of them that are unlinked. */
        data class Group(val count: Int, val columns: List<String>, val unlinked: List<String>)
        fun JsonObject.paths(name: String) = get(name)!!.jsonArray.map { it.jsonPrimitive.content }
        suspend fun McpAgent.groups(): Map<String, Group> {
            val answer = call("list_duplicate_candidates", mcpArgs("q" to tag, "pageSize" to 100))
            val groups = answer.items.associate { item ->
                val name = item["name"]!!.jsonPrimitive.content.removeSuffix("_$tag").replace("_", "")
                name to Group(item["count"]!!.jsonPrimitive.content.toInt(), item.paths("columns"), item.paths("unlinked"))
            }
            assertEquals(groups.size, answer.int("total"))
            assertEquals(groups.size, call("list_duplicate_candidates", mcpArgs("q" to tag, "pageSize" to 1)).int("total"))
            return groups
        }

        withMcpAgent(IntegrationScope.READ) { agent ->
            val groups = agent.groups()
            // Through and partly are linked in all their columns, so they are no candidates for who sees the hidden column.
            assertEquals(setOf("alone", "pair", "settled", "onet"), groups.keys)
            assertEquals(listOf(2, 3, 3, 3), listOf("alone", "pair", "settled", "onet").map { groups.getValue(it).count })
            assertEquals(listOf(path(hidden, "h", "settled")), groups.getValue("settled").unlinked)
        }
        val access = KeyAccess(IntegrationScope.READ, seesAll = false, listOf(seen.id), changesAll = true, emptyList())
        withMcpAgent(access) { agent ->
            val groups = agent.groups()
            // Alone has one column left and onet two of one table: no group. Settled is linked in both of those left.
            assertEquals(setOf("pair", "through", "partly"), groups.keys)
            fun both(column: String) = listOf(path(seen, "a", column), path(seen, "b", column))
            assertEquals(Group(2, both("pair"), both("pair")), groups.getValue("pair"))
            assertEquals(Group(2, both("through"), both("through")), groups.getValue("through"))
            val partly = listOf("a", "b", "c").map { path(seen, it, "partly") }
            assertEquals(Group(3, partly, partly.take(1)), groups.getValue("partly"))
        }
    }

    // --- What no tool shows yet, asked of the services -------------------------------------------------------------------------

    @Test
    fun `the services leave out links into a hidden database from filters and counts too`() = testApplication {
        enabled()
        val b = boundary()
        val assets = AssetService(sharedDatabaseForTests())
        val links = LinkService(sharedDatabaseForTests())
        val reach = Reach.of(seesAll = false, changesAll = true, listed = mapOf(b.seen.id to false))
        suspend fun linked(kind: AssetKind, link: LinkKind, of: Reach): Set<String> = assets.list(
            AssetFilter(kind, databaseId = b.seen.id, linked = link), PageRequest(1, 100, ASSET_DEFAULT_SORT), of,
        ).items.map { it.path.removePrefix("${b.seen.name}.") }.toSet()

        assertEquals(setOf("public.customers.email", "late.notes.body"), linked(AssetKind.COLUMN, LinkKind.DUPLICATES, reach))
        // The lineage of the seen database is the view over orders; all else of it comes from, or goes into, the hidden one.
        val seenLineage = mapOf(
            AssetKind.DATABASE to setOf(b.seen.name),
            AssetKind.SCHEMA to setOf("public"),
            AssetKind.TABLE to setOf("public.orders", "public.order_totals"),
            AssetKind.COLUMN to emptySet(),
        )
        val allLineage = mapOf(
            AssetKind.DATABASE to setOf(b.seen.name),
            AssetKind.SCHEMA to setOf("public", "late"),
            AssetKind.TABLE to setOf("public.orders", "public.order_totals", "public.customers", "late.notes"),
            AssetKind.COLUMN to setOf("public.orders.total", "late.notes.body"),
        )
        for (kind in AssetKind.entries) {
            assertEquals(seenLineage.getValue(kind), linked(kind, LinkKind.DERIVED_FROM, reach), kind.name)
            assertEquals(allLineage.getValue(kind), linked(kind, LinkKind.DERIVED_FROM, Reach.EVERYTHING), kind.name)
        }

        val total = b.asset("public.orders.total")
        val counts = assertNotNull(assets.read(total.id, reach)).linkCounts
        assertEquals(listOf(0, 0, 0, 0, 0), with(counts) { listOf(references, referencedBy, derivedFrom, feeds, duplicates) })
        assertEquals(1, assertNotNull(assets.read(total.id, Reach.EVERYTHING)).linkCounts.references)

        val hidden = b.asset("${b.schema}.${b.table}")
        assertNull(assets.read(hidden.id, reach))
        assertNull(links.listFor(hidden.id, reach))
        assertEquals(0, assertNotNull(links.listFor(total.id, Reach.EVERYTHING)).outside)
    }

    private companion object {
        /** The cases whose answers hold nothing of the hidden database for any key: only counts and ids, tested elsewhere, or no name. */
        val TELL_NOTHING = setOf(
            "describe_query_language",
            "describe_lineage_method",
            "annotate_assets",
            "list_classifications",
            "list_owners",
            "withdraw_suggestions",
            "add_links",
            "remove_link",
            "update_links",
            "add_toadie_references",
            "remove_toadie_reference",
            "import_schema",
        )
    }
}
