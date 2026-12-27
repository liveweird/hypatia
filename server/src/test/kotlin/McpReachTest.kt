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
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkService
import ch.nokillswit.catalog.Reach
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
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
 * a tool that is limited may. A new tool gets a case here; [NOT_YET_LIMITED] names those that still answer from the whole catalog.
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
                columns = listOf(columnOf("$canary-parent", "integer")),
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

    // --- The sweep -------------------------------------------------------------------------------------------------------------

    /** The calls of one tool that could tell of the hidden database, as whole answers. */
    private val cases: Map<String, suspend (McpAgent, Boundary) -> List<String>> = mapOf(
        "list_databases" to { agent, _ -> listOf(agent.answer("list_databases", mcpArgs("pageSize" to 100))) },
        "search_assets" to { agent, b -> searches(b).map { agent.answer("search_assets", it) } },
        "get_asset" to { agent, b -> b.seenAssets.keys.map { agent.answer("get_asset", mcpArgs("path" to it)) } },
        "describe_query_language" to { agent, _ -> listOf(agent.answer("describe_query_language")) },
        // It names only what the key sees: a hidden path would be echoed by its own refusal, which the test of the paths below holds.
        "annotate_assets" to { agent, b ->
            val answer = agent.answer("annotate_assets", mcpArgs("items" to b.seenAssets.keys.map(::annotation)))
            // A refusal would hold no canary either: only a call that did its work says anything.
            assertTrue("\"mode\":\"suggested\"" in answer, answer)
            listOf(answer)
        },
    )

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
    fun `every tool has a case here or is named as not yet limited`() = testApplication {
        enabled()
        withMcpAgent(IntegrationScope.READ) { agent ->
            assertEquals(emptySet(), cases.keys.intersect(NOT_YET_LIMITED), "a limited tool leaves the list")
            assertEquals(agent.toolNames(), cases.keys + NOT_YET_LIMITED)
        }
    }

    @Test
    fun `no answer of a limited tool says anything of a database the key does not see`() = testApplication {
        enabled()
        val b = boundary()
        // The fixture can be seen: a key without a reach is told the canary by every case that could tell it.
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            for ((tool, case) in cases - TELL_NOTHING) {
                assertTrue(case(agent, b).any { b.canary in it }, "$tool never shows the hidden database, even to who sees it")
            }
        }
        withMcpAgent(b.seesOnly(IntegrationScope.WRITE)) { agent ->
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
                add("annotate_assets" to mcpArgs("items" to listOf(annotation(visible), annotation(exact))))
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
            for (kind in AssetKind.entries) {
                assertEquals(0, agent.call("search_assets", mcpArgs("kind" to kind.name)).int("total"), kind.name)
            }
            for (path in b.seenAssets.keys) {
                agent.call("get_asset", mcpArgs("path" to path)).assertFailed("NOT_FOUND", "No asset at $path")
            }
            agent.call("search_assets", mcpArgs("within" to b.seen.name)).assertFailed("NOT_FOUND")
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
        /** The cases whose answers hold nothing of the hidden database for any key: no vocabulary of its own, only counts. */
        val TELL_NOTHING = setOf("describe_query_language", "annotate_assets")

        /**
         * These still answer from, or write to, the whole catalog; each step that limits one takes it from here. `get_asset` is not
         * among them, but the suggestions it shows are not limited yet either.
         */
        val NOT_YET_LIMITED = setOf(
            "list_classifications",
            "list_owners",
            "run_query",
            "list_duplicate_candidates",
            "list_suggestions",
            "add_links",
            "remove_link",
            "withdraw_suggestions",
            "import_schema",
        )
    }
}
