package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * `list_links` over the real endpoint: the links within a database, schema, table or column, what narrows them, and what a key that
 * does not see every database is told of them (beside `McpReachTest`, which sweeps it with the other tools).
 */
class McpLinkListTest {

    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    /**
     * The shop (two links the database declares: `orders.customer_id` references `customers.id`, the view `order_totals` is derived
     * from `orders`) with a second schema, `late`, and four entered links, in the order of their ids: [sum] by a person, [copy] and
     * [same] likewise, and [inLate] within `late`.
     */
    private class Shop(
        val admin: HttpClient,
        val database: DatabaseResponse,
        private val assets: Map<String, AssetResponse>,
    ) {
        lateinit var declared: List<UInt>
        var sum: UInt = 0u
        var copy: UInt = 0u
        var same: UInt = 0u
        var inLate: UInt = 0u

        fun path(path: String) = if (path.isEmpty()) database.name else "${database.name}.$path"

        fun asset(path: String) = assets.getValue(path(path))

        val all get() = declared + listOf(sum, copy, same, inLate)
    }

    private fun lateSchema() = schema("late", tbl("notes", columnOf("body", "text"), columnOf("copy", "text")))

    private suspend fun HttpClient.enter(request: LinkRequest): UInt {
        val response = postJson("/api/v1/links", request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body<LinkResponse>().id
    }

    private suspend fun ApplicationTestBuilder.shop(): Shop {
        val admin = catalogAdmin()
        val database = admin.addDatabase(freshName("shop"))
        admin.importSchemas(database.id, shopSchema(), lateSchema())
        val shop = Shop(admin, database, admin.assetsByPath(database.id))
        withMcpAgent(IntegrationScope.READ) { agent ->
            shop.declared = agent.links(shop.path("")).items.map { it.id() }
        }
        fun link(kind: LinkKind, source: String, target: String, note: String, transformation: LinkTransformation? = null) =
            LinkRequest(kind, shop.asset(source).id, shop.asset(target).id, transformation, note)
        shop.sum = admin.enter(
            link(
                LinkKind.DERIVED_FROM, "public.order_totals.total", "public.orders.total", SUM_NOTE, LinkTransformation.AGGREGATED,
            ),
        )
        shop.copy = admin.enter(
            link(LinkKind.DERIVED_FROM, "public.order_totals.customer_id", "public.orders.customer_id", "Żółty 100% copy_of it"),
        )
        shop.same = admin.enter(link(LinkKind.DUPLICATES, "public.customers.email", "public.customers.name", "The copyXof 1000"))
        shop.inLate = admin.enter(link(LinkKind.DERIVED_FROM, "late.notes.copy", "late.notes.body", "Stays in late"))
        return shop
    }

    private suspend fun McpAgent.links(within: String, vararg more: Pair<String, Any?>): McpOutcome =
        call("list_links", mcpArgs("within" to within, "pageSize" to 100, *more)).also { assertFalse(it.isError, it.message) }

    private fun JsonObject.id(): UInt = getValue("linkId").jsonPrimitive.content.toUInt()

    private fun McpOutcome.ids(): List<UInt> = items.map { it.id() }.also { assertEquals(it.size, int("total"), "$data") }

    private val McpOutcome.outside: Int? get() = data["linksOutside"]?.jsonPrimitive?.content?.toInt()

    @Test
    fun `lists the links within a database, schema, table or column, oldest first, as get_asset words them`() = testApplication {
        enabled()
        val shop = shop()
        withMcpAgent(IntegrationScope.READ) { agent ->
            assertEquals(2, shop.declared.size)
            val view = viewLink(agent, shop)
            val references = shop.declared.single { it != view }
            val expected = mapOf(
                "" to shop.all,
                "public" to shop.declared + listOf(shop.sum, shop.copy, shop.same),
                "late" to listOf(shop.inLate),
                "public.orders" to shop.declared + listOf(shop.sum, shop.copy),
                "public.customers" to listOf(references, shop.same),
                "public.order_totals" to listOf(view, shop.sum, shop.copy),
                "public.orders.total" to listOf(shop.sum),
                "public.orders.id" to emptyList(),
            )
            for ((path, ids) in expected) {
                val listed = agent.links(shop.path(path))
                assertEquals(ids.sorted(), listed.ids(), path)
                assertNull(listed.outside, "a key that sees everything is told no such number: $path")
                // `get_asset` lists the links of a table or a column only, those `list_links` has for it, word for word.
                if (path.isNotEmpty() && shop.asset(path).kind != AssetKind.SCHEMA) {
                    val detail = agent.call("get_asset", mcpArgs("path" to shop.path(path))).data["links"]?.jsonArray.orEmpty()
                    assertEquals(detail.map { it.jsonObject }.sortedBy { it.id() }, listed.items, path)
                }
            }
            val sum = agent.links(shop.path("public.orders.total")).items.single()
            assertEquals(setOf("linkId", "kind", "source", "target", "provenance", "transformation", "note"), sum.keys)
            assertEquals(shop.path("public.order_totals.total"), sum.getValue("source").jsonPrimitive.content)
            assertEquals(shop.path("public.orders.total"), sum.getValue("target").jsonPrimitive.content)
            assertEquals(SUM_NOTE, sum.getValue("note").jsonPrimitive.content)
            val declared = agent.links(shop.path("public.orders.customer_id"), "provenance" to "DATABASE").items.single()
            assertEquals("orders_customer_fk", declared.getValue("constraint").jsonPrimitive.content)
        }
    }

    /** The link the database declares for the view. */
    private suspend fun viewLink(agent: McpAgent, shop: Shop): UInt =
        agent.links(shop.path("public.order_totals"), "provenance" to "DATABASE").ids().single()

    @Test
    fun `narrows by the end that is within, by kind, provenance and the words of the note`() = testApplication {
        enabled()
        val shop = shop()
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            val source = shop.path("public.orders.id")
            val target = shop.path("public.customers.id")
            val added = agent.call(
                "add_links",
                mcpArgs("links" to listOf(mapOf("kind" to "DUPLICATES", "source" to source, "target" to target))),
            )
            assertEquals(1, added.int("added"), added.message)
            val byAgent = agent.links(shop.path(""), "provenance" to "AGENT").ids().single()

            val view = viewLink(agent, shop)
            val references = shop.declared.single { it != view }
            val orders = shop.path("public.orders")
            val fromOrders = agent.links(orders, "end" to "SOURCE").ids()
            val intoOrders = agent.links(orders, "end" to "TARGET").ids()
            // A duplicate is stored from the lower id, which is the column of customers.
            assertEquals(listOf(references), fromOrders)
            assertEquals(listOf(view, shop.sum, shop.copy, byAgent).sorted(), intoOrders)
            assertEquals((fromOrders + intoOrders).sorted(), agent.links(orders, "end" to "EITHER").ids())
            for (end in listOf("SOURCE", "TARGET")) {
                assertEquals(shop.all + byAgent, agent.links(shop.path(""), "end" to end).ids(), "the whole database: $end")
            }
            assertEquals(listOf(shop.sum), agent.links(shop.path("public.order_totals.total"), "end" to "SOURCE").ids())
            assertEquals(emptyList(), agent.links(shop.path("public.order_totals.total"), "end" to "TARGET").ids())

            suspend fun whole(vararg args: Pair<String, Any?>) = agent.links(shop.path(""), *args).ids()
            assertEquals(listOf(view, shop.sum, shop.copy, shop.inLate).sorted(), whole("kind" to "DERIVED_FROM"))
            assertEquals(listOf(shop.same, byAgent), whole("kind" to "DUPLICATES"))
            assertEquals(listOf(references), whole("kind" to "REFERENCES"))
            assertEquals(shop.declared, whole("provenance" to "DATABASE"))
            assertEquals(listOf(shop.sum, shop.copy, shop.same, shop.inLate), whole("provenance" to "USER"))

            assertEquals(listOf(shop.sum), whole("noteContains" to "FOUND IN THE CODE OF billing:"))
            assertEquals(listOf(shop.sum), whole("noteContains" to "up to.\n\nFound"), "across the lines of a note")
            assertEquals(listOf(shop.copy), whole("noteContains" to "zolty"), "ignoring case and accents")
            // What means something to LIKE stands for itself: neither the note with `1000` nor the one with `copyXof` is found.
            assertEquals(listOf(shop.copy), whole("noteContains" to "100%"))
            assertEquals(listOf(shop.copy), whole("noteContains" to "copy_of"))
            assertEquals(emptyList(), whole("noteContains" to "x".repeat(200)))
            assertEquals(listOf(shop.sum), whole("noteContains" to "the", "kind" to "DERIVED_FROM", "provenance" to "USER"))
            // A blank one is none, as a blank `q` of the other lists is: the declared links, which have no note, are listed too.
            for (blank in listOf("", " ", " \n\t ")) assertEquals(shop.all + byAgent, whole("noteContains" to blank), "'$blank'")
        }
    }

    @Test
    fun `pages the links, and one entered meanwhile lands on the last page`() = testApplication {
        enabled()
        val shop = shop()
        withMcpAgent(IntegrationScope.READ) { agent ->
            suspend fun page(number: Int, size: Int = 4) =
                agent.call("list_links", mcpArgs("within" to shop.path(""), "page" to number, "pageSize" to size))
            val pages = (1..3).map { page(it) }
            assertEquals(shop.all.chunked(4), pages.take(2).map { outcome -> outcome.items.map { it.id() } })
            assertEquals(emptyList(), pages[2].items, "a page past the end is empty")
            pages.forEachIndexed { index, outcome ->
                assertEquals(listOf(index + 1, 4, shop.all.size), listOf("page", "pageSize", "total").map(outcome::int))
            }
            val plain = agent.call("list_links", mcpArgs("within" to shop.path("")))
            assertEquals(listOf(1, 20), listOf(plain.int("page"), plain.int("pageSize")))
            assertEquals(emptyList(), page(Int.MAX_VALUE, size = 100).items)

            val entered = shop.admin.addLink(LinkKind.DERIVED_FROM, shop.asset("late.notes.body").id, shop.asset("public.orders.id").id)
            assertEquals(shop.all.chunked(4)[0], page(1).items.map { it.id() })
            assertEquals((shop.all + entered.id).chunked(4)[1], page(2).items.map { it.id() })
        }
    }

    @Test
    fun `refuses what it cannot read, and then a path that leads nowhere`() = testApplication {
        enabled()
        val shop = shop()
        val nowhere = shop.path("public.nowhere")
        withMcpAgent(IntegrationScope.READ) { agent ->
            suspend fun call(vararg args: Pair<String, Any?>) = agent.call("list_links", mcpArgs(*args))
            call().assertFailed("BAD_REQUEST", "within is required")
            call("within" to 1).assertFailed("BAD_REQUEST", "within must be a string")
            call("within" to nowhere).assertFailed("NOT_FOUND", "No asset at $nowhere")
            val unreadable = listOf(
                ("end" to "BOTH") to "end must be one of SOURCE, TARGET, EITHER",
                ("kind" to "LINEAGE") to "kind must be one of REFERENCES, DERIVED_FROM, DUPLICATES",
                ("provenance" to "PERSON") to "provenance must be one of DATABASE, USER, AGENT",
                ("noteContains" to "x".repeat(201)) to "noteContains must be at most 200 characters",
                ("noteContains" to "a\u0000b") to "noteContains must not contain control characters",
                ("page" to 0) to "page must be between",
                ("pageSize" to 101) to "pageSize must be between",
            )
            for ((argument, message) in unreadable) {
                // Judged before the path: the same answer wherever the call points.
                for (within in listOf(shop.path(""), nowhere)) {
                    call("within" to within, argument).assertFailed("BAD_REQUEST", message)
                }
            }
        }
    }

    @Test
    fun `lists a link with an end that is no longer in its database wherever its ends were, marked, as get_asset does`() = testApplication {
        enabled()
        val shop = shop()
        // A column goes (`total` of the view, where `sum` starts) and a whole table (`late.notes`, which holds both ends of `inLate`
        // and only the target of `intoNotes`).
        val intoNotes = shop.admin.addLink(LinkKind.DERIVED_FROM, shop.asset("public.customers.name").id, shop.asset("late.notes.body").id)
        val view = ORDER_TOTALS_VIEW.copy(columns = ORDER_TOTALS_VIEW.columns.filter { it.name != "total" })
        shop.admin.importSchemas(
            shop.database.id,
            schema("public", CUSTOMERS_TABLE, ORDERS_TABLE, view),
            schema("late", tbl("other", columnOf("a", "text"))),
        )
        val inactive = setOf(shop.sum, shop.inLate, intoNotes.id)
        withMcpAgent(IntegrationScope.READ) { agent ->
            fun List<JsonObject>.inactive() = associate { it.id() to it["inactive"]?.jsonPrimitive?.content }
            fun marked(ids: List<UInt>) = ids.associateWith { id -> "true".takeIf { id in inactive } }
            // The references are the one declared link that ends at customers.
            val references = shop.declared.single { it != viewLink(agent, shop) }
            val expected = mapOf(
                "" to shop.all + intoNotes.id,
                "public" to shop.declared + listOf(shop.sum, shop.copy, shop.same, intoNotes.id),
                "late" to listOf(shop.inLate, intoNotes.id),
                "public.customers" to listOf(references, shop.same, intoNotes.id),
            )
            for ((path, ids) in expected) assertEquals(marked(ids), agent.links(shop.path(path)).items.inactive(), "'$path'")
            // What was removed has no path to be asked by; its links are found from the other end and from what holds it.
            for (gone in listOf("late.notes", "late.notes.body")) {
                agent.call("list_links", mcpArgs("within" to shop.path(gone))).assertFailed("NOT_FOUND", "No asset at ${shop.path(gone)}")
            }
            val into = agent.links(shop.path("public.customers.name"), "end" to "SOURCE").items.inactive()
            assertEquals(marked(listOf(intoNotes.id)), into)
            val assets = mapOf("public.orders.total" to listOf(shop.sum), "public.customers.name" to listOf(shop.same, intoNotes.id))
            for ((path, ids) in assets) {
                val asset = agent.call("get_asset", mcpArgs("path" to shop.path(path))).data
                assertEquals(marked(ids), asset.getValue("links").jsonArray.map { it.jsonObject }.inactive(), path)
            }
        }
    }

    @Test
    fun `a key that does not see a database gets no link into it, only their number whatever narrows the list`() = testApplication {
        enabled()
        val shop = shop()
        val secret = "secret" + UUID.randomUUID().toString().take(8)
        val hidden = shop.admin.addDatabase()
        shop.admin.importSchemas(hidden.id, schema("public", tbl("vault", columnOf("a", "text"), columnOf("b", "text"))))
        val vault = shop.admin.assetsByPath(hidden.id)
        fun vault(column: String) = vault.getValue("${hidden.name}.public.vault.$column").id
        // One from the shop into the hidden database and one from it into the shop: of different kinds, both with a secret note.
        val total = shop.asset("public.orders.total").id
        val email = shop.asset("public.customers.email").id
        shop.admin.enter(LinkRequest(LinkKind.DERIVED_FROM, total, vault("a"), note = "$secret one"))
        shop.admin.enter(LinkRequest(LinkKind.REFERENCES, vault("b"), email, note = "$secret two"))

        val access = KeyAccess(IntegrationScope.READ, seesAll = false, listOf(shop.database.id), changesAll = true, emptyList())
        withMcpAgent(access) { agent ->
            val everything = agent.links(shop.path(""))
            assertEquals(shop.all, everything.ids())
            assertEquals(2, everything.outside)
            // The number is the place's and the end's: were it narrowed by the rest, it would tell what a hidden note says.
            val narrowings: List<Pair<String, Any?>> = listOf(
                "kind" to "DUPLICATES",
                "kind" to "DERIVED_FROM",
                "provenance" to "DATABASE",
                "provenance" to "AGENT",
                "noteContains" to secret,
                "noteContains" to "$secret one",
                "noteContains" to "nothing has these words",
            )
            for (narrowing in narrowings) {
                val narrowed = agent.links(shop.path(""), narrowing)
                assertEquals(2, narrowed.outside, "$narrowing")
                if (narrowing.first == "noteContains") assertEquals(emptyList(), narrowed.ids(), "$narrowing")
            }
            val past = agent.call("list_links", mcpArgs("within" to shop.path(""), "page" to 9))
            assertEquals(listOf(shop.all.size, 2), listOf(past.int("total"), past.outside))

            assertEquals(1, agent.links(shop.path("public.orders"), "end" to "SOURCE").outside)
            assertNull(agent.links(shop.path("public.orders"), "end" to "TARGET").outside, "absent when there is none")
            assertEquals(1, agent.links(shop.path("public.customers"), "end" to "TARGET").outside)
            assertEquals(1, agent.links(shop.path("public.orders.total")).outside)
            assertNull(agent.links(shop.path("late")).outside)
            assertNull(agent.links(shop.path("public.orders.id")).outside)
        }
        withMcpAgent(IntegrationScope.READ) { agent ->
            val whole = agent.links(shop.path(""))
            assertEquals(shop.all.size + 2, whole.ids().size)
            assertNull(whole.outside)
            assertEquals(2, agent.links(shop.path(""), "noteContains" to secret).ids().size)
        }

        // A database that cannot be told is left out of the catalog altogether: its links are in no number either.
        try {
            damage("databases", "engine = 'NOT_OURS'", hidden.id)
            for (key in listOf(access, KeyAccess.toEverything(IntegrationScope.READ))) {
                withMcpAgent(key) { agent ->
                    val listed = agent.links(shop.path(""))
                    assertEquals(shop.all, listed.ids())
                    assertNull(listed.outside)
                }
            }
        } finally {
            damage("databases", "engine = 'POSTGRESQL'", hidden.id)
        }
    }

    private companion object {
        const val SUM_NOTE = "What a customer's orders add up to.\n\nFound in the code of billing: src/Totals.kt, refresh of orders."
    }
}
