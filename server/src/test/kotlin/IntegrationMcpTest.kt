package ch.nokillswit

import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.MCP_MAX_BATCH_SIZE
import ch.nokillswit.integration.MCP_MAX_BODY_BYTES
import ch.nokillswit.integration.MCP_MAX_JSON_VALUES
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The MCP (Model Context Protocol) endpoint (`POST /integration/mcp`, `integration/Mcp.kt`) — the protocol plumbing with no
 * domain tools registered: authentication, admission, the body/batch/value caps and the transport's own answers. Drives raw
 * JSON-RPC 2.0 over [jsonClient] (the [OpenApiConformance] plugin only validates `/api/` traffic, so it never sees this path).
 * Tool behaviour is pinned by the domain tool tests; `McpToolsTest` pins `guarded`'s outcome mapping below the route.
 *
 * **Stateless transport.** `respondIntegrationMcp` builds a brand-new
 * [io.modelcontextprotocol.kotlin.sdk.server.Server] + [io.modelcontextprotocol.kotlin.sdk.server.StreamableHttpServerTransport]
 * PER HTTP POST with `setSessionIdGenerator(null)`. In that stateless mode a lone `tools/list`/`tools/call` POST needs NO prior
 * `initialize` — every request here is a single JSON-RPC object. A batch mixing `initialize` with another request is refused by
 * the transport (`Only one initialization request is allowed`), which is why the helper never batches it.
 */
class IntegrationMcpTest {
    private suspend fun ApplicationTestBuilder.enabledApp() {
        configureApp()
        startApplication()
    }

    private fun initializeRpc(id: Int) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", id)
        put("method", "initialize")
        put(
            "params",
            buildJsonObject {
                put("protocolVersion", "2025-06-18")
                put("capabilities", buildJsonObject {})
                put("clientInfo", buildJsonObject { put("name", "test"); put("version", "1") })
            },
        )
    }

    private suspend fun HttpClient.mcp(key: String?, method: String, params: JsonObject? = null, id: Int = 1): HttpResponse {
        val call = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", method)
            params?.let { put("params", it) }
        }
        val body: JsonElement = if (method == "initialize") initializeRpc(id) else call
        return post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            key?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body.toString())
        }
    }

    /** A top-level JSON-RPC 2.0 BATCH (an array of request objects) — the SDK transport dispatches
     *  its calls concurrently, which is exactly the shape M1's serialization/rate-charge guard covers. */
    private suspend fun HttpClient.mcpBatch(key: String?, calls: List<Pair<String, JsonObject>>): HttpResponse {
        val body = JsonArray(
            calls.mapIndexed { index, (method, params) ->
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", index + 1)
                    put("method", method)
                    put("params", params)
                }
            },
        )
        return post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            key?.let { header(HttpHeaders.Authorization, "Bearer $it") }
            setBody(body.toString())
        }
    }

    private suspend fun HttpResponse.rpc(): JsonObject {
        val text = bodyAsText()
        check(status == HttpStatusCode.OK) { "MCP answered $status: $text" }
        val parsed = Json.parseToJsonElement(text)
        return when (parsed) {
            is JsonArray -> parsed.last().jsonObject
            is JsonObject -> parsed
            else -> error("unexpected MCP response shape: $text")
        }
    }

    private suspend fun ApplicationTestBuilder.withKey(
        prefix: String,
        scope: IntegrationScope = IntegrationScope.READ,
        block: suspend (String, UInt) -> Unit,
    ) {
        val owner = TestUsers.seed(uniqueEmail(prefix), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("$prefix-${UUID.randomUUID()}", owner, scope)
        try {
            block(key, clientId)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    private suspend fun HttpResponse.toolNames(): Set<String> =
        rpc()["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()

    @Test
    fun `disabled endpoint is absent`() = testApplication {
        configureApp()
        agentAccessOff()
        startApplication()
        assertEquals(HttpStatusCode.NotFound, jsonClient().post("/integration/mcp").status)
    }

    @Test
    fun `authentication precedes the JSON-RPC body`() = testApplication {
        enabledApp()
        val plain = jsonClient()
        withAuditCapture { capture ->
            val response = plain.mcp(null, "initialize")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertNotNull(capture.awaitEvent { it.message == "integration.auth_failed" })
        }

        val email = uniqueEmail("mcp-auth")
        TestUsers.seed(email, "pw")
        val jwtClient = authedClient(email, "pw")
        // A login JWT never matches the `hypatia_int_...` bearer grammar and is never accepted here.
        assertEquals(HttpStatusCode.Unauthorized, jwtClient.mcp(null, "initialize").status)
        assertEquals(HttpStatusCode.Unauthorized, plain.mcp("not-a-real-key", "initialize").status)
    }

    @Test
    fun `initialize answers server identity and tool capability`() = testApplication {
        enabledApp()
        withKey("mcp-init") { key, _ ->
            val response = jsonClient().mcp(key, "initialize")
            assertEquals(HttpStatusCode.OK, response.status)
            val result = response.rpc()["result"]!!.jsonObject
            assertEquals("hypatia", result["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.content)
            assertNotNull(result["capabilities"]!!.jsonObject["tools"])
        }
    }

    @Test
    fun `responses carry no null members so the TypeScript client accepts them`() = testApplication {
        // JSON-response mode goes through Ktor's ContentNegotiation; the application-wide serializer would write
        // `"resources":null`, `"title":null`, `"_meta":null`, which the official TypeScript SDK's schemas reject
        // (`invalid_union`) — the route negotiates with the SDK's own `McpJson`. Assert on the RAW bodies.
        enabledApp()
        withKey("mcp-nulls") { key, _ ->
            val client = jsonClient()
            val bodies = listOf(
                client.mcp(key, "initialize", initializeRpc(1)["params"]!!.jsonObject).bodyAsText(),
                client.mcp(key, "tools/list").bodyAsText(),
                client.mcp(key, "ping").bodyAsText(),
                client.mcpBatch(key, listOf("tools/list" to buildJsonObject {}, "ping" to buildJsonObject {})).bodyAsText(),
            )
            bodies.forEach { body ->
                assertTrue(body.isNotBlank())
                assertNoNullMembers(Json.parseToJsonElement(body), "$")
            }
        }
    }

    private fun assertNoNullMembers(element: JsonElement, path: String) {
        when (element) {
            is JsonObject -> element.forEach { (k, v) ->
                assertTrue(v !is JsonNull, "null member at $path.$k — the TypeScript MCP client rejects explicit nulls")
                assertNoNullMembers(v, "$path.$k")
            }
            is JsonArray -> element.forEachIndexed { i, v -> assertNoNullMembers(v, "$path[$i]") }
            else -> Unit
        }
    }

    @Test
    fun `tools list is the same catalogue for every key regardless of scope`() = testApplication {
        enabledApp()
        withKey("mcp-toolslist-r", IntegrationScope.READ) { readKey, _ ->
            withKey("mcp-toolslist-w", IntegrationScope.WRITE) { writeKey, _ ->
                withKey("mcp-toolslist-t", IntegrationScope.TRUSTED) { trustedKey, _ ->
                    val client = jsonClient()
                    val names = client.mcp(readKey, "tools/list").toolNames()
                    assertEquals(names, client.mcp(writeKey, "tools/list").toolNames())
                    assertEquals(names, client.mcp(trustedKey, "tools/list").toolNames())
                }
            }
        }
    }

    @Test
    fun `a JSON-RPC batch answers one result per call`() = testApplication {
        enabledApp()
        withKey("mcp-batch") { key, _ ->
            val response = jsonClient().mcpBatch(key, List(3) { "tools/list" to buildJsonObject {} })
            assertEquals(HttpStatusCode.OK, response.status)
            val results = Json.parseToJsonElement(response.bodyAsText()).jsonArray
            assertEquals(3, results.size)
            assertEquals(setOf("1", "2", "3"), results.map { it.jsonObject["id"]!!.jsonPrimitive.content }.toSet())
            results.forEach { assertNotNull(it.jsonObject["result"]) }
        }
    }

    @Test
    fun `a request beyond the per-client allowance is refused with 429 and Retry-After, and audited`() = testApplication {
        enabledApp()
        withKey("mcp-rate") { key, clientId ->
            val client = jsonClient()
            withAuditCapture { capture ->
                // The per-key bucket is 120 requests a minute: the 121st is refused before any admission permit is taken.
                repeat(120) { assertEquals(HttpStatusCode.OK, client.mcp(key, "ping").status) }
                val refused = client.mcp(key, "ping")
                assertEquals(HttpStatusCode.TooManyRequests, refused.status)
                assertNotNull(refused.headers[HttpHeaders.RetryAfter]?.toIntOrNull())
                val event = assertNotNull(capture.awaitEvent { it.message == "integration.rate_limited" })
                assertTrue(event.hasKeyValue("clientId", clientId.toLong()))
            }
        }
    }

    @Test
    fun `an oversized body is rejected`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-oversized"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-oversized-${UUID.randomUUID()}", owner)
        try {
            val padding = "x".repeat(5 * 1024 * 1024)
            val response = jsonClient().post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody("""{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"padding":"$padding"}}""")
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            // Our problem body, not the SDK transport's JSON-RPC error.
            assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a batch of tools call messages over the cap is refused with 400 and no request ran`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-batchcap"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-batchcap-${UUID.randomUUID()}", owner)
        try {
            withAuditCapture { capture ->
                val calls = List(MCP_MAX_BATCH_SIZE + 1) { "tools/list" to buildJsonObject {} }
                val response = jsonClient().mcpBatch(key, calls)
                assertEquals(HttpStatusCode.BadRequest, response.status)
                assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
                assertTrue(response.bodyAsText().contains("MCP batch exceeds $MCP_MAX_BATCH_SIZE messages"))
                assertTrue(capture.events.none { it.message == "integration.mcp_call" }, "no call may have run")
            }
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a 4 MiB body of JSON values within the byte limit is refused with the values message`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-values"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-values-${UUID.randomUUID()}", owner)
        try {
            // ~2M elements nested inside ONE message: the message cap passes, the value cap must refuse it.
            val tail = "0,".repeat(2_000_000) + "0"
            val body = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"x","arguments":{"a":[$tail]}}}"""
            val response = jsonClient().post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody(body)
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
            assertTrue(response.bodyAsText().contains("MCP request exceeds $MCP_MAX_JSON_VALUES JSON values"))
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `an oversized streaming body that never completes is refused promptly`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-hang"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-hang-${UUID.randomUUID()}", owner)
        try {
            val never = CompletableDeferred<Unit>()
            val response = withTimeout(5_000) {
                jsonClient().post("/integration/mcp") {
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer $key")
                    setBody(object : OutgoingContent.WriteChannelContent() {
                        override val contentType = ContentType.Application.Json
                        override suspend fun writeTo(channel: ByteWriteChannel) {
                            channel.writeFully(ByteArray(MCP_MAX_BODY_BYTES.toInt() + 1) { ' '.code.toByte() })
                            channel.flush()
                            never.await()
                        }
                    })
                }
            }
            never.complete(Unit)
            assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters())
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a batch of exactly the cap is answered in full`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-batchmax"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-batchmax-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().mcpBatch(key, List(MCP_MAX_BATCH_SIZE) { "tools/list" to buildJsonObject {} })
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(MCP_MAX_BATCH_SIZE, Json.parseToJsonElement(response.bodyAsText()).jsonArray.size)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }

    @Test
    fun `a malformed JSON body is the transport's 400 not a 500`() = testApplication {
        enabledApp()
        val owner = TestUsers.seed(uniqueEmail("mcp-malformed"), "pw")
        val (clientId, key) = TestIntegrationClients.service.create("mcp-malformed-${UUID.randomUUID()}", owner)
        try {
            val response = jsonClient().post("/integration/mcp") {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, "application/json, text/event-stream")
                header(HttpHeaders.Authorization, "Bearer $key")
                setBody("""[{"jsonrpc":"2.0","id":1,"method":""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
        } finally {
            TestIntegrationClients.service.revoke(clientId)
        }
    }
}
