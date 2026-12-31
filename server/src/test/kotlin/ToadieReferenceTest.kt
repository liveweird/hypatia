package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.MAX_TOADIE_REFERENCES_PER_ASSET
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceList
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieReferenceResponse
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What people say about an asset and an entity of Toadie: the kinds, the levels they are said on, what they do and do not touch, the
 * limit and the locks. A reference asks nothing of Toadie, so nothing here has a Toadie to stand in for (`ToadieRoutesTest` has).
 */
class ToadieReferenceTest {
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY

    private fun path(asset: UInt) = "/api/v1/assets/$asset/toadie-references"

    private suspend fun HttpClient.addReference(
        asset: UInt,
        blueprint: String = "resource",
        identifier: String = "orders-db",
        kind: ToadieReferenceKind = same,
        note: String? = null,
    ): ToadieReferenceResponse {
        val response = postJson(path(asset), ToadieReferenceRequest(kind, blueprint, identifier, note))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.referencesOf(asset: UInt): List<ToadieReferenceResponse> {
        val response = get(path(asset))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<ToadieReferenceList>().items
    }

    private suspend fun HttpClient.refused(asset: UInt, request: ToadieReferenceRequest, status: HttpStatusCode, message: String) {
        val response = postJson(path(asset), request)
        assertEquals(status, response.status, response.bodyAsText())
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
    }

    private suspend fun countOf(asset: UInt): Long = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT count(*) FROM asset_toadie_references WHERE asset_id = ").bind(asset).long()
    }

    private suspend fun HttpClient.revision(asset: AssetResponse) = assetDetail(asset.id).asset.revision

    @Test
    fun `a reference is created, read back, and is history for its asset without changing its revision`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val revision = admin.revision(table)

        val response = admin.postJson(path(table.id), ToadieReferenceRequest(usedBy, "service", "checkout-service", "  reads it nightly  "))

        assertEquals(HttpStatusCode.Created, response.status)
        val created = response.body<ToadieReferenceResponse>()
        assertEquals("/api/v1/toadie-references/${created.id}", response.headers[HttpHeaders.Location])
        assertEquals(usedBy, created.kind)
        assertEquals("service", created.blueprint)
        assertEquals("checkout-service", created.identifier)
        assertEquals("reads it nightly", created.note)
        assertEquals("Test", created.createdByName)
        assertEquals(table.id, created.asset.id)
        assertEquals(table.path, created.asset.path)
        assertFalse(created.inherited)
        assertEquals(created, admin.get("/api/v1/toadie-references/${created.id}").body<ToadieReferenceResponse>())
        assertEquals(listOf(created), admin.referencesOf(table.id))

        val event = admin.assetEvents(table.id).first()
        assertEquals(AssetEventType.REFERENCE_ADDED, event.type)
        assertEquals(mapOf("kind" to "USED_BY", "blueprint" to "service", "identifier" to "checkout-service"), event.params)
        assertEquals(revision, admin.revision(table), "a reference is not metadata: the revision a person saves against does not move")
    }

    @Test
    fun `a database, a schema and a table take both kinds, and removing a reference deletes it for good`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        for (path in listOf(db.name, "${db.name}.public", "${db.name}.public.customers")) {
            val asset = admin.assetAt(db.id, path)
            val one = admin.addReference(asset.id, "resource", "orders-db", same)
            val two = admin.addReference(asset.id, "service", "checkout", usedBy, "Reads it at night.\nAsk the shop team.")
            assertEquals(listOf(one.id, two.id), admin.referencesOf(asset.id).filter { !it.inherited }.map { it.id }.sorted(), path)
        }
        val table = admin.assetAt(db.id, "${db.name}.public.customers")
        val gone = admin.referencesOf(table.id).first { it.kind == usedBy }

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${gone.id}").status)

        assertEquals(listOf(same), admin.referencesOf(table.id).filter { !it.inherited }.map { it.kind })
        assertEquals(
            0L,
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("SELECT count(*) FROM asset_toadie_references WHERE id = ").bind(gone.id).long()
            },
        )
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/toadie-references/${gone.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/toadie-references/${gone.id}").status)
        val event = admin.assetEvents(table.id).first()
        assertEquals(AssetEventType.REFERENCE_REMOVED, event.type)
        val said = mapOf("kind" to "USED_BY", "blueprint" to "service", "identifier" to "checkout")
        assertEquals(said + ("note" to "Reads it at night.\nAsk the shop team."), event.params, "the note is kept whole")

        val bare = admin.referencesOf(table.id).single { !it.inherited }
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${bare.id}").status)
        assertFalse("note" in admin.assetEvents(table.id).first().params, "a reference without a note says nothing of one")
    }

    @Test
    fun `the longest note of a removed reference is in the history uncut`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.customers")
        val note = "n".repeat(MAX_NOTE_LENGTH)
        val reference = admin.addReference(table.id, note = note)

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${reference.id}").status)

        assertEquals(note, admin.assetEvents(table.id).first().params["note"])
    }

    @Test
    fun `references add up on the way down, each says the asset it is said on, and nothing flows up or sideways`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val root = admin.assetAt(db.id, db.name)
        val schema = admin.assetAt(db.id, "${db.name}.public")
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val onRoot = admin.addReference(root.id, "resource", "shop-db")
        val onSchema = admin.addReference(schema.id, "resource", "shop-public")
        val onOrders = admin.addReference(orders.id, "dataset", "orders", usedBy)
        val onCustomers = admin.addReference(customers.id, "dataset", "customers")

        val seen = admin.referencesOf(orders.id)
        assertEquals(listOf(onOrders.id, onSchema.id, onRoot.id), seen.map { it.id }, "its own first, then from the table up")
        assertEquals(listOf(false, true, true), seen.map { it.inherited })
        assertEquals(listOf(AssetKind.TABLE, AssetKind.SCHEMA, AssetKind.DATABASE), seen.map { it.asset.kind })
        assertEquals(listOf(orders.path, schema.path, root.path), seen.map { it.asset.path })
        assertEquals(
            setOf(onOrders.id, onSchema.id, onRoot.id),
            admin.referencesOf(total.id).map { it.id }.toSet(),
            "a column shows what is above it",
        )
        assertTrue(admin.referencesOf(total.id).all { it.inherited })
        assertEquals(listOf(onRoot.id), admin.referencesOf(root.id).map { it.id }, "nothing flows up")
        assertEquals(
            setOf(onCustomers.id, onSchema.id, onRoot.id),
            admin.referencesOf(customers.id).map { it.id }.toSet(),
            "nothing flows sideways",
        )
        assertFalse(onOrders.id in admin.referencesOf(customers.id).map { it.id })
    }

    @Test
    fun `a column has none of its own, and a refusal leaves no reference and no history behind`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val column = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val events = admin.assetEvents(column.id).size

        admin.refused(
            column.id,
            ToadieReferenceRequest(same, "dataset", "orders"),
            HttpStatusCode.BadRequest,
            "A column has no references of its own",
        )

        assertEquals(0L, countOf(column.id))
        assertEquals(events, admin.assetEvents(column.id).size)
    }

    @Test
    fun `an asset that is not there is a 404 to read, to add to and to remove from`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        assertEquals(HttpStatusCode.NotFound, admin.get(path(2_000_000_000u)).status)
        assertEquals(HttpStatusCode.NotFound, admin.postJson(path(2_000_000_000u), ToadieReferenceRequest(same, "a", "b")).status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/toadie-references/2000000000").status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/toadie-references/2000000000").status)
    }

    @Test
    fun `the same reference twice is a 409, whatever the case of its blueprint and identifier`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val other = admin.assetAt(db.id, "${db.name}.public.customers")
        admin.addReference(table.id, "Resource", "Orders-DB")

        admin.refused(
            table.id,
            ToadieReferenceRequest(same, "Resource", "Orders-DB", "again"),
            HttpStatusCode.Conflict,
            "This reference already exists",
        )
        admin.refused(
            table.id,
            ToadieReferenceRequest(same, "RESOURCE", "Orders-DB"),
            HttpStatusCode.Conflict,
            "This reference already exists",
        )
        admin.refused(
            table.id,
            ToadieReferenceRequest(same, "resource", "Orders-DB"),
            HttpStatusCode.Conflict,
            "This reference already exists",
        )

        // Toadie's own index is on LOWER(identifier): another case of the identifier is the same entity.
        admin.refused(
            table.id,
            ToadieReferenceRequest(same, "resource", "orders-db"),
            HttpStatusCode.Conflict,
            "This reference already exists",
        )
        admin.refused(
            table.id,
            ToadieReferenceRequest(same, "RESOURCE", "ORDERS-DB"),
            HttpStatusCode.Conflict,
            "This reference already exists",
        )
        assertEquals(listOf("Orders-DB"), admin.referencesOf(table.id).map { it.identifier }, "what was typed is kept")

        admin.addReference(table.id, "resource", "Orders-DB", usedBy)
        admin.addReference(other.id, "Resource", "Orders-DB")
        assertEquals(2L, countOf(table.id), "the other kind and another asset are new references")
        assertEquals(1L, countOf(other.id))
    }

    @Test
    fun `the blueprint and the identifier are two values that are judged as such`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val bad = HttpStatusCode.BadRequest

        admin.refused(table.id, ToadieReferenceRequest(same, "", "x"), bad, "blueprint must not be empty")
        admin.refused(table.id, ToadieReferenceRequest(same, "x", ""), bad, "identifier must not be empty")
        admin.refused(table.id, ToadieReferenceRequest(same, " ", "x"), bad, "blueprint must not contain a space")
        admin.refused(table.id, ToadieReferenceRequest(same, "re source", "x"), bad, "blueprint must not contain a space")
        admin.refused(table.id, ToadieReferenceRequest(same, "x", " orders-db"), bad, "identifier must not contain a space")
        admin.refused(table.id, ToadieReferenceRequest(same, "x", "a\tb"), bad, "identifier must not contain a space")
        admin.refused(table.id, ToadieReferenceRequest(same, "x", "a\u202Eb"), bad, "identifier must not contain a space")
        admin.refused(table.id, ToadieReferenceRequest(same, "x", "a\u0000b"), bad, "identifier must not contain a space")
        admin.refused(table.id, ToadieReferenceRequest(same, "b".repeat(101), "x"), bad, "blueprint must be at most 100 characters")
        admin.refused(table.id, ToadieReferenceRequest(same, "x", "i".repeat(201)), bad, "identifier must be at most 200 characters")
        admin.refused(table.id, ToadieReferenceRequest(same, "x", "y", "n".repeat(2001)), bad, "note must be at most 2000 characters")
        assertEquals(0L, countOf(table.id))

        val longest = admin.addReference(table.id, "b".repeat(100), "i".repeat(200))
        assertEquals(100, longest.blueprint.length)
        assertEquals(200, longest.identifier.length)
        val kept = admin.addReference(table.id, "repository", "org/repo.v1+x", note = "   ")
        assertEquals("org/repo.v1+x", kept.identifier, "an identifier is kept as it was given, a slash included")
        assertNull(kept.note, "a blank note is no note")
    }

    @Test
    fun `a body that is not a reference is a 400, and nobody who is not signed in gets as far as the body`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        suspend fun raw(client: HttpClient, body: String) = client.post(path(table.id)) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.BadRequest, raw(admin, """{"kind":"RELATED","blueprint":"a","identifier":"b"}""").status)
        assertEquals(HttpStatusCode.BadRequest, raw(admin, """{"kind":"SAME","blueprint":"a"}""").status)
        assertEquals(HttpStatusCode.BadRequest, raw(admin, "{").status)

        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, raw(anonymous, "{").status)
        assertEquals(HttpStatusCode.Unauthorized, raw(anonymous, """{"kind":"RELATED"}""").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.postJson(path(table.id), ToadieReferenceRequest(same, "a", "b")).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(path(table.id)).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/toadie-references/1").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.delete("/api/v1/toadie-references/1").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/toadie").status)
        assertEquals(0L, countOf(table.id))
    }

    @Test
    fun `any signed-in person may say it and take it away, as with a link`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")

        val created = user.addReference(table.id, "resource", "orders-db")

        assertEquals(listOf(created.id), admin.referencesOf(table.id).map { it.id })
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${created.id}").status, "somebody else's too")
        assertEquals(emptyList(), user.referencesOf(table.id))
    }

    @Test
    fun `an asset has at most 50 references of its own, those from above do not count, and removing one makes room`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val other = admin.assetAt(db.id, "${db.name}.public.customers")
        val root = admin.assetAt(db.id, db.name)
        repeat(3) { admin.addReference(root.id, "resource", "above-$it") }
        val made = (1..MAX_TOADIE_REFERENCES_PER_ASSET).map { admin.addReference(table.id, "dataset", "d$it") }

        admin.refused(
            table.id,
            ToadieReferenceRequest(same, "dataset", "one-too-many"),
            HttpStatusCode.Conflict,
            "at most 50 references of its own",
        )
        assertEquals(MAX_TOADIE_REFERENCES_PER_ASSET + 3, admin.referencesOf(table.id).size)
        admin.addReference(other.id, "dataset", "d1")

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${made.first().id}").status)
        admin.addReference(table.id, "dataset", "one-more")
        assertEquals(MAX_TOADIE_REFERENCES_PER_ASSET.toLong(), countOf(table.id))
    }

    @Test
    fun `two writers at 49 cannot both add the 50th, because the second waits for the first at the asset`() = testApplication {
        usePostgresTestcontainer()
        val (first, firstId) = catalogAdminAndId()
        val second = catalogAdmin()
        val db = first.shopDatabase()
        val table = first.assetAt(db.id, "${db.name}.public.orders")
        repeat(MAX_TOADIE_REFERENCES_PER_ASSET - 1) { first.addReference(table.id, "dataset", "d$it") }
        // What stops the first after it counted 49 and before its row is in: the row names the person who says it.
        val holder = holdLocks("SELECT id FROM users WHERE id = $firstId FOR UPDATE")
        try {
            coroutineScope {
                val one = async(Dispatchers.IO) { first.postJson(path(table.id), ToadieReferenceRequest(same, "dataset", "late-one")) }
                awaitBlockedBy(holder.pid)
                val two = async(Dispatchers.IO) { second.postJson(path(table.id), ToadieReferenceRequest(same, "dataset", "late-two")) }
                try {
                    awaitBlockedBehindWaiterOf(holder.pid)
                } finally {
                    holder.release()
                }
                val statuses = awaitAll(one, two).map { it.status }
                assertEquals(listOf(HttpStatusCode.Created, HttpStatusCode.Conflict), statuses, "the first in wins, the second counts 50")
            }
        } finally {
            holder.release()
        }
        assertEquals(MAX_TOADIE_REFERENCES_PER_ASSET.toLong(), countOf(table.id))
    }

    @Test
    fun `a reference waits for an import that holds the database, and is judged after it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val importing = holdLocks("SELECT id FROM databases WHERE id = ${db.id} FOR UPDATE")
        try {
            coroutineScope {
                val adding = async(Dispatchers.IO) { admin.postJson(path(table.id), ToadieReferenceRequest(same, "dataset", "orders")) }
                try {
                    awaitBlockedBy(importing.pid)
                    assertEquals(0L, countOf(table.id), "nothing is written while the import has the database")
                    // An import that finds the table gone from its database commits before the reference is looked at.
                    importing.connection.createStatement().use {
                        it.execute("UPDATE assets SET state = 'REMOVED' WHERE id = ${table.id}")
                    }
                    importing.connection.commit()
                } finally {
                    importing.release()
                }
                val refused = adding.await()
                assertEquals(HttpStatusCode.BadRequest, refused.status, refused.bodyAsText())
                assertContains(refused.body<ProblemDetail>().detail.orEmpty(), "is no longer in its database")
            }
        } finally {
            importing.release()
        }
        assertEquals(0L, countOf(table.id))
    }

    @Test
    fun `removing a reference waits for the database lock, and one taken meanwhile is a 404 without a history line`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val created = admin.addReference(table.id)
        val deleting = holdLocks("SELECT id FROM databases WHERE id = ${db.id} FOR UPDATE")
        try {
            coroutineScope {
                val removing = async(Dispatchers.IO) { admin.delete("/api/v1/toadie-references/${created.id}") }
                try {
                    awaitBlockedBy(deleting.pid)
                    assertEquals(1L, countOf(table.id), "nothing is deleted while the database is held")
                    // What a database delete does under its lock: the references go with it, then it commits.
                    deleting.connection.createStatement().use {
                        it.execute("DELETE FROM asset_toadie_references WHERE id = ${created.id}")
                    }
                    deleting.connection.commit()
                } finally {
                    deleting.release()
                }
                assertEquals(HttpStatusCode.NotFound, removing.await().status)
            }
        } finally {
            deleting.release()
        }
        assertEquals(
            listOf(AssetEventType.REFERENCE_ADDED),
            admin.assetEvents(table.id).map { it.type }
                .filter { it in setOf(AssetEventType.REFERENCE_ADDED, AssetEventType.REFERENCE_REMOVED) },
            "a reference that was already gone leaves no REFERENCE_REMOVED line",
        )
    }

    @Test
    fun `a reference to a database that is deleted meanwhile is a 404, and none is left behind`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val deleting = holdLocks("SELECT id FROM databases WHERE id = ${db.id} FOR UPDATE")
        try {
            coroutineScope {
                val adding = async(Dispatchers.IO) { admin.postJson(path(table.id), ToadieReferenceRequest(same, "dataset", "orders")) }
                try {
                    awaitBlockedBy(deleting.pid)
                    deleting.connection.createStatement().use {
                        it.execute("UPDATE assets SET state = 'DELETED' WHERE database_id = ${db.id}")
                    }
                    deleting.connection.commit()
                } finally {
                    deleting.release()
                }
                assertEquals(HttpStatusCode.NotFound, adding.await().status)
            }
        } finally {
            deleting.release()
        }
        assertEquals(0L, countOf(table.id))
    }

    @Test
    fun `an import never touches references, and an asset found gone keeps them and can lose them but not gain one`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val view = admin.assetAt(db.id, "${db.name}.public.order_totals")
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val onView = admin.addReference(view.id, "dataset", "order-totals")
        val onOrders = admin.addReference(orders.id, "dataset", "orders", usedBy)
        val revision = admin.revision(view)

        admin.importSchemas(db.id, shopSchema(), complete = true)
        assertEquals(listOf(onView.id), admin.referencesOf(view.id).map { it.id })

        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)
        assertEquals(AssetState.REMOVED, admin.assetDetail(view.id).asset.state)
        assertEquals(listOf(onView.id), admin.referencesOf(view.id).map { it.id }, "what is gone from its database keeps its references")
        admin.refused(
            view.id,
            ToadieReferenceRequest(same, "dataset", "another"),
            HttpStatusCode.BadRequest,
            "is no longer in its database",
        )
        val gone = admin.referencesOf(view.id).single()
        assertEquals(
            HttpStatusCode.NoContent,
            admin.delete("/api/v1/toadie-references/${gone.id}").status,
            "taking one away is allowed, as for a link",
        )
        assertEquals(AssetEventType.REFERENCE_REMOVED, admin.assetEvents(view.id).first().type)

        admin.importSchemas(db.id, shopSchema(), complete = true)
        assertEquals(AssetState.ACTIVE, admin.assetDetail(view.id).asset.state)
        assertEquals(listOf(onOrders.id), admin.referencesOf(orders.id).map { it.id })
        assertEquals(revision, admin.revision(view), "an import takes no revision, and a reference none")
        admin.addReference(view.id, "dataset", "another")
    }

    @Test
    fun `a database that leaves the catalog takes its references along, and nobody else's`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val kept = admin.shopDatabase()
        val ids = listOf(db.name, "${db.name}.public", "${db.name}.public.orders").map { admin.assetAt(db.id, it) }
            .map { admin.addReference(it.id, "resource", "shop-${it.kind}") }
        val stays = admin.addReference(admin.assetAt(kept.id, "${kept.name}.public.orders").id, "resource", "other-db")

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${db.id}").status)

        for (reference in ids) {
            assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/toadie-references/${reference.id}").status)
            assertEquals(0L, countOf(reference.asset.id))
        }
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/toadie-references/${stays.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.get(path(ids.last().asset.id)).status)
    }

    @Test
    fun `adding and removing a reference are audited by the ids alone`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        withAuditCapture { capture ->
            val created = admin.addReference(table.id, "secret-blueprint", "secret-identifier", note = "secret note")
            val added = assertNotNull(
                capture.awaitEvent { it.message == "toadie_reference.created" && it.hasKeyValue("referenceId", created.id.toLong()) },
            )
            assertTrue(added.hasKeyValue("byUserId", adminId.toLong()))
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/toadie-references/${created.id}").status)
            val removed = assertNotNull(
                capture.awaitEvent { it.message == "toadie_reference.deleted" && it.hasKeyValue("referenceId", created.id.toLong()) },
            )
            assertTrue(removed.hasKeyValue("byUserId", adminId.toLong()))
            for (event in listOf(added, removed)) {
                assertEquals(setOf("byUserId", "referenceId"), event.keyValuePairs.map { it.key }.toSet())
            }
            assertFalse("secret" in capture.text(), "neither the entity nor the note is ever in the trail")
            // A refusal changes nothing, so it leaves no line.
            admin.refused(table.id, ToadieReferenceRequest(same, "", "x"), HttpStatusCode.BadRequest, "blueprint")
            assertEquals(2, capture.events.count { it.message.startsWith("toadie_reference.") })
        }
    }
}
