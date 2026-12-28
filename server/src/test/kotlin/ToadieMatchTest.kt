package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.ToadieEntityState
import ch.nokillswit.catalog.ToadieMatchPage
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * What is linked to one entity of Toadie (`GET /api/v1/toadie-references`), the read behind the page that Toadie opens: where it is
 * said, in what order, with the asset as the list shows it, and what is refused.
 */
class ToadieMatchTest {
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY

    private suspend fun HttpClient.say(
        asset: UInt,
        kind: ToadieReferenceKind,
        blueprint: String,
        identifier: String,
        note: String? = null,
    ) {
        val response = postJson("/api/v1/assets/$asset/toadie-references", ToadieReferenceRequest(kind, blueprint, identifier, note))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.find(blueprint: String, identifier: String, extra: String = ""): HttpResponse =
        get("/api/v1/toadie-references") {
            parameter("blueprint", blueprint)
            parameter("identifier", identifier)
            if (extra.isNotEmpty()) url.encodedParameters.append(extra.substringBefore('='), extra.substringAfter('='))
        }

    private suspend fun HttpClient.matches(blueprint: String, identifier: String, extra: String = ""): ToadieMatchPage {
        val response = find(blueprint, identifier, extra)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.refused(blueprint: String?, identifier: String?, message: String) {
        val response = get("/api/v1/toadie-references") {
            blueprint?.let { parameter("blueprint", it) }
            identifier?.let { parameter("identifier", it) }
        }
        assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
    }

    @Test
    fun `an entity with nothing linked, or that nobody has heard of, is an empty page and never a 404`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val unique = freshName("nobody")

        val page = admin.matches("resource", unique)

        assertEquals(emptyList(), page.items)
        assertEquals(0L, page.total)
        assertEquals(1, page.page)
        assertEquals(20, page.pageSize)
        assertEquals(ToadieEntityState("resource", unique, null, ToadieState.NOT_READ, null), page.entity)
    }

    @Test
    fun `both keys compare without case, and the blueprint and the identifier are never one value`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val unique = freshName("Orders-DB")
        admin.say(table.id, same, "Resource", unique, "the store of the orders")

        for ((blueprint, identifier) in listOf("resource" to unique, "RESOURCE" to unique.uppercase(), "Resource" to unique.lowercase())) {
            val found = admin.matches(blueprint, identifier).items.single()
            assertEquals(table.id, found.asset.id)
            assertEquals(same, found.kind)
            assertEquals("the store of the orders", found.note)
            assertEquals("Test", found.createdByName)
        }
        assertEquals(0L, admin.matches("resource/$unique", "x").total, "a joined text is not an entity")
        assertEquals(0L, admin.matches("dataset", unique).total, "another blueprint is another entity")
        assertEquals(0L, admin.matches("resource", "$unique-2").total)
    }

    @Test
    fun `an identifier with a slash, a plus and non-ASCII letters travels as a value and finds its entity`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val identifiers = listOf("team/${freshName("a+b")}", "zażółć-${freshName("x")}", "v1.", "it's:=@${freshName("q")}")
        identifiers.forEach { admin.say(table.id, same, "resource", it) }

        for (identifier in identifiers) {
            assertEquals(table.id, admin.matches("resource", identifier).items.single().asset.id, identifier)
        }
        assertEquals(0L, admin.matches("resource", identifiers[0].replace("+", " ")).total, "a plus is a plus")
    }

    @Test
    fun `the answer is only where it is said, SAME before USED_BY, then by path, with a REMOVED asset marked`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val schema = admin.assetAt(db.id, "${db.name}.public")
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val view = admin.assetAt(db.id, "${db.name}.public.order_totals")
        val unique = freshName("entity")
        admin.say(orders.id, usedBy, "resource", unique)
        admin.say(view.id, same, "resource", unique)
        admin.say(customers.id, same, "resource", unique)
        admin.say(schema.id, usedBy, "resource", unique)
        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

        val page = admin.matches("resource", unique)

        assertEquals(
            listOf(
                same to customers.id,
                same to view.id,
                usedBy to schema.id,
                usedBy to orders.id,
            ),
            page.items.map { it.kind to it.asset.id },
            "SAME first, then by path (a schema comes before its tables); nothing below a schema is in the answer",
        )
        assertEquals(4L, page.total)
        assertEquals(AssetState.REMOVED, page.items.single { it.asset.id == view.id }.asset.state)
        assertEquals(AssetState.ACTIVE, page.items.single { it.asset.id == customers.id }.asset.state)
        assertEquals(listOf(AssetKind.TABLE, AssetKind.TABLE, AssetKind.SCHEMA, AssetKind.TABLE), page.items.map { it.asset.kind })
    }

    @Test
    fun `each asset comes as the asset list shows it, with its classifications and its owner own or inherited`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val schema = admin.assetAt(db.id, "${db.name}.public")
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val schemaOwner = admin.createOwner()
        val tableOwner = admin.createOwner()
        admin.setOwner(schema.id, schemaOwner.id)
        admin.setOwner(orders.id, tableOwner.id)
        admin.annotate(orders.id, listOf("confidential"), "The orders")
        val unique = freshName("entity")
        admin.say(orders.id, same, "resource", unique)
        admin.say(customers.id, same, "resource", unique)

        val found = admin.matches("resource", unique).items.associateBy { it.asset.id }

        val ofOrders = found.getValue(orders.id).asset
        assertEquals("The orders", ofOrders.description)
        assertEquals(listOf("confidential"), ofOrders.classifications.map { it.key })
        assertEquals(tableOwner.id, ofOrders.owner?.id)
        assertEquals("${db.name}.public.orders", ofOrders.path)
        assertNull(found.getValue(customers.id).asset.owner)
        val inherited = found.getValue(customers.id).asset.inheritedOwner
        assertEquals(schemaOwner.id, inherited?.owner?.id, "an owner from above is shown as inherited")
        assertEquals(schemaOwner.contact, inherited?.owner?.contact)
    }

    @Test
    fun `the page is cut after the order, and a page past the end is empty`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val unique = freshName("entity")
        val tables = listOf("customers", "order_totals", "orders").map { admin.assetAt(db.id, "${db.name}.public.$it") }
        tables.forEach { admin.say(it.id, same, "resource", unique) }

        val first = admin.matches("resource", unique, "pageSize=2")
        val second = admin.matches("resource", unique, "pageSize=2&page=2")
        val past = admin.matches("resource", unique, "pageSize=2&page=3")

        assertEquals(tables.map { it.id }, (first.items + second.items).map { it.asset.id })
        assertEquals(listOf(2, 1, 0), listOf(first.items.size, second.items.size, past.items.size))
        assertEquals(listOf(3L, 3L, 3L), listOf(first.total, second.total, past.total))
        assertEquals(2, second.page)
    }

    @Test
    fun `a missing, blank, repeated or over-long key is a 400, a sort too, and a lookup that cannot match is not`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()

        admin.refused(null, "x", "blueprint is required")
        admin.refused("x", null, "identifier is required")
        admin.refused("  ", "x", "blueprint is required")
        admin.refused("x", "", "identifier is required")
        admin.refused("b".repeat(101), "x", "blueprint must be at most 100 characters")
        admin.refused("x", "i".repeat(201), "identifier must be at most 200 characters")
        admin.refused("x", "a\u0000b", "identifier must not contain a character that cannot be stored")
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/toadie-references?blueprint=a&blueprint=b&identifier=x").status)
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/toadie-references?blueprint=a&identifier=x&sort=path").status)
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/toadie-references?blueprint=a&identifier=x&page=0").status)
        assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/toadie-references?blueprint=a&identifier=x&pageSize=101").status)
        assertEquals(0L, admin.matches("b".repeat(100), "i".repeat(200)).total)
        assertEquals(0L, admin.matches("re source", "a b").total, "a space is in no reference, so it finds none")
    }

    @Test
    fun `it needs a sign-in, and any signed-in person reads it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val unique = freshName("entity")
        admin.say(table.id, usedBy, "resource", unique)

        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/toadie-references?blueprint=resource&identifier=$unique").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/toadie-references").status, "the guard before the keys")
        assertEquals(table.id, user.matches("resource", unique).items.single().asset.id)
        assertNotNull(user.matches("resource", unique).items.single().createdByName)
        assertTrue(user.matches("resource", unique).items.single().kind == usedBy)
    }
}
