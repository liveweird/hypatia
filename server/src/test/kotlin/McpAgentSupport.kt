package ch.nokillswit

import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import java.util.UUID
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/* What the tests of the MCP tools over the real endpoint share: an agent with a key of some scope, and its calls. */

/** What a tool answered: [isError] with the structured [data] either way (a failure has `code` and `message`). */
internal class McpOutcome(val isError: Boolean, val data: JsonObject) {
    val code: String? get() = data["code"]?.jsonPrimitive?.content
    val message: String get() = data["message"]?.jsonPrimitive?.content.orEmpty()
    val items: List<JsonObject> get() = data["items"]!!.jsonArray.map { it.jsonObject }
    fun text(name: String): String? = data[name]?.jsonPrimitive?.content
    fun int(name: String): Int = data[name]!!.jsonPrimitive.content.toInt()

    fun assertFailed(code: String, vararg parts: String) {
        assertTrue(isError, "expected $code but the call succeeded: $data")
        assertEquals(code, this.code, message)
        parts.forEach { assertContains(message, it) }
    }
}

internal class McpAgent(val http: HttpClient, val key: String, val clientId: UInt, val name: String, val serviceUserId: UInt) {
    suspend fun call(tool: String, arguments: JsonObject = buildJsonObject {}): McpOutcome {
        val body = answer(tool, arguments)
        val result = Json.parseToJsonElement(body).jsonObject["result"]!!.jsonObject
        val isError = result["isError"]?.jsonPrimitive?.boolean == true
        return McpOutcome(isError, result["structuredContent"]?.jsonObject ?: buildJsonObject {})
    }

    /** The whole answer to a call, as it went over the wire. */
    suspend fun answer(tool: String, arguments: JsonObject = buildJsonObject {}): String =
        rpc("tools/call", buildJsonObject { put("name", tool); put("arguments", arguments) })

    /** The entries of `tools/list`, each with its `name`, `description` and `inputSchema`. */
    suspend fun tools(): List<JsonObject> = Json.parseToJsonElement(rpc("tools/list", buildJsonObject {}))
        .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject }

    suspend fun toolNames(): Set<String> = tools().map { it["name"]!!.jsonPrimitive.content }.toSet()

    private suspend fun rpc(method: String, params: JsonObject): String {
        val response = http.post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $key")
            setBody(
                buildJsonObject {
                    put("jsonrpc", "2.0")
                    put("id", 1)
                    put("method", method)
                    put("params", params)
                }.toString(),
            )
        }
        check(response.status == HttpStatusCode.OK) { "MCP answered ${response.status}: ${response.bodyAsText()}" }
        return response.bodyAsText()
    }
}

/** Runs [block] with a fresh key of [scope] on a started application (`configureApp("integration.enabled" to "true")` first). */
internal suspend fun ApplicationTestBuilder.withMcpAgent(scope: IntegrationScope, block: suspend (McpAgent) -> Unit) =
    withMcpAgent(KeyAccess.toEverything(scope), block)

/** As [withMcpAgent], for a key that reaches what [access] says. */
internal suspend fun ApplicationTestBuilder.withMcpAgent(access: KeyAccess, block: suspend (McpAgent) -> Unit) {
    val owner = TestUsers.seed(uniqueEmail("mcp-catalog"), "pw")
    val name = "agent-${UUID.randomUUID().toString().take(8)}"
    val created = TestIntegrationClients.service.create(name, owner, access)
    try {
        block(McpAgent(jsonClient(), created.apiKey, created.id, name, created.serviceUserId))
    } finally {
        TestIntegrationClients.service.revoke(created.id)
    }
}

internal fun mcpArgs(vararg pairs: Pair<String, Any?>): JsonObject = buildJsonObject {
    for ((name, value) in pairs) put(name, value.toMcpJson())
}

internal fun Any?.toMcpJson(): JsonElement = when (this) {
    null -> JsonPrimitive(null as String?)
    is JsonElement -> this
    is String -> JsonPrimitive(this)
    is Boolean -> JsonPrimitive(this)
    is Number -> JsonPrimitive(this)
    is List<*> -> JsonArray(map { it.toMcpJson() })
    is Map<*, *> -> JsonObject(entries.associate { (key, value) -> key.toString() to value.toMcpJson() })
    else -> error("no JSON for $this")
}
