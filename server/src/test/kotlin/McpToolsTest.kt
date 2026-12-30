package ch.nokillswit

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.integration.IntegrationClientPrincipal
import ch.nokillswit.integration.IntegrationLimits
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.McpToolContext
import ch.nokillswit.integration.NewToadieReference
import ch.nokillswit.integration.argBool
import ch.nokillswit.integration.argIds
import ch.nokillswit.integration.argInt
import ch.nokillswit.integration.argObjects
import ch.nokillswit.integration.argString
import ch.nokillswit.integration.guarded
import ch.nokillswit.integration.items
import ch.nokillswit.integration.mcpPageRequest
import ch.nokillswit.integration.readBounded
import ch.nokillswit.integration.requireString
import ch.nokillswit.integration.stringProp
import ch.nokillswit.integration.toolResult
import io.ktor.server.plugins.BadRequestException
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.r2dbc.spi.R2dbcDataIntegrityViolationException
import io.r2dbc.spi.R2dbcTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The MCP tool plumbing (`integration/McpTools.kt`, `McpSchemas.kt`) below the route: the
 * argument decoders' every refusal, the in-memory pager's edges, and `guarded`'s exception →
 * tool-result table. `IntegrationMcpTest` drives the happy paths over the wire; this file pins the
 * branches a well-behaved client never exercises.
 */
class McpToolsTest {
    private fun request(vararg args: Pair<String, Any?>): CallToolRequest = CallToolRequest(
        CallToolRequestParams(
            name = "t",
            arguments = buildJsonObject {
                args.forEach { (k, v) ->
                    when (v) {
                        null -> put(k, JsonPrimitive(null as String?))
                        is String -> put(k, v)
                        is Int -> put(k, v)
                        is Boolean -> put(k, v)
                        is JsonObject -> put(k, v)
                        is JsonArray -> put(k, v)
                        else -> error("unsupported fixture value $v")
                    }
                }
            },
        ),
    )

    private fun noArgs() = CallToolRequest(CallToolRequestParams(name = "t", arguments = null))

    private fun badRequest(block: () -> Any?): String = assertFailsWith<BadRequestException> { block() }.message!!

    @Test
    fun `argString accepts strings and refuses everything else`() {
        assertEquals("x", request("a" to "x").argString("a"))
        assertNull(noArgs().argString("a"))
        assertNull(request("b" to "x").argString("a"))
        assertEquals("a is required", badRequest { request("b" to "x").argString("a", required = true) })
        assertEquals("a must be a string", badRequest { request("a" to 1).argString("a") })
        assertEquals("a must be a string", badRequest { request("a" to buildJsonObject {}).argString("a") })
        assertEquals("x", request("a" to "x").requireString("a"))
        assertEquals("a is required", badRequest { noArgs().requireString("a") })
    }

    @Test
    fun `argInt defaults, parses, and bounds`() {
        assertEquals(7, request().argInt("n", default = 7, min = 1, max = 10))
        assertEquals(3, request("n" to 3).argInt("n", default = 7, min = 1, max = 10))
        assertEquals(3, request("n" to "3").argInt("n", default = 7, min = 1, max = 10))
        assertEquals("n must be an integer", badRequest { request("n" to "three").argInt("n", 7, 1, 10) })
        assertEquals("n must be an integer", badRequest { request("n" to buildJsonObject {}).argInt("n", 7, 1, 10) })
        assertEquals("n must be between 1 and 10", badRequest { request("n" to 0).argInt("n", 7, 1, 10) })
        assertEquals("n must be between 1 and 10", badRequest { request("n" to 11).argInt("n", 7, 1, 10) })
    }

    @Test
    fun `argBool defaults and refuses non-booleans`() {
        assertEquals(false, request().argBool("b"))
        assertEquals(true, request().argBool("b", default = true))
        assertEquals(true, request("b" to true).argBool("b"))
        assertEquals(false, request("b" to "false").argBool("b"))
        assertEquals("b must be a boolean", badRequest { request("b" to "yes").argBool("b") })
        assertEquals("b must be a boolean", badRequest { request("b" to 1).argBool("b") })
        assertEquals("b must be a boolean", badRequest { request("b" to buildJsonObject {}).argBool("b") })
    }

    @Test
    fun `argObjects refuses wrong shapes and sizes`() {
        val obj = buildJsonObject { put("k", "v") }
        val docs = JsonArray(listOf(obj, obj))
        assertEquals(2, request("d" to docs).argObjects("d", 1, 5).size)
        assertEquals("d is required", badRequest { request().argObjects("d", 1, 5) })
        assertEquals("d must be an array", badRequest { request("d" to obj).argObjects("d", 1, 5) })
        assertEquals("d must contain between 1 and 5 items", badRequest { request("d" to JsonArray(emptyList())).argObjects("d", 1, 5) })
        assertEquals("d must contain between 1 and 1 items", badRequest { request("d" to docs).argObjects("d", 1, 1) })
        assertEquals("d items must be objects", badRequest { request("d" to JsonArray(listOf(JsonPrimitive("s")))).argObjects("d", 1, 5) })
    }

    @Test
    fun `argIds takes whole numbers from 1, each once in the order sent, and refuses the rest`() {
        fun ids(vararg values: JsonPrimitive) = request("ids" to JsonArray(values.toList()))
        fun number(value: Number) = JsonPrimitive(value)

        assertEquals(listOf(7u, 1u, 3u), ids(number(7), number(1), number(7), number(3)).argIds("ids", 1, 5))
        assertEquals("ids is required", badRequest { request().argIds("ids", 1, 100) })
        assertEquals("ids must be an array", badRequest { request("ids" to 1).argIds("ids", 1, 100) })
        assertEquals("ids must contain between 1 and 100 items", badRequest { ids().argIds("ids", 1, 100) })
        val tooMany = JsonArray(List(101) { number(1) })
        assertEquals("ids must contain between 1 and 100 items", badRequest { request("ids" to tooMany).argIds("ids", 1, 100) })
        for (wrong in listOf(JsonPrimitive("1"), number(0), number(-1), number(1.5), JsonPrimitive(true), JsonPrimitive(null as String?))) {
            assertEquals("ids items must be integers of at least 1", badRequest { ids(number(1), wrong).argIds("ids", 1, 100) }, "$wrong")
        }
        val nested = request("ids" to JsonArray(listOf(buildJsonObject {})))
        assertEquals("ids items must be integers of at least 1", badRequest { nested.argIds("ids", 1, 100) })
    }

    @Test
    fun `page request and in-memory pager honour bounds and edges`() {
        val defaults = request().mcpPageRequest(emptyList())
        assertEquals(1, defaults.page)
        assertEquals(20, defaults.pageSize)
        assertEquals(2, request("page" to 2, "pageSize" to 5).mcpPageRequest(emptyList()).page)
        assertTrue(badRequest { request("pageSize" to 101).mcpPageRequest(emptyList()) }.startsWith("pageSize must be between"))
        assertTrue(badRequest { request("page" to 0).mcpPageRequest(emptyList()) }.startsWith("page must be between"))
    }

    @Test
    fun `stringProp carries an enum only when given one`() {
        assertNull(stringProp("d")["enum"])
        assertEquals(listOf("a", "b"), stringProp("d", listOf("a", "b"))["enum"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    private fun code(result: CallToolResult): String = result.structuredContent!!["code"]!!.jsonPrimitive.content

    private fun principal(scope: IntegrationScope = IntegrationScope.WRITE) =
        IntegrationClientPrincipal(1u, "t", scope, serviceUserId = null, reach = Reach.EVERYTHING, accessRevision = 7)

    @Test
    fun `a cancelled tool call still audits integration mcp_call ok false exactly once and rethrows`() = runBlocking {
        withAuditCapture { capture ->
            val context = McpToolContext(principal())
            assertFailsWith<CancellationException> {
                context.guarded("cancelled_tool") { throw CancellationException("deadline") }
            }
            val event = capture.events.filter { it.message == "integration.mcp_call" }.single()
            assertTrue(event.hasKeyValue("tool", "cancelled_tool"))
            assertTrue(event.hasKeyValue("accessRevision", 7L))
            assertTrue(event.hasKeyValue("ok", false))
            // The request lock was released by the cancelled call: the same context still serves.
            val next = context.guarded("after_cancel") { toolResult(buildJsonObject { put("k", "v") }) }
            assertTrue(next.isError != true)
        }
    }

    @Test
    fun `guarded maps every domain failure to a structured tool error and rethrows cancellation`() = runBlocking {
        withAuditCapture { capture ->
            val context = McpToolContext(principal())
            val ok = context.guarded("t") { toolResult(buildJsonObject { put("k", "v") }) }
            assertEquals(null, ok.isError)
            assertEquals("v", ok.structuredContent!!["k"]!!.jsonPrimitive.content)

            assertEquals("BAD_REQUEST", code(context.guarded("t") { throw BadRequestException("bad") }))
            assertEquals("CONFLICT", code(context.guarded("t") { throw ConflictException("clash") }))
            assertEquals("NOT_FOUND", code(context.guarded("t") { throw NotFoundException("gone") }))
            assertEquals("BUSY", code(context.guarded("t") { throw TooManyRequestsException("busy") }))
            assertEquals("INTERNAL", code(context.guarded("t") { throw IllegalStateException("boom") }))
            assertEquals(
                "CONFLICT",
                code(context.guarded("t") { throw R2dbcDataIntegrityViolationException("duplicate key", "23505") }),
            )
            assertEquals("TIMEOUT", code(context.guarded("t") { withTimeout(1) { delay(10_000); toolResult(buildJsonObject {}) } }))
            // The database may stop a read's statement before the read's own deadline passes.
            val stopped = context.guarded("t") { readBounded { throw R2dbcTimeoutException("canceling statement", "57014") } }
            assertEquals("TIMEOUT", code(stopped))
            assertFailsWith<CancellationException> { context.guarded("t") { throw CancellationException("caller went away") } }

            val huge = buildJsonObject { put("blob", "x".repeat(4 * 1024 * 1024 + 1)) }
            assertEquals("RESULT_TOO_LARGE", code(context.guarded("t") { toolResult(huge) }))

            val calls = capture.events.filter { it.message == "integration.mcp_call" }
            assertTrue(calls.any { it.hasKeyValue("ok", true) } && calls.any { it.hasKeyValue("ok", false) })
            assertTrue(calls.all { it.hasKeyValue("tool", "t") })
        }
    }

    @Test
    fun `an internal failure answers a fixed message that never carries the exception text`() = runBlocking {
        val context = McpToolContext(principal())
        val result = context.guarded("t") { throw IllegalStateException("secret-detail-from-the-database") }
        assertEquals("INTERNAL", code(result))
        assertTrue("secret-detail" !in result.structuredContent.toString())
    }

    @Test
    fun `a read-scope principal is refused FORBIDDEN before a write tool's block runs`() = runBlocking {
        withAuditCapture { capture ->
            val context = McpToolContext(principal(IntegrationScope.READ))
            var ran = false
            val result = context.guarded("t", needs = IntegrationScope.WRITE) { ran = true; toolResult(buildJsonObject {}) }
            assertEquals("FORBIDDEN", code(result))
            assertTrue(ran.not(), "a scope-denied write tool must never run its block")
            val denied = assertNotNull(capture.events.find { it.message == "integration.scope_denied" })
            assertTrue(denied.hasKeyValue("tool", "t"))
            assertTrue(denied.hasKeyValue("needs", "write"))
            assertTrue(capture.events.any { it.message == "integration.mcp_call" && it.hasKeyValue("ok", false) })
        }
    }

    @Test
    fun `a reference to Toadie that cannot be read names its item and no class of ours`() {
        fun read(vararg fields: Pair<String, Any?>) = CallToolRequest(
            CallToolRequestParams("t", mcpArgs("items" to listOf(mapOf("path" to "a", "blueprint" to "b", "identifier" to "c") + fields))),
        ).items<NewToadieReference>("items", 1).single()
        assertEquals(NewToadieReference("a", ToadieReferenceKind.USED_BY, "b", "c", null), read("kind" to "USED_BY"))
        val unfit = listOf(emptyArray(), arrayOf("kind" to "ALIKE"), arrayOf("kind" to "SAME", "team" to "x"), arrayOf("kind" to 1))
        for (fields in unfit) {
            val refused = assertFailsWith<BadRequestException> { read(*fields) }.message.orEmpty()
            assertTrue(refused.startsWith("items[0]: "), refused)
            assertTrue("ch.nokillswit" !in refused, refused)
        }
    }

    @Test
    fun `a scope ranks below the ones after it and a tool needs at least its own`() = runBlocking {
        suspend fun ran(scope: IntegrationScope, needs: IntegrationScope): Boolean {
            var ran = false
            McpToolContext(principal(scope)).guarded("t", needs = needs) { ran = true; toolResult(buildJsonObject {}) }
            return ran
        }
        val expected = mapOf(
            IntegrationScope.READ to setOf(IntegrationScope.READ),
            IntegrationScope.WRITE to setOf(IntegrationScope.READ, IntegrationScope.WRITE),
            IntegrationScope.TRUSTED to IntegrationScope.entries.toSet(),
        )
        for ((scope, allowed) in expected) {
            for (needs in IntegrationScope.entries) assertEquals(needs in allowed, ran(scope, needs), "$scope needing $needs")
        }
        withAuditCapture { capture ->
            val denied = McpToolContext(principal(IntegrationScope.WRITE))
                .guarded("t", needs = IntegrationScope.TRUSTED) { toolResult(buildJsonObject {}) }
            val said = denied.structuredContent!!["message"]!!.jsonPrimitive.content
            assertTrue("write scope" in said && "trusted-scope key" in said, said)
            assertTrue(assertNotNull(capture.events.find { it.message == "integration.scope_denied" }).hasKeyValue("needs", "trusted"))
        }
    }

    @Test
    fun `a read-scope principal may still run a read tool`() = runBlocking {
        val context = McpToolContext(principal(IntegrationScope.READ))
        assertEquals(null, context.guarded("t") { toolResult(buildJsonObject {}) }.isError)
    }

    @Test
    fun `the second call in one request draws from the per-client bucket, the first does not`() = runBlocking {
        val limits = IntegrationLimits(requestsPerMinute = 1)
        // The request-level admission check (`requireRateAllowance`, `integration/Integration.kt`)
        // already draws the request's own token from this SAME bucket before any tool call runs —
        // simulate that here so the bucket is already exhausted when the SECOND tool call asks.
        assertTrue(limits.allow(principal().clientId))
        val context = McpToolContext(principal(), limits)
        val first = context.guarded("t") { toolResult(buildJsonObject {}) }
        assertEquals(null, first.isError)
        val second = context.guarded("t") { toolResult(buildJsonObject {}) }
        assertEquals("RATE_LIMITED", code(second))
    }

    /**
     * The request lock: a JSON-RPC batch dispatches its calls concurrently on the SDK
     * transport, so `guarded` must run one call's block at a time per context. Deterministic, no
     * sleeps: both calls run on ONE serial dispatcher (`limitedParallelism(1)`), so after the
     * second call is launched a single `yield()` lets it run to its first suspension point — which
     * is the mutex while the first block still holds the latch, and would be the end of its whole
     * block if the lock did not exist. The latches then release the first and the order is read back.
     */
    @Test
    fun `two concurrent guarded calls on one context run strictly one after the other`() = runBlocking {
        val context = McpToolContext(principal())
        val order = mutableListOf<String>()
        val firstEntered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        withContext(Dispatchers.Default.limitedParallelism(1)) {
            val first = async {
                context.guarded("first") {
                    order += "first-start"
                    firstEntered.complete(Unit)
                    releaseFirst.await()
                    order += "first-end"
                    toolResult(buildJsonObject {})
                }
            }
            firstEntered.await()
            val second = async {
                context.guarded("second") {
                    order += "second-start"
                    toolResult(buildJsonObject {})
                }
            }
            yield() // the second call runs up to the request lock (or, without one, through its whole block)
            assertEquals(listOf("first-start"), order.toList(), "the second call must wait for the first to release the lock")
            releaseFirst.complete(Unit)
            assertEquals(null, first.await().isError)
            assertEquals(null, second.await().isError)
        }
        assertEquals(listOf("first-start", "first-end", "second-start"), order)
    }
}
