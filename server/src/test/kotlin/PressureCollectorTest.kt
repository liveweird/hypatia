package ch.nokillswit

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.integration.IntegrationLimits
import ch.nokillswit.integration.IntegrationPressure
import ch.nokillswit.integration.IntegrationPressureKey
import ch.nokillswit.sync.ImportPressure
import ch.nokillswit.sync.SyncServiceKey
import ch.nokillswit.telemetry.MetricDef
import ch.nokillswit.telemetry.MetricGroup
import ch.nokillswit.telemetry.PressureCollector
import ch.nokillswit.telemetry.Reading
import ch.nokillswit.telemetry.TelemetryMetrics
import ch.nokillswit.telemetry.TelemetryOverrides
import ch.nokillswit.telemetry.TelemetryOverridesKey
import ch.nokillswit.telemetry.TelemetrySamplerKey
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * `telemetry/PressureCollector.kt`: every seam figure lands as a row of its metric, the refusal counters become per-interval deltas,
 * an absent seam (the integration API when disabled) writes nothing - and, over a real application, the keys the collector reads are
 * the ones the composition root publishes.
 */
class PressureCollectorTest {
    private var imports = ImportPressure(0, 2, 0, 2, 0, 4, 0L)
    private var integration = IntegrationPressure(0, 4, 0L)

    private fun List<Reading>.value(metric: MetricDef): Double? = firstOrNull { it.metric == metric }?.value

    @Test
    fun `every seam figure lands as a row of its metric`() {
        imports = ImportPressure(
            running = 2, permits = 2, connectorActive = 1, connectorWorkers = 2, connectorQueued = 3, connectorQueueCapacity = 4,
            refusals = 5L,
        )
        integration = IntegrationPressure(inUse = 2, permits = 4, refusals = 6L)
        val collector = PressureCollector(imports = { imports }, integration = { integration })

        val readings = collector.collect()
        val expected = mapOf(
            TelemetryMetrics.IMPORT_RUNNING to 2.0, TelemetryMetrics.IMPORT_REFUSALS to 5.0,
            TelemetryMetrics.CONNECTOR_ACTIVE to 1.0, TelemetryMetrics.CONNECTOR_QUEUED to 3.0,
            TelemetryMetrics.INTEGRATION_IN_USE to 2.0, TelemetryMetrics.INTEGRATION_REFUSALS to 6.0,
        )
        for ((metric, value) in expected) assertEquals(value, readings.value(metric), metric.name)
        assertEquals(expected.size, readings.size, "nothing else is written")
        assertTrue(readings.all { it.metric.group == MetricGroup.PRESSURE && it.label.isEmpty() })
    }

    @Test
    fun `refusal counters are deltas of the previous committed read and never negative`() {
        var refusals = 3L
        val collector = PressureCollector(
            imports = { ImportPressure(0, 2, 0, 2, 0, 4, refusals) },
            integration = { integration },
        )
        fun take() = collector.collect().also { collector.commit() }
        assertEquals(3.0, take().value(TelemetryMetrics.IMPORT_REFUSALS), "the first read counts from the process start")
        refusals = 8
        integration = IntegrationPressure(0, 4, 9L)
        var next = take()
        assertEquals(5.0, next.value(TelemetryMetrics.IMPORT_REFUSALS))
        assertEquals(9.0, next.value(TelemetryMetrics.INTEGRATION_REFUSALS), "the integration counter's own first delta")
        next = take()
        assertEquals(0.0, next.value(TelemetryMetrics.IMPORT_REFUSALS), "an idle interval writes a zero, not the running total")
        assertEquals(0.0, next.value(TelemetryMetrics.INTEGRATION_REFUSALS))
        refusals = 1 // a counter that went backwards (a rebuilt service): clamped
        assertEquals(0.0, take().value(TelemetryMetrics.IMPORT_REFUSALS))
    }

    @Test
    fun `an uncommitted read advances nothing, so the next one reports both intervals`() {
        var refusals = 2L
        val collector = PressureCollector(
            imports = { ImportPressure(0, 2, 0, 2, 0, 4, refusals) },
            integration = { integration },
        )
        collector.collect() // the write of this interval failed: no commit
        refusals = 5
        val retried = collector.collect()
        assertEquals(5.0, retried.value(TelemetryMetrics.IMPORT_REFUSALS), "both intervals' refusals, from the last committed baseline")
        collector.commit()
        refusals = 6
        assertEquals(1.0, collector.collect().value(TelemetryMetrics.IMPORT_REFUSALS))
    }

    @Test
    fun `an absent seam writes no rows`() {
        assertEquals(emptyList(), PressureCollector().collect())
        val withoutIntegration = PressureCollector(imports = { imports }).collect()
        assertTrue(withoutIntegration.isNotEmpty())
        assertTrue(withoutIntegration.none { it.metric.name.startsWith("integration.") }, "no integration rows without the key")
    }

    private fun tickedMetrics(vararg overrides: Pair<String, String>): Set<String> = runBlocking {
        val store = telemetryStore()
        wipeTelemetry(store)
        val identity = testIdentity()
        lateinit var app: Application
        var metrics = emptySet<String>()
        testApplication {
            configureApp("telemetry.enabled" to "true", *overrides)
            application {
                app = this
                attributes.put(TelemetryOverridesKey, TelemetryOverrides(identity = identity, firstTickDelayMillis = Long.MAX_VALUE / 4))
            }
            startApplication()
            assertNotNull(app.attributes.getOrNull(TelemetrySamplerKey)).tick()
            metrics = store.samples(assertNotNull(store.processId(identity))).map { it.metric }.toSet()
        }
        metrics
    }

    @Test
    fun `a sampled application writes the seams the composition root publishes, the integration rows only when the API is on`() {
        val without = tickedMetrics("integration.enabled" to "false")
        for (metric in listOf("import.running", "import.refusals", "connector.active", "connector.queued")) {
            assertTrue(metric in without, "$metric in $without")
        }
        assertTrue(without.none { it.startsWith("integration.") }, "$without")

        val with = tickedMetrics("integration.enabled" to "true")
        assertEquals(
            setOf("integration.in_use", "integration.refusals"),
            with.filter { it.startsWith("integration.") }.toSet(),
        )
    }

    @Test
    fun `the keys are published where the seams are built`() = testApplication {
        configureApp("integration.enabled" to "false")
        startApplication()
        assertNotNull(application.attributes.getOrNull(SyncServiceKey), "the import service")
        assertNull(application.attributes.getOrNull(IntegrationPressureKey), "absent while the integration API is off")
    }

    @Test
    fun `the integration key is a live function of the limits`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val pressure = assertNotNull(application.attributes.getOrNull(IntegrationPressureKey))
        val reading = pressure()
        assertEquals(0, reading.inUse)
        assertEquals(4, reading.permits)
    }

    @Test
    fun `the limits count the admissions they refuse and the permits taken`() = runBlocking {
        val limits =
            IntegrationLimits(nowMillis = { 0L }, concurrentRequests = 1, requestsPerMinute = 1, patience = Duration.ZERO)
        limits.admitted(7u) {
            assertEquals(1, limits.pressure().inUse)
            assertFailsWith<TooManyRequestsException>("the one permit is taken") { limits.admitted(8u) { } }
            assertTrue(limits.allow(7u))
            assertTrue(!limits.allow(7u), "the client's minute is used up")
        }
        val after = limits.pressure()
        assertEquals(0, after.inUse)
        assertEquals(1, after.permits)
        assertEquals(2L, after.refusals, "one admission and one allowance refused")
    }
}
