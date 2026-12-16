package ch.nokillswit

import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.query.QueryVisibility
import ch.nokillswit.query.SavedQueryPage
import ch.nokillswit.query.SavedQueryRequest
import ch.nokillswit.query.SavedQueryResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Saved queries over HTTP: who sees what, who changes what, in which order a request is judged, and what stays unique. */
class SavedQueryTest {

    private val simple = "MATCH (t:Table)-[:HAS]->(c:Column)\nWHERE c.name = 'email'\nRETURN t"

    private fun tag() = UUID.randomUUID().toString().take(8)

    private suspend fun HttpClient.save(
        name: String,
        visibility: QueryVisibility = QueryVisibility.PRIVATE,
        query: String = simple,
    ): HttpResponse = postJson("/api/v1/saved-queries", SavedQueryRequest(name, visibility, query))

    private suspend fun HttpClient.created(
        name: String,
        visibility: QueryVisibility = QueryVisibility.PRIVATE,
        query: String = simple,
    ): SavedQueryResponse {
        val response = save(name, visibility, query)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.replace(id: UInt, name: String, visibility: QueryVisibility, query: String = simple): HttpResponse =
        putJson("/api/v1/saved-queries/$id", SavedQueryRequest(name, visibility, query))

    /** Every saved query the caller sees, whose name starts with [prefix]: the shared database holds the rest of the suite's. */
    private suspend fun HttpClient.listed(prefix: String, sort: String? = null): List<SavedQueryResponse> {
        val found = mutableListOf<SavedQueryResponse>()
        var page = 1
        do {
            val result: SavedQueryPage = get("/api/v1/saved-queries") {
                parameter("page", page)
                parameter("pageSize", 100)
                sort?.let { parameter("sort", it) }
            }.body()
            found += result.items.filter { it.name.startsWith(prefix) }
            page++
        } while ((page - 1) * 100L < result.total)
        return found
    }

    /** [annPlain] is [ann] again, without the contract check (see [unvalidatedClient]). */
    private data class People(val ann: HttpClient, val bob: HttpClient, val admin: HttpClient, val annPlain: HttpClient)

    private suspend fun ApplicationTestBuilder.people(): People {
        val email = uniqueEmail("sq-ann")
        TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        return People(
            authedClient(email, "pw"),
            seededClient("sq-bob"),
            seededClient("sq-admin", UserRole.ADMIN),
            unvalidatedClient(email, "pw"),
        )
    }

    @Test
    fun `a saved query is created, read back, replaced and deleted`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val name = "Emails ${tag()}"
        val response = ann.save(name, QueryVisibility.PRIVATE)
        assertEquals(HttpStatusCode.Created, response.status)
        val saved: SavedQueryResponse = response.body()
        assertEquals(name, saved.name)
        assertEquals(QueryVisibility.PRIVATE, saved.visibility)
        assertEquals(simple, saved.query)
        assertTrue(saved.createdByName.isNotBlank())
        assertEquals(saved.createdAt, saved.updatedAt)
        assertEquals("/api/v1/saved-queries/${saved.id}", response.headers[HttpHeaders.Location])
        assertEquals(saved, ann.get("/api/v1/saved-queries/${saved.id}").body<SavedQueryResponse>())

        val replaced = ann.replace(saved.id, "$name (2)", QueryVisibility.PUBLIC, "MATCH (c:Column) RETURN c LIMIT 3")
        assertEquals(HttpStatusCode.NoContent, replaced.status)
        val read: SavedQueryResponse = ann.get("/api/v1/saved-queries/${saved.id}").body()
        assertEquals("$name (2)", read.name)
        assertEquals(QueryVisibility.PUBLIC, read.visibility)
        assertEquals("MATCH (c:Column) RETURN c LIMIT 3", read.query)
        assertEquals(saved.createdAt, read.createdAt)
        assertEquals(saved.createdBy, read.createdBy)
        assertTrue(read.updatedAt >= saved.updatedAt)

        assertEquals(HttpStatusCode.NoContent, ann.delete("/api/v1/saved-queries/${saved.id}").status)
        assertEquals(HttpStatusCode.NotFound, ann.get("/api/v1/saved-queries/${saved.id}").status)
        assertEquals(emptyList(), ann.listed(name))
    }

    @Test
    fun `a private query is the creator's alone, and a public one is everybody's to read`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, admin) = people()
        val tag = tag()
        val secret = ann.created("Secret $tag", QueryVisibility.PRIVATE)
        val shared = ann.created("Shared $tag", QueryVisibility.PUBLIC)

        assertEquals(HttpStatusCode.NotFound, bob.get("/api/v1/saved-queries/${secret.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/saved-queries/${secret.id}").status)
        assertEquals(HttpStatusCode.OK, ann.get("/api/v1/saved-queries/${secret.id}").status)
        assertEquals(shared, bob.get("/api/v1/saved-queries/${shared.id}").body<SavedQueryResponse>())
        assertEquals(shared, admin.get("/api/v1/saved-queries/${shared.id}").body<SavedQueryResponse>())

        assertEquals(listOf(secret.id), ann.listed("Secret $tag").map { it.id })
        assertEquals(listOf(shared.id), ann.listed("Shared $tag").map { it.id })
        assertEquals(emptyList(), bob.listed("Secret $tag"))
        assertEquals(listOf(shared.id), bob.listed("Shared $tag").map { it.id })
        assertEquals("Shared $tag", bob.listed("Shared $tag").single().name)
        assertEquals(shared.createdByName, bob.listed("Shared $tag").single().createdByName)
    }

    @Test
    fun `making a public query private takes it away from everybody else at once`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val saved = ann.created("Flip ${tag()}", QueryVisibility.PUBLIC)
        assertEquals(HttpStatusCode.OK, bob.get("/api/v1/saved-queries/${saved.id}").status)
        assertEquals(HttpStatusCode.NoContent, ann.replace(saved.id, saved.name, QueryVisibility.PRIVATE).status)
        assertEquals(HttpStatusCode.NotFound, bob.get("/api/v1/saved-queries/${saved.id}").status)
        assertEquals(HttpStatusCode.NoContent, ann.replace(saved.id, saved.name, QueryVisibility.PUBLIC).status)
        assertEquals(HttpStatusCode.OK, bob.get("/api/v1/saved-queries/${saved.id}").status)
    }

    @Test
    fun `only the creator changes a query, and a stranger to a private one is told there is none`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, admin) = people()
        val tag = tag()
        val secret = ann.created("Mine $tag", QueryVisibility.PRIVATE)
        val shared = ann.created("Ours $tag", QueryVisibility.PUBLIC)

        for (stranger in listOf(bob, admin)) {
            assertEquals(HttpStatusCode.NotFound, stranger.replace(secret.id, "Stolen", QueryVisibility.PUBLIC).status)
            assertEquals(HttpStatusCode.NotFound, stranger.delete("/api/v1/saved-queries/${secret.id}").status)
            assertEquals(HttpStatusCode.Forbidden, stranger.replace(shared.id, "Stolen", QueryVisibility.PRIVATE).status)
            assertEquals(HttpStatusCode.Forbidden, stranger.delete("/api/v1/saved-queries/${shared.id}").status)
        }
        assertEquals(secret, ann.get("/api/v1/saved-queries/${secret.id}").body<SavedQueryResponse>())
        assertEquals(shared, ann.get("/api/v1/saved-queries/${shared.id}").body<SavedQueryResponse>())
    }

    @Test
    fun `who may is answered before what was sent is judged`() = testApplication {
        usePostgresTestcontainer()
        val people = people()
        val (ann, bob) = people
        val annPlain = people.annPlain
        val tag = tag()
        val secret = ann.created("Hidden $tag", QueryVisibility.PRIVATE)
        val shared = ann.created("Visible $tag", QueryVisibility.PUBLIC)
        val nothing = "MATCH (a:Table RETURN a"

        assertEquals(HttpStatusCode.NotFound, bob.replace(secret.id, "x", QueryVisibility.PUBLIC, nothing).status)
        assertEquals(HttpStatusCode.NotFound, bob.replace(secret.id, "", QueryVisibility.PUBLIC, nothing).status)
        assertEquals(HttpStatusCode.Forbidden, bob.replace(shared.id, "x", QueryVisibility.PUBLIC, nothing).status)
        assertEquals(HttpStatusCode.Forbidden, bob.replace(shared.id, "", QueryVisibility.PUBLIC, nothing).status)
        for ((id, expected) in listOf(secret.id to HttpStatusCode.NotFound, shared.id to HttpStatusCode.Forbidden)) {
            val undecodable = bob.put("/api/v1/saved-queries/$id") {
                contentType(ContentType.Application.Json)
                setBody("{")
            }
            assertEquals(expected, undecodable.status)
        }
        assertEquals(HttpStatusCode.NotFound, ann.replace(shared.id + 100_000u, "x", QueryVisibility.PUBLIC, nothing).status)
        assertEquals(HttpStatusCode.BadRequest, annPlain.replace(shared.id, "x", QueryVisibility.PUBLIC, nothing).status)
        assertEquals(HttpStatusCode.BadRequest, ann.replace(shared.id, "", QueryVisibility.PUBLIC).status)
        assertEquals(shared, ann.get("/api/v1/saved-queries/${shared.id}").body<SavedQueryResponse>())
    }

    @Test
    fun `a name is unique among its creator's queries, whatever its case, until the query is deleted`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val name = "Unique ${tag()}"
        val first = ann.created(name)

        for (again in listOf(name, name.uppercase(), name.lowercase(), " $name ")) {
            val clash = ann.save(again, QueryVisibility.PUBLIC)
            assertEquals(HttpStatusCode.Conflict, clash.status, again)
        }
        val other = ann.created("$name other")
        assertEquals(HttpStatusCode.Conflict, ann.replace(other.id, name.uppercase(), QueryVisibility.PRIVATE).status)
        assertEquals(HttpStatusCode.NoContent, ann.replace(first.id, name.uppercase(), QueryVisibility.PRIVATE).status)

        assertEquals(HttpStatusCode.Created, bob.save(name).status, "the rule is per creator")
        assertEquals(HttpStatusCode.NoContent, ann.delete("/api/v1/saved-queries/${first.id}").status)
        assertEquals(HttpStatusCode.Created, ann.save(name).status, "a deleted query frees its name")
    }

    @Test
    fun `a public name taken by somebody else does not stop another creator from using it`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val name = "Same ${tag()}"
        ann.created(name, QueryVisibility.PUBLIC)
        assertEquals(HttpStatusCode.Created, bob.save(name, QueryVisibility.PUBLIC).status)
        assertEquals(2, bob.listed(name).size)
    }

    @Test
    fun `a query has to parse, and only that, since its names may not exist yet`() = testApplication {
        usePostgresTestcontainer()
        val people = people()
        val ann = people.ann
        val annPlain = people.annPlain
        val tag = tag()
        val broken = annPlain.save("Broken $tag", query = "MATCH (a:Table RETURN a")
        assertEquals(HttpStatusCode.BadRequest, broken.status)
        assertTrue("SYNTAX" in broken.bodyAsText(), broken.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, annPlain.save("Empty $tag", query = "").status)
        assertEquals(HttpStatusCode.BadRequest, annPlain.save("Blank $tag", query = "  \n ").status)
        val tooLong = "MATCH (a:Table) WHERE a.name = '" + "x".repeat(2000) + "' RETURN a"
        assertEquals(HttpStatusCode.BadRequest, annPlain.save("Long $tag", query = tooLong).status)
        assertEquals(emptyList(), ann.listed("Broken $tag") + ann.listed("Empty $tag") + ann.listed("Blank $tag") + ann.listed("Long $tag"))

        val unknown = ann.created("Unknown $tag", query = "MATCH (a:Gadget) WHERE a.size > 3 RETURN a")
        assertEquals("MATCH (a:Gadget) WHERE a.size > 3 RETURN a", unknown.query)
        val multiline = ann.created("Lines $tag", query = "MATCH (a:Table)\r\nWHERE a.name = 'x'\r\nRETURN a")
        assertTrue(multiline.query.contains("WHERE"))
    }

    @Test
    fun `a name is trimmed, kept on one line and at most a hundred characters`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val tag = tag()
        assertEquals("Padded $tag", ann.created("  Padded $tag \t").name)
        val hundred = ("L$tag").padEnd(100, 'x')
        assertEquals(hundred, ann.created(hundred).name)
        assertEquals(HttpStatusCode.BadRequest, ann.save(hundred + "x").status)
        assertEquals(HttpStatusCode.BadRequest, ann.save("").status)
        assertEquals(HttpStatusCode.BadRequest, ann.save("   ").status)
        assertEquals(HttpStatusCode.BadRequest, ann.save("Two\nlines $tag").status)
        assertEquals(HttpStatusCode.BadRequest, ann.save("Nul\u0000 $tag").status)
        assertEquals(emptyList(), ann.listed("Two"))
    }

    @Test
    fun `a request that is not a saved query is a bad request`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        suspend fun raw(body: String) = ann.post("/api/v1/saved-queries") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        assertEquals(HttpStatusCode.BadRequest, raw("""{"name":"x","visibility":"SECRET","query":"MATCH (a) RETURN a"}""").status)
        assertEquals(HttpStatusCode.BadRequest, raw("""{"name":"x","query":"MATCH (a) RETURN a"}""").status)
        assertEquals(HttpStatusCode.BadRequest, raw("not json").status)
        assertEquals(HttpStatusCode.BadRequest, ann.get("/api/v1/saved-queries/abc").status)
    }

    @Test
    fun `a missing query is not found, and a deleted one is gone for good`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val saved = ann.created("Gone ${tag()}")
        assertEquals(HttpStatusCode.NotFound, ann.get("/api/v1/saved-queries/${saved.id + 100_000u}").status)
        assertEquals(HttpStatusCode.NotFound, ann.delete("/api/v1/saved-queries/${saved.id + 100_000u}").status)
        assertEquals(HttpStatusCode.NoContent, ann.delete("/api/v1/saved-queries/${saved.id}").status)
        assertEquals(HttpStatusCode.NotFound, ann.delete("/api/v1/saved-queries/${saved.id}").status)
        assertEquals(HttpStatusCode.NotFound, ann.replace(saved.id, "back", QueryVisibility.PRIVATE).status)
    }

    @Test
    fun `the list is sorted by name unless asked otherwise, and pages`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val tag = tag()
        val b = ann.created("$tag b")
        val a = bob.created("$tag a", QueryVisibility.PUBLIC)
        val c = ann.created("$tag c", QueryVisibility.PUBLIC)
        ann.replace(b.id, b.name, QueryVisibility.PRIVATE)

        assertEquals(listOf(a.id, b.id, c.id), ann.listed(tag).map { it.id })
        assertEquals(listOf(c.id, b.id, a.id), ann.listed(tag, "-name").map { it.id })
        assertEquals(listOf(b.id, a.id, c.id), ann.listed(tag, "id").map { it.id })
        assertEquals(listOf(a.id, c.id), bob.listed(tag).map { it.id })
        assertEquals(setOf(a.id, b.id, c.id), ann.listed(tag, "-updatedAt").map { it.id }.toSet())

        val first: PageResponse<SavedQueryResponse> = ann.get("/api/v1/saved-queries") {
            parameter("pageSize", 1)
            parameter("sort", "name")
        }.body()
        assertEquals(1, first.items.size)
        assertEquals(1, first.pageSize)
        assertTrue(first.total >= 3)
        assertEquals(HttpStatusCode.BadRequest, ann.get("/api/v1/saved-queries") { parameter("sort", "query") }.status)
        assertEquals(HttpStatusCode.BadRequest, ann.get("/api/v1/saved-queries") { parameter("pageSize", 0) }.status)
        val beyond: PageResponse<SavedQueryResponse> = ann.get("/api/v1/saved-queries") { parameter("page", 100_000) }.body()
        assertEquals(emptyList(), beyond.items)
    }

    @Test
    fun `the queries need a session`() = testApplication {
        usePostgresTestcontainer()
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/saved-queries").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.save("x").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/saved-queries/1").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.replace(1u, "x", QueryVisibility.PRIVATE).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.delete("/api/v1/saved-queries/1").status)
    }

    @Test
    fun `saving, replacing and deleting are audited, without the text of the query`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val tag = tag()
        withAuditCapture { capture ->
            val saved = ann.created("Audited $tag", QueryVisibility.PUBLIC, "MATCH (t:Table) WHERE t.name = 'secret-$tag' RETURN t")
            ann.replace(saved.id, saved.name, QueryVisibility.PRIVATE, "MATCH (t:Table) WHERE t.name = 'secret2-$tag' RETURN t")
            ann.delete("/api/v1/saved-queries/${saved.id}")
            val created = capture.awaitEvent { it.message == "saved_query.created" && it.hasKeyValue("savedQueryId", saved.id.toLong()) }
            val updated = capture.awaitEvent { it.message == "saved_query.updated" && it.hasKeyValue("savedQueryId", saved.id.toLong()) }
            val deleted = capture.awaitEvent { it.message == "saved_query.deleted" && it.hasKeyValue("savedQueryId", saved.id.toLong()) }
            assertNotNull(created)
            assertNotNull(updated)
            assertNotNull(deleted)
            assertTrue(created.hasKeyValue("visibility", "PUBLIC"))
            assertTrue(updated.hasKeyValue("visibility", "PRIVATE"))
            assertTrue(
                capture.events.none { event ->
                    "secret" in event.formattedMessage || event.keyValuePairs.orEmpty().any { "secret" in it.value.toString() }
                },
            )
        }
    }
}
