package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetBulkMetadataRequest
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.OverviewResponse
import ch.nokillswit.catalog.OwnerHolder
import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.OwnerSource
import ch.nokillswit.catalog.ToadieOwnerTeam
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/** An owner on a database, schema or table: how it is set and recorded, how it is inherited, and what leaves it alone. */
class AssetOwnerTest {
    private fun OwnerResponse.ref() = OwnerRef(id, key, name, contact)

    private suspend fun HttpClient.owner(id: UInt): OwnerResponse = get("/api/v1/owners/$id").body()

    /** What the newest history line of [asset] says about its owner: from and to, as keys. */
    private suspend fun HttpClient.ownerChange(asset: UInt): Pair<String?, String?> =
        assetEvents(asset).first().let { it.params["owner.from"] to it.params["owner.to"] }

    private suspend fun HttpClient.overview(): OverviewResponse = get("/api/v1/overview").body()

    @Test
    fun `an owner is set, replaced and cleared, each time with a revision and a history line naming the keys`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val first = admin.createOwner()
        val second = admin.createOwner(contact = null)

        admin.setOwner(table.id, first.id)

        val set = admin.assetDetail(table.id).asset
        assertEquals(first.ref(), set.owner)
        assertEquals(table.revision + 1, set.revision)
        val event = admin.assetEvents(table.id).first()
        assertEquals(AssetEventType.METADATA_CHANGED, event.type)
        assertEquals("owner", event.params["changed"])
        assertEquals(first.key, event.params["owner.to"])
        assertNull(event.params["owner.from"])

        admin.setOwner(table.id, second.id)

        assertEquals(second.ref(), admin.assetDetail(table.id).asset.owner)
        assertEquals(first.key to second.key, admin.ownerChange(table.id))
        assertEquals(0L, admin.owner(first.id).assetCount)
        assertEquals(1L, admin.owner(second.id).assetCount)

        admin.setOwner(table.id, null)

        assertNull(admin.assetDetail(table.id).asset.owner)
        val cleared = admin.assetEvents(table.id).first()
        assertEquals(second.key, cleared.params["owner.from"])
        assertNull(cleared.params["owner.to"])
        val revision = admin.assetDetail(table.id).asset.revision
        admin.setOwner(table.id, null)
        assertEquals(revision, admin.assetDetail(table.id).asset.revision, "a save that changes nothing records nothing")
    }

    @Test
    fun `a database, a schema and a table each take an owner, and what is below inherits the nearest one above`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val paths = listOf(db.name, "${db.name}.public", "${db.name}.public.orders", "${db.name}.public.orders.total")
        val assets = paths.map { admin.assetAt(db.id, it) }
        val database = assets[0]
        val schema = assets[1]
        val table = assets[2]
        val column = assets[3]
        val onDatabase = admin.createOwner()
        val onSchema = admin.createOwner()
        val onTable = admin.createOwner()

        admin.setOwner(database.id, onDatabase.id)

        suspend fun asset(of: AssetResponse) = admin.assetDetail(of.id).asset
        assertEquals(onDatabase.ref(), asset(database).owner)
        assertNull(asset(database).inheritedOwner, "nothing is above a database")
        for (below in listOf(schema, table, column)) {
            val inherited = assertNotNull(asset(below).inheritedOwner)
            assertEquals(onDatabase.ref(), inherited.owner)
            assertEquals(OwnerHolder(database.id, AssetKind.DATABASE, db.name), inherited.from)
            assertNull(asset(below).owner)
        }

        admin.setOwner(schema.id, onSchema.id)

        assertEquals(onDatabase.ref(), asset(schema).inheritedOwner?.owner, "a schema's own does not replace what is above it")
        assertEquals(onSchema.ref(), asset(schema).owner)
        for (below in listOf(table, column)) {
            assertEquals(onSchema.ref(), asset(below).inheritedOwner?.owner)
            assertEquals(schema.id, asset(below).inheritedOwner?.from?.id)
        }

        admin.setOwner(table.id, onTable.id)

        assertEquals(onTable.ref(), asset(table).owner)
        assertEquals(onSchema.ref(), asset(table).inheritedOwner?.owner)
        assertEquals(AssetKind.TABLE, asset(column).inheritedOwner?.from?.kind)
        assertEquals(onTable.ref(), asset(column).inheritedOwner?.owner)
        assertNull(asset(column).owner)
        // The list says the same, for the whole page at once.
        val listed = admin.assetsByPath(db.id)
        assertEquals(onTable.ref(), listed.getValue(paths[3]).inheritedOwner?.owner)
        assertEquals(onSchema.ref(), listed.getValue(paths[2]).inheritedOwner?.owner)
        assertEquals(onSchema.ref(), listed.getValue("${db.name}.public.customers").inheritedOwner?.owner)
        assertEquals(onTable.ref(), listed.getValue(paths[2]).owner)

        admin.setOwner(table.id, null)
        assertEquals(onSchema.ref(), asset(column).inheritedOwner?.owner, "clearing falls back to the next one above")
    }

    @Test
    fun `a column has no owner of its own, and a refusal changes nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val owner = admin.createOwner()

        val response = admin.putOwner(column.id, owner.id)

        assertEquals(HttpStatusCode.BadRequest, response.status)
        assertEquals("A column has no owner of its own", response.body<ProblemDetail>().detail)
        assertEquals(column.revision, admin.assetDetail(column.id).asset.revision)
        assertEquals(0L, admin.owner(owner.id).assetCount)
        admin.setOwner(column.id, null)
    }

    @Test
    fun `an owner that is not in the list or was deleted is a 400 naming it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val gone = admin.createOwner()
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${gone.id}").status)

        for (id in listOf(gone.id, 999_999_999u)) {
            val response = admin.putOwner(table.id, id)
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals("Unknown owner: $id", response.body<ProblemDetail>().detail)
        }
        assertEquals(table.revision, admin.assetDetail(table.id).asset.revision)
    }

    @Test
    fun `an owner is saved against the revision like the rest, and a stale one is a 409`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        admin.annotateAsset(table, description = "Somebody was here first")

        val stale = admin.putOwner(table.id, owner.id, revision = table.revision)

        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertNull(admin.assetDetail(table.id).asset.owner)
    }

    @Test
    fun `saving the rest of the metadata keeps the owner, and an owner can be saved with it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()

        val saved = admin.putJson(
            "/api/v1/assets/${table.id}/metadata",
            AssetMetadataRequest("Orders", null, null, emptyList(), table.revision, owner.id),
        )

        assertEquals(HttpStatusCode.NoContent, saved.status)
        val after = admin.assetDetail(table.id).asset
        assertEquals(listOf("Orders", owner.key), listOf(after.description, after.owner?.key))
        assertEquals("description,owner", admin.assetEvents(table.id).first().params["changed"])
    }

    @Test
    fun `an import leaves the owner alone, through REMOVED and back`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val owner = admin.createOwner()
        val view = admin.assetAt(db.id, "${db.name}.public.order_totals")
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        admin.setOwner(view.id, owner.id)
        admin.setOwner(orders.id, owner.id)
        val before = admin.overview().removed

        admin.importSchemas(db.id, shopSchema(), complete = true)
        assertEquals(owner.ref(), admin.assetDetail(view.id).asset.owner)

        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)
        val removed = admin.assetDetail(view.id).asset
        assertEquals(AssetState.REMOVED, removed.state)
        assertEquals(owner.ref(), removed.owner, "what is gone from its database keeps its owner")
        assertEquals(before + 1, admin.overview().removed, "an owner is something an asset that is gone still carries")
        assertEquals(2L, admin.owner(owner.id).assetCount)

        admin.importSchemas(db.id, shopSchema(), complete = true)
        val back = admin.assetDetail(view.id).asset
        assertEquals(AssetState.ACTIVE, back.state)
        assertEquals(owner.ref(), back.owner)
        assertEquals(owner.ref(), admin.assetDetail(orders.id).asset.owner)
        assertEquals(removed.revision, back.revision, "an import takes no revision")
    }

    @Test
    fun `an owner in use is a 409 on delete through the API, until nothing has it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        admin.setOwner(table.id, owner.id)

        val refused = admin.delete("/api/v1/owners/${owner.id}")

        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("The owner is in use by 1 assets", refused.body<ProblemDetail>().detail)
        admin.setOwner(table.id, null)
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${owner.id}").status)
        assertEquals(owner.key to null, admin.ownerChange(table.id))
    }

    @Test
    fun `an owner that is being set holds its row, so a delete waits for it and then finds it in use`() = testApplication {
        usePostgresTestcontainer()
        val deleter = catalogAdmin()
        val (setter, setterId) = catalogAdminAndId()
        val db = setter.shopDatabase()
        val table = setter.assetAt(db.id, "${db.name}.public.orders")
        val owner = setter.createOwner()
        // What stops the set after it has looked at the owner and before it writes: the history line needs the person's row.
        val holder = holdLocks("SELECT id FROM users WHERE id = $setterId FOR UPDATE")
        try {
            coroutineScope {
                val setting = async(Dispatchers.IO) { setter.putOwner(table.id, owner.id) }
                awaitBlockedBy(holder.pid)
                val deleting = async(Dispatchers.IO) { deleter.delete("/api/v1/owners/${owner.id}") }
                try {
                    awaitBlockedBehindWaiterOf(holder.pid)
                } finally {
                    holder.release()
                }
                assertEquals(HttpStatusCode.NoContent, setting.await().status)
                val refused = deleting.await()
                assertEquals(HttpStatusCode.Conflict, refused.status)
                assertEquals("The owner is in use by 1 assets", refused.body<ProblemDetail>().detail)
            }
        } finally {
            holder.release()
        }
        assertEquals(owner.ref(), setter.assetDetail(table.id).asset.owner)
    }

    @Test
    fun `an owner that is being deleted holds its row, so a set waits for it and then finds it gone`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        val deleting = holdLocks("SELECT id FROM owners WHERE id = ${owner.id} AND NOT marked_as_deleted FOR UPDATE")
        try {
            coroutineScope {
                val setting = async(Dispatchers.IO) { admin.putOwner(table.id, owner.id) }
                try {
                    awaitBlockedBy(deleting.pid)
                    deleting.connection.createStatement().use {
                        it.execute("UPDATE owners SET marked_as_deleted = TRUE WHERE id = ${owner.id}")
                    }
                    deleting.connection.commit()
                } finally {
                    deleting.release()
                }
                val refused = setting.await()
                assertEquals(HttpStatusCode.BadRequest, refused.status)
                assertEquals("Unknown owner: ${owner.id}", refused.body<ProblemDetail>().detail)
            }
        } finally {
            deleting.release()
        }
        assertNull(admin.assetDetail(table.id).asset.owner)
    }

    @Test
    fun `saving something else on an asset that has an owner keeps the owner and says nothing of it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        admin.setOwner(table.id, owner.id)

        admin.annotateAsset(table, description = "Orders")

        val after = admin.assetDetail(table.id).asset
        assertEquals(listOf("Orders", owner.key), listOf(after.description, after.owner?.key))
        val event = admin.assetEvents(table.id).first()
        assertEquals("description", event.params["changed"])
        assertNull(event.params["owner.from"])
        assertNull(event.params["owner.to"])
    }

    @Test
    fun `a bulk update of an owned asset keeps the owner`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        val classification = admin.addClassification()
        admin.setOwner(table.id, owner.id)

        val response = admin.postJson(
            "/api/v1/assets/metadata",
            AssetBulkMetadataRequest(listOf(table.id), addClassificationIds = listOf(classification.id), origin = DataOrigin.API_IMPORT),
        )

        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val after = admin.assetDetail(table.id).asset
        assertEquals(listOf(owner.key, classification.key), listOf(after.owner?.key, after.classifications.single().key))
        assertEquals("origin,classifications", admin.assetEvents(table.id).first().params["changed"])
    }

    @Test
    fun `a request without ownerId is a 400, so that a client that does not know owners cannot clear one`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        admin.setOwner(table.id, owner.id)
        val revision = admin.assetDetail(table.id).asset.revision

        val response = admin.put("/api/v1/assets/${table.id}/metadata") {
            setBody(TextContent("""{"description":"Orders","classificationIds":[],"revision":$revision}""", ContentType.Application.Json))
        }

        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertEquals(owner.ref(), admin.assetDetail(table.id).asset.owner)
        assertEquals(revision, admin.assetDetail(table.id).asset.revision)
    }

    // --- Toadie's owner --------------------------------------------------------------------------------------------------------------

    @Test
    fun `a read says both owners an asset has, and the nearest above with where it comes from`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val paid = admin.tiedOwner(payments)
            val hand = admin.createOwner()
            val db = admin.shopDatabase()
            val ids = admin.assetsByPath(db.id).mapValues { it.value.id }
            fun id(path: String = "") = ids.getValue(if (path.isEmpty()) db.name else "${db.name}.$path")
            suspend fun read(path: String = "") = admin.assetDetail(id(path)).asset
            suspend fun above(path: String) = read(path).inheritedOwner?.let { Triple(it.owner.id, it.from.id, it.source) }
            val revision = read().revision

            admin.say(id(), store)

            val database = read()
            assertNull(database.owner)
            assertEquals(paid.id, database.toadieOwner?.owner?.id)
            assertEquals(paid.key, database.toadieOwner?.owner?.key)
            assertEquals(ToadieOwnerTeam(payments.identifier, "The payments"), database.toadieOwner?.team)
            assertNull(database.inheritedOwner, "nothing is above a database")
            assertEquals(revision, database.revision, "it is worked out, nothing was written")
            assertEquals(Triple(paid.id, id(), OwnerSource.TOADIE), above("public.orders.total"))

            admin.setOwner(id("public"), hand.id)
            admin.say(id("public"), store)

            val schema = read("public")
            assertEquals(hand.id to paid.id, schema.owner?.id to schema.toadieOwner?.owner?.id, "both of its own")
            assertEquals(Triple(paid.id, id(), OwnerSource.TOADIE), above("public"), "whether or not it has its own")
            for (path in listOf("public.customers", "public.orders.total")) {
                assertEquals(Triple(hand.id, id("public"), OwnerSource.HAND), above(path), "$path, hand-set first on one asset")
                assertNull(read(path).toadieOwner, "only what names an entity has one")
            }

            admin.setOwner(id(), hand.id)
            admin.setOwner(id("public"), null)

            val listed = admin.assetsByPath(db.id)
            val table = listed.getValue("${db.name}.public.customers").inheritedOwner
            assertEquals(Triple(paid.id, id("public"), OwnerSource.TOADIE), table?.let { Triple(it.owner.id, it.from.id, it.source) })
            assertEquals(paid.id, listed.getValue("${db.name}.public").toadieOwner?.owner?.id, "a page of assets says the same")
            assertEquals(hand.id, listed.getValue(db.name).owner?.id)
        }
    }
}
