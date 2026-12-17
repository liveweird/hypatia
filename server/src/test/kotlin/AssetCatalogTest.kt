package ch.nokillswit

import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetBulkMetadataResponse
import ch.nokillswit.catalog.AssetDetailResponse
import ch.nokillswit.catalog.AssetEventResponse
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.TableType
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.setBody
import io.ktor.client.request.put
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Reading the asset catalog and editing what people know about it: filters, sorting, paging, detail, metadata, bulk, history. */
class AssetCatalogTest {
    private suspend fun HttpClient.assets(databaseId: UInt, query: String): AssetPage {
        val response = get("/api/v1/assets?databaseId=$databaseId&$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.namesOf(databaseId: UInt, query: String): List<String> =
        assets(databaseId, query).items.map { it.name }

    private suspend fun HttpClient.refused(query: String, message: String) {
        val response = get("/api/v1/assets?$query")
        assertEquals(HttpStatusCode.BadRequest, response.status, query)
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
    }

    private suspend fun HttpClient.putMetadata(id: UInt, request: AssetMetadataRequest) = putJson("/api/v1/assets/$id/metadata", request)

    private suspend fun HttpClient.eventsPage(id: UInt, query: String = ""): PageResponse<AssetEventResponse> {
        val response = get("/api/v1/assets/$id/events$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    // --- reading -------------------------------------------------------------------------------------------------------

    @Test
    fun `the list shows one kind at a time, tables by default, with the place of each asset`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()

        assertEquals(setOf("customers", "orders", "order_totals"), admin.namesOf(db.id, "").toSet())
        assertEquals(1, admin.assets(db.id, "kind=DATABASE").total)
        assertEquals(listOf("public"), admin.namesOf(db.id, "kind=SCHEMA"))
        assertEquals(3L, admin.assets(db.id, "kind=TABLE").total)
        assertEquals(8L, admin.assets(db.id, "kind=COLUMN").total)

        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        assertEquals(AssetKind.COLUMN, column.kind)
        assertEquals(db.name, column.databaseName)
        assertEquals("public", column.schemaName)
        assertEquals("orders", column.tableName)
        assertEquals(column.tableId, admin.assetAt(db.id, "${db.name}.public.orders").id)
        assertEquals(column.parentId, column.tableId)
        assertEquals(2, column.position)
        assertEquals(3, admin.assetAt(db.id, "${db.name}.public.orders").childCount)
        assertEquals(3, admin.assetAt(db.id, "${db.name}.public").childCount)
        assertEquals(1, admin.assets(db.id, "kind=DATABASE").items.single().childCount)
    }

    @Test
    fun `the list narrows to a schema, a table or a parent`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        admin.importSchemas(db.id, shopSchema(), shopSchema("archive").copy(tables = listOf(CUSTOMERS_TABLE)))
        val assets = admin.assetsByPath(db.id)
        val publicSchema = assets.getValue("${db.name}.public")
        val customers = assets.getValue("${db.name}.public.customers")

        assertEquals(3L, admin.assets(db.id, "kind=TABLE&schemaId=${publicSchema.id}").total)
        assertEquals(1L, admin.assets(db.id, "kind=SCHEMA&schemaId=${publicSchema.id}").total)
        assertEquals(listOf("id", "email", "name"), admin.namesOf(db.id, "kind=COLUMN&tableId=${customers.id}"))
        assertEquals(1L, admin.assets(db.id, "kind=TABLE&tableId=${customers.id}").total)
        assertEquals(listOf("id", "email", "name"), admin.namesOf(db.id, "kind=COLUMN&parentId=${customers.id}"))
        assertEquals(4L, admin.assets(db.id, "kind=TABLE").total)
        assertEquals(2L, admin.assets(db.id, "kind=SCHEMA").total)
        assertEquals(0L, admin.assets(db.id, "kind=COLUMN&tableId=${publicSchema.id}").total)
    }

    @Test
    fun `text search needs every word in the name, the description or the comment of the database, ignoring case`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        admin.annotateAsset(orders, "Everything a CUSTOMER ever ordered")

        assertEquals(listOf("customers"), admin.namesOf(db.id, "q=people"), "the comment in the database")
        assertEquals(listOf("customers"), admin.namesOf(db.id, "q=PEOPLE%20BUY"))
        assertEquals(listOf("orders"), admin.namesOf(db.id, "q=ever%20ordered"), "Hypatia's description")
        assertEquals(setOf("customers", "orders"), admin.namesOf(db.id, "q=customer").toSet())
        assertEquals(emptyList(), admin.namesOf(db.id, "q=people%20ordered"))
        assertEquals(listOf("total", "total"), admin.namesOf(db.id, "kind=COLUMN&q=tot"))
        assertEquals(3L, admin.assets(db.id, "q=%20%20").total, "blank text filters nothing")
        assertEquals(emptyList(), admin.namesOf(db.id, "q=100%25"), "a percent sign is text, not a wildcard")
        assertEquals(emptyList(), admin.namesOf(db.id, "q=_rder"), "an underscore is text, not a wildcard")
    }

    @Test
    fun `the list filters by table type, data type, description, origin and link kind`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val total = assets.getValue("${db.name}.public.orders.total")
        val email = assets.getValue("${db.name}.public.customers.email")
        admin.annotateAsset(total, "Gross", origin = DataOrigin.CALCULATED)

        assertEquals(listOf("order_totals"), admin.namesOf(db.id, "tableType=VIEW"))
        assertEquals(setOf("customers", "orders"), admin.namesOf(db.id, "tableType=TABLE").toSet())
        assertEquals(emptyList(), admin.namesOf(db.id, "tableType=DICTIONARY"))
        assertEquals(setOf("total", "total"), admin.namesOf(db.id, "kind=COLUMN&dataType=NUMERIC").toSet())
        assertEquals(listOf("email"), admin.namesOf(db.id, "kind=COLUMN&dataType=varying"))

        val described = admin.namesOf(db.id, "kind=COLUMN&described=true")
        assertEquals(listOf("total"), described)
        assertEquals(7L, admin.assets(db.id, "kind=COLUMN&described=false").total)
        assertEquals(listOf("customers"), admin.namesOf(db.id, "described=true"), "a comment in the database is a description")
        assertEquals(setOf("orders", "order_totals"), admin.namesOf(db.id, "described=false").toSet())

        assertEquals(listOf("total"), admin.namesOf(db.id, "kind=COLUMN&origin=CALCULATED"))
        assertEquals(listOf("orders"), admin.namesOf(db.id, "kind=TABLE&origin=CALCULATED"), "a table has what one of its columns has")
        assertEquals(emptyList(), admin.namesOf(db.id, "kind=COLUMN&origin=MANUAL_INPUT"))

        assertEquals(listOf("customer_id", "id"), admin.namesOf(db.id, "kind=COLUMN&linked=REFERENCES").sorted())
        assertEquals(setOf("customers", "orders"), admin.namesOf(db.id, "kind=TABLE&linked=REFERENCES").toSet())
        assertEquals(setOf("order_totals", "orders"), admin.namesOf(db.id, "kind=TABLE&linked=DERIVED_FROM").toSet())
        assertEquals(listOf("public"), admin.namesOf(db.id, "kind=SCHEMA&linked=REFERENCES"))
        assertEquals(1L, admin.assets(db.id, "kind=DATABASE&linked=DERIVED_FROM").total)
        assertEquals(emptyList(), admin.namesOf(db.id, "kind=TABLE&linked=DUPLICATES"))
        assertEquals(emptyList(), admin.namesOf(db.id, "kind=SCHEMA&linked=DUPLICATES"))

        admin.addLink(LinkKind.DUPLICATES, email.id, assets.getValue("${db.name}.public.customers.name").id)
        assertEquals(setOf("email", "name"), admin.namesOf(db.id, "kind=COLUMN&linked=DUPLICATES").toSet())
    }

    @Test
    fun `classification filters see what an asset carries, inherits from above and rolls up from its columns`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val onColumn = admin.addClassification()
        val onTable = admin.addClassification()
        val onSchema = admin.addClassification()
        val onDatabase = admin.addClassification()
        admin.annotateAsset(assets.getValue("${db.name}.public.orders.total"), classificationIds = listOf(onColumn.id))
        admin.annotateAsset(assets.getValue("${db.name}.public.customers"), classificationIds = listOf(onTable.id))
        admin.annotateAsset(assets.getValue("${db.name}.public"), classificationIds = listOf(onSchema.id))
        admin.annotateAsset(assets.getValue(db.name), classificationIds = listOf(onDatabase.id))

        assertEquals(listOf("total"), admin.namesOf(db.id, "kind=COLUMN&classification=${onColumn.key}"))
        assertEquals(listOf("orders"), admin.namesOf(db.id, "kind=TABLE&classification=${onColumn.key}"), "rolled up to its table")
        assertEquals(emptyList(), admin.namesOf(db.id, "kind=SCHEMA&classification=${onColumn.key}"))
        assertEquals(
            setOf("id", "email", "name"),
            admin.namesOf(db.id, "kind=COLUMN&classification=${onTable.key}").toSet(),
            "inherited from the table",
        )
        assertEquals(listOf("customers"), admin.namesOf(db.id, "kind=TABLE&classification=${onTable.key}"))
        assertEquals(8L, admin.assets(db.id, "kind=COLUMN&classification=${onSchema.key}").total)
        assertEquals(3L, admin.assets(db.id, "kind=TABLE&classification=${onDatabase.key}").total)
        assertEquals(
            3L,
            admin.assets(db.id, "kind=TABLE&classification=${onSchema.key}&classification=${onTable.key}").total,
            "either of them",
        )
        assertEquals(emptyList(), admin.namesOf(db.id, "kind=TABLE&unclassified=true"), "the schema and the database classify everything")
        assertEquals(emptyList(), admin.namesOf(db.id, "kind=TABLE&classification=no-such-key"))

        val bare = admin.addDatabase()
        admin.importSchemas(bare.id, shopSchema())
        assertEquals(3L, admin.assets(bare.id, "kind=TABLE&unclassified=true").total)
        val tableOnly = admin.assetAt(bare.id, "${bare.name}.public.customers")
        admin.annotateAsset(tableOnly, classificationIds = listOf(onTable.id))
        assertEquals(setOf("orders", "order_totals"), admin.namesOf(bare.id, "kind=TABLE&unclassified=true").toSet())
        assertEquals(
            setOf("orders.total", "order_totals.total").size,
            admin.assets(bare.id, "kind=COLUMN&unclassified=true&q=total").total.toInt(),
        )
    }

    @Test
    fun `effective classifications of one asset say where each came from`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val onColumn = admin.addClassification()
        val onTable = admin.addClassification()
        val onDatabase = admin.addClassification()
        admin.annotateAsset(assets.getValue("${db.name}.public.customers.email"), classificationIds = listOf(onColumn.id))
        admin.annotateAsset(assets.getValue("${db.name}.public.customers"), classificationIds = listOf(onTable.id, onColumn.id))
        admin.annotateAsset(assets.getValue(db.name), classificationIds = listOf(onDatabase.id))

        val table = admin.assetDetail(assets.getValue("${db.name}.public.customers").id).asset
        assertEquals(setOf(onTable.key, onColumn.key), table.classifications.map { it.key }.toSet())
        assertEquals(listOf(onDatabase.key), table.inheritedClassifications.map { it.key })
        assertEquals(emptyList(), table.columnClassifications, "what the table carries itself is not repeated")

        val column = admin.assetDetail(assets.getValue("${db.name}.public.customers.email").id).asset
        assertEquals(listOf(onColumn.key), column.classifications.map { it.key })
        assertEquals(setOf(onTable.key, onDatabase.key), column.inheritedClassifications.map { it.key }.toSet())

        val sibling = admin.assetDetail(assets.getValue("${db.name}.public.customers.name").id).asset
        assertEquals(emptyList(), sibling.classifications)
        assertEquals(setOf(onTable.key, onColumn.key, onDatabase.key), sibling.inheritedClassifications.map { it.key }.toSet())

        val orders = admin.assetDetail(assets.getValue("${db.name}.public.orders").id).asset
        assertEquals(listOf(onDatabase.key), orders.inheritedClassifications.map { it.key })
        assertEquals(emptyList(), orders.columnClassifications)
        val schema = admin.assetDetail(assets.getValue("${db.name}.public").id).asset
        assertEquals(listOf(onDatabase.key), schema.inheritedClassifications.map { it.key })
    }

    @Test
    fun `removed assets are listed only when asked for`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

        assertEquals(setOf("customers", "orders"), admin.namesOf(db.id, "").toSet())
        assertEquals(listOf("order_totals"), admin.namesOf(db.id, "state=REMOVED"))
        assertEquals(listOf("order_totals"), admin.namesOf(db.id, "state=REMOVED&kind=TABLE"))
        assertEquals(2L, admin.assets(db.id, "state=REMOVED&kind=COLUMN").total)
        assertEquals(AssetState.REMOVED, admin.assets(db.id, "state=REMOVED").items.single().state)
        admin.refused("state=DELETED", "Unknown state")
        admin.refused("state=GONE", "Unknown state")
    }

    @Test
    fun `the list sorts by any column of the table, by path by default, and pages`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")

        assertEquals(listOf("id", "email", "name"), admin.namesOf(db.id, "kind=COLUMN&tableId=${customers.id}"), "by position")
        assertEquals(listOf("name", "email", "id"), admin.namesOf(db.id, "kind=COLUMN&tableId=${customers.id}&sort=-path"))
        assertEquals(listOf("email", "id", "name"), admin.namesOf(db.id, "kind=COLUMN&tableId=${customers.id}&sort=name"))
        assertEquals(listOf("name", "id", "email"), admin.namesOf(db.id, "kind=COLUMN&tableId=${customers.id}&sort=-name"))
        assertEquals(listOf("id", "email", "name"), admin.namesOf(db.id, "kind=COLUMN&tableId=${customers.id}&sort=position"))
        assertEquals(
            listOf("id", "customer_id", "total"),
            admin.namesOf(db.id, "kind=COLUMN&tableId=${orders.id}&sort=dataType"),
            "bigint, integer, numeric",
        )
        assertEquals(listOf("total", "customer_id", "id"), admin.namesOf(db.id, "kind=COLUMN&tableId=${orders.id}&sort=-dataType"))
        assertEquals(listOf("customers"), admin.namesOf(db.id, "sort=rowEstimate").take(1), "unknown estimates come last")
        assertEquals(listOf("customers"), admin.namesOf(db.id, "sort=-rowEstimate").take(1))
        assertEquals(3, admin.namesOf(db.id, "sort=byteLength").size)
        assertEquals(3, admin.namesOf(db.id, "sort=annotatedAt").size)
        val byId = admin.assets(db.id, "kind=COLUMN&sort=id").items.map { it.id }
        assertEquals(byId.sorted(), byId)
        assertEquals(byId.sortedDescending(), admin.assets(db.id, "kind=COLUMN&sort=-id").items.map { it.id })

        val ordered = admin.assets(db.id, "kind=COLUMN&sort=id")
        val second = admin.assets(db.id, "kind=COLUMN&sort=id&pageSize=3&page=2")
        assertEquals(ordered.items.drop(3).take(3).map { it.id }, second.items.map { it.id })
        assertEquals(8L, second.total)
        assertEquals(2, second.page)
        assertEquals(3, second.pageSize)
        assertEquals(emptyList(), admin.assets(db.id, "kind=COLUMN&pageSize=3&page=9").items)
    }

    @Test
    fun `a filter that cannot be read is a 400 that names it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        admin.refused("kind=VIEW", "Unknown kind")
        admin.refused("origin=SOMEWHERE", "Unknown origin")
        admin.refused("tableType=BASE", "Unknown tableType")
        admin.refused("linked=KNOWS", "Unknown linked")
        admin.refused("databaseId=-1", "databaseId must be a non-negative integer")
        admin.refused("schemaId=abc", "schemaId must be a non-negative integer")
        admin.refused("tableId=1.5", "tableId")
        admin.refused("parentId=-5", "parentId")
        admin.refused("databaseId=1&databaseId=2", "must not be repeated")
        admin.refused("described=maybe", "described must be true or false")
        admin.refused("unclassified=1", "unclassified must be true or false")
        admin.refused("q=${"w".repeat(201)}", "q must be at most 200 characters")
        admin.refused("dataType=${"w".repeat(201)}", "dataType must be at most 200 characters")
        admin.refused("sort=colour", "Unknown sort field")
        admin.refused("classification=a%00b", "NUL")
        admin.refused("page=0", "page must be >= 1")
        admin.refused("pageSize=0", "pageSize must be between")
        admin.refused("pageSize=10000", "pageSize must be between")
        admin.refused((1..51).joinToString("&") { "classification=k$it" }, "Too many classification values")
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/assets").status)
    }

    @Test
    fun `a table's detail has its keys and how many links of each kind touch it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")

        val detail = admin.assetDetail(customers.id)
        assertEquals(listOf(KeyKind.PRIMARY_KEY, KeyKind.UNIQUE), detail.keys.map { it.kind })
        assertEquals(listOf("customers_pkey", "customers_email_key"), detail.keys.map { it.name })
        assertEquals(listOf("email"), detail.keys.last().columns)
        assertNull(detail.keys.last().definition)
        assertEquals(1, detail.linkCounts.referencedBy, "orders point at customers")
        assertEquals(0, detail.linkCounts.references)
        val ordersLinks = admin.assetDetail(orders.id).linkCounts
        assertEquals(1, ordersLinks.references)
        assertEquals(1, ordersLinks.feeds, "the view reads from orders")
        assertEquals(0, ordersLinks.derivedFrom)
        assertEquals(0, ordersLinks.duplicates)
        val view = admin.assetDetail(admin.assetAt(db.id, "${db.name}.public.order_totals").id)
        assertEquals(1, view.linkCounts.derivedFrom)
        assertEquals(emptyList(), view.keys)
        assertEquals(
            emptyList(),
            admin.assetDetail(admin.assetAt(db.id, "${db.name}.public.customers.id").id).keys,
            "only tables have keys",
        )

        val one = admin.assetAt(db.id, "${db.name}.public.customers.email")
        val two = admin.assetAt(db.id, "${db.name}.public.customers.name")
        admin.addLink(LinkKind.DUPLICATES, one.id, two.id)
        assertEquals(1, admin.assetDetail(one.id).linkCounts.duplicates)
        assertEquals(1, admin.assetDetail(two.id).linkCounts.duplicates)
        assertEquals(1, admin.assetDetail(customers.id).linkCounts.duplicates, "a link inside the table is one, not one per end")
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/assets/999999999").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/assets/999999999/links").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/assets/999999999/events").status)
    }

    // --- writing metadata ----------------------------------------------------------------------------------------------

    @Test
    fun `a metadata update replaces everything, counts a revision and leaves a history entry saying what changed`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val first = admin.addClassification()
        val second = admin.addClassification()

        val response = admin.putMetadata(
            column.id,
            AssetMetadataRequest("  Gross total  ", DataOrigin.CALCULATED, "nightly job", listOf(first.id, second.id), revision = 0, null),
        )

        assertEquals(HttpStatusCode.NoContent, response.status)
        val after = admin.assetDetail(column.id).asset
        assertEquals("Gross total", after.description)
        assertEquals(DataOrigin.CALCULATED, after.origin)
        assertEquals("nightly job", after.originNote)
        assertEquals(1L, after.revision)
        assertEquals(setOf(first.key, second.key), after.classifications.map { it.key }.toSet())
        assertNotNull(after.annotatedAt)
        assertEquals("Test", after.annotatedByName)
        assertEquals(1L, admin.get("/api/v1/classifications/${first.id}").body<ClassificationResponse>().assetCount)

        val event = admin.eventsPage(column.id).items.single()
        assertEquals(AssetEventType.METADATA_CHANGED, event.type)
        assertEquals(adminId, event.userId)
        assertEquals(false, event.byAgent)
        assertEquals("description,origin,originNote,classifications", event.params["changed"])
        assertNull(event.params["description.to"], "free text is named in the history, never copied into it")
        assertNull(event.params["originNote.to"])
        assertEquals("CALCULATED", event.params["origin.to"])
        assertEquals(setOf(first.key, second.key), event.params.getValue("classifications.added").split(",").toSet())

        admin.putMetadata(column.id, AssetMetadataRequest(null, null, null, listOf(second.id), revision = 1, null))
        val cleared = admin.assetDetail(column.id).asset
        assertNull(cleared.description, "what is left out is cleared")
        assertNull(cleared.origin)
        assertNull(cleared.originNote)
        assertEquals(listOf(second.key), cleared.classifications.map { it.key })
        assertEquals(2L, cleared.revision)
        val newest = admin.eventsPage(column.id).items.first()
        assertEquals(first.key, newest.params["classifications.removed"])
        assertNull(newest.params["description.from"])
        assertEquals("CALCULATED", newest.params["origin.from"])
    }

    @Test
    fun `a text with half of a character is refused by name, and its text is not in the answer`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")

        // A description cut in the middle of an emoji: JSON can carry the lone half as an escape; the database would store a "?".
        val body = io.ktor.http.content.TextContent(
            """{"description":"visible-text-\ud83d","classificationIds":[],"revision":0,"ownerId":null}""",
            io.ktor.http.ContentType.Application.Json,
        )
        val response = admin.put("/api/v1/assets/${column.id}/metadata") { setBody(body) }

        assertEquals(HttpStatusCode.BadRequest, response.status)
        val detail = response.body<ProblemDetail>().detail.orEmpty()
        assertContains(detail, "description")
        assertFalse("visible-text" in detail)
        assertEquals(0L, admin.assetDetail(column.id).asset.revision)
        val whole = admin.putMetadata(
            column.id,
            AssetMetadataRequest("whole \uD83D\uDE00 emoji", null, null, emptyList(), revision = 0, ownerId = null),
        )
        assertEquals(HttpStatusCode.NoContent, whole.status)
        assertEquals("whole \uD83D\uDE00 emoji", admin.assetDetail(column.id).asset.description)
    }

    @Test
    fun `an update that changes nothing is accepted and leaves no revision, no history and no audit event`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        admin.annotateAsset(column, "Stays")

        withAuditCapture { capture ->
            val same = admin.putMetadata(column.id, AssetMetadataRequest("Stays", null, null, emptyList(), revision = 1, null))
            assertEquals(HttpStatusCode.NoContent, same.status)
            val blank = admin.putMetadata(column.id, AssetMetadataRequest(" Stays ", null, "   ", emptyList(), revision = 1, null))
            assertEquals(HttpStatusCode.NoContent, blank.status)
            assertTrue(capture.events.none { it.message == "asset.metadata_updated" && it.hasKeyValue("assetId", column.id.toLong()) })
        }
        assertEquals(1L, admin.assetDetail(column.id).asset.revision)
        assertEquals(1, admin.eventsPage(column.id).total)
    }

    @Test
    fun `an update from a stale revision is a 409, and the checks run in the order not found, conflict, bad request`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        admin.annotateAsset(column, "Version one")

        val stale = admin.putMetadata(column.id, AssetMetadataRequest("Version two", null, null, emptyList(), revision = 0, null))
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals("Somebody changed this asset in the meantime", stale.body<ProblemDetail>().detail)
        assertEquals("Version one", admin.assetDetail(column.id).asset.description)

        val unknownAndStale = admin.putMetadata(column.id, AssetMetadataRequest(null, null, null, listOf(999_999_999u), revision = 0, null))
        assertEquals(HttpStatusCode.Conflict, unknownAndStale.status)
        val unknown = admin.putMetadata(column.id, AssetMetadataRequest(null, null, null, listOf(999_999_999u), revision = 1, null))
        assertEquals(HttpStatusCode.BadRequest, unknown.status)
        assertEquals("Unknown classification: 999999999", unknown.body<ProblemDetail>().detail)
        assertEquals(
            HttpStatusCode.NotFound,
            admin.putMetadata(999_999_999u, AssetMetadataRequest(null, null, null, listOf(999_999_999u), revision = 5, null)).status,
        )
        assertEquals(1L, admin.assetDetail(column.id).asset.revision)
    }

    @Test
    fun `a deleted classification cannot be given and the limits of description, note and classifications hold`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val gone = admin.addClassification()
        admin.delete("/api/v1/classifications/${gone.id}")
        suspend fun refused(request: AssetMetadataRequest, message: String) {
            val response = admin.putMetadata(column.id, request)
            assertEquals(HttpStatusCode.BadRequest, response.status, message)
            assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
        }

        refused(AssetMetadataRequest(null, null, null, listOf(gone.id), 0, null), "Unknown classification")
        refused(AssetMetadataRequest("d".repeat(10_001), null, null, emptyList(), 0, null), "description must be at most 10000")
        refused(AssetMetadataRequest(null, null, "n".repeat(2_001), emptyList(), 0, null), "originNote must be at most 2000")
        refused(AssetMetadataRequest("bad\u0000text", null, null, emptyList(), 0, null), "description")
        refused(AssetMetadataRequest(null, null, null, (1u..51u).toList(), 0, null), "at most 50 classifications")
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putMetadata(column.id, AssetMetadataRequest("d".repeat(10_000), null, "n".repeat(2_000), emptyList(), 0, null)).status,
        )
        assertEquals(10_000, admin.assetDetail(column.id).asset.description?.length)
        assertEquals(1L, admin.assetDetail(column.id).asset.revision)
    }

    @Test
    fun `a removed asset keeps its metadata and can still be edited, a deleted one cannot`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val view = admin.assetAt(db.id, "${db.name}.public.order_totals")
        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

        assertEquals(
            HttpStatusCode.NoContent,
            admin.putMetadata(view.id, AssetMetadataRequest("Retired view", null, null, emptyList(), 0, null)).status,
        )
        assertEquals(AssetState.REMOVED, admin.assetDetail(view.id).asset.state)
        admin.delete("/api/v1/databases/${db.id}")
        val again = admin.putMetadata(view.id, AssetMetadataRequest("Again", null, null, emptyList(), 1, null))
        assertEquals(HttpStatusCode.NotFound, again.status)
    }

    @Test
    fun `anybody signed in edits metadata and reads the history`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")

        val response = user.putMetadata(column.id, AssetMetadataRequest("From a user", null, null, emptyList(), 0, null))

        assertEquals(HttpStatusCode.NoContent, response.status)
        assertEquals("From a user", user.assetDetail(column.id).asset.description)
        assertEquals(1, user.eventsPage(column.id).total)
        assertEquals(
            HttpStatusCode.Unauthorized,
            jsonClient()
                .putJson("/api/v1/assets/${column.id}/metadata", AssetMetadataRequest(null, null, null, emptyList(), 0, null)).status,
        )
    }

    @Test
    fun `a bulk update adds and removes classifications and sets an origin on many assets at once`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val columns = admin.assetsByPath(db.id).filterValues { it.kind == AssetKind.COLUMN && it.tableName == "customers" }.values.toList()
        val one = admin.addClassification()
        val two = admin.addClassification()
        admin.annotateAsset(columns[0], "Keep me", DataOrigin.MANUAL_INPUT, "form", listOf(two.id))

        val added = admin.postJson(
            "/api/v1/assets/metadata",
            AssetBulkMetadataRequest(
                columns.map { it.id } + columns[0].id,
                addClassificationIds = listOf(one.id),
                origin = DataOrigin.API_IMPORT,
            ),
        )

        assertEquals(HttpStatusCode.OK, added.status)
        assertEquals(AssetBulkMetadataResponse(changed = 3, unchanged = 0), added.body())
        val after = columns.map { admin.assetDetail(it.id).asset }
        assertTrue(after.all { it.origin == DataOrigin.API_IMPORT && one.key in it.classifications.map { c -> c.key } })
        assertEquals("Keep me", after[0].description, "a bulk update leaves the rest alone")
        assertEquals("form", after[0].originNote)
        assertEquals(setOf(one.key, two.key), after[0].classifications.map { it.key }.toSet())
        assertEquals(2L, after[0].revision)
        assertEquals(1L, after[1].revision)

        val again = admin.postJson(
            "/api/v1/assets/metadata",
            AssetBulkMetadataRequest(columns.map { it.id }, addClassificationIds = listOf(one.id)),
        )
        assertEquals(AssetBulkMetadataResponse(changed = 0, unchanged = 3), again.body())
        assertEquals(1, admin.eventsPage(columns[1].id).total, "nothing changed, nothing recorded")

        val removed = admin.postJson(
            "/api/v1/assets/metadata",
            AssetBulkMetadataRequest(columns.map { it.id }, removeClassificationIds = listOf(one.id, two.id)),
        )
        assertEquals(AssetBulkMetadataResponse(changed = 3, unchanged = 0), removed.body())
        val details = columns.map { admin.assetDetail(it.id).asset }
        assertTrue(details.all { it.classifications.isEmpty() && it.origin == DataOrigin.API_IMPORT })
        assertEquals(AssetEventType.METADATA_CHANGED, admin.eventsPage(columns[0].id).items.first().type)
    }

    @Test
    fun `a bulk update is refused whole when anything in it is wrong`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val classification = admin.addClassification()
        suspend fun refused(request: AssetBulkMetadataRequest, status: HttpStatusCode, message: String) {
            val response = admin.postJson("/api/v1/assets/metadata", request)
            assertEquals(status, response.status, message)
            assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
        }

        refused(AssetBulkMetadataRequest(emptyList(), listOf(classification.id)), HttpStatusCode.BadRequest, "between 1 and 500")
        refused(AssetBulkMetadataRequest((1u..501u).toList(), listOf(classification.id)), HttpStatusCode.BadRequest, "between 1 and 500")
        refused(
            AssetBulkMetadataRequest(listOf(column.id), listOf(classification.id), listOf(classification.id)),
            HttpStatusCode.BadRequest,
            "both added and removed",
        )
        refused(AssetBulkMetadataRequest(listOf(column.id), (1u..51u).toList()), HttpStatusCode.BadRequest, "at most 50")
        refused(AssetBulkMetadataRequest(listOf(column.id), listOf(999_999_999u)), HttpStatusCode.BadRequest, "Unknown classification")
        refused(
            AssetBulkMetadataRequest(listOf(column.id, 999_999_999u), listOf(classification.id)),
            HttpStatusCode.NotFound,
            "Asset 999999999 not found",
        )
        assertEquals(emptyList(), admin.assetDetail(column.id).asset.classifications, "the valid asset was not touched either")
        assertEquals(0, admin.eventsPage(column.id).total)
    }

    @Test
    fun `the history is newest first, can be sorted and paged, and tells links and renames apart from edits`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val other = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
        admin.annotateAsset(column, "One")
        val link = admin.addLink(LinkKind.DERIVED_FROM, other.id, column.id)
        admin.annotateAsset(column, "Two")

        val all = admin.eventsPage(column.id)
        assertEquals(
            listOf(AssetEventType.METADATA_CHANGED, AssetEventType.LINK_ADDED, AssetEventType.METADATA_CHANGED),
            all.items.map { it.type },
        )
        val added = all.items[1]
        assertEquals("DERIVED_FROM", added.params["kind"])
        assertEquals("IN", added.params["direction"])
        assertEquals(other.path, added.params["other"])
        assertEquals(other.id.toString(), added.params["otherId"])
        assertEquals("OUT", admin.eventsPage(other.id).items.first().params["direction"])
        assertEquals(link.source.id, other.id)

        assertEquals(all.items.reversed().map { it.id }, admin.eventsPage(column.id, "?sort=id").items.map { it.id })
        assertEquals(all.items.map { it.id }, admin.eventsPage(column.id, "?sort=-timestamp").items.map { it.id })
        val page = admin.eventsPage(column.id, "?pageSize=1&page=2")
        assertEquals(listOf(all.items[1].id), page.items.map { it.id })
        assertEquals(3L, page.total)
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/assets/${column.id}/events?sort=type").status)
    }

    @Test
    fun `an asset response is the same asset whichever way it is reached`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val listed: AssetResponse = admin.assetAt(db.id, "${db.name}.public.customers.email")

        val detail: AssetDetailResponse = admin.assetDetail(listed.id)

        assertEquals(listed, detail.asset)
        assertEquals("character varying(200)", listed.dataType)
        assertEquals("character varying", listed.typeName)
        assertEquals(200, listed.charLength)
        assertEquals(true, listed.nullable)
        assertEquals(true, listed.inUnique)
        assertEquals(false, listed.inPrimaryKey)
        assertNull(listed.tableType)
        assertNull(listed.rowEstimate)
        assertEquals(TableType.TABLE, admin.assetAt(db.id, "${db.name}.public.customers").tableType)
        assertEquals(1_000L, admin.assetAt(db.id, "${db.name}.public.customers").rowEstimate)
    }
}
