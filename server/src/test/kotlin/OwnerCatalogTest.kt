package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.OwnerList
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.infra.db.SqlText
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
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** The list of owners: everybody reads it, an administrator keeps it, and nothing in use is deleted. */
class OwnerCatalogTest {
    private fun request(key: String = freshName("o"), name: String = "Name of $key") =
        OwnerRequest(key, name, "$key@example.test", "About it")

    private suspend fun HttpClient.refused(request: OwnerRequest, message: String) {
        val response = postJson("/api/v1/owners", request)
        assertEquals(HttpStatusCode.BadRequest, response.status, message)
        assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
    }

    private suspend fun HttpClient.all(): List<OwnerResponse> = get("/api/v1/owners").body<OwnerList>().items

    private suspend fun HttpClient.addOwner(request: OwnerRequest = request()): OwnerResponse {
        val response = postJson("/api/v1/owners", request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun setOwnerInSql(assetId: UInt, ownerId: UInt) = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("UPDATE assets SET owner_id = ").bind(ownerId).sql(" WHERE id = ").bind(assetId).execute()
    }

    @Test
    fun `an administrator adds an owner and everybody reads it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val wanted = request().copy(key = "  ${freshName("trimmed")}  ", name = "  Spaced   name ", description = "  words  ")

        val response = admin.postJson("/api/v1/owners", wanted)

        assertEquals(HttpStatusCode.Created, response.status)
        val created = response.body<OwnerResponse>()
        assertEquals("/api/v1/owners/${created.id}", response.headers[HttpHeaders.Location])
        assertEquals(wanted.key.trim(), created.key)
        assertTrue(created.name.startsWith("Spaced"))
        assertEquals(wanted.contact, created.contact)
        assertEquals("words", created.description)
        assertEquals(0L, created.assetCount)
        assertEquals(created, user.get("/api/v1/owners/${created.id}").body<OwnerResponse>())
        assertTrue(created.id in user.all().map { it.id })
        assertEquals(HttpStatusCode.NotFound, user.get("/api/v1/owners/999999999").status)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/owners").status)
    }

    @Test
    fun `the list is ordered by name, ignoring case, then id`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val tag = freshName("order")
        admin.addOwner(request(name = "$tag b"))
        admin.addOwner(request(name = "$tag B2"))
        admin.addOwner(request(name = "$tag a"))

        val items = admin.all()

        assertEquals(items.sortedWith(compareBy({ it.name.lowercase() }, { it.id })).map { it.id }, items.map { it.id })
        assertEquals(listOf("$tag a", "$tag b", "$tag B2"), items.map { it.name }.filter { it.startsWith(tag) })
    }

    @Test
    fun `only an administrator keeps the list`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val existing = admin.addOwner()

        assertEquals(HttpStatusCode.Forbidden, user.postJson("/api/v1/owners", request()).status)
        assertEquals(HttpStatusCode.Forbidden, user.putJson("/api/v1/owners/${existing.id}", request()).status)
        assertEquals(HttpStatusCode.Forbidden, user.delete("/api/v1/owners/${existing.id}").status)
        assertEquals(existing, admin.get("/api/v1/owners/${existing.id}").body<OwnerResponse>())
        assertEquals(HttpStatusCode.Forbidden, user.putJson("/api/v1/owners/999999999", request()).status, "403 wins over 404")
    }

    @Test
    fun `a request that is not an owner is a 400 that says why`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val key = "lower-case-1"
        admin.refused(request(key = "Upper"), "key must be lower-case")
        admin.refused(request(key = "has space"), "key must be lower-case")
        admin.refused(request(key = "double--hyphen"), "key must be lower-case")
        admin.refused(request(key = ""), "key must be lower-case")
        admin.refused(request(key = "k".repeat(64)), "at most 63 characters")
        admin.refused(request(key = key, name = " "), "name")
        admin.refused(request(key = key, name = "n".repeat(101)), "name must be between 1 and 100")
        admin.refused(request(key = key).copy(contact = "c".repeat(201)), "contact must be at most 200")
        admin.refused(request(key = key).copy(contact = "two\nlines"), "contact must not contain control characters")
        admin.refused(request(key = key).copy(description = "d".repeat(2_001)), "description must be at most 2000")
        // Raw, because the client's own encoder would replace the half of an emoji before it is sent.
        val cut = admin.post("/api/v1/owners") {
            contentType(ContentType.Application.Json)
            setBody("""{"key": "$key", "name": "Cut", "contact": "x\ud83d"}""")
        }
        assertEquals("contact must not contain a character that is cut in two", cut.body<ProblemDetail>().detail)
        assertTrue(admin.all().none { it.key == key })
        val longest = request(key = "k".repeat(63)).copy(contact = "c".repeat(200))
        assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/owners", longest).status)
    }

    @Test
    fun `a blank contact or description is none, and a description may span lines`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()

        val blank = admin.addOwner(request().copy(contact = "   ", description = " \n "))
        val lines = admin.addOwner(request().copy(contact = null, description = "first\nsecond"))

        assertEquals(null, blank.contact)
        assertEquals(null, blank.description)
        assertEquals(null, lines.contact)
        assertEquals("first\nsecond", lines.description)
    }

    @Test
    fun `a key and a name, ignoring case, belong to one owner`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val first = admin.addOwner()

        val sameKey = admin.postJson("/api/v1/owners", request(key = first.key, name = "Another"))
        assertEquals(HttpStatusCode.Conflict, sameKey.status)
        assertEquals("An owner with this key already exists", sameKey.body<ProblemDetail>().detail)
        val sameName = admin.postJson("/api/v1/owners", request(name = first.name.uppercase()))
        assertEquals(HttpStatusCode.Conflict, sameName.status)
        assertEquals("An owner with this name already exists", sameName.body<ProblemDetail>().detail)
        val second = admin.addOwner()
        assertEquals(HttpStatusCode.Conflict, admin.putJson("/api/v1/owners/${second.id}", request(key = first.key)).status)
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson("/api/v1/owners/${second.id}", request(key = second.key, name = second.name)).status,
        )
    }

    @Test
    fun `an update replaces every field, and an unknown owner is a 404`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addOwner()
        val changed = OwnerRequest(freshName("renamed"), freshName("Renamed"), null, null)

        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/owners/${created.id}", changed).status)

        val after = admin.get("/api/v1/owners/${created.id}").body<OwnerResponse>()
        assertEquals(changed.key, after.key)
        assertEquals(changed.name, after.name)
        assertEquals(null, after.contact)
        assertEquals(null, after.description)
        assertEquals(HttpStatusCode.NotFound, admin.putJson("/api/v1/owners/999999999", changed).status)
        assertEquals(HttpStatusCode.BadRequest, admin.putJson("/api/v1/owners/${created.id}", changed.copy(key = "No")).status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/owners/999999999").status)
    }

    @Test
    fun `an unused owner is deleted and its key and name can be used again`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addOwner()

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${created.id}").status)

        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/owners/${created.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/owners/${created.id}").status)
        assertTrue(created.id !in admin.all().map { it.id })
        assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/owners", request(key = created.key, name = created.name)).status)
    }

    @Test
    fun `an owner in use counts its assets and cannot be deleted until nothing has it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val owner = admin.addOwner()
        val tables = listOf("orders", "customers").map { admin.assetAt(db.id, "${db.name}.public.$it") }
        tables.forEach { admin.setOwner(it.id, owner.id) }

        assertEquals(2L, admin.get("/api/v1/owners/${owner.id}").body<OwnerResponse>().assetCount)
        val refused = admin.delete("/api/v1/owners/${owner.id}")
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("The owner is in use by 2 assets", refused.body<ProblemDetail>().detail)
        assertEquals(owner, admin.all().single { it.id == owner.id }.copy(assetCount = owner.assetCount))

        admin.delete("/api/v1/databases/${db.id}")

        assertEquals(0L, admin.get("/api/v1/owners/${owner.id}").body<OwnerResponse>().assetCount)
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${owner.id}").status)
    }

    @Test
    fun `a column never has an owner of its own`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val owner = admin.addOwner()
        val column = admin.assetsByPath(db.id).values.first { it.kind == AssetKind.COLUMN }

        val failure = runCatching { setOwnerInSql(column.id, owner.id) }.exceptionOrNull()

        assertNotNull(failure)
        assertContains(generateSequence(failure) { it.cause }.mapNotNull { it.message }.joinToString(), "ck_assets_owner_not_column")
        assertEquals(0L, admin.get("/api/v1/owners/${owner.id}").body<OwnerResponse>().assetCount)
    }

    @Test
    fun `the list holds at most five hundred owners`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val prefix = "cap-filler-"
        try {
            val active = admin.all().size
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("INSERT INTO owners (key, name) SELECT ").bind(prefix).sql(" || n, 'Filler ' || n FROM generate_series(1, ")
                    .bind((MAX - active).toLong()).sql(") n").execute()
            }
            assertEquals(MAX, admin.all().size)

            val response = admin.postJson("/api/v1/owners", request())

            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertEquals("The list already has 500 owners", response.body<ProblemDetail>().detail)
            val filler = admin.all().first { it.key.startsWith(prefix) }
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${filler.id}").status)
            // One place is free, and only one of two at once gets it.
            val answers = coroutineScope { List(2) { async { admin.postJson("/api/v1/owners", request()).status } }.awaitAll() }
            assertEquals(setOf(HttpStatusCode.Created, HttpStatusCode.Conflict), answers.toSet())
        } finally {
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("DELETE FROM owners WHERE key LIKE ").bind("$prefix%").execute()
            }
        }
    }

    @Test
    fun `every change is audited with who made it, and never with the contact or the description`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        withAuditCapture { capture ->
            suspend fun event(name: String, id: UInt) =
                assertNotNull(capture.awaitEvent { it.message == name && it.hasKeyValue("ownerId", id.toLong()) }, name)

            val created = admin.addOwner(request().copy(contact = "secret-contact@example.test", description = "secret-description"))
            event("owner.created", created.id).also {
                assertTrue(it.hasKeyValue("byUserId", adminId.toLong()))
                assertTrue(it.hasKeyValue("key", created.key))
            }
            admin.putJson("/api/v1/owners/${created.id}", OwnerRequest(created.key, created.name, "secret-contact@example.test", "x"))
            event("owner.updated", created.id).also { assertTrue(it.hasKeyValue("key", created.key)) }
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${created.id}").status)
            event("owner.deleted", created.id).also { assertTrue(it.hasKeyValue("byUserId", adminId.toLong())) }

            val values = capture.events.flatMap { e -> e.keyValuePairs.orEmpty().map { it.value.toString() } + e.formattedMessage }
            assertFalse(values.any { "secret-contact" in it || "secret-description" in it }, "contact or description in the audit trail")
        }
    }

    private companion object {
        const val MAX = 500
    }
}
