package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.switches.AppSwitchNow
import ch.nokillswit.switches.AppSwitchRequest
import ch.nokillswit.switches.AppSwitchService
import ch.nokillswit.sync.ImportPressure
import ch.nokillswit.telemetry.CgroupProbe
import ch.nokillswit.telemetry.GcTotals
import ch.nokillswit.telemetry.JvmProbe
import ch.nokillswit.telemetry.JvmSources
import ch.nokillswit.telemetry.MetricDef
import ch.nokillswit.telemetry.MetricGroup
import ch.nokillswit.telemetry.MetricKind
import ch.nokillswit.telemetry.MetricUnit
import ch.nokillswit.telemetry.PressureCollector
import ch.nokillswit.telemetry.ProcessCollector
import ch.nokillswit.telemetry.ProcessIdentity
import ch.nokillswit.telemetry.Reading
import ch.nokillswit.telemetry.SampleRow
import ch.nokillswit.telemetry.TelemetryConfig
import ch.nokillswit.telemetry.TelemetryCurrent
import ch.nokillswit.telemetry.TelemetryOverrides
import ch.nokillswit.telemetry.TelemetryOverridesKey
import ch.nokillswit.telemetry.TelemetrySampler
import ch.nokillswit.telemetry.TelemetrySamplerKey
import ch.nokillswit.telemetry.TelemetryStore
import ch.nokillswit.telemetry.hourFloor
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.lang.management.MemoryUsage
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val INTERVAL = 300_000L
private const val ROUTE = "/api/v1/zz-switch"

/** The figures that tell of the time since the previous read, which the first tick after a pause leaves out. */
private val OVER_AN_INTERVAL = setOf(
    "http.count", "http.p50", "http.p95", "import.refusals", "integration.refusals", "jvm.gc_count", "jvm.gc_time_ms",
    "jvm.cpu_ratio", "mem.old_gen_peak",
)

/**
 * The sampler and the switch `TELEMETRY` (`telemetry/TelemetrySampler.kt`): off, a tick collects and writes nothing; on again, it
 * samples from the next tick without counting anything of the pause; a switch that cannot be read skips the tick and keeps the
 * baselines.
 */
class TelemetrySwitchTest {
    private val store = telemetryStore()
    private val identity = testIdentity()
    private val config = TelemetryConfig(sampleIntervalSeconds = 300, storageIntervalSeconds = 3600)
    private var now = hourFloor(1_800_000_000_000L) + 123_456

    private var refusals = 0L
    private var on = true

    @BeforeTest
    fun emptyTelemetry() = runBlocking {
        wipeTelemetry(store)
        AppSwitchDatabase.reset()
    }

    private class CountingJvm : JvmSources {
        var collections = 0L
        override fun heap() = MemoryUsage(0, 100, 200, 1000)
        override fun nonHeap() = MemoryUsage(0, 70, 80, -1)
        override fun oldGenPeakBytesAndReset(): Long = 500
        override fun directBufferBytes(): Long = 9
        override fun processCpuNanos() = collections * 1000
        override fun nanoTime() = collections * 4000 + 1
        override fun availableProcessors() = 4
        override fun threadCount() = 31
        override fun gcTotals() = listOf(GcTotals("Copy", collections, collections * 10))
    }

    private fun pressure(): ProcessCollector {
        val collector = PressureCollector(imports = { ImportPressure(1, 2, 1, 2, 0, 4, refusals) })
        return ProcessCollector("pressure", commit = collector::commit) { collector.collect() }
    }

    private fun sampler(
        collecting: suspend () -> Boolean = { on },
        jvm: JvmSources = CountingJvm(),
        extra: List<ProcessCollector> = listOf(pressure()),
        clock: () -> Long = { now },
        who: ProcessIdentity = identity,
    ) = TelemetrySampler(
        store, config, { who }, clock, JvmProbe(jvm),
        CgroupProbe(Path.of("/nonexistent/cgroup"), Path.of("/nonexistent/status"), Path.of("/nonexistent/proc-cgroup")),
        { null }, extra, collecting = collecting,
    )

    private suspend fun rows(from: TelemetryStore = store): List<SampleRow> =
        from.processId(identity)?.let { from.samples(it) }.orEmpty()

    private suspend fun figures(metric: String): List<Double> = rows().filter { it.metric == metric }.sortedBy { it.ts }.map { it.avg }

    @Test
    fun `off writes nothing at all, and the first tick after it leaves out what tells of the pause`() = runBlocking {
        val jvm = CountingJvm()
        val sampler = sampler(jvm = jvm)
        on = false
        sampler.tick()
        assertNull(store.processId(identity), "no process row")

        on = true
        jvm.collections = 40
        refusals = 7
        now += INTERVAL
        sampler.tick()
        val first = rows()
        assertTrue(first.any { it.metric == "mem.heap_used" } && first.any { it.metric == "import.running" }, "$first")
        assertEquals(emptySet(), first.map { it.metric }.toSet() intersect OVER_AN_INTERVAL, "nothing since the process started")

        jvm.collections = 43
        refusals = 9
        now += INTERVAL
        sampler.tick()
        assertEquals(listOf(3.0), figures("jvm.gc_count"))
        assertEquals(listOf(30.0), figures("jvm.gc_time_ms"))
        assertEquals(listOf(2.0), figures("import.refusals"))
        assertEquals(1, figures("jvm.cpu_ratio").size)
        assertEquals(1, figures("mem.old_gen_peak").size)

        on = false
        val written = rows()
        val lastSeen = store.processView(assertNotNull(store.processId(identity))).lastSeen
        jvm.collections = 90
        refusals = 20
        repeat(3) {
            now += INTERVAL
            sampler.tick()
        }
        assertEquals(written, rows())
        assertEquals(lastSeen, store.processView(assertNotNull(store.processId(identity))).lastSeen, "last_seen is not stamped")

        on = true
        now += INTERVAL
        sampler.tick()
        now += INTERVAL
        jvm.collections = 91
        refusals = 21
        sampler.tick()
        assertEquals(listOf(3.0, 1.0), figures("jvm.gc_count"), "nothing of the pause, nor of the tick that ended it")
        assertEquals(listOf(2.0, 1.0), figures("import.refusals"))
    }

    @Test
    fun `a collector that fails on the first tick after a pause does not report the pause on the next one`() = runBlocking {
        val collector = PressureCollector(imports = { ImportPressure(1, 2, 1, 2, 0, 4, refusals) })
        var fails = false
        val sampler = sampler(
            extra = listOf(
                ProcessCollector("pressure", commit = collector::commit) {
                    check(!fails) { "kaboom" }
                    collector.collect()
                },
            ),
        )
        sampler.tick()
        on = false
        now += INTERVAL
        sampler.tick()

        on = true
        fails = true
        refusals = 50
        now += INTERVAL
        sampler.tick()
        fails = false
        now += INTERVAL
        sampler.tick()
        assertEquals(listOf(0.0), figures("import.refusals"), "only the tick before the pause")

        refusals = 52
        now += INTERVAL
        sampler.tick()
        assertEquals(listOf(0.0, 2.0), figures("import.refusals"))
    }

    @Test
    fun `a first tick after a pause that cannot be stored does not leave the pause to the next one`() = runBlocking {
        // A metric whose name Postgres refuses (a NUL byte): the tick that carries it fails its whole insert.
        val poison = MetricDef("poison\u0000", MetricKind.GAUGE, MetricUnit.COUNT, MetricGroup.JVM)
        var poisoned = false
        val refused = ProcessCollector("poison") { if (poisoned) listOf(Reading(poison, 1.0)) else emptyList() }
        val sampler = sampler(extra = listOf(refused, pressure()))
        sampler.tick()
        on = false
        now += INTERVAL
        sampler.tick()

        on = true
        poisoned = true
        refusals = 50
        now += INTERVAL
        sampler.tick()
        poisoned = false
        refusals = 53
        now += INTERVAL
        sampler.tick()

        assertEquals(listOf(0.0, 3.0), figures("import.refusals"), "what came after the pause, and nothing of it")
    }

    @Test
    fun `turning it off during a tick lets that tick finish`() = runBlocking {
        val sampler = sampler(
            extra = listOf(
                ProcessCollector("switches off") {
                    on = false
                    emptyList()
                },
                pressure(),
            ),
        )
        sampler.tick()
        assertEquals(listOf(0.0), figures("import.refusals"))
    }

    @Test
    fun `a switch that cannot be read skips the tick, warns once and loses no interval`() = runBlocking {
        var unreadable = false
        val sampler = sampler(collecting = { check(!unreadable) { "no database" }; true })
        refusals = 2
        sampler.tick()

        val log = LogCapture(TelemetrySampler::class.java.name)
        try {
            unreadable = true
            val written = rows()
            repeat(2) {
                refusals += 1
                now += INTERVAL
                sampler.tick()
            }
            assertEquals(written, rows())
            unreadable = false
            now += INTERVAL
            sampler.tick()
        } finally {
            log.detach()
        }
        assertEquals(listOf(2.0, 2.0), figures("import.refusals"), "both intervals of the failed reads")
        val warnings = log.events.filter { it.level.toString() == "WARN" }
        assertEquals(1, warnings.size, "$warnings")
        assertTrue("switch" in warnings.single().formattedMessage)
        assertTrue(log.events.any { it.formattedMessage == "Telemetry collector switch recovered" })
    }

    @Test
    fun `an unreadable switch does not end the loop`() = runBlocking {
        val asked = AtomicInteger()
        // A clock one millisecond before a boundary: the loop's next tick is one millisecond away.
        val sampler = sampler(
            collecting = { check(asked.incrementAndGet() > 3) { "no database" }; true },
            clock = { hourFloor(now) + INTERVAL - 1 },
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            sampler.start(scope, firstTickDelayMillis = 0)
            withTimeout(20.seconds) { while (rows().isEmpty()) delay(20) }
            assertTrue(assertNotNull(sampler.loop).isActive)
        } finally {
            scope.cancel()
            sampler.loop?.join()
        }
    }

    @Test
    fun `off, on and off again over one running application, and nothing of a pause is counted`() = testApplication {
        val own = TelemetryStore(AppSwitchDatabase.database)
        wipeTelemetry(own)
        val switches = AppSwitchService(AppSwitchDatabase.database)
        switches.set(AppSwitch.TELEMETRY, false, null)
        configureApp("postgres.jdbcUrl" to AppSwitchDatabase.jdbcUrl, "postgres.r2dbcUrl" to AppSwitchDatabase.r2dbcUrl)
        storedSwitches()
        application {
            attributes.put(
                TelemetryOverridesKey,
                TelemetryOverrides(clock = { now }, identity = identity, firstTickDelayMillis = Long.MAX_VALUE / 4),
            )
            routing { get(ROUTE) { call.respondText("ok") } }
        }
        startApplication()
        val sampler = application.attributes[TelemetrySamplerKey]

        suspend fun requests(count: Int) = repeat(count) { assertEquals(HttpStatusCode.OK, client.get(ROUTE).status) }
        suspend fun tickLater(intervals: Int = 1): List<SampleRow> {
            now += intervals * INTERVAL
            sampler.tick()
            return rows(own).filter { it.ts == now - now % INTERVAL }
        }
        fun List<SampleRow>.counted() = singleOrNull { it.metric == "http.count" && it.label == "*" }?.avg

        requests(3)
        tickLater()
        assertNull(own.processId(identity), "off since the start: no process row")

        switches.set(AppSwitch.TELEMETRY, true, null)
        val resumed = tickLater()
        assertTrue(resumed.any { it.metric == "mem.heap_used" }, "it samples from the next tick on")
        assertEquals(emptySet(), resumed.map { it.metric }.toSet() intersect OVER_AN_INTERVAL)

        requests(1)
        val second = tickLater()
        assertEquals(1.0, second.counted(), "the three requests of the pause are not there")
        assertTrue(second.any { it.metric == "import.refusals" } && second.any { it.metric == "jvm.gc_count" }, "$second")

        switches.set(AppSwitch.TELEMETRY, false, null)
        val written = rows(own)
        val lastSeen = own.processView(assertNotNull(own.processId(identity))).lastSeen
        requests(5)
        assertEquals(emptyList(), tickLater(3))
        assertEquals(written, rows(own))
        assertEquals(lastSeen, own.processView(assertNotNull(own.processId(identity))).lastSeen)

        switches.set(AppSwitch.TELEMETRY, true, null)
        assertNull(tickLater().counted())
        requests(2)
        assertEquals(2.0, tickLater().counted())

        // The answer of the read API follows the stored switch.
        val email = uniqueEmail("telemetry-switch")
        UserService(AppSwitchDatabase.database).create(
            User(name = "Ada", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN),
        )
        val admin = authedClient(email, "pw")
        suspend fun enabled() = admin.get("/api/v1/telemetry/current").body<TelemetryCurrent>().telemetryEnabled
        assertTrue(enabled())
        assertEquals(HttpStatusCode.NoContent, admin.putJson("/api/v1/switches/TELEMETRY", AppSwitchRequest(false)).status)
        assertFalse(enabled())
        val changedAt = assertNotNull(switches.states().single { it.name == AppSwitch.TELEMETRY }.updatedAt)
        assertEquals(AppSwitchNow(on = false, changedAt = changedAt), switches.current(AppSwitch.TELEMETRY))
    }
}
