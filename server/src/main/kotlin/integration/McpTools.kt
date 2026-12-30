package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.HiddenTeamException
import ch.nokillswit.catalog.OutOfReachException
import ch.nokillswit.catalog.OutOfSightException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.withStatementBudget
import ch.nokillswit.infra.paging.DEFAULT_PAGE_SIZE
import ch.nokillswit.infra.paging.MAX_PAGE_SIZE
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.translatingFailures
import ch.nokillswit.infra.validation.InvalidPayloadException
import ch.nokillswit.plugins.isQueryCanceled
import ch.nokillswit.plugins.isUniqueViolation
import io.ktor.server.plugins.BadRequestException
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.slf4j.LoggerFactory
import kotlin.time.Duration.Companion.milliseconds

/**
 * The per-call context every tool handler closes over: the authenticated [IntegrationClientPrincipal] (its `scope` gates the
 * write tools inside [guarded], since every tool is registered for every key) and [limits], the SAME per-client rate bucket the
 * request-level admission already drew from once. A JSON-RPC BATCH dispatches its calls concurrently on the SDK
 * transport, so [requestLock] serializes every call within one POST to one at a time, and
 * [callCount] charges [limits] for every call after the first (the first call is covered by the request's own admission check).
 */
internal class McpToolContext(
    val principal: IntegrationClientPrincipal,
    val limits: IntegrationLimits = IntegrationLimits(),
) {
    /**
     * What the key of this request reaches: what it reached when it authenticated, and the databases it has made since in this
     * request. Read and widened only by a call that holds the request's lock ([withRequestLock]).
     */
    var reach: Reach = principal.reach
        private set

    /** The key has just made [databaseId]: the calls that follow in this request reach it ([Reach.joined]). */
    fun reachCreated(databaseId: UInt) {
        reach = reach.joined(databaseId)
    }

    private val requestLock = Mutex()
    private val callCount = AtomicInteger(0)

    internal suspend fun <T> withRequestLock(block: suspend () -> T): T = requestLock.withLock { block() }

    internal fun isFirstCallInRequest(): Boolean = callCount.getAndIncrement() == 0
}

private val mcpLogger = LoggerFactory.getLogger("ch.nokillswit.integration.mcp")

/** One deadline per READ tool call — a slow read must not consume the whole request's [MCP_REQUEST_TIMEOUT_MILLIS] budget. */
internal const val MCP_READ_TOOL_TIMEOUT_MILLIS = EXECUTION_TIMEOUT_MILLIS

/** The database stopped a statement of a read before the read's own deadline did: the same `TIMEOUT` for the agent. */
internal class ReadStoppedException : RuntimeException("The read took longer than $EXECUTION_TIMEOUT_MILLIS ms")

/**
 * Runs one READ tool's domain call under its own [MCP_READ_TOOL_TIMEOUT_MILLIS] deadline, which holds for its statements in the
 * database too ([withStatementBudget]), so that nothing works on behind the answer. Either way of running out of time
 * ([TimeoutCancellationException], [ReadStoppedException]) is what [guarded] maps to the `TIMEOUT` tool error.
 */
internal suspend fun <T> readBounded(block: suspend () -> T): T =
    translatingFailures({ if (it !is CancellationException && it.isQueryCanceled()) ReadStoppedException() else null }) {
        withTimeout(MCP_READ_TOOL_TIMEOUT_MILLIS) { withStatementBudget(MCP_READ_TOOL_TIMEOUT_MILLIS.milliseconds, block) }
    }

/**
 * The ONE outcome mapper every tool handler runs through: serializes the calls of one POST ([McpToolContext.withRequestLock]);
 * charges [McpToolContext.limits] for every call AFTER the first, answering `RATE_LIMITED` once the per-client bucket is
 * exhausted; refuses a tool for a key whose scope ranks below [needs] with `FORBIDDEN` (naming both), audited
 * `integration.scope_denied` with the tool and the scope it needs; maps a domain exception to a structured [CallToolResult] (never a
 * JSON-RPC protocol error — a rejected write is a normal MCP tool failure, not a broken call), an [OutOfSightException] to the same
 * `NOT_FOUND` as anything missing, as is a [HiddenTeamException], and an [OutOfReachException] to `FORBIDDEN`, all audited
 * `integration.limit_denied`; enforces
 * the result size limit; and audits exactly once as `integration.mcp_call`. [CancellationException] (other than a per-tool
 * [TimeoutCancellationException]) always propagates unswallowed, but the call is still audited, `ok=false`, on its way out.
 */
// The MCP tool boundary — every failure must answer a CallToolResult, never crash the session.
@Suppress("TooGenericExceptionCaught")
internal suspend fun McpToolContext.guarded(
    tool: String,
    needs: IntegrationScope = IntegrationScope.READ,
    block: suspend () -> CallToolResult,
): CallToolResult = withRequestLock {
    val rateLimited = !isFirstCallInRequest() && !limits.allow(principal.clientId)
    val scopeDenied = principal.scope < needs
    var result = when {
        rateLimited -> {
            audit("integration.rate_limited", "clientId" to principal.clientId.toLong(), "clientName" to principal.name)
            toolError("RATE_LIMITED", "Integration client rate limit exceeded — retry later")
        }
        scopeDenied -> {
            audit(
                "integration.scope_denied",
                "clientId" to principal.clientId.toLong(),
                "clientName" to principal.name,
                "tool" to tool,
                "needs" to needs.name.lowercase(),
            )
            toolError(
                "FORBIDDEN",
                "This key has ${principal.scope.name.lowercase()} scope; $tool needs a ${needs.name.lowercase()}-scope key",
            )
        }
        else -> try {
            block()
        } catch (e: TimeoutCancellationException) {
            toolError("TIMEOUT", e.message ?: "Tool call timed out")
        } catch (e: ReadStoppedException) {
            toolError("TIMEOUT", e.message.orEmpty())
        } catch (e: CancellationException) {
            // The call still audits (ok=false) — a deadline-cancelled write may have committed —
            // and the cancellation then propagates unswallowed.
            auditMcpCall(tool, ok = false)
            throw e
        } catch (e: BadRequestException) {
            toolError("BAD_REQUEST", e.message ?: "Bad request")
        } catch (e: InvalidPayloadException) {
            toolError("BAD_REQUEST", e.message ?: "Bad request")
        } catch (e: ConflictException) {
            conflict(e)
        } catch (e: NotFoundException) {
            notFound(tool, e)
        } catch (e: OutOfReachException) {
            auditLimitDenied(tool, limit = "changes", databaseId = e.databaseId)
            toolError("FORBIDDEN", e.message ?: "Forbidden")
        } catch (e: TooManyRequestsException) {
            toolError("BUSY", e.message ?: "Busy — retry shortly")
        } catch (e: Exception) {
            if (e.isUniqueViolation()) {
                toolError("CONFLICT", "Conflicting write")
            } else {
                mcpLogger.warn("mcp tool call failed ({}): {}", tool, e.javaClass.name)
                toolError("INTERNAL", "Internal error")
            }
        }
    }
    if (result.isError != true && result.structuredContent?.toString().orEmpty().utf8Size() > MAX_RESPONSE_BYTES) {
        result = toolError("RESULT_TOO_LARGE", "The result exceeds the response size limit — ask for a smaller page")
    }
    auditMcpCall(tool, ok = result.isError != true)
    result
}

/** A busy database is a conflict on the REST API and one to try again here: the same call may succeed a moment later. */
private fun conflict(e: ConflictException): CallToolResult =
    toolError(if (e is DatabaseBusyException) "BUSY" else "CONFLICT", e.message ?: "Conflict")

/** A hidden asset and a missing one are answered alike, to the byte: only the audit trail tells them apart. */
private fun McpToolContext.notFound(tool: String, e: NotFoundException): CallToolResult {
    if (e is OutOfSightException) auditLimitDenied(tool, limit = "sees", databaseId = e.databaseId)
    if (e is HiddenTeamException) auditLimitDenied(tool, limit = "teams", databaseId = e.databaseId)
    return toolError("NOT_FOUND", e.message ?: "Not found")
}

internal fun McpToolContext.auditLimitDenied(tool: String, limit: String, databaseId: UInt) {
    audit(
        "integration.limit_denied",
        "clientId" to principal.clientId.toLong(),
        "clientName" to principal.name,
        "tool" to tool,
        "limit" to limit,
        "databaseId" to databaseId.toLong(),
    )
}

private fun McpToolContext.auditMcpCall(tool: String, ok: Boolean) {
    audit(
        "integration.mcp_call",
        "clientId" to principal.clientId.toLong(),
        "clientName" to principal.name,
        "tool" to tool,
        "ok" to ok,
        "accessRevision" to principal.accessRevision,
    )
}

// ---------------------------------------------------------------------------------------------
// Argument decoding — every tool reads its `arguments` JsonObject through these, never by hand.
// ---------------------------------------------------------------------------------------------

private fun CallToolRequest.rawArg(name: String): JsonElement? = arguments?.get(name)

internal fun CallToolRequest.argString(name: String, required: Boolean = false): String? {
    val value = rawArg(name) ?: if (required) throw BadRequestException("$name is required") else return null
    val primitive = value as? JsonPrimitive
    if (primitive == null || !primitive.isString) throw BadRequestException("$name must be a string")
    return primitive.content
}

internal fun CallToolRequest.requireString(name: String): String = checkNotNull(argString(name, required = true))

internal fun CallToolRequest.argInt(name: String, default: Int, min: Int, max: Int): Int {
    val value = rawArg(name) ?: return default
    val parsed = (value as? JsonPrimitive)?.content?.toIntOrNull() ?: throw BadRequestException("$name must be an integer")
    if (parsed !in min..max) throw BadRequestException("$name must be between $min and $max")
    return parsed
}

internal fun CallToolRequest.argBool(name: String, default: Boolean = false): Boolean {
    val value = rawArg(name) ?: return default
    return (value as? JsonPrimitive)?.content?.toBooleanStrictOrNull()
        ?: throw BadRequestException("$name must be a boolean")
}

internal fun CallToolRequest.argObjects(name: String, min: Int, max: Int): List<JsonObject> {
    val value = rawArg(name) ?: throw BadRequestException("$name is required")
    val array = value as? JsonArray ?: throw BadRequestException("$name must be an array")
    if (array.size !in min..max) throw BadRequestException("$name must contain between $min and $max items")
    return array.map { it as? JsonObject ?: throw BadRequestException("$name items must be objects") }
}

/** Ids as JSON numbers, between [min] and [max] of them as sent; each once, in the order sent. */
internal fun CallToolRequest.argIds(name: String, min: Int, max: Int): List<UInt> {
    val value = rawArg(name) ?: throw BadRequestException("$name is required")
    val array = value as? JsonArray ?: throw BadRequestException("$name must be an array")
    if (array.size !in min..max) throw BadRequestException("$name must contain between $min and $max items")
    return array.map { item ->
        (item as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()?.takeIf { it >= 1 }?.toUInt()
            ?: throw BadRequestException("$name items must be integers of at least 1")
    }.distinct()
}

/** One-based `page`/`pageSize` over tool arguments. */
internal fun CallToolRequest.mcpPageRequest(sort: List<SortField>): PageRequest {
    val page = argInt("page", default = 1, min = 1, max = Int.MAX_VALUE)
    val pageSize = argInt("pageSize", default = DEFAULT_PAGE_SIZE, min = 1, max = MAX_PAGE_SIZE)
    return PageRequest(page, pageSize, sort)
}
