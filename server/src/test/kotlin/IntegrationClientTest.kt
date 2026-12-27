package ch.nokillswit

import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.integration.INTEGRATION_API_KEY_PREFIX
import ch.nokillswit.integration.IntegrationClientAccessRequest
import ch.nokillswit.integration.IntegrationClientCreateResponse
import ch.nokillswit.integration.IntegrationClientListResponse
import ch.nokillswit.integration.IntegrationClientRequest
import ch.nokillswit.integration.IntegrationClientResponse
import ch.nokillswit.integration.IntegrationClientService
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.RevokeOutcome
import ch.nokillswit.integration.MAX_KEY_DATABASES
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.infra.db.id
import ch.nokillswit.integration.apiKeyHash
import ch.nokillswit.integration.generateApiKey
import ch.nokillswit.integration.accountId
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.v1.core.eq
import org.slf4j.LoggerFactory
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

/**
 * The integration-client registry: ADMIN-only CRUD including reads (the management
 * policy), the show-the-key-once create, and the terminal revoke. The MCP endpoint the
 * keys authenticate is covered by IntegrationMcpTest.
 */
class IntegrationClientTest {

    private fun uniqueName(prefix: String) = "$prefix-${UUID.randomUUID()}"

    // Audit ids are logged as Longs; the shared hasKeyValue helper compares Strings only.
    private fun ch.qos.logback.classic.spi.ILoggingEvent.hasLongValue(key: String, value: Long) =
        keyValuePairs?.any { it.key == key && it.value == value } == true

    private suspend fun HttpClient.createClient(name: String, scope: IntegrationScope? = null): HttpResponse =
        post("/api/v1/integration-clients") {
            contentType(ContentType.Application.Json)
            setBody(IntegrationClientRequest(name = name, scope = scope ?: IntegrationScope.READ))
        }

    @Test
    fun `admin can create, read, list, and revoke an integration client`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intc-admin")
        TestUsers.seed(adminEmail, "pw", name = "Int Admin")
        val admin = authedClient(adminEmail, "pw")
        val name = uniqueName("intc")

        val created = admin.createClient(name)
        assertEquals(HttpStatusCode.Created, created.status)
        val body = created.body<IntegrationClientCreateResponse>()
        assertTrue(body.apiKey.startsWith(INTEGRATION_API_KEY_PREFIX))
        assertEquals(name, body.client.name)
        assertEquals("Int Admin", body.client.createdByName)
        assertFalse(body.client.revoked)
        assertNull(body.client.lastUsedAt)
        assertEquals("/api/v1/integration-clients/${body.client.id}", created.headers[HttpHeaders.Location])

        // The single GET and the list never carry the key — it existed once, in the create body.
        val fetched = admin.get("/api/v1/integration-clients/${body.client.id}")
        assertEquals(HttpStatusCode.OK, fetched.status)
        assertEquals(name, fetched.body<IntegrationClientResponse>().name)
        assertFalse(fetched.bodyAsText().contains(body.apiKey))
        assertFalse(fetched.bodyAsText().contains("keyHash"))
        assertEquals("no-store", created.headers[HttpHeaders.CacheControl])
        val listed = admin.get("/api/v1/integration-clients?pageSize=100&sort=-id").body<IntegrationClientListResponse>()
        assertNotNull(listed.items.find { it.id == body.client.id })

        // Revoke: terminal, idempotence-guarded (repeat → 409), row stays listed as revoked.
        assertEquals(
            HttpStatusCode.NoContent,
            admin.post("/api/v1/integration-clients/${body.client.id}/revoke").status,
        )
        assertEquals(
            HttpStatusCode.Conflict,
            admin.post("/api/v1/integration-clients/${body.client.id}/revoke").status,
        )
        val revoked = admin.get("/api/v1/integration-clients/${body.client.id}")
            .body<IntegrationClientResponse>()
        assertTrue(revoked.revoked)
        assertNotNull(revoked.revokedAt)
    }

    @Test
    fun `unknown client ids answer 404`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intc-404")
        TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/integration-clients/999999999").status)
        assertEquals(HttpStatusCode.NotFound, admin.post("/api/v1/integration-clients/999999999/revoke").status)
    }

    @Test
    fun `unauthenticated requests return 401`() = testApplication {
        usePostgresTestcontainer()
        val plain = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, plain.get("/api/v1/integration-clients").status)
        assertEquals(HttpStatusCode.Unauthorized, plain.createClient("x").status)
        assertEquals(HttpStatusCode.Unauthorized, plain.post("/api/v1/integration-clients/1/revoke").status)
        assertEquals(HttpStatusCode.Unauthorized, plain.setAccess(1u, access(1)).status)
    }

    @Test
    fun `non-admins get 403 before resource lookup or request validation`() = testApplication {
        usePostgresTestcontainer()
        val userEmail = uniqueEmail("intc-user")
        TestUsers.seed(userEmail, "pw", role = UserRole.USER)
        val client = authedClient(userEmail, "pw")
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/integration-clients?page=0").status)
        assertEquals(HttpStatusCode.Forbidden, client.createClient(" ").status)
        assertEquals(HttpStatusCode.Forbidden, client.get("/api/v1/integration-clients/999999999").status)
        assertEquals(HttpStatusCode.Forbidden, client.post("/api/v1/integration-clients/999999999/revoke").status)
        // Neither the missing client nor the broken lists are told.
        val broken = access(0, sees = tooMany())
        assertEquals(HttpStatusCode.Forbidden, client.setAccess(999999999u, broken).status)
    }

    @Test
    fun `client names are validated up-front`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intc-val")
        TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")
        assertEquals(HttpStatusCode.BadRequest, admin.createClient("   ").status)
        assertEquals(HttpStatusCode.BadRequest, admin.createClient("x".repeat(101)).status)
        assertEquals(HttpStatusCode.BadRequest, admin.createClient("badname").status)
    }

    @Test
    fun `a client name may hide nothing from a reviewer`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intc-hide")
        TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")
        for (hidden in listOf("\u0007", "\u202E", "\u200B", "\u00AD", "\u2028", "\uFEFF", "\u0085")) {
            val refused = admin.createClient("agent${hidden}-x")
            assertEquals(HttpStatusCode.BadRequest, refused.status, "U+%04X".format(hidden.codePointAt(0)))
            // The answer names the field, never the name.
            assertTrue(!refused.bodyAsText().contains("agent"))
        }
        // The joiners stay allowed, as in every other text of an agent, and an ordinary name still passes.
        assertEquals(HttpStatusCode.Created, admin.createClient(uniqueName("intc-zwj\u200D")).status)
    }

    @Test
    fun `create and revoke are audited, including scope and the paired service account`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intc-audit")
        val adminId = TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")
        val appender = LogCapture("ch.nokillswit.audit")
        try {
            val name = uniqueName("intc-audit")
            val clientId = admin.createClient(name, IntegrationScope.WRITE)
                .body<IntegrationClientCreateResponse>().client.id
            admin.post("/api/v1/integration-clients/$clientId/revoke")

            val created = appender.events.find {
                it.message == "integration_client.created" && it.hasLongValue("clientId", clientId.toLong())
            }
            assertNotNull(created, "expected an integration_client.created audit event")
            assertTrue(created.hasLongValue("byUserId", adminId.toLong()))
            assertTrue(created.hasKeyValue("name", name))
            assertTrue(created.hasKeyValue("scope", "write"))
            val serviceUserId = created.keyValuePairs?.find { it.key == "serviceUserId" }?.value as? Long
            assertNotNull(serviceUserId, "expected a serviceUserId on the created audit event")
            val revoked = appender.events.find {
                it.message == "integration_client.revoked" && it.hasLongValue("clientId", clientId.toLong())
            }
            assertNotNull(revoked, "expected an integration_client.revoked audit event")
        } finally {
            appender.detach()
        }
    }

    @Test
    fun `key scope defaults to read, round-trips, and rejects an unknown value`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intc-scope")
        TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")

        // Omitted scope defaults to read, and it round-trips on GET/list.
        val readCreated = admin.createClient(uniqueName("intc-read")).body<IntegrationClientCreateResponse>()
        assertEquals(IntegrationScope.READ, readCreated.client.scope)
        val readFetched = admin.get("/api/v1/integration-clients/${readCreated.client.id}")
            .body<IntegrationClientResponse>()
        assertEquals(IntegrationScope.READ, readFetched.scope)
        val readListed = admin.get("/api/v1/integration-clients?pageSize=100&sort=-id")
            .body<IntegrationClientListResponse>().items.find { it.id == readCreated.client.id }
        assertEquals(IntegrationScope.READ, assertNotNull(readListed).scope)

        // Explicit write scope.
        val writeCreated = admin.createClient(uniqueName("intc-write"), IntegrationScope.WRITE)
            .body<IntegrationClientCreateResponse>()
        assertEquals(IntegrationScope.WRITE, writeCreated.client.scope)
        val writeFetched = admin.get("/api/v1/integration-clients/${writeCreated.client.id}")
            .body<IntegrationClientResponse>()
        assertEquals(IntegrationScope.WRITE, writeFetched.scope)

        // The third scope, the one whose entries apply at once.
        val trustedCreated = admin.createClient(uniqueName("intc-trusted"), IntegrationScope.TRUSTED)
            .body<IntegrationClientCreateResponse>()
        assertEquals(IntegrationScope.TRUSTED, trustedCreated.client.scope)
        assertEquals(
            IntegrationScope.TRUSTED,
            admin.get("/api/v1/integration-clients/${trustedCreated.client.id}").body<IntegrationClientResponse>().scope,
        )
        assertTrue(admin.post("/api/v1/integration-clients") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"${uniqueName("intc-trusted-json")}","scope":"trusted"}""")
        }.status == HttpStatusCode.Created)

        // An unknown scope value is a plain 400 (kotlinx serialization's unknown-enum-value
        // decode failure, wrapped by the ContentConvertException handler).
        val invalidScope = admin.post("/api/v1/integration-clients") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"${uniqueName("intc-bad-scope")}","scope":"admin"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, invalidScope.status)
    }

    @Test
    fun `every client is paired with a service account hidden from user management`() = testApplication {
        usePostgresTestcontainer()
        val adminEmail = uniqueEmail("intc-svc")
        TestUsers.seed(adminEmail, "pw")
        val admin = authedClient(adminEmail, "pw")
        val name = uniqueName("intc-svc")

        val appender = LogCapture("ch.nokillswit.audit")
        val clientId: UInt
        val serviceUserId: UInt
        try {
            val created = admin.createClient(name).body<IntegrationClientCreateResponse>()
            clientId = created.client.id
            val event = assertNotNull(
                appender.events.find {
                    it.message == "integration_client.created" && it.hasLongValue("clientId", clientId.toLong())
                },
            )
            serviceUserId = (event.keyValuePairs?.find { it.key == "serviceUserId" }?.value as Long).toUInt()
        } finally {
            appender.detach()
        }

        // The paired row: a real service account, never a person's row.
        val raw = assertNotNull(TestUsers.rawRow(serviceUserId), "expected the paired service account to exist")
        assertEquals("integration-client-$clientId@hypatia.invalid", raw.email)
        assertTrue(raw.serviceAccount)
        assertEquals(UserRole.USER, raw.role)
        assertFalse(raw.markedAsDeleted)

        // Invisible to the whole /api/v1/users management surface.
        assertEquals(
            0L,
            admin.get("/api/v1/users?email=${raw.email}").body<ch.nokillswit.users.UserPageResponse>().total,
        )
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/users/$serviceUserId").status)

        // Revoking the client soft-deletes its service account in the same transaction.
        assertEquals(HttpStatusCode.NoContent, admin.post("/api/v1/integration-clients/$clientId/revoke").status)
        val raw2 = assertNotNull(TestUsers.rawRow(serviceUserId))
        assertTrue(raw2.markedAsDeleted, "revoking a client must soft-delete its service account")
    }

    @Test
    fun `management listing is paged and rejects invalid paging or sort`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("intc-pages", role = UserRole.ADMIN)
        val created = admin.createClient(uniqueName("page")).body<IntegrationClientCreateResponse>()
        val first = admin.get("/api/v1/integration-clients?pageSize=1&sort=-id").body<IntegrationClientListResponse>()
        assertEquals(1, first.page)
        assertEquals(1, first.pageSize)
        assertEquals(created.client.id, first.items.single().id)
        assertTrue(first.total >= 1)
        val far = admin.get("/api/v1/integration-clients?page=2147483647&pageSize=100")
            .body<IntegrationClientListResponse>()
        assertTrue(far.items.isEmpty())
        assertEquals(first.total, far.total)
        for (query in listOf("page=0", "page=no", "pageSize=101", "pageSize=0", "sort=name", "page=1&page=2")) {
            assertEquals(HttpStatusCode.BadRequest, admin.get("/api/v1/integration-clients?$query").status)
        }
    }

    // --- what a key reaches, over REST ------------------------------------------------------------------------------------

    /** Chosen lists; [sees] null is every database and [changes] null is everything the key sees. */
    private fun access(
        revision: Long,
        sees: List<UInt>? = null,
        changes: List<UInt>? = null,
        scope: IntegrationScope = IntegrationScope.WRITE,
    ) = IntegrationClientAccessRequest(scope, sees == null, sees.orEmpty(), changes == null, changes.orEmpty(), revision)

    /** One database more than a list may name, none of them in the catalog. */
    private fun tooMany() = (1..MAX_KEY_DATABASES + 1).map { 2_000_000_000u + it.toUInt() }

    private suspend fun HttpClient.setAccess(id: UInt, request: IntegrationClientAccessRequest) =
        putJson("/api/v1/integration-clients/$id/access", request)

    private suspend fun HttpClient.client(id: UInt): IntegrationClientResponse =
        get("/api/v1/integration-clients/$id").body()

    private suspend fun HttpClient.key(request: IntegrationClientRequest): IntegrationClientCreateResponse {
        val response = postJson("/api/v1/integration-clients", request)
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private fun limitedTo(sees: List<UInt>, scope: IntegrationScope = IntegrationScope.READ) =
        IntegrationClientRequest(uniqueName("intc-limited"), scope, seesAll = false, seesDatabaseIds = sees)

    /** The five access fields of a client: scope, both lists (null is "all") and the revision. */
    private fun IntegrationClientResponse.reaches() = listOf(
        scope,
        seesDatabaseIds.takeUnless { seesAll },
        changesDatabaseIds.takeUnless { changesAll },
        accessRevision,
    )

    private suspend fun HttpResponse.assertProblem(status: HttpStatusCode, detail: String, type: String = "about:blank") {
        assertEquals(status, this.status, bodyAsText())
        val problem = body<ProblemDetail>()
        assertEquals(type, problem.type)
        assertEquals(detail, problem.detail)
    }

    @Test
    fun `a new key reaches everything unless the request says otherwise, and the client says what it reaches`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (a, b) = List(2) { admin.addDatabase().id }.sorted()

        val plain = admin.postJson("/api/v1/integration-clients", mapOf("name" to uniqueName("intc-all")))
        assertEquals(HttpStatusCode.Created, plain.status, plain.bodyAsText())
        val everything = plain.body<IntegrationClientCreateResponse>().client
        assertEquals(listOf(IntegrationScope.READ, null, null, 0L), everything.reaches())
        val shape = """"seesAll":true,"seesDatabaseIds":[],"changesAll":true,"changesDatabaseIds":[],"accessRevision":0"""
        assertTrue(shape in plain.bodyAsText(), plain.bodyAsText())

        // Out of order and repeated: what is told back is each database once, in id order.
        val chosen = admin.key(
            IntegrationClientRequest(
                uniqueName("intc-chosen"),
                IntegrationScope.WRITE,
                seesAll = false,
                seesDatabaseIds = listOf(b, a, b),
                changesAll = false,
                changesDatabaseIds = listOf(a, a),
            ),
        ).client
        assertEquals(listOf(IntegrationScope.WRITE, listOf(a, b), listOf(a), 0L), chosen.reaches())
        assertEquals(chosen, admin.client(chosen.id))

        suspend fun refused(detail: String, request: IntegrationClientRequest) =
            admin.postJson("/api/v1/integration-clients", request).assertProblem(HttpStatusCode.BadRequest, detail)
        val name = uniqueName("intc-refused")
        refused("A key that sees all databases names none it sees", IntegrationClientRequest(name, seesDatabaseIds = listOf(a)))
        refused(
            "A key that changes everything it sees names no database it changes",
            IntegrationClientRequest(name, changesDatabaseIds = listOf(a)),
        )
        refused(
            "A key may change only databases it sees",
            limitedTo(listOf(a)).copy(name = name, changesAll = false, changesDatabaseIds = listOf(b)),
        )
        refused("Unknown database: 2000000000", limitedTo(listOf(a, 2_000_000_000u)).copy(name = name))
        // The entries are counted as they are sent, so one database named too often is too long a list too.
        for (long in listOf(tooMany(), List(MAX_KEY_DATABASES + 1) { a })) {
            refused("The list a key sees names at most $MAX_KEY_DATABASES databases", limitedTo(long).copy(name = name))
        }
        refused(
            "The list a key changes names at most $MAX_KEY_DATABASES databases",
            IntegrationClientRequest(name, changesAll = false, changesDatabaseIds = tooMany()),
        )
        // A misspelled or null field is refused: read as left out, it would make a key that reaches everything.
        for (body in listOf("""{"name":"$name","seesDatabaseId":[$a]}""", """{"name":"$name","seesAll":null}""")) {
            val response = admin.post("/api/v1/integration-clients") {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
        }
        val newest = admin.get("/api/v1/integration-clients?pageSize=100&sort=-id").body<IntegrationClientListResponse>()
        assertTrue(newest.items.none { it.name == name }, "a refused request made a key")
    }

    @Test
    fun `an administrator replaces what a key may do and reach, and only a real change moves the revision`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (a, b) = List(2) { admin.addDatabase().id }.sorted()
        val id = admin.key(IntegrationClientRequest(uniqueName("intc-put"))).client.id

        val changed = admin.setAccess(id, access(0, sees = listOf(b, a), changes = listOf(b), scope = IntegrationScope.TRUSTED))
        assertEquals(HttpStatusCode.NoContent, changed.status, changed.bodyAsText())
        assertEquals("no-store", changed.headers[HttpHeaders.CacheControl])
        val after = listOf(IntegrationScope.TRUSTED, listOf(a, b), listOf(b), 1L)
        assertEquals(after, admin.client(id).reaches())

        // The access the client already has: nothing is written.
        val same = access(1, sees = listOf(a, b), changes = listOf(b), scope = IntegrationScope.TRUSTED)
        assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, same).status)
        assertEquals(after, admin.client(id).reaches())

        // A form made from the client as it was before the change, even one that asks for what is there now.
        for (stale in listOf(access(0), same.copy(revision = 0), same.copy(revision = 2))) {
            admin.setAccess(id, stale).assertProblem(
                HttpStatusCode.Conflict,
                "The key's access was changed in the meantime; read the client again",
                "urn:hypatia:access-changed",
            )
        }
        assertEquals(after, admin.client(id).reaches())

        // Every database again, with a list of the ones it may change, on a key that changes nothing until its scope is raised.
        val reading = access(1, changes = listOf(a), scope = IntegrationScope.READ)
        assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, reading).status)
        assertEquals(listOf(IntegrationScope.READ, null, listOf(a), 2L), admin.client(id).reaches())
        assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, access(2)).status)
        assertEquals(listOf(IntegrationScope.WRITE, null, null, 3L), admin.client(id).reaches())
    }

    @Test
    fun `a missing or revoked client and a wrong body are refused in the order of the contract`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val a = admin.addDatabase().id
        val id = admin.key(limitedTo(listOf(a))).client.id
        val before = admin.client(id)
        val missing = 999999999u
        val brokenRules = access(0, changes = null).copy(seesDatabaseIds = listOf(a))

        // The shape first, whatever the client: a field left out or null, an unknown scope, a list that is too long.
        val whole = """{"scope":"read","seesAll":true,"seesDatabaseIds":[],"changesAll":true,"changesDatabaseIds":[],"revision":0}"""
        val bodies = listOf("scope", "seesAll", "seesDatabaseIds", "changesAll", "changesDatabaseIds", "revision").map { field ->
            val rest = Json.parseToJsonElement(whole).jsonObject.filterKeys { it != field }
            JsonObject(rest).toString()
        } + listOf(
            "{",
            whole.replace("\"read\"", "\"admin\""),
            whole.replace("\"seesAll\":true", "\"seesAll\":null"),
            whole.dropLast(1) + ""","seesDatabaseId":[]}""",
        )
        for (target in listOf(id, missing)) {
            for (body in bodies) {
                val response = admin.put("/api/v1/integration-clients/$target/access") {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status, body)
            }
            val repeated = List(MAX_KEY_DATABASES + 1) { a }
            val tooLong = listOf(
                "sees" to access(0, sees = tooMany()),
                "changes" to access(0, changes = tooMany()),
                "sees" to access(0, sees = repeated),
            )
            for ((list, request) in tooLong) {
                admin.setAccess(target, request).assertProblem(
                    HttpStatusCode.BadRequest,
                    "The list a key $list names at most $MAX_KEY_DATABASES databases",
                )
            }
        }
        // Then the client, before anything its lists break.
        admin.setAccess(missing, brokenRules).assertProblem(HttpStatusCode.NotFound, "Integration client not found")
        admin.setAccess(id, brokenRules.copy(revision = 7)).assertProblem(
            HttpStatusCode.Conflict,
            "The key's access was changed in the meantime; read the client again",
            "urn:hypatia:access-changed",
        )
        admin.setAccess(id, brokenRules).assertProblem(HttpStatusCode.BadRequest, "A key that sees all databases names none it sees")
        admin.setAccess(id, access(0, sees = emptyList(), changes = listOf(a)))
            .assertProblem(HttpStatusCode.BadRequest, "A key may change only databases it sees")
        admin.setAccess(id, access(0, sees = listOf(a, 2_000_000_000u)))
            .assertProblem(HttpStatusCode.BadRequest, "Unknown database: 2000000000")
        assertEquals(before, admin.client(id))

        // Revoked is told before a stale revision and before the lists.
        assertEquals(HttpStatusCode.NoContent, admin.post("/api/v1/integration-clients/$id/revoke").status)
        for (request in listOf(access(0), brokenRules.copy(revision = 7))) {
            admin.setAccess(id, request).assertProblem(HttpStatusCode.Conflict, "Client is revoked")
        }
        assertEquals(before.reaches(), admin.client(id).reaches())
    }

    /** Every database a change names is locked for it, so a list past the cap is refused while one of them is held by somebody else. */
    @Test
    fun `a list that is too long is refused before any database is shared`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val a = admin.addDatabase().id
        val id = admin.key(IntegrationClientRequest(uniqueName("intc-long"))).client.id
        val holder = holdLocks("SELECT id FROM databases WHERE id = $a FOR UPDATE")
        coroutineScope {
            val change = async(Dispatchers.IO) { admin.setAccess(id, access(0, sees = tooMany() + a)) }
            // The lock is let go before anything is judged: a request that did wait then ends, and the test fails and does not hang.
            val refused = try {
                withContext(Dispatchers.IO) { withTimeoutOrNull(20_000) { change.await() } }
            } finally {
                holder.release()
            }
            assertEquals(HttpStatusCode.BadRequest, assertNotNull(refused, "the change waited for a database").status)
        }
    }

    @Test
    fun `a database deleted meanwhile is unknown to a form that names it, and an emptied list stays chosen`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val a = admin.addDatabase().id
        val created = admin.key(limitedTo(listOf(a)))
        val id = created.client.id

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/$a").status)
        // The list lost its only database and is still a chosen one: nothing, never everything. No form was made stale by it.
        assertEquals(listOf(IntegrationScope.READ, emptyList<UInt>(), null, 0L), admin.client(id).reaches())
        assertFalse(assertNotNull(TestIntegrationClients.service.authenticate(created.apiKey)).reach.sees(a))
        admin.setAccess(id, access(0, sees = listOf(a))).assertProblem(HttpStatusCode.BadRequest, "Unknown database: $a")

        assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, access(0, sees = emptyList())).status)
        assertEquals(listOf(IntegrationScope.WRITE, emptyList<UInt>(), null, 1L), admin.client(id).reaches())
    }

    @Test
    fun `a change reaches the key at its next request, and the key stays the same`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val admin = catalogAdmin()
        val first = admin.addDatabase()
        val second = admin.addDatabase()
        val created = admin.key(limitedTo(listOf(first.id)))
        val id = created.client.id
        val agent = McpAgent(jsonClient(), created.apiKey, id, created.client.name, serviceUserId = 0u)
        suspend fun listed() = agent.call("list_databases").items.map { it["name"]!!.jsonPrimitive.content }
        suspend fun annotate() = agent.call(
            "annotate_assets",
            mcpArgs("items" to listOf(mapOf("path" to second.name, "description" to "Said by an agent"))),
        )
        suspend fun change(revision: Long, scope: IntegrationScope) =
            assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, access(revision, sees = listOf(second.id), scope = scope)).status)
        assertEquals(listOf(first.name), listed())

        change(0, IntegrationScope.READ)
        assertEquals(listOf(second.name), listed())
        annotate().assertFailed("FORBIDDEN")
        change(1, IntegrationScope.WRITE)
        assertFalse(annotate().isError)
        change(2, IntegrationScope.READ)
        annotate().assertFailed("FORBIDDEN")

        // Revoked: the key opens nothing, and its access can no longer be changed.
        assertEquals(HttpStatusCode.NoContent, admin.post("/api/v1/integration-clients/$id/revoke").status)
        val refused = assertFailsWith<IllegalStateException> { listed() }
        assertTrue("401" in refused.message.orEmpty(), refused.message)
        admin.setAccess(id, access(3)).assertProblem(HttpStatusCode.Conflict, "Client is revoked")
    }

    @Test
    fun `a page of keys tells each its own lists, read in one statement`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (a, b, c) = List(3) { admin.addDatabase().id }.sorted()
        val keys = listOf(listOf(a), listOf(b, c), emptyList()).map { admin.key(limitedTo(it)).client }
        val exposed = LoggerFactory.getLogger("Exposed") as Logger
        val level = exposed.level
        val capture = LogCapture("Exposed")
        exposed.level = Level.DEBUG
        try {
            val page = admin.get("/api/v1/integration-clients?sort=-id&pageSize=3").body<IntegrationClientListResponse>()
            assertEquals(keys.reversed().map { it.reaches() }, page.items.map { it.reaches() })
            val reads = capture.events.count { "from integration_client_databases" in it.formattedMessage.lowercase() }
            assertEquals(1, reads)
        } finally {
            exposed.level = level
            capture.detach()
        }
    }

    @Test
    fun `a change of access is audited as what it was and is, and only when something changed`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val (a, b, c) = List(3) { admin.addDatabase().id }.sorted()
        withAuditCapture { capture ->
            fun events(name: String, id: UInt) =
                capture.events.filter { it.message == name && it.hasKeyValue("clientId", id.toLong()) }
            fun ILoggingEvent.fields() = keyValuePairs.associate { it.key to it.value }
            val id = admin.key(limitedTo(listOf(a, b), IntegrationScope.WRITE)).client.id
            val created = events("integration_client.created", id).single().fields()
            assertEquals("chosen:2", created["sees"])
            assertEquals("all", created["changes"])
            assertEquals("$a,$b", created["seesDatabaseIds"])
            assertEquals("", created["changesDatabaseIds"])

            val change = access(0, sees = listOf(b, c), changes = listOf(c), scope = IntegrationScope.TRUSTED)
            assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, change).status)
            val expected = mapOf<String, Any>(
                "byUserId" to adminId.toLong(),
                "clientId" to id.toLong(),
                "scopeFrom" to "write",
                "scopeTo" to "trusted",
                "seesFrom" to "chosen:2",
                "seesTo" to "chosen:2",
                "changesFrom" to "all",
                "changesTo" to "chosen:1",
                "seesAdded" to "$c",
                "seesAddedCount" to 1,
                "seesRemoved" to "$a",
                "seesRemovedCount" to 1,
                "changesAdded" to "$c",
                "changesAddedCount" to 1,
                "changesRemoved" to "",
                "changesRemovedCount" to 0,
                "accessRevision" to 1L,
            )
            assertEquals(expected, events("integration_client.access_changed", id).single().fields())

            // Unchanged, stale, refused: nothing is told.
            admin.setAccess(id, change.copy(revision = 1))
            admin.setAccess(id, change)
            admin.setAccess(id, access(1, sees = listOf(2_000_000_000u)))
            assertEquals(1, events("integration_client.access_changed", id).size)

            // The right to change moves from one database to another, and what the key sees stays.
            val moved = change.copy(changesDatabaseIds = listOf(b), revision = 1)
            assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, moved).status)
            val second = events("integration_client.access_changed", id).last().fields()
            assertEquals(listOf("", ""), listOf(second["seesAdded"], second["seesRemoved"]))
            assertEquals("$b", second["changesAdded"])
            assertEquals("$c", second["changesRemoved"])
            assertEquals(1, second["changesRemovedCount"])

            // Both ids of a key that was made with both lists chosen.
            val both = admin.key(limitedTo(listOf(b, a)).copy(changesAll = false, changesDatabaseIds = listOf(b))).client.id
            val named = events("integration_client.created", both).single().fields()
            assertEquals("$a,$b", named["seesDatabaseIds"])
            assertEquals("$b", named["changesDatabaseIds"])
            assertEquals("chosen:1", named["changes"])
        }
    }

    @Test
    fun `an audited change names every database of a long list`() = testApplication {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        val prefix = uniqueName("intc-many")
        val database = TestIntegrationClients.service.database
        val many = suspendTransaction(database) {
            SqlText("INSERT INTO databases (name, engine, created_by, created_at) SELECT ").bind(prefix)
                .sql(" || n, 'OTHER', ").bind(adminId).sql(", 0 FROM generate_series(1, 101) n RETURNING id")
                .rows { it.id("id") }
        }.sorted()
        try {
            val id = admin.key(IntegrationClientRequest(uniqueName("intc-many-key"))).client.id
            withAuditCapture { capture ->
                assertEquals(HttpStatusCode.NoContent, admin.setAccess(id, access(0, sees = many)).status)
                val event = capture.events.single {
                    it.message == "integration_client.access_changed" && it.hasKeyValue("clientId", id.toLong())
                }
                assertTrue(event.hasKeyValue("seesAdded", many.joinToString(",")))
                assertTrue(event.hasKeyValue("seesAddedCount", 101))
            }
        } finally {
            suspendTransaction(database) {
                SqlText("DELETE FROM integration_client_databases WHERE database_id = ").bindAnyId(many).execute()
                SqlText("DELETE FROM databases WHERE id = ").bindAnyId(many).execute()
            }
        }
    }

    @Test
    fun `a raw update cannot leave a write-scope client without its paired service account`() = testApplication {
        usePostgresTestcontainer()
        val ownerId = TestUsers.seed(uniqueEmail("intc-checkraw"), "pw")
        val created = TestIntegrationClients.service.create(uniqueName("intc-checkraw"), ownerId)
        val id = created.id

        // The CHECK constraint is the last line of defense — it fires even for a raw UPDATE
        // that bypasses every application-level guard, the `TestUsers.forcePromoteToAdmin` idiom.
        val thrown = runCatching {
            suspendTransaction(TestIntegrationClients.service.database) {
                IntegrationClientService.IntegrationClients.update({ IntegrationClientService.IntegrationClients.id eq id }) {
                    it[scope] = "write"
                    it[serviceUserId] = null
                }
            }
        }.exceptionOrNull()
        assertNotNull(thrown, "the CHECK constraint should have refused scope=write with no service user")
        assertTrue(
            generateSequence(thrown) { it.cause }.any {
                it.message?.contains("ck_integration_clients_write_needs_service_user") == true
            },
            "expected ck_integration_clients_write_needs_service_user in the cause chain, got: $thrown",
        )
    }

    @Test
    fun `the scope CHECK admits exactly read, write and trusted`() = testApplication {
        usePostgresTestcontainer()
        val ownerId = TestUsers.seed(uniqueEmail("intc-scopecheck"), "pw")
        val created = TestIntegrationClients.service.create(uniqueName("intc-scopecheck"), ownerId, IntegrationScope.WRITE)
        for (scope in listOf("trusted", "read", "write")) {
            suspendTransaction(TestIntegrationClients.service.database) {
                IntegrationClientService.IntegrationClients.update({ IntegrationClientService.IntegrationClients.id eq created.id }) {
                    it[this.scope] = scope
                }
            }
        }
        for (scope in listOf("admin", "rules", "report", "suggest", "TRUSTED")) {
            val thrown = runCatching {
                suspendTransaction(TestIntegrationClients.service.database) {
                    IntegrationClientService.IntegrationClients.update({ IntegrationClientService.IntegrationClients.id eq created.id }) {
                        it[this.scope] = scope
                    }
                }
            }.exceptionOrNull()
            assertNotNull(thrown, "the unknown scope $scope must be refused")
            assertTrue(
                generateSequence(thrown) { it.cause }.any { it.message?.contains("ck_integration_clients_scope") == true },
                "expected ck_integration_clients_scope in the cause chain, got: $thrown",
            )
        }
        TestIntegrationClients.service.revoke(created.id)
    }

    @Test
    fun `authenticate resolves the client's scope and paired service account, and accountId matches`() = testApplication {
        usePostgresTestcontainer()
        val ownerId = TestUsers.seed(uniqueEmail("intc-writerid"), "pw")
        val service = TestIntegrationClients.service

        val readCreated = service.create(uniqueName("intc-read-auth"), ownerId, IntegrationScope.READ)
        val readPrincipal = assertNotNull(service.authenticate(readCreated.apiKey))
        assertEquals(IntegrationScope.READ, readPrincipal.scope)
        assertEquals(readCreated.serviceUserId, readPrincipal.serviceUserId)

        val writeCreated = service.create(uniqueName("intc-write-auth"), ownerId, IntegrationScope.WRITE)
        val writePrincipal = assertNotNull(service.authenticate(writeCreated.apiKey))
        assertEquals(IntegrationScope.WRITE, writePrincipal.scope)
        assertEquals(writeCreated.serviceUserId, writePrincipal.serviceUserId)
        assertEquals(writeCreated.serviceUserId, writePrincipal.accountId())

        val trustedCreated = service.create(uniqueName("intc-trusted-auth"), ownerId, IntegrationScope.TRUSTED)
        val trustedPrincipal = assertNotNull(service.authenticate(trustedCreated.apiKey))
        assertEquals(IntegrationScope.TRUSTED, trustedPrincipal.scope)
        assertEquals(trustedCreated.serviceUserId, trustedPrincipal.accountId())
    }

    private suspend fun setModes(clientId: UInt, seesAll: Boolean, changesAll: Boolean) =
        suspendTransaction(TestIntegrationClients.service.database) {
            IntegrationClientService.IntegrationClients.update({ IntegrationClientService.IntegrationClients.id eq clientId }) {
                it[this.seesAll] = seesAll
                it[this.changesAll] = changesAll
            }
        }

    private suspend fun list(clientId: UInt, databaseId: UInt, mayChange: Boolean) =
        suspendTransaction(TestIntegrationClients.service.database) {
            IntegrationClientService.IntegrationClientDatabases.insert {
                it[this.clientId] = clientId
                it[this.databaseId] = databaseId
                it[this.mayChange] = mayChange
            }
        }

    @Test
    fun `a new key, and a key from before there was a reach, reach everything`() = testApplication {
        usePostgresTestcontainer()
        val ownerId = TestUsers.seed(uniqueEmail("intc-reach-all"), "pw")
        val service = TestIntegrationClients.service
        val created = service.create(uniqueName("intc-reach-new"), ownerId)
        assertSame(Reach.EVERYTHING, assertNotNull(service.authenticate(created.apiKey)).reach)

        // It names none of the columns V25 added, so it shows what their defaults say.
        val rawKey = generateApiKey()
        suspendTransaction(service.database) {
            SqlText("INSERT INTO integration_clients (name, key_hash, created_by, created_at, scope) VALUES (")
                .bind(uniqueName("intc-reach-old")).sql(", ").bind(apiKeyHash(rawKey)).sql(", ").bind(ownerId)
                .sql(", ").bind(System.currentTimeMillis()).sql(", 'read')").execute()
        }
        assertSame(Reach.EVERYTHING, assertNotNull(service.authenticate(rawKey)).reach)
    }

    @Test
    fun `the modes and the list of a key make its reach, and an emptied chosen list stays chosen`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val first = admin.addDatabase().id
        val second = admin.addDatabase().id
        val third = admin.addDatabase().id
        val databases = listOf(first, second, third)
        val ownerId = TestUsers.seed(uniqueEmail("intc-reach-some"), "pw")
        val service = TestIntegrationClients.service
        val created = service.create(uniqueName("intc-reach-some"), ownerId, IntegrationScope.WRITE)
        // Another key's list is not this one's.
        val other = service.create(uniqueName("intc-reach-other"), ownerId)
        setModes(other.id, seesAll = false, changesAll = true)
        list(other.id, third, mayChange = false)

        suspend fun reach(): Reach = assertNotNull(service.authenticate(created.apiKey)).reach

        setModes(created.id, seesAll = false, changesAll = false)
        list(created.id, first, mayChange = true)
        list(created.id, second, mayChange = false)
        assertEquals(listOf(first, second), databases.filter(reach()::sees))
        assertEquals(listOf(first), databases.filter(reach()::changes))

        setModes(created.id, seesAll = false, changesAll = true)
        assertEquals(listOf(first, second), databases.filter(reach()::changes))

        setModes(created.id, seesAll = true, changesAll = false)
        assertEquals(databases, databases.filter(reach()::sees))
        assertEquals(listOf(first), databases.filter(reach()::changes))

        setModes(created.id, seesAll = false, changesAll = true)
        suspendTransaction(service.database) {
            IntegrationClientService.IntegrationClientDatabases.deleteWhere {
                IntegrationClientService.IntegrationClientDatabases.clientId eq created.id
            }
        }
        val emptied = reach()
        assertEquals(emptyList(), databases.filter(emptied::sees))
        assertEquals(emptyList(), databases.filter(emptied::changes))
    }

    @Test
    fun `authenticate stamps the last use, and neither answers for nor stamps a revoked or unknown key`() = testApplication {
        usePostgresTestcontainer()
        val ownerId = TestUsers.seed(uniqueEmail("intc-lastused"), "pw")
        val service = TestIntegrationClients.service
        val created = service.create(uniqueName("intc-lastused"), ownerId)
        assertNull(assertNotNull(service.read(created.id)).lastUsedAt)

        assertNotNull(service.authenticate(created.apiKey))
        val used = assertNotNull(assertNotNull(service.read(created.id)).lastUsedAt)

        service.revoke(created.id)
        assertNull(service.authenticate(created.apiKey))
        assertEquals(used, assertNotNull(service.read(created.id)).lastUsedAt)
        assertNull(service.authenticate(generateApiKey()))
    }

    @Test
    fun `revoking a client with no paired service account succeeds and touches no user`() = testApplication {
        usePostgresTestcontainer()
        val ownerId = TestUsers.seed(uniqueEmail("intc-prev42"), "pw")
        val rawKey = generateApiKey()
        val service = TestIntegrationClients.service

        // A row shape the CHECK still permits: scope='read', service_user_id NULL.
        val id = suspendTransaction(service.database) {
            val record = IntegrationClientService.IntegrationClients.insert {
                it[name] = uniqueName("intc-prev42")
                it[keyHash] = apiKeyHash(rawKey)
                it[createdBy] = ownerId
                it[createdAt] = System.currentTimeMillis()
                it[scope] = "read"
            }
            record[IntegrationClientService.IntegrationClients.id].value
        }

        val result = service.revoke(id)
        assertEquals(RevokeOutcome.REVOKED, result.outcome)
        assertNull(result.serviceUserId)

        // No user row was touched: the owner is still active and unmodified.
        val ownerRow = assertNotNull(TestUsers.rawRow(ownerId))
        assertFalse(ownerRow.markedAsDeleted)
    }
}
