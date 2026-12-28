package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.MAX_COUNTED_ASSETS
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCounts
import ch.nokillswit.suggestions.SuggestionPage
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * How many suggestions wait about a table or a column (`GET /api/v1/suggestions/counts`) and the list filter that finds the same
 * assets (`hasWaitingSuggestions`). The number is the `total` of the list of suggestions the badge leads to, and the filter finds a
 * row exactly when its number is above zero: both are asked of every table and column of a database, with a link entered from one
 * end and found from the other, a key's and another key's suggestions, a decided one, a removed asset and a damaged row.
 */
class SuggestionCountsTest {
    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String) = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun counts(ids: Collection<UInt>): SuggestionCounts {
            val response = admin.get("/api/v1/suggestions/counts?" + ids.joinToString("&") { "assetId=$it" })
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        suspend fun countsOf(vararg assets: AssetResponse): Map<UInt, Int> =
            counts(assets.map { it.id }).items.associate { it.assetId to it.pending }

        /** The `total` of the list of suggestions the badge of [asset] leads to. */
        suspend fun listTotal(asset: AssetResponse): Long {
            val scope = if (asset.kind == AssetKind.TABLE) "tableId" else "assetId"
            val response = admin.get("/api/v1/suggestions?$scope=${asset.id}&pageSize=1")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body<SuggestionPage>().total
        }

        /**
         * For the tables and the columns of this database in [state]: the number is the total of the list it leads to, and the
         * filter (true and false) finds a row exactly when its number is above zero. Every asset asked has an entry.
         */
        suspend fun assertAgreement(label: String, state: AssetState = AssetState.ACTIVE) {
            for (kind in listOf(AssetKind.TABLE, AssetKind.COLUMN)) {
                val everyone = assetsOf(kind, "&state=$state")
                val counts = counts(everyone.map { it.id }).items.associate { it.assetId to it.pending }
                assertEquals(everyone.map { it.id }.sorted(), counts.keys.sorted(), "$label: an entry for each $kind")
                everyone.forEach { assertEquals(listTotal(it), counts.getValue(it.id).toLong(), "$label: ${it.path}") }
                val waiting = everyone.filter { counts.getValue(it.id) > 0 }.map { it.id }.toSet()
                val has = assetsOf(kind, "&state=$state&hasWaitingSuggestions=true").map { it.id }.toSet()
                val none = assetsOf(kind, "&state=$state&hasWaitingSuggestions=false").map { it.id }.toSet()
                assertEquals(waiting, has, "$label: $kind that have some")
                assertEquals(everyone.map { it.id }.toSet() - waiting, none, "$label: $kind that have none")
            }
        }

        suspend fun assetsOf(kind: AssetKind, query: String = ""): List<AssetResponse> {
            val response = admin.get("/api/v1/assets?kind=$kind&databaseId=${database.id}&pageSize=100$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body<AssetPage>().items
        }
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        block(Shop(admin, admin.shopDatabase()))
    }

    /** What the two keys of the tests suggest: five suggestions, one of them a link from `orders.customer_id` to `customers.id`. */
    private suspend fun Shop.suggestSomething(first: SuggestingKey, second: SuggestingKey) {
        val customers = asset("customers")
        val email = asset("customers.email")
        first.suggest(
            SuggestedDescription(customers.id, "The table of people"),
            SuggestedDescription(email.id, "Where we write to them"),
            SuggestedDescription(asset("orders.customer_id").id, "Who bought"),
            SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, asset("orders.customer_id").id, asset("customers.id").id)),
        )
        second.suggest(SuggestedDescription(email.id, "The address"))
    }

    @Test
    fun `a waiting correction of a link counts at both its ends, as the list counts it`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val link = shop.admin.addLink(LinkKind.REFERENCES, shop.asset("orders.total").id, shop.asset("customers.name").id)
                settle()
                key.correct(link, "Words")
                val source = shop.asset("orders.total")
                val target = shop.asset("customers.name")

                assertEquals(mapOf(source.id to 1, target.id to 1), shop.countsOf(source, target))
                assertEquals(1, shop.countsOf(shop.asset("orders"))[shop.asset("orders").id])
                assertEquals(0, shop.countsOf(shop.asset("customers"))[shop.asset("customers").id], "a table counts a link at its source")
                shop.assertAgreement("a correction")
            }
        }
    }

    @Test
    fun `the number is the total of the list it leads to, for every table and column, with a link counted at both its ends`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { first ->
                    withSuggestingKey { second ->
                        val before = shop.assetsOf(AssetKind.TABLE) + shop.assetsOf(AssetKind.COLUMN)
                        assertEquals(before.map { it.id }.sorted(), shop.counts(before.map { it.id }).items.map { it.assetId })
                        assertEquals(setOf(0), shop.counts(before.map { it.id }).items.map { it.pending }.toSet(), "nothing waits yet")

                        shop.suggestSomething(first, second)
                        val counts = shop.counts(before.map { it.id }).items.associate { it.assetId to it.pending }
                        before.forEach { assertEquals(shop.listTotal(it), counts.getValue(it.id).toLong(), it.path) }
                        // The table: about itself and its columns (a link by its source only); the column: about it and links at it.
                        assertEquals(3, counts[shop.asset("customers").id], "its own, and the address from two keys")
                        assertEquals(2, counts[shop.asset("orders").id], "the description of a column and the link that starts there")
                        assertEquals(0, counts[shop.asset("order_totals").id])
                        assertEquals(2, counts[shop.asset("customers.email").id], "two keys")
                        assertEquals(2, counts[shop.asset("orders.customer_id").id], "a description and the link at its source")
                        assertEquals(1, counts[shop.asset("customers.id").id], "the link at its target")
                        assertEquals(0, counts[shop.asset("customers.name").id])
                    }
                }
            }
        }

    @Test
    fun `a decided suggestion, a damaged row and a deleted database stop counting, and the numbers follow the list`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { first ->
                    withSuggestingKey { second ->
                        shop.suggestSomething(first, second)
                        val email = shop.asset("customers.email")
                        val table = shop.asset("customers")
                        assertEquals(2, shop.countsOf(email)[email.id])

                        // Approved: confirmed metadata now, no longer waiting.
                        val ids = first.ids()
                        val decision = shop.admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids.take(1)))
                        assertEquals(HttpStatusCode.OK, decision.status, decision.bodyAsText())
                        assertEquals(2, shop.countsOf(table)[table.id], "the table's own description was the first")

                        // A name nobody knows leaves the row out of the list and of the number.
                        damage("suggestions", "kind = 'DAMAGED_KIND'", second.ids().single())
                        assertEquals(1, shop.countsOf(email)[email.id])
                        assertEquals(shop.listTotal(email), shop.countsOf(email).getValue(email.id).toLong())

                        // A database that left the catalog takes its assets out of every answer.
                        assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${shop.database.id}").status)
                        assertEquals(emptyList(), shop.counts(listOf(email.id, table.id)).items)
                    }
                }
            }
        }

    @Test
    fun `an id that is no table or column has no entry, a repeated id is one, and the limits are the contract's`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                val schema = shop.assetsOf(AssetKind.SCHEMA).single()
                key.suggest(SuggestedDescription(column.id, "About it"), SuggestedDescription(schema.id, "About its schema"))
                val unknown = 2_000_000_000u
                val counts = shop.counts(listOf(unknown, schema.id, shop.assetsOf(AssetKind.DATABASE).single().id, column.id, column.id))
                val entries = counts.items.map { it.assetId to it.pending }
                assertEquals(listOf(column.id to 1), entries, "only the column; a schema is not asked")

                val ok = (1..MAX_COUNTED_ASSETS).joinToString("&") { "assetId=$it" }
                assertEquals(HttpStatusCode.OK, shop.admin.get("/api/v1/suggestions/counts?$ok").status)
                listOf(
                    "",
                    "?assetId=",
                    "?assetId=-1",
                    "?assetId=abc",
                    "?assetId=${column.id}&assetId=1.5",
                    "?assetId=99999999999",
                    "?$ok&assetId=${MAX_COUNTED_ASSETS + 1}",
                ).forEach {
                    val response = shop.admin.get("/api/v1/suggestions/counts$it")
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$it: ${response.bodyAsText()}")
                }
            }
        }
    }

    @Test
    fun `any signed-in person may ask, an anonymous caller and a key's token may not`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                key.suggest(SuggestedDescription(column.id, "About it"))
                val user = catalogUser()
                val response = user.get("/api/v1/suggestions/counts?assetId=${column.id}")
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                assertEquals(1, response.body<SuggestionCounts>().items.single().pending)
                assertFalse(response.bodyAsText().contains("About it"), "a count says nothing of what was suggested")

                assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/suggestions/counts?assetId=${column.id}").status)
                val owner = TestUsers.seed(uniqueEmail("counts-bearer"), "pw")
                val (id, apiKey) = TestIntegrationClients.service.create("counts-bearer", owner, IntegrationScope.WRITE)
                try {
                    val withKey = jsonClient().get("/api/v1/suggestions/counts?assetId=${column.id}") {
                        header(HttpHeaders.Authorization, "Bearer $apiKey")
                    }
                    assertEquals(HttpStatusCode.Unauthorized, withKey.status)
                } finally {
                    TestIntegrationClients.service.revoke(id)
                }
            }
        }
    }

    @Test
    fun `the filter finds a table or column exactly when its number is above zero, and says nothing of what waits`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    shop.suggestSomething(first, second)
                    val classification = shop.admin.addClassification()
                    first.suggest(SuggestedClassification(shop.asset("orders.total").id, classification.id, add = true))
                    for (kind in listOf(AssetKind.TABLE, AssetKind.COLUMN)) {
                        val everyone = shop.assetsOf(kind)
                        val counts = shop.counts(everyone.map { it.id }).items.associate { it.assetId to it.pending }
                        val expectedWaiting = everyone.filter { counts.getValue(it.id) > 0 }.map { it.id }.toSet()
                        assertTrue(expectedWaiting.isNotEmpty() && expectedWaiting.size < everyone.size, "$kind: some do, some do not")

                        val of = "/api/v1/assets?kind=$kind&databaseId=${shop.database.id}&pageSize=100&hasWaitingSuggestions="
                        val has = shop.admin.get(of + "true")
                        assertEquals(HttpStatusCode.OK, has.status, has.bodyAsText())
                        val hasPage = has.body<AssetPage>()
                        assertEquals(expectedWaiting, hasPage.items.map { it.id }.toSet(), "$kind: has")
                        assertEquals(expectedWaiting.size.toLong(), hasPage.total)
                        val none = shop.admin.get(of + "false")
                        val nonePage = none.body<AssetPage>()
                        assertEquals(everyone.map { it.id }.toSet() - expectedWaiting, nonePage.items.map { it.id }.toSet(), "$kind: none")
                        assertEquals(everyone.size.toLong(), hasPage.total + nonePage.total)

                        listOf("The table of people", "Where we write to them", "Who bought", "The address", classification.key).forEach {
                            assertFalse(has.bodyAsText().contains(it), "nothing suggested is in the list")
                        }
                    }
                    // It combines with the others, and the list's own `total` follows.
                    val narrowed = shop.assetsOf(AssetKind.COLUMN, "&hasWaitingSuggestions=true&q=email")
                    assertEquals(listOf("email"), narrowed.map { it.name })
                    assertEquals(
                        emptyList(),
                        shop.assetsOf(AssetKind.TABLE, "&hasWaitingSuggestions=true&described=false&tableType=VIEW").map { it.name },
                    )
                }
            }
        }
    }

    @Test
    fun `the filter is for tables and columns, strict, and not repeated`() = testApplication {
        shop { shop ->
            listOf(
                "kind=SCHEMA&hasWaitingSuggestions=true",
                "kind=DATABASE&hasWaitingSuggestions=false",
                "hasWaitingSuggestions=yes",
                "hasWaitingSuggestions=true&hasWaitingSuggestions=false",
            ).forEach {
                val response = shop.admin.get("/api/v1/assets?databaseId=${shop.database.id}&$it")
                assertEquals(HttpStatusCode.BadRequest, response.status, "$it: ${response.bodyAsText()}")
            }
            // Blank is absent, as for every filter.
            assertEquals(HttpStatusCode.OK, shop.admin.get("/api/v1/assets?kind=SCHEMA&hasWaitingSuggestions=").status)
        }
    }

    @Test
    fun `a removed column and a removed table keep their suggestions, and the number, the filter and the list agree for them`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val total = shop.asset("orders.total")
                    val view = shop.asset("order_totals")
                    val viewColumn = shop.asset("order_totals.customer_id")
                    key.suggest(
                        SuggestedDescription(total.id, "About the total"),
                        SuggestedDescription(view.id, "About the view"),
                        SuggestedDescription(viewColumn.id, "About its column"),
                        SuggestedDescription(shop.asset("customers.email").id, "About the address"),
                    )
                    val withoutTotal = ORDERS_TABLE.copy(columns = ORDERS_TABLE.columns.filter { it.name != "total" })
                    val gone = shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, withoutTotal))
                    shop.admin.importSchemas(shop.database.id, gone, complete = true)

                    val removedColumn = shop.admin.assetAt(shop.database.id, total.path, AssetState.REMOVED)
                    val removedView = shop.admin.assetAt(shop.database.id, view.path, AssetState.REMOVED)
                    assertEquals(AssetState.REMOVED, removedColumn.state)
                    assertEquals(mapOf(removedColumn.id to 1), shop.countsOf(removedColumn))
                    assertEquals(mapOf(removedView.id to 2), shop.countsOf(removedView), "its own and its column's")
                    shop.assertAgreement("removed", AssetState.REMOVED)
                    shop.assertAgreement("active", AssetState.ACTIVE)
                    assertEquals(
                        setOf(removedView.id),
                        shop.assetsOf(AssetKind.TABLE, "&state=REMOVED&hasWaitingSuggestions=true").map { it.id }.toSet(),
                    )
                }
            }
        }

    @Test
    fun `a link inside one table counts once for the table, and a link between two tables counts for its source table only`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val email = shop.asset("customers.email")
                    val name = shop.asset("customers.name")
                    val customers = shop.asset("customers")
                    val orders = shop.asset("orders")
                    key.suggest(
                        SuggestedLink(LinkRequest(LinkKind.DUPLICATES, email.id, name.id)),
                        // From a table to a table: `customers` is the other end, which the badge of a table does not count.
                        SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, orders.id, customers.id)),
                    )
                    val counts = shop.countsOf(email, name, customers, orders)
                    assertEquals(1, counts[email.id], "the source of the first link")
                    assertEquals(1, counts[name.id], "its target")
                    assertEquals(1, counts[customers.id], "the first link once, though both ends are in it")
                    assertEquals(1, counts[orders.id], "the source of the second link")
                    shop.assertAgreement("links")
                    // The suggestions about the table as a link's other end are found from that end by the list, as the page says.
                    assertEquals(1L, shop.admin.get("/api/v1/suggestions?assetId=${customers.id}").body<SuggestionPage>().total)
                }
            }
        }

    @Test
    fun `a damaged database leaves its suggestions out of every number, and a link into it counts as the list counts it`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val good = Shop(admin, admin.shopDatabase())
            val bad = Shop(admin, admin.shopDatabase())
            try {
                withSuggestingKey { key ->
                    val everyAsset = listOf(AssetKind.TABLE, AssetKind.COLUMN).flatMap { kind -> good.assetsOf(kind) + bad.assetsOf(kind) }
                    val badCustomers = bad.asset("customers")
                    val badEmail = bad.asset("customers.email")
                    val badId = bad.asset("customers.id")
                    val goodSource = good.asset("orders.customer_id")
                    key.suggest(
                        SuggestedDescription(badEmail.id, "In the database that gets damaged"),
                        SuggestedDescription(good.asset("customers.email").id, "In the sound one"),
                        SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, goodSource.id, badId.id)),
                        SuggestedLink(LinkRequest(LinkKind.DERIVED_FROM, bad.asset("orders.total").id, good.asset("customers.id").id)),
                    )
                    assertEquals(1, good.countsOf(badEmail)[badEmail.id])

                    damage("databases", "engine = 'DAMAGED_ENGINE'", bad.database.id)
                    try {
                        val counts = good.counts(everyAsset.map { it.id }).items.associate { it.assetId to it.pending }
                        assertEquals(0, counts[badEmail.id], "about an asset of the damaged database: left out")
                        assertEquals(0, counts[badCustomers.id])
                        assertEquals(1, counts[goodSource.id], "a link that starts in the sound database and ends in the damaged one")
                        everyAsset.forEach { assertEquals(good.listTotal(it), counts.getValue(it.id).toLong(), it.path) }
                        val listed = admin.get("/api/v1/assets?kind=COLUMN&databaseId=${bad.database.id}&pageSize=100")
                        assertEquals(emptyList(), listed.body<AssetPage>().items, "no list shows it")
                    } finally {
                        damage("databases", "engine = 'POSTGRESQL'", bad.database.id)
                    }
                    good.assertAgreement("good, once the other is sound again")
                }
            } finally {
                listOf(good, bad).forEach { admin.delete("/api/v1/databases/${it.database.id}") }
            }
        }
}
