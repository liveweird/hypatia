package ch.nokillswit

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.savedfilters.FilterParam
import ch.nokillswit.savedfilters.FilterView
import ch.nokillswit.savedfilters.FilterVisibility
import ch.nokillswit.savedfilters.SavedFilterPage
import ch.nokillswit.savedfilters.SavedFilterRequest
import ch.nokillswit.savedfilters.SavedFilterResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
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
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** Saved filters over HTTP: who sees what, who changes what, in which order a request is judged, what is kept and how many. */
class SavedFilterTest {

    private val simple = listOf(FilterParam("q", "email"))

    private fun tag() = UUID.randomUUID().toString().take(8)

    private fun request(
        name: String,
        visibility: FilterVisibility = FilterVisibility.PRIVATE,
        view: FilterView = FilterView.TABLES,
        params: List<FilterParam> = simple,
    ) = SavedFilterRequest(name, visibility, view, params)

    private suspend fun HttpClient.save(
        name: String,
        visibility: FilterVisibility = FilterVisibility.PRIVATE,
        view: FilterView = FilterView.TABLES,
        params: List<FilterParam> = simple,
    ): HttpResponse = postJson("/api/v1/saved-filters", request(name, visibility, view, params))

    private suspend fun HttpClient.created(
        name: String,
        visibility: FilterVisibility = FilterVisibility.PRIVATE,
        view: FilterView = FilterView.TABLES,
        params: List<FilterParam> = simple,
    ): SavedFilterResponse {
        val response = save(name, visibility, view, params)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.replace(
        id: UInt,
        name: String,
        visibility: FilterVisibility,
        view: FilterView = FilterView.TABLES,
        params: List<FilterParam> = simple,
    ): HttpResponse = putJson("/api/v1/saved-filters/$id", request(name, visibility, view, params))

    private suspend fun HttpClient.page(view: FilterView, page: Int, pageSize: Int, sort: String? = null): SavedFilterPage {
        val response = get("/api/v1/saved-filters") {
            parameter("view", view.name)
            parameter("page", page)
            parameter("pageSize", pageSize)
            sort?.let { parameter("sort", it) }
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    /** Everything the caller sees of [view]; the total of a page counts exactly that. */
    private suspend fun HttpClient.all(view: FilterView = FilterView.TABLES, sort: String? = null): List<SavedFilterResponse> {
        val found = mutableListOf<SavedFilterResponse>()
        var page = 1
        do {
            val result = page(view, page, 100, sort)
            found += result.items
            page++
        } while ((page - 1) * 100L < result.total)
        assertEquals(page(view, 1, 1).total, found.size.toLong())
        return found
    }

    /** [all] narrowed to the names that start with [prefix]: the shared database holds the rest of the suite's. */
    private suspend fun HttpClient.listed(prefix: String, view: FilterView = FilterView.TABLES, sort: String? = null) =
        all(view, sort).filter { it.name.startsWith(prefix) }

    private data class People(val ann: HttpClient, val bob: HttpClient, val admin: HttpClient)

    private suspend fun ApplicationTestBuilder.people() =
        People(seededClient("sf-ann"), seededClient("sf-bob"), seededClient("sf-admin", UserRole.ADMIN))

    private suspend fun execute(sql: String) = suspendTransaction(sharedDatabaseForTests()) { SqlText(sql).execute() }

    private fun rowsOf(id: UInt): Int =
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use {
            it.prepareStatement("SELECT COUNT(*) FROM saved_filters WHERE id = ?").use { query ->
                query.setLong(1, id.toLong())
                query.executeQuery().use { result ->
                    result.next()
                    result.getInt(1)
                }
            }
        }

    @Test
    fun `saved filters are created, read back, replaced and deleted`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val name = "Emails ${tag()}"
        val params = listOf(FilterParam("kind", "VIEW"), FilterParam("q", " a \n\tb & c=d ż "), FilterParam("kind", "TABLE"))
        val response = ann.save(name, params = params)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        val saved: SavedFilterResponse = response.body()
        assertEquals(name, saved.name)
        assertEquals(FilterVisibility.PRIVATE, saved.visibility)
        assertEquals(FilterView.TABLES, saved.view)
        assertEquals(params, saved.params, "kept as sent, in order, a name as often as it came")
        assertTrue(saved.createdByName.isNotBlank())
        assertEquals(saved.createdAt, saved.updatedAt)
        assertEquals("/api/v1/saved-filters/${saved.id}", response.headers[HttpHeaders.Location])
        assertEquals(saved, ann.get("/api/v1/saved-filters/${saved.id}").body<SavedFilterResponse>())

        val other = listOf(FilterParam("databaseId", "7"))
        val replaced = ann.replace(saved.id, "$name (2)", FilterVisibility.PUBLIC, params = other)
        assertEquals(HttpStatusCode.NoContent, replaced.status)
        val read: SavedFilterResponse = ann.get("/api/v1/saved-filters/${saved.id}").body()
        assertEquals("$name (2)", read.name)
        assertEquals(FilterVisibility.PUBLIC, read.visibility)
        assertEquals(other, read.params, "the whole record is replaced")
        assertEquals(saved.createdAt, read.createdAt)
        assertEquals(saved.createdBy, read.createdBy)
        assertTrue(read.updatedAt >= saved.updatedAt)

        assertEquals(HttpStatusCode.NoContent, ann.delete("/api/v1/saved-filters/${saved.id}").status)
        assertEquals(HttpStatusCode.NotFound, ann.get("/api/v1/saved-filters/${saved.id}").status)
        assertEquals(emptyList(), ann.listed(name))
        assertEquals(1, rowsOf(saved.id), "the row is kept")
    }

    @Test
    fun `a private one is the creator's alone, and a public one is everybody's to read`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, admin) = people()
        val tag = tag()
        val secret = ann.created("Secret $tag")
        val shared = ann.created("Shared $tag", FilterVisibility.PUBLIC)

        assertEquals(HttpStatusCode.NotFound, bob.get("/api/v1/saved-filters/${secret.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/saved-filters/${secret.id}").status)
        assertEquals(HttpStatusCode.OK, ann.get("/api/v1/saved-filters/${secret.id}").status)
        assertEquals(shared, bob.get("/api/v1/saved-filters/${shared.id}").body<SavedFilterResponse>())
        assertEquals(shared, admin.get("/api/v1/saved-filters/${shared.id}").body<SavedFilterResponse>())

        assertEquals(listOf(secret.id), ann.listed("Secret $tag").map { it.id })
        assertEquals(listOf(shared.id), ann.listed("Shared $tag").map { it.id })
        assertEquals(emptyList(), bob.listed("Secret $tag"))
        assertEquals(emptyList(), admin.listed("Secret $tag"))
        assertEquals(listOf(shared), bob.listed("Shared $tag"))
    }

    @Test
    fun `making a public one private takes it away from everybody else at once`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val saved = ann.created("Flip ${tag()}", FilterVisibility.PUBLIC)
        assertEquals(HttpStatusCode.OK, bob.get("/api/v1/saved-filters/${saved.id}").status)
        assertEquals(HttpStatusCode.NoContent, ann.replace(saved.id, saved.name, FilterVisibility.PRIVATE).status)
        assertEquals(HttpStatusCode.NotFound, bob.get("/api/v1/saved-filters/${saved.id}").status)
        assertEquals(HttpStatusCode.NoContent, ann.replace(saved.id, saved.name, FilterVisibility.PUBLIC).status)
        assertEquals(HttpStatusCode.OK, bob.get("/api/v1/saved-filters/${saved.id}").status)
    }

    @Test
    fun `only the creator changes one, and a stranger to a private one is told there is none`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, admin) = people()
        val tag = tag()
        val secret = ann.created("Mine $tag")
        val shared = ann.created("Ours $tag", FilterVisibility.PUBLIC)

        for (stranger in listOf(bob, admin)) {
            assertEquals(HttpStatusCode.NotFound, stranger.get("/api/v1/saved-filters/${secret.id}").status)
            assertEquals(HttpStatusCode.NotFound, stranger.replace(secret.id, "Stolen", FilterVisibility.PUBLIC).status)
            assertEquals(HttpStatusCode.NotFound, stranger.delete("/api/v1/saved-filters/${secret.id}").status)
            assertEquals(HttpStatusCode.Forbidden, stranger.replace(shared.id, "Stolen", FilterVisibility.PRIVATE).status)
            assertEquals(HttpStatusCode.Forbidden, stranger.delete("/api/v1/saved-filters/${shared.id}").status)
        }
        assertEquals(secret, ann.get("/api/v1/saved-filters/${secret.id}").body<SavedFilterResponse>())
        assertEquals(shared, ann.get("/api/v1/saved-filters/${shared.id}").body<SavedFilterResponse>())
    }

    @Test
    fun `who may is answered before what was sent is judged`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val tag = tag()
        val secret = ann.created("Hidden $tag")
        val shared = ann.created("Visible $tag", FilterVisibility.PUBLIC)
        val bad = listOf(FilterParam("not a name", "x"))

        assertEquals(HttpStatusCode.NotFound, bob.replace(secret.id, "x", FilterVisibility.PUBLIC, params = bad).status)
        assertEquals(HttpStatusCode.NotFound, bob.replace(secret.id, "", FilterVisibility.PUBLIC).status)
        assertEquals(HttpStatusCode.NotFound, bob.replace(secret.id, "x", FilterVisibility.PUBLIC, FilterView.GRAPH).status)
        assertEquals(HttpStatusCode.Forbidden, bob.replace(shared.id, "x", FilterVisibility.PUBLIC, params = bad).status)
        assertEquals(HttpStatusCode.Forbidden, bob.replace(shared.id, "", FilterVisibility.PUBLIC).status)
        assertEquals(HttpStatusCode.Forbidden, bob.replace(shared.id, "x", FilterVisibility.PUBLIC, FilterView.GRAPH).status)
        for ((id, expected) in listOf(secret.id to HttpStatusCode.NotFound, shared.id to HttpStatusCode.Forbidden)) {
            val undecodable = bob.put("/api/v1/saved-filters/$id") {
                contentType(ContentType.Application.Json)
                setBody("{")
            }
            assertEquals(expected, undecodable.status)
        }
        assertEquals(HttpStatusCode.NotFound, ann.replace(shared.id + 100_000u, "x", FilterVisibility.PUBLIC, params = bad).status)
        assertEquals(HttpStatusCode.BadRequest, ann.replace(shared.id, "x", FilterVisibility.PUBLIC, params = bad).status)
        assertEquals(HttpStatusCode.BadRequest, ann.replace(shared.id, "", FilterVisibility.PUBLIC).status)
        assertEquals(shared, ann.get("/api/v1/saved-filters/${shared.id}").body<SavedFilterResponse>())
    }

    @Test
    fun `the page of a saved filter cannot be changed`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val saved = ann.created("Fixed ${tag()}")
        for (view in FilterView.entries - FilterView.TABLES) {
            val moved = ann.replace(saved.id, saved.name, FilterVisibility.PRIVATE, view)
            assertEquals(HttpStatusCode.BadRequest, moved.status, view.name)
            assertEquals("view cannot be changed", moved.body<ProblemDetail>().detail)
        }
        assertEquals(saved, ann.get("/api/v1/saved-filters/${saved.id}").body<SavedFilterResponse>())
    }

    @Test
    fun `a name is unique among its creator's filters of one page, whatever its case, until deleted`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val name = "Unique ${tag()}"
        val first = ann.created(name)

        for (again in listOf(name, name.uppercase(), name.lowercase(), " $name ")) {
            val clash = ann.save(again, FilterVisibility.PUBLIC)
            assertEquals(HttpStatusCode.Conflict, clash.status, again)
            assertEquals("You already have saved filters with this name on this page", clash.body<ProblemDetail>().detail)
        }
        assertEquals(HttpStatusCode.Created, ann.save(name, view = FilterView.COLUMNS).status, "the rule is per page")
        val other = ann.created("$name other")
        assertEquals(HttpStatusCode.Conflict, ann.replace(other.id, name.uppercase(), FilterVisibility.PRIVATE).status)
        assertEquals(HttpStatusCode.NoContent, ann.replace(first.id, name.uppercase(), FilterVisibility.PRIVATE).status)

        assertEquals(HttpStatusCode.Created, bob.save(name).status, "the rule is per creator")
        assertEquals(HttpStatusCode.NoContent, ann.delete("/api/v1/saved-filters/${first.id}").status)
        assertEquals(HttpStatusCode.Created, ann.save(name).status, "a deleted one frees its name")
    }

    @Test
    fun `a public name taken by somebody else does not stop another creator from using it`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val name = "Same ${tag()}"
        ann.created(name, FilterVisibility.PUBLIC)
        assertEquals(HttpStatusCode.Created, bob.save(name, FilterVisibility.PUBLIC).status)
        assertEquals(2, bob.listed(name).size)
    }

    @Test
    fun `parameters are held to their shape, and to nothing a page knows`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val tag = tag()
        var number = 0
        suspend fun status(params: List<FilterParam>) = ann.save("P${number++} $tag", params = params).status
        suspend fun refused(params: List<FilterParam>, what: String) = assertEquals(HttpStatusCode.BadRequest, status(params), what)
        suspend fun kept(params: List<FilterParam>, what: String) = assertEquals(HttpStatusCode.Created, status(params), what)

        kept(emptyList(), "no filter at all")
        kept(listOf(FilterParam("noPageKnowsThis9", "gone")), "unknown to every page")
        kept(List(100) { FilterParam("q", "x") }, "a hundred items")
        refused(List(101) { FilterParam("q", "x") }, "a hundred and one items")

        kept(listOf(FilterParam("a".repeat(40), "x")), "a name of 40")
        for (name in listOf("", "a".repeat(41), "1q", "q_q", "q-q", "q q", "q\n", "ż", "filters[0]")) {
            refused(listOf(FilterParam(name, "x")), "name '$name'")
        }

        kept(listOf(FilterParam("q", "x".repeat(2000))), "a value of 2000")
        refused(listOf(FilterParam("q", "x".repeat(2001))), "a value of 2001")
        refused(listOf(FilterParam("q", "")), "an empty value")
        kept(listOf(FilterParam("q", " \n\r\t ")), "line breaks, tabs and blanks, as they are")
        for (control in listOf("\u0000", "\u0001", "\u000B", "\u001B", "\u007F", "\u0085")) {
            refused(listOf(FilterParam("q", "a${control}b")), "control character ${control[0].code}")
        }

        val atTheLimit = List(4) { FilterParam("q", "x".repeat(1999)) }
        kept(atTheLimit, "8000 characters of names and values")
        refused(List(3) { FilterParam("q", "x".repeat(1999)) } + FilterParam("q", "x".repeat(2000)), "8001 characters")

        val leaked = ann.save("Leak $tag", params = listOf(FilterParam("q", "secretvalue\u0000")))
        assertTrue("secretvalue" !in leaked.bodyAsText(), "a refusal does not repeat what was sent")
        assertEquals(emptyList(), ann.listed("Leak"))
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
    fun `a request that is not a saved filter is a bad request`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        suspend fun raw(body: String) = ann.post("/api/v1/saved-filters") {
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status
        val name = "Raw ${tag()}"
        fun body(visibility: String = "\"PRIVATE\"", view: String = "\"TABLES\"", params: String = "[]") =
            """{"name":"$name","visibility":$visibility,"view":$view,"params":$params}"""

        assertEquals(HttpStatusCode.BadRequest, raw(body(visibility = "\"SECRET\"")))
        assertEquals(HttpStatusCode.BadRequest, raw(body(view = "\"EXPLORER\"")))
        assertEquals(HttpStatusCode.BadRequest, raw(body(params = "\"q=x\"")))
        assertEquals(HttpStatusCode.BadRequest, raw(body(params = """[{"name":"q"}]""")))
        assertEquals(HttpStatusCode.BadRequest, raw(body(params = """[{"name":"q","value":null}]""")))
        assertEquals(HttpStatusCode.BadRequest, raw("""{"name":"$name","visibility":"PRIVATE","view":"TABLES"}"""))
        assertEquals(HttpStatusCode.BadRequest, raw("""{"name":"$name","visibility":"PRIVATE","params":[]}"""))
        assertEquals(HttpStatusCode.BadRequest, raw("not json"))
        assertEquals(HttpStatusCode.BadRequest, ann.get("/api/v1/saved-filters/abc").status)
        assertEquals(HttpStatusCode.Created, raw(body()), "the body the others each spoil")
    }

    @Test
    fun `a missing one is not found, and a deleted one is gone for good`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val saved = ann.created("Gone ${tag()}")
        assertEquals(HttpStatusCode.NotFound, ann.get("/api/v1/saved-filters/${saved.id + 100_000u}").status)
        assertEquals(HttpStatusCode.NotFound, ann.delete("/api/v1/saved-filters/${saved.id + 100_000u}").status)
        assertEquals(HttpStatusCode.NoContent, ann.delete("/api/v1/saved-filters/${saved.id}").status)
        assertEquals(HttpStatusCode.NotFound, ann.delete("/api/v1/saved-filters/${saved.id}").status)
        assertEquals(HttpStatusCode.NotFound, ann.replace(saved.id, "back", FilterVisibility.PRIVATE).status)
    }

    @Test
    fun `the list is of one page, sorted by name unless asked otherwise, and pages`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val tag = tag()
        val b = ann.created("$tag b")
        val a = bob.created("$tag a", FilterVisibility.PUBLIC)
        val c = ann.created("$tag c", FilterVisibility.PUBLIC)
        val elsewhere = ann.created("$tag d", view = FilterView.LINEAGE)
        ann.replace(b.id, b.name, FilterVisibility.PRIVATE)

        assertEquals(listOf(a.id, b.id, c.id), ann.listed(tag).map { it.id })
        assertEquals(listOf(c.id, b.id, a.id), ann.listed(tag, sort = "-name").map { it.id })
        assertEquals(listOf(b.id, a.id, c.id), ann.listed(tag, sort = "id").map { it.id })
        assertEquals(listOf(a.id, c.id), bob.listed(tag).map { it.id })
        val times = mapOf(a.id to 2_000L, b.id to 3_000L, c.id to 1_000L)
        times.forEach { (id, at) -> execute("UPDATE saved_filters SET updated_at = $at WHERE id = $id") }
        assertEquals(listOf(b.id, a.id, c.id), ann.listed(tag, sort = "-updatedAt").map { it.id })
        assertEquals(listOf(elsewhere.id), ann.listed(tag, FilterView.LINEAGE).map { it.id })
        assertEquals(emptyList(), ann.listed(tag, FilterView.COLUMNS))

        val all = ann.all()
        val size = minOf(all.size - 1, 100)
        val first = ann.page(FilterView.TABLES, 1, size)
        val second = ann.page(FilterView.TABLES, 2, size)
        assertEquals(size, first.items.size)
        assertEquals(all.size.toLong(), first.total)
        assertEquals(all.take(size), first.items)
        assertEquals(all.drop(size).take(size), second.items)
        assertEquals(2, second.page)
        assertEquals(size, second.pageSize)
        assertEquals(emptyList(), ann.page(FilterView.TABLES, 100_000, 100).items)
    }

    @Test
    fun `the list needs one page it knows, and refuses what any list refuses`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        suspend fun status(query: String) = ann.get("/api/v1/saved-filters$query").status

        assertEquals(HttpStatusCode.OK, status("?view=TABLES"))
        for (query in listOf(
            "",
            "?view=",
            "?view=%20",
            "?view=tables",
            "?view=EXPLORER",
            "?view=TABLES&view=TABLES",
            "?view=TABLES&view=COLUMNS",
            "?view=TABLES&sort=params",
            "?view=TABLES&sort=view",
            "?view=TABLES&page=0",
            "?view=TABLES&pageSize=0",
            "?view=TABLES&pageSize=101",
        )) {
            assertEquals(HttpStatusCode.BadRequest, status(query), query)
        }
    }

    @Test
    fun `a person keeps at most fifty on a page, and a deleted one frees a place`() = testApplication {
        usePostgresTestcontainer()
        val (ann, bob, _) = people()
        val tag = tag()
        val kept = (1..50).map { ann.created("$tag $it", if (it == 1) FilterVisibility.PUBLIC else FilterVisibility.PRIVATE) }

        val over = ann.save("$tag over")
        assertEquals(HttpStatusCode.Conflict, over.status, over.bodyAsText())
        assertEquals("urn:hypatia:saved-filter-limit", over.body<ProblemDetail>().type)
        assertEquals(50, ann.listed(tag).size)
        assertEquals(HttpStatusCode.NoContent, ann.replace(kept[1].id, "$tag renamed", FilterVisibility.PRIVATE).status)
        assertEquals(HttpStatusCode.Created, ann.save("$tag over", view = FilterView.COLUMNS).status, "the limit is per page")
        assertEquals(HttpStatusCode.Created, bob.save("$tag over").status, "and per person, whatever they see of others")

        assertEquals(HttpStatusCode.NoContent, ann.delete("/api/v1/saved-filters/${kept[2].id}").status)
        assertEquals(HttpStatusCode.Created, ann.save("$tag over").status)
        assertEquals(HttpStatusCode.Conflict, ann.save("$tag over again").status)
    }

    @Test
    fun `two saves at once cannot both take the last place`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val tag = tag()
        val kept = (1..49).map { ann.created("$tag $it") }

        // Both queue behind a lock on one of the kept rows, so that neither has counted when the other starts.
        val holder = holdLocks("SELECT id FROM saved_filters WHERE id = ${kept.first().id} FOR UPDATE")
        val statuses = coroutineScope {
            val saves = try {
                val both = listOf("x", "y").map { async { ann.save("$tag $it").status } }
                awaitBlockedBehindWaiterOf(holder.pid)
                both
            } finally {
                holder.release()
            }
            saves.map { it.await() }
        }

        assertEquals(listOf(HttpStatusCode.Created, HttpStatusCode.Conflict), statuses.sortedBy { it.value })
        assertEquals(50, ann.listed(tag).size)
    }

    @Test
    fun `a change that waited for a deletion finds nothing to change`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val saved = ann.created("${tag()} going")
        val holder = holdLocks("UPDATE saved_filters SET marked_as_deleted = TRUE WHERE id = ${saved.id}")
        val status = coroutineScope {
            val change = async { ann.replace(saved.id, "Back", FilterVisibility.PUBLIC).status }
            try {
                awaitBlockedBy(holder.pid)
                withContext(Dispatchers.IO) { holder.connection.commit() }
            } finally {
                holder.release()
            }
            change.await()
        }
        assertEquals(HttpStatusCode.NotFound, status)
    }

    @Test
    fun `a name that others would misread is refused`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val saved = ann.created("${tag()} plain")
        for (name in listOf("\u200B", "Checked \u202E(Ann)", "two\u0007")) {
            assertEquals(HttpStatusCode.BadRequest, ann.save(name).status)
            assertEquals(HttpStatusCode.BadRequest, ann.replace(saved.id, name, FilterVisibility.PUBLIC).status)
        }
    }

    @Test
    fun `those of a deleted account are gone for everybody, and their rows stay`() = testApplication {
        usePostgresTestcontainer()
        val (_, bob, admin) = people()
        val email = uniqueEmail("sf-leaver")
        val leaverId = TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        val leaver = authedClient(email, "pw")
        val tag = tag()
        val shared = leaver.created("$tag shared", FilterVisibility.PUBLIC)
        val own = bob.created("$tag own")
        assertEquals(listOf(own.id, shared.id), bob.listed(tag).map { it.id })

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/users/$leaverId").status)

        assertEquals(listOf(own.id), bob.listed(tag).map { it.id })
        assertEquals(emptyList(), admin.listed(tag))
        assertEquals(HttpStatusCode.NotFound, bob.get("/api/v1/saved-filters/${shared.id}").status)
        assertEquals(HttpStatusCode.NotFound, bob.replace(shared.id, "Taken", FilterVisibility.PUBLIC).status)
        assertEquals(HttpStatusCode.NotFound, bob.delete("/api/v1/saved-filters/${shared.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/saved-filters/${shared.id}").status)
        assertEquals(1, rowsOf(shared.id))
    }

    @Test
    fun `saved filters need a session`() = testApplication {
        usePostgresTestcontainer()
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/saved-filters?view=TABLES").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/saved-filters").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.save("x").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("/api/v1/saved-filters/1").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.replace(1u, "x", FilterVisibility.PRIVATE).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.delete("/api/v1/saved-filters/1").status)
    }

    @Test
    fun `an integration key reaches none of them, whatever its scope`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val shared = ann.created("Keys ${tag()}", FilterVisibility.PUBLIC)
        val path = "/api/v1/saved-filters"
        for (scope in IntegrationScope.entries) {
            withMcpAgent(scope) { agent ->
                assertTrue(agent.toolNames().isNotEmpty(), "the key itself works")
                val bearer = "Bearer ${agent.key}"
                val body = request("From a key ${tag()}", FilterVisibility.PUBLIC)
                val answers = listOf(
                    agent.http.get("$path?view=TABLES") { header(HttpHeaders.Authorization, bearer) },
                    agent.http.get("$path/${shared.id}") { header(HttpHeaders.Authorization, bearer) },
                    agent.http.post(path) {
                        header(HttpHeaders.Authorization, bearer)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    },
                    agent.http.put("$path/${shared.id}") {
                        header(HttpHeaders.Authorization, bearer)
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    },
                    agent.http.delete("$path/${shared.id}") { header(HttpHeaders.Authorization, bearer) },
                )
                assertEquals(List(answers.size) { HttpStatusCode.Unauthorized }, answers.map { it.status }, scope.name)
            }
        }
        assertEquals(shared, ann.get("$path/${shared.id}").body<SavedFilterResponse>())
    }

    @Test
    fun `saving, replacing and deleting are audited, without the name or the parameters`() = testApplication {
        usePostgresTestcontainer()
        val (ann, _, _) = people()
        val tag = tag()
        withAuditCapture { capture ->
            val params = listOf(FilterParam("secretName", "secret-$tag"))
            val saved = ann.created("secret $tag", FilterVisibility.PUBLIC, FilterView.GRAPH, params)
            ann.replace(saved.id, "secret2 $tag", FilterVisibility.PRIVATE, FilterView.GRAPH, params)
            ann.delete("/api/v1/saved-filters/${saved.id}")
            val events = listOf("saved_filter.created", "saved_filter.updated", "saved_filter.deleted").map { name ->
                assertNotNull(capture.awaitEvent { it.message == name && it.hasKeyValue("savedFilterId", saved.id.toLong()) }, name)
            }
            events.forEach { assertTrue(it.hasKeyValue("byUserId", saved.createdBy.toLong())) }
            assertTrue(events[0].hasKeyValue("view", "GRAPH"))
            assertTrue(events[0].hasKeyValue("visibility", "PUBLIC"))
            assertTrue(events[1].hasKeyValue("view", "GRAPH"))
            assertTrue(events[1].hasKeyValue("visibility", "PRIVATE"))
            assertTrue(
                capture.events.none { event ->
                    "secret" in event.formattedMessage || event.keyValuePairs.orEmpty().any { "secret" in it.value.toString() }
                },
            )
        }
    }
}
