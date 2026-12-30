package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.INTEGRATION_RATE_LIMIT
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.plugins.respondProblem
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.log
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration

/** Registers the separately authenticated MCP endpoint (`POST /integration/mcp`) when explicitly enabled. */
fun Application.configureIntegration() {
    val enabled = environment.config.propertyOrNull("integration.enabled")?.getString()?.toBoolean() == true
    if (!enabled) {
        log.info("Integration API disabled (integration.enabled=false)")
        return
    }
    val clients = attributes[IntegrationClientServiceKey]
    val catalogs = KeyCatalog.Source(this)
    // The admission-permit count is a test seam only (never set in application.yaml): zero permits prove admission runs AFTER
    // authentication, and nobody waits for one. Honoured in development mode only and never negative, so production keeps the fixed bound.
    val limits = environment.config.propertyOrNull("integration.admissionPermits")?.getString()?.toInt()
        ?.takeIf { developmentMode }
        ?.also { require(it >= 0) { "integration.admissionPermits must be >= 0" } }
        ?.let { IntegrationLimits(concurrentRequests = it, patience = Duration.ZERO) }
        ?: IntegrationLimits()
    attributes.put(IntegrationPressureKey) { limits.pressure() }

    routing {
        // The per-IP bucket (registered in configureAuthRoutes, where the plugin is installed) fronts every integration
        // route; authentication then precedes admission.
        rateLimit(RateLimitName(INTEGRATION_RATE_LIMIT)) {
            route("/integration/mcp") {
                encodeMcpResponsesWithMcpJson()
                replayMcpPreReadBody()
                post {
                    val principal = call.authenticateIntegration(clients, limits) ?: return@post
                    withAdmission(limits, principal) {
                        call.respondIntegrationMcp(principal, limits, catalogs)
                    }
                }
            }
        }
    }
}

/**
 * Authentication and the per-client allowance under the five-second deadline, BEFORE any admission permit is taken: an
 * unauthenticated flood must never take or wait for a place. Answers the 408 itself and returns null when the deadline passes.
 */
internal suspend fun ApplicationCall.authenticateIntegration(
    clients: IntegrationClientService,
    limits: IntegrationLimits,
): IntegrationClientPrincipal? {
    val principal = withTimeoutOrNull(EXECUTION_TIMEOUT_MILLIS) {
        integrationCaller(clients).also { requireRateAllowance(limits, it) }
    }
    if (principal == null) respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
    return principal
}

/**
 * The MCP pre-read scans and caps the bytes it buffers, and Compression decodes a `Content-Encoding` request body on the way: a
 * gzip body would be scanned compressed and PARSED inflated, past the batch/value/depth caps. Nothing legitimate compresses a
 * machine request, so any non-identity encoding is refused (`400`, fixed text).
 */
internal fun ApplicationCall.requireIdentityContentEncoding() {
    val encodings = request.headers.getAll(HttpHeaders.ContentEncoding).orEmpty()
        .flatMap { it.split(',') }
        .map { it.trim().lowercase() }
        .filter { it.isNotEmpty() && it != "identity" }
    if (encodings.isNotEmpty()) throw BadRequestException("Content-Encoding is not supported on the integration API")
}

internal suspend fun RoutingContext.withAdmission(
    limits: IntegrationLimits,
    principal: IntegrationClientPrincipal,
    block: suspend () -> Unit,
) = limits.admitted(principal.clientId) {
    call.requireIdentityContentEncoding()
    block()
}

private fun integrationBearerToken(call: ApplicationCall): String? {
    val header = call.request.headers.getAll(HttpHeaders.Authorization)?.singleOrNull() ?: return null
    return BEARER_PATTERN.matchEntire(header.trim())?.groupValues?.get(1)
}

internal suspend fun ApplicationCall.integrationCaller(clients: IntegrationClientService): IntegrationClientPrincipal {
    val key = integrationBearerToken(this)
    if (key == null) {
        audit("integration.auth_failed", "reason" to "missing_or_malformed")
        throw UnauthorizedException("Missing or invalid integration API key")
    }
    return clients.authenticate(key) ?: run {
        audit("integration.auth_failed", "reason" to "unknown_or_revoked")
        throw UnauthorizedException("Missing or invalid integration API key")
    }
}

internal fun ApplicationCall.requireRateAllowance(limits: IntegrationLimits, principal: IntegrationClientPrincipal) {
    if (!limits.allow(principal.clientId)) {
        audit("integration.rate_limited", "clientId" to principal.clientId.toLong(), "clientName" to principal.name)
        response.headers.append(HttpHeaders.RetryAfter, limits.retryAfterSeconds(principal.clientId).toString())
        throw TooManyRequestsException("Integration client rate limit exceeded — retry later")
    }
}

private val BEARER_PATTERN = Regex(
    "^(?i:Bearer)[\\t ]+(${Regex.escape(INTEGRATION_API_KEY_PREFIX)}[A-Za-z0-9_-]{43})[\\t ]*$",
)
