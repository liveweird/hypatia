package ch.nokillswit.telemetry

import ch.nokillswit.integration.IntegrationPressure
import ch.nokillswit.sync.ImportPressure

/**
 * The pressure section's per-process collector (`.claude/docs/observability.md` "Telemetry"): the bounded things that answer "is
 * Hypatia near a limit?" - the schema imports (their two permits), the connector pool that reads the catalogued databases, and the
 * integration API's admission. Each source is a function seam resolved at `ApplicationStarted`; an absent one (the integration API
 * when disabled) writes no rows. Counters that only grow (the refusals) become DELTAS against the previous read, kept here, the
 * first against zero (the process start); a counter that went backwards is clamped to 0. The baselines advance in [commit], which the
 * sampler calls only after the readings were durably stored, so an interval whose write failed is not lost: the next [collect]
 * reports the deltas of both. Not thread-safe - the sampler ticks from one coroutine.
 */
class PressureCollector(
    private val imports: (() -> ImportPressure)? = null,
    private val integration: (() -> IntegrationPressure)? = null,
) {
    private val previous = HashMap<String, Long>()
    private var pending = HashMap<String, Long>()

    fun collect(): List<Reading> = buildList {
        val nextBaseline = HashMap<String, Long>()
        imports?.invoke()?.let {
            add(Reading(TelemetryMetrics.IMPORT_RUNNING, it.running.toDouble()))
            add(Reading(TelemetryMetrics.IMPORT_REFUSALS, delta(nextBaseline, "import", it.refusals)))
            add(Reading(TelemetryMetrics.CONNECTOR_ACTIVE, it.connectorActive.toDouble()))
            add(Reading(TelemetryMetrics.CONNECTOR_QUEUED, it.connectorQueued.toDouble()))
        }
        integration?.invoke()?.let {
            add(Reading(TelemetryMetrics.INTEGRATION_IN_USE, it.inUse.toDouble()))
            add(Reading(TelemetryMetrics.INTEGRATION_REFUSALS, delta(nextBaseline, "integration", it.refusals)))
        }
        pending = nextBaseline
    }

    /** Called by the sampler once the readings of the last [collect] are stored: the baselines advance. */
    fun commit() {
        previous.putAll(pending)
    }

    /** The growth of a cumulative [current] since the last COMMITTED read of [key] (never negative); [next] takes the new baseline. */
    private fun delta(next: MutableMap<String, Long>, key: String, current: Long): Double {
        next[key] = current
        return (current - (previous[key] ?: 0L)).coerceAtLeast(0L).toDouble()
    }
}
