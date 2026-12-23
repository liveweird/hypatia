package ch.nokillswit

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.catalog.TableType
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.sync.SchemaDocumentRequest
import ch.nokillswit.sync.SyncAction
import ch.nokillswit.sync.SyncRunDetail
import ch.nokillswit.sync.SyncRequest
import ch.nokillswit.sync.SyncRunPage
import ch.nokillswit.sync.SyncSource
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.sync.SyncSummary
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A schema document imported over HTTP (`POST /databases/{id}/schema-document`): what it writes, keeps and refuses. */
class SchemaImportTest {
    private suspend fun HttpClient.database(id: UInt): DatabaseResponse = get("/api/v1/databases/$id").body()

    private suspend fun HttpClient.runs(databaseId: UInt, query: String = ""): SyncRunPage =
        get("/api/v1/databases/$databaseId/sync-runs$query").body()

    @Test
    fun `a preview computes the changes and writes nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()

        val preview = admin.importDoc(db.id, SchemaDocumentRequest(preview = true, schemas = listOf(shopSchema())))

        assertTrue(preview.run.preview)
        assertEquals(SyncStatus.SUCCEEDED, preview.run.status)
        assertEquals(SyncSource.DOCUMENT, preview.run.source)
        assertEquals(AssetCounts(schemas = 1, tables = 3, columns = 8), preview.run.summary.added)
        assertEquals(1, preview.changesTotal)
        assertEquals(setOf(db.name), admin.assetsByPath(db.id).keys, "only the database's own root asset exists")
        val after = admin.database(db.id)
        assertEquals(AssetCounts(), after.counts)
        assertNull(after.lastSync, "a preview is not the database's latest import")
        assertEquals(listOf(preview.run.id), admin.runs(db.id).items.map { it.id })
    }

    @Test
    fun `an import writes the schema, its structure and its keys, and becomes the latest import`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()

        val run = admin.importSchemas(db.id, shopSchema())

        assertEquals(SyncStatus.SUCCEEDED, run.run.status)
        assertFalse(run.run.preview)
        assertNotNull(run.run.finishedAt)
        assertFalse(run.run.startedByAgent)
        assertEquals(
            listOf(SyncAction.ADDED to AssetKind.SCHEMA),
            run.changes.map { it.action to it.kind },
        )
        val loaded = admin.database(db.id)
        assertEquals(AssetCounts(schemas = 1, tables = 3, columns = 8), loaded.counts)
        assertEquals(run.run.id, loaded.lastSync?.id)

        val assets = admin.assetsByPath(db.id)
        val total = assets.getValue("${db.name}.public.orders.total")
        assertEquals("numeric(10,2)", total.dataType)
        assertEquals("numeric", total.typeName)
        assertEquals(10, total.numericPrecision)
        assertEquals(2, total.numericScale)
        assertEquals(true, total.nullable)
        assertTrue(assets.getValue("${db.name}.public.orders.customer_id").inForeignKey)
        assertTrue(assets.getValue("${db.name}.public.customers.id").inPrimaryKey)
        assertTrue(assets.getValue("${db.name}.public.customers.email").inUnique)
        val customers = assets.getValue("${db.name}.public.customers")
        assertEquals("People who buy", customers.comment)
        assertEquals(1_000L, customers.rowEstimate)
        assertEquals(TableType.TABLE, customers.tableType)
        assertEquals(3, customers.childCount)
        assertEquals(TableType.VIEW, assets.getValue("${db.name}.public.order_totals").tableType)
        assertEquals("Main schema", assets.getValue("${db.name}.public").comment)
        assertEquals(0L, total.revision, "an import never counts as an annotation")
        assertNull(total.annotatedAt)

        val keys = admin.assetDetail(customers.id).keys
        assertEquals(listOf("customers_pkey", "customers_email_key"), keys.map { it.name })
        assertEquals(listOf("id"), keys.first().columns)
        assertEquals("Test", run.run.startedByName)
    }

    @Test
    fun `the values of an enumeration are imported, queried and compared`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        fun states(vararg states: String) = SchemaSnapshot(
            "public",
            tables = listOf(
                TableSnapshot(
                    "t",
                    columns = listOf(
                        columnOf("state", "public.state", allowedValues = states.toList()),
                        columnOf("size", "enum('s','m')"),
                        columnOf("plain", "text", allowedValues = emptyList()),
                    ),
                ),
            ),
        )
        admin.importSchemas(db.id, states("new", "paid", "lost"))

        val state = admin.assetsByPath(db.id).getValue("${db.name}.public.t.state")
        assertEquals(listOf("new", "paid", "lost"), state.allowedValues)
        assertEquals(listOf("s", "m"), admin.assetsByPath(db.id).getValue("${db.name}.public.t.size").allowedValues)
        assertNull(admin.assetsByPath(db.id).getValue("${db.name}.public.t.plain").allowedValues)
        suspend fun found(condition: String) =
            admin.queryPage("MATCH (c) WHERE c.database = '${db.name}' AND $condition RETURN c").items.map { it.name }.sorted()
        assertEquals(listOf("state"), found("'paid' IN c.allowedValues"))
        assertEquals(listOf("size", "state"), found("c.allowedValues IS NOT NULL"))
        assertEquals(listOf("plain"), found("c.allowedValues IS NULL AND c.dataType = 'text'"))
        assertEquals(listOf("state"), found("c.allowedValues =~ 'n.w'"))
        assertEquals(emptyList(), found("'PAID' IN c.allowedValues"))

        val changed = admin.importSchemas(db.id, states("new", "lost", "sent")).changes.single()
        assertEquals(
            mapOf("changed" to "allowedValues", "allowedValues.added" to "sent", "allowedValues.removed" to "paid"),
            changed.details,
        )
        assertEquals(0, admin.importSchemas(db.id, states("sent", "new", "lost")).changesTotal, "a new order is not worth a line")
        assertEquals(listOf("sent", "new", "lost"), admin.assetsByPath(db.id).getValue(state.path).allowedValues, "but it is kept")

        val unclear = admin.importSchemas(db.id, states("yes,no", "new")).changes.single()
        assertEquals(mapOf("changed" to "allowedValues"), unclear.details, "a comma would read as two values")
        val twice = admin.postJson("/api/v1/databases/${db.id}/schema-document", SchemaDocumentRequest(schemas = listOf(states("a", "a"))))
        assertEquals(HttpStatusCode.BadRequest, twice.status)

        val tooMany = states(*Array(501) { "v$it" })
        val response = admin.postJson("/api/v1/databases/${db.id}/schema-document", SchemaDocumentRequest(schemas = listOf(tooMany)))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `importing the same document again changes nothing and says so`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        admin.importSchemas(db.id, shopSchema())
        val before = admin.assetsByPath(db.id)

        val again = admin.importSchemas(db.id, shopSchema(), complete = true)

        assertEquals(0, again.changesTotal)
        assertEquals(emptyList(), again.changes)
        assertEquals(SyncSummary(), again.run.summary)
        assertEquals(before.mapValues { it.value.id }, admin.assetsByPath(db.id).mapValues { it.value.id })
        assertEquals(2, admin.runs(db.id).total)
    }

    @Test
    fun `an invalid document is a 400 with the reason, leaves a failed run and writes nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val duplicated = shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, CUSTOMERS_TABLE))

        val response = admin.postJson("/api/v1/databases/${db.id}/schema-document", SchemaDocumentRequest(schemas = listOf(duplicated)))

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), "Duplicate table in schema public: customers")
        val failed = admin.runs(db.id).items.single()
        assertEquals(SyncStatus.FAILED, failed.status)
        assertEquals(ConnectionProblem.INVALID_DOCUMENT, failed.problem)
        assertContains(failed.problemDetail.orEmpty(), "Duplicate table")
        assertNotNull(failed.finishedAt)
        assertEquals(AssetCounts(), admin.database(db.id).counts)
        assertEquals(failed.id, admin.database(db.id).lastSync?.id, "a failed import is still the latest one")
    }

    @Test
    fun `a reference to a table nobody described fails the whole import and rolls it back`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val dangling = TableSnapshot("a", columns = listOf(columnOf("x", "integer")), references = listOf(fkOf("fk", "x", "nowhere")))

        val response = admin.postJson(
            "/api/v1/databases/${db.id}/schema-document",
            SchemaDocumentRequest(schemas = listOf(shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, dangling)))),
        )

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), "refers to an unknown table: nowhere")
        assertEquals(AssetCounts(), admin.database(db.id).counts, "the valid part was not kept")
        assertEquals(ConnectionProblem.INVALID_DOCUMENT, admin.runs(db.id).items.single().problem)
    }

    @Test
    fun `an unknown database is a 404 and a malformed document a 400`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        assertEquals(
            HttpStatusCode.NotFound,
            admin.postJson("/api/v1/databases/999999999/schema-document", SchemaDocumentRequest(schemas = emptyList())).status,
        )
        val db = admin.addDatabase()
        val malformed = admin.post("/api/v1/databases/${db.id}/schema-document") {
            contentType(ContentType.Application.Json)
            setBody("""{"schemas":[{"tables":[]}]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
    }

    @Test
    fun `only an administrator imports, everybody reads the runs`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val user = catalogUser()

        assertEquals(
            HttpStatusCode.Forbidden,
            user.postJson("/api/v1/databases/${db.id}/schema-document", SchemaDocumentRequest(schemas = emptyList())).status,
        )
        assertEquals(HttpStatusCode.Forbidden, user.postJson("/api/v1/databases/${db.id}/sync-runs", SyncRequest()).status)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/databases/${db.id}/sync-runs").status)

        val run = user.runs(db.id).items.single()
        assertEquals(HttpStatusCode.OK, user.get("/api/v1/databases/${db.id}/sync-runs/${run.id}").status)
    }

    @Test
    fun `runs are listed newest first, can be paged and read one by one with their changes`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val first = admin.importSchemas(db.id, shopSchema()).run
        val second = admin.importSchemas(db.id, shopSchema()).run
        val third = admin.importDocument(db.id, preview = true).run

        assertEquals(listOf(third.id, second.id, first.id), admin.runs(db.id).items.map { it.id })
        assertEquals(listOf(first.id, second.id, third.id), admin.runs(db.id, "?sort=id").items.map { it.id })
        val page = admin.runs(db.id, "?pageSize=2&page=2")
        assertEquals(listOf(first.id), page.items.map { it.id })
        assertEquals(3L, page.total)

        val detail = admin.get("/api/v1/databases/${db.id}/sync-runs/${first.id}").body<SyncRunDetail>()
        assertEquals(first.id, detail.run.id)
        assertEquals(1, detail.changes.size)
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/databases/${db.id}/sync-runs?sort=started").status)
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/databases/${db.id}/sync-runs?pageSize=0").status)
    }

    private suspend fun HttpClient.importDocument(databaseId: UInt, preview: Boolean): SyncRunDetail =
        importDoc(databaseId, SchemaDocumentRequest(preview = preview, schemas = listOf(shopSchema())))

    @Test
    fun `a run of another database or an unknown one is a 404`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val one = admin.addDatabase()
        val other = admin.shopDatabase()
        val run = admin.runs(other.id).items.single()

        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/databases/${one.id}/sync-runs/${run.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/databases/${other.id}/sync-runs/999999999").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/databases/999999999/sync-runs").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/databases/999999999/sync-runs/${run.id}").status)
    }

    @Test
    fun `an import over a connection needs a connection`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()

        val response = admin.postJson("/api/v1/databases/${db.id}/sync-runs", SyncRequest())
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals("The database has no connection", response.body<ProblemDetail>().detail)
        assertEquals(HttpStatusCode.NotFound, admin.postJson("/api/v1/databases/999999999/sync-runs", SyncRequest()).status)
        assertEquals(0L, admin.runs(db.id).total, "refused before a run was written")
    }

    @Test
    fun `a second import while one is running is a 409 and so is removing the database`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val db = admin.addDatabase()
        val running = insertRunningRun(db.id, adminId)

        val blocked = admin.postJson("/api/v1/databases/${db.id}/schema-document", SchemaDocumentRequest(schemas = listOf(shopSchema())))
        assertEquals(HttpStatusCode.Conflict, blocked.status)
        assertEquals("An import of this database is already running", blocked.body<ProblemDetail>().detail)
        assertEquals(HttpStatusCode.Conflict, admin.delete("/api/v1/databases/${db.id}").status)
        assertEquals(SyncStatus.RUNNING, admin.get("/api/v1/databases/${db.id}/sync-runs/$running").body<SyncRunDetail>().run.status)
        assertEquals(AssetCounts(), admin.database(db.id).counts)
    }

    @Test
    fun `a run that may have waited for its turn and then taken its own time still keeps its database`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val db = admin.addDatabase()
        insertRunningRun(db.id, adminId, startedAt = System.currentTimeMillis() - 21 * 60_000)

        assertEquals(HttpStatusCode.Conflict, admin.delete("/api/v1/databases/${db.id}").status)
    }

    @Test
    fun `a run that outlived its own timeout does not keep the database from being removed`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val db = admin.addDatabase()
        insertRunningRun(db.id, adminId, startedAt = System.currentTimeMillis() - 26 * 60_000)

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${db.id}").status)
    }

    @Test
    fun `a run that outlived its own timeout is failed so it cannot block the database for ever`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val db = admin.addDatabase()
        val stale = insertRunningRun(db.id, adminId, startedAt = System.currentTimeMillis() - 26 * 60_000)

        val imported = admin.importSchemas(db.id, shopSchema())

        assertEquals(SyncStatus.SUCCEEDED, imported.run.status)
        val old = admin.get("/api/v1/databases/${db.id}/sync-runs/$stale").body<SyncRunDetail>().run
        assertEquals(SyncStatus.FAILED, old.status)
        assertEquals(ConnectionProblem.INTERRUPTED, old.problem)
        assertNotNull(old.finishedAt)
    }

    @Test
    fun `runs cut off by a shutdown are failed when the application starts again`() {
        var databaseId = 0u
        var runId = 0u
        testApplication {
            usePostgresTestcontainer()
            val (admin, adminId) = catalogAdminAndId()
            databaseId = admin.addDatabase().id
            runId = insertRunningRun(databaseId, adminId)
        }
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val run = admin.get("/api/v1/databases/$databaseId/sync-runs/$runId").body<SyncRunDetail>().run
            assertEquals(SyncStatus.FAILED, run.status)
            assertEquals(ConnectionProblem.INTERRUPTED, run.problem)
            assertNotNull(run.finishedAt)
            assertEquals(SyncStatus.SUCCEEDED, admin.importDoc(databaseId, SchemaDocumentRequest(schemas = emptyList())).run.status)
        }
    }

    // --- what an import leaves alone ----------------------------------------------------------------------------------------

    @Test
    fun `metadata and links people entered survive imports that change, remove and bring back what they describe`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val gdpr = admin.addClassification()
        val assets = admin.assetsByPath(db.id)
        val total = assets.getValue("${db.name}.public.orders.total")
        val name = assets.getValue("${db.name}.public.customers.name")
        val view = assets.getValue("${db.name}.public.order_totals")
        val viewTotal = assets.getValue("${db.name}.public.order_totals.total")
        admin.annotateAsset(total, "Gross total of the order", DataOrigin.CALCULATED, "nightly job", listOf(gdpr.id))
        admin.annotateAsset(name, "Display name")
        admin.annotateAsset(view, "Totals per customer", classificationIds = listOf(gdpr.id))
        val link = admin.addLink(LinkKind.DERIVED_FROM, viewTotal.id, total.id)

        val changed = shopSchema().copy(
            tables = listOf(
                CUSTOMERS_TABLE.copy(columns = CUSTOMERS_TABLE.columns.filter { it.name != "name" }),
                ORDERS_TABLE.copy(
                    columns = ORDERS_TABLE.columns.map { if (it.name == "total") columnOf("total", "numeric(12,2)") else it },
                ),
            ),
        )
        val removal = admin.importSchemas(db.id, changed, complete = true)

        assertEquals(AssetCounts(tables = 1, columns = 3), removal.run.summary.removed)
        val afterRemoval = admin.assetsByPath(db.id)
        val changedTotal = afterRemoval.getValue("${db.name}.public.orders.total")
        assertEquals(total.id, changedTotal.id, "the same asset, so the same history")
        assertEquals("numeric(12,2)", changedTotal.dataType)
        assertEquals("Gross total of the order", changedTotal.description)
        assertEquals(DataOrigin.CALCULATED, changedTotal.origin)
        assertEquals(listOf(gdpr.key), changedTotal.classifications.map { it.key })
        assertEquals(1L, changedTotal.revision, "the import did not touch the revision")
        val removed = admin.assetsByPath(db.id, AssetState.REMOVED)
        assertEquals(
            setOf(
                "${db.name}.public.customers.name",
                "${db.name}.public.order_totals",
                "${db.name}.public.order_totals.customer_id",
                "${db.name}.public.order_totals.total",
            ),
            removed.keys,
        )
        val removedName = admin.assetDetail(name.id).asset
        assertEquals(AssetState.REMOVED, removedName.state)
        assertEquals("Display name", removedName.description, "what was said about a vanished column is kept")
        assertEquals(listOf(gdpr.key), admin.assetDetail(view.id).asset.classifications.map { it.key })
        val links = admin.get("/api/v1/assets/${total.id}/links").body<LinkList>().items
        val kept = links.single { it.id == link.id }
        assertEquals(LinkProvenance.USER, kept.provenance)
        assertEquals(AssetState.REMOVED, kept.source.state)

        val returned = admin.importSchemas(db.id, shopSchema(), complete = true)

        assertEquals(AssetCounts(tables = 1, columns = 3), returned.run.summary.restored)
        assertEquals(AssetCounts(), returned.run.summary.added, "restored, not new")
        val again = admin.assetsByPath(db.id)
        assertEquals(view.id, again.getValue("${db.name}.public.order_totals").id)
        assertEquals(name.id, again.getValue("${db.name}.public.customers.name").id)
        assertEquals("Display name", again.getValue("${db.name}.public.customers.name").description)
        assertEquals(AssetState.ACTIVE, admin.assetDetail(viewTotal.id).asset.state)

        val history = admin.assetEvents(name.id)
        assertEquals(
            listOf(AssetEventType.RESTORED, AssetEventType.REMOVED, AssetEventType.METADATA_CHANGED),
            history.map { it.type },
        )
        assertTrue(history.none { it.byAgent })
        val totalHistory = admin.assetEvents(total.id).map { it.type }
        assertEquals(
            listOf(
                AssetEventType.STRUCTURE_CHANGED,
                AssetEventType.STRUCTURE_CHANGED,
                AssetEventType.LINK_ADDED,
                AssetEventType.METADATA_CHANGED,
            ),
            totalHistory,
            "the type change and its return, after the annotation and the link",
        )
        val typeChange = admin.assetEvents(total.id).first()
        assertEquals("dataType", typeChange.params["changed"])
        assertEquals("numeric(12,2)", typeChange.params["dataType.from"])
    }

    @Test
    fun `foreign keys and view dependencies become links the database owns and nobody can edit`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val assets = admin.assetsByPath(db.id)
        val orders = assets.getValue("${db.name}.public.orders")

        val links = admin.get("/api/v1/assets/${orders.id}/links").body<LinkList>()

        assertFalse(links.truncated)
        val reference = links.items.single { it.kind == LinkKind.REFERENCES }
        assertEquals(LinkProvenance.DATABASE, reference.provenance)
        assertEquals("orders_customer_fk", reference.constraintName)
        assertEquals("${db.name}.public.orders.customer_id", reference.source.path)
        assertEquals("${db.name}.public.customers.id", reference.target.path)
        assertNull(reference.createdByName)
        val lineage = links.items.single { it.kind == LinkKind.DERIVED_FROM }
        assertEquals("${db.name}.public.order_totals", lineage.source.path)
        assertEquals("${db.name}.public.orders", lineage.target.path)

        for (link in links.items) {
            assertEquals(HttpStatusCode.Conflict, admin.putJson("/api/v1/links/${link.id}", LinkUpdateRequest(note = "mine")).status)
            assertEquals(HttpStatusCode.Conflict, admin.delete("/api/v1/links/${link.id}").status)
            assertEquals(HttpStatusCode.OK, admin.get("/api/v1/links/${link.id}").status)
        }
    }

    @Test
    fun `a link stops counting while one of its ends is gone and counts again when it returns`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val linked = "/api/v1/assets?kind=TABLE&databaseId=${db.id}&linked=DERIVED_FROM"
        assertEquals(
            setOf("${db.name}.public.orders", "${db.name}.public.order_totals"),
            admin.get(linked).body<AssetPage>().items.map { it.path }.toSet(),
        )

        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)
        assertEquals(emptyList(), admin.get(linked).body<AssetPage>().items)
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val stillListed = admin.get("/api/v1/assets/${orders.id}/links").body<LinkList>().items.single { it.kind == LinkKind.DERIVED_FROM }
        assertEquals(AssetState.REMOVED, stillListed.source.state)

        admin.importSchemas(db.id, shopSchema(), complete = true)
        assertEquals(2, admin.get(linked).body<AssetPage>().items.size)
    }

    @Test
    fun `a foreign key dropped in the database is gone from the catalog after the next import`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val run = admin.importSchemas(
            db.id,
            shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE.copy(references = emptyList()), ORDER_TOTALS_VIEW)),
        )
        assertEquals(1, run.run.summary.linksRemoved)
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        assertEquals(listOf(LinkKind.DERIVED_FROM), admin.get("/api/v1/assets/${orders.id}/links").body<LinkList>().items.map { it.kind })
        assertFalse(admin.assetAt(db.id, "${db.name}.public.orders.customer_id").inForeignKey)
    }

    @Test
    fun `a partial document leaves other schemas alone and a complete one removes them`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        admin.importSchemas(db.id, shopSchema(), shopSchema("archive").copy(tables = listOf(CUSTOMERS_TABLE)))

        val partial = admin.importSchemas(db.id, shopSchema())
        assertEquals(0, partial.changesTotal)
        assertEquals(
            setOf("public", "archive"),
            admin.assetsByPath(admin.database(db.id).id).values.filter { it.kind == AssetKind.SCHEMA }.map { it.name }.toSet(),
        )

        val complete = admin.importSchemas(db.id, shopSchema(), complete = true)
        assertEquals(AssetCounts(schemas = 1, tables = 1, columns = 3), complete.run.summary.removed)
        assertEquals(setOf("public"), admin.assetsByPath(db.id).values.filter { it.kind == AssetKind.SCHEMA }.map { it.name }.toSet())
    }

    @Test
    fun `a view dependency on a table in another schema resolves inside the document`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        val reporting = shopSchema("reporting").copy(
            tables = listOf(ORDER_TOTALS_VIEW.copy(derivedFrom = listOf(TableName("public", "orders")))),
        )

        admin.importSchemas(db.id, shopSchema(), reporting)

        val view = admin.assetAt(db.id, "${db.name}.reporting.order_totals")
        val link = admin.get("/api/v1/assets/${view.id}/links").body<LinkList>().items.single()
        assertEquals("${db.name}.public.orders", link.target.path)
    }

    @Test
    fun `where a column comes from is read from a document, and changes with it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        fun totals(how: LinkTransformation) = shopSchema().copy(
            tables = listOf(
                CUSTOMERS_TABLE, ORDERS_TABLE,
                ORDER_TOTALS_VIEW.copy(
                    columns = ORDER_TOTALS_VIEW.columns.map { it.copy(derivedFrom = listOf(ColumnSource(null, "orders", it.name, how))) },
                ),
            ),
        )

        for (how in listOf(LinkTransformation.COPY, LinkTransformation.AGGREGATED)) {
            admin.importSchemas(db.id, totals(how))
            val total = admin.assetAt(db.id, "${db.name}.public.order_totals.total")
            val link = admin.get("/api/v1/assets/${total.id}/links").body<LinkList>().items.single()
            assertEquals("${db.name}.public.orders.total", link.target.path)
            assertEquals(how to LinkProvenance.DATABASE, link.transformation to link.provenance)
        }
    }

    @Test
    fun `an import reports a changed column in the viewer's history with who ran it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val email = admin.assetAt(db.id, "${db.name}.public.customers.email")

        val run = admin.importSchemas(
            db.id,
            shopSchema().copy(
                tables = listOf(
                    CUSTOMERS_TABLE.copy(
                        columns = CUSTOMERS_TABLE.columns.map {
                            if (it.name == "email") columnOf("email", "text", nullable = false) else it
                        },
                    ),
                    ORDERS_TABLE,
                    ORDER_TOTALS_VIEW,
                ),
            ),
        )

        val change = run.changes.single()
        assertEquals(SyncAction.CHANGED, change.action)
        assertEquals("${db.name}.public.customers.email", change.path)
        val event = admin.assetEvents(email.id).single()
        assertEquals(AssetEventType.STRUCTURE_CHANGED, event.type)
        assertEquals(change.details, event.params)
        assertFalse(event.byAgent)
        assertFalse(event.userDeleted)
    }
}
