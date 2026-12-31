package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.INTEGRATION_RATE_LIMIT
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.infra.db.withStatementBudget
import ch.nokillswit.plugins.NO_INTEGRATION_ENDPOINT
import ch.nokillswit.plugins.isQueryCanceled
import ch.nokillswit.plugins.respondProblem
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.appSwitchGate
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.application
import io.ktor.server.application.call
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.routing.RoutingContext
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.r2dbc.spi.R2dbcException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Registers the separately authenticated MCP endpoint (`POST /integration/mcp`). The route is always there; whether it answers is
 * the switch [AppSwitch.AGENT_ACCESS], asked at every request.
 */
fun Application.configureIntegration() {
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
        // route; the switch and authentication then precede admission.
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
 * The switch, authentication and the per-client allowance under the one five-second deadline, BEFORE any admission permit is
 * taken: an unauthenticated flood must never take or wait for a place. The deadline holds for the statements in the database too
 * ([withStatementBudget]), or one that waits for a lock would keep its connection, and the answer, past it. Answers the 408 itself and
 * returns null when the deadline passes, whichever of the two notices first. The switch is judged here only: a call that passed it
 * runs to its end, one that still waits for its place included.
 */
internal suspend fun ApplicationCall.authenticateIntegration(
    clients: IntegrationClientService,
    limits: IntegrationLimits,
): IntegrationClientPrincipal? {
    val principal = try {
        withTimeoutOrNull(EXECUTION_TIMEOUT_MILLIS) {
            withStatementBudget(EXECUTION_TIMEOUT_MILLIS.milliseconds) {
                requireAgentAccess()
                integrationCaller(clients).also { requireRateAllowance(limits, it) }
            }
        }
    } catch (failure: R2dbcException) {
        if (!failure.isQueryCanceled()) throw failure
        null
    }
    if (principal == null) respondProblem(HttpStatusCode.RequestTimeout, "Integration request timed out")
    return principal
}

/**
 * Read at every request and before the key is looked at: while agent access is off nothing is authenticated, stamped or audited,
 * and every caller gets the answer of a path that is not there. A switch that cannot be read throws, as a key that cannot be
 * read does: it never counts as on.
 */
private suspend fun ApplicationCall.requireAgentAccess() {
    if (!application.appSwitchGate().isOn(AppSwitch.AGENT_ACCESS)) throw NotFoundException(NO_INTEGRATION_ENDPOINT)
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
