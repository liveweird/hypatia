package ch.nokillswit.telemetry

import ch.nokillswit.auth.TELEMETRY_RATE_LIMIT
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.integration.IntegrationPressureKey
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.appSwitchGate
import ch.nokillswit.sync.SyncServiceKey
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ratelimit.RateLimitName
import io.ktor.server.plugins.ratelimit.rateLimit
import io.ktor.server.resources.get
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/telemetry/current")
class TelemetryCurrentRoute

@Serializable
@Resource("/api/v1/telemetry/history")
class TelemetryHistoryRoute

/**
 * The telemetry read API (`.claude/docs/observability.md` "Telemetry"): `GET /api/v1/telemetry/current` and
 * `GET /api/v1/telemetry/history?group=&range=`, ADMIN only (operational data: process sizes, container limits, pressure and
 * catalog figures), read-only, no audit event of their own (a denial is the generic `authz.denied`). `requireAdmin` runs before
 * the query is read, so a non-admin learns nothing about the parameters (403 outranks 400). The samples are written by the
 * sampler (`configureTelemetry`); this module only reads them, whether the switch `TELEMETRY` is on or off.
 * Registered with the feature routes in `application.yaml`.
 */
fun Application.configureTelemetryRoutes() {
    val config = readTelemetryConfig(environment.config)
    val store = TelemetryStore(attributes[DatabaseKey])
    val reads = TelemetryReads(store, config.sampleIntervalSeconds)
    val poolMaxSize = environment.config.property("postgres.pool.maxSize").getString().toInt()
    // Resolved per request: the integration API is configured AFTER the feature routes, and the import seam and the agent access
    // switch are only read, never cached, so the answer is always the live one.
    val limits: suspend () -> TelemetryLimits = {
        val imports = attributes.getOrNull(SyncServiceKey)?.pressure()
        val agentAccess = appSwitchGate().isOn(AppSwitch.AGENT_ACCESS)
        val integration = attributes.getOrNull(IntegrationPressureKey)?.invoke()
        TelemetryLimits(
            importPermits = imports?.permits ?: 0,
            connectorWorkers = imports?.connectorWorkers ?: 0,
            connectorQueueCapacity = imports?.connectorQueueCapacity ?: 0,
            integrationEnabled = agentAccess,
            integrationPermits = integration?.permits?.takeIf { agentAccess },
            poolMaxSize = poolMaxSize,
        )
    }
    val current = TelemetryCurrentReport(reads, limits, config.sampleIntervalSeconds) { appSwitchGate().current(AppSwitch.TELEMETRY) }
    val history = TelemetryHistoryReport(reads, config.sampleIntervalSeconds)
    // Read per request: a test replaces the clock on `application {}` after this module has run (TelemetryOverridesKey).
    val clock: () -> Long = { attributes.getOrNull(TelemetryOverridesKey)?.clock?.invoke() ?: System.currentTimeMillis() }

    routing {
        authenticate {
            // The per-user telemetry bucket (auth/AuthRoutes.kt), inside `authenticate` so its key is the verified caller.
            rateLimit(RateLimitName(TELEMETRY_RATE_LIMIT)) {
                get<TelemetryCurrentRoute> {
                    requireAdmin(call.caller())
                    call.respond(HttpStatusCode.OK, current.build(clock()))
                }
                get<TelemetryHistoryRoute> {
                    requireAdmin(call.caller())
                    val group = call.request.queryParameters.optionalString("group")?.let(HistoryGroup::parse)
                        ?: throw BadRequestException("group is required: one of ${HistoryGroup.entries.joinToString("|") { it.param }}")
                    val range = call.request.queryParameters.optionalString("range")?.let(HistoryRange::parse)
                        ?: throw BadRequestException("range is required: one of ${HistoryRange.entries.joinToString("|") { it.param }}")
                    call.respond(HttpStatusCode.OK, history.build(group, range, clock()))
                }
            }
        }
    }
}
