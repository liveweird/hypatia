package ch.nokillswit

import ch.nokillswit.switches.AppSwitch
import ch.nokillswit.telemetry.ProcessIdentity
import ch.nokillswit.telemetry.TelemetryOverrides
import ch.nokillswit.telemetry.TelemetryOverridesKey
import ch.nokillswit.telemetry.TelemetrySampler
import ch.nokillswit.telemetry.TelemetrySamplerKey
import io.ktor.server.application.Application
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The sampler's lifecycle (`telemetry/Telemetry.kt`): the application always starts the sampler. With telemetry switched on, its
 * first tick (made immediate here) registers the process and its samples land; switched off (the suite default) it writes nothing.
 * Once the application stops, the sampling loop is completed, not left running against a disposed pool.
 */
class TelemetryLifecycleTest {
    private val store = telemetryStore()

    @BeforeTest
    fun emptyTelemetry() = runBlocking { wipeTelemetry(store) }

    /**
     * Boots one application; [overridden] pins a unique identity (the process row is then findable by it), otherwise the sampler
     * detects its own, as in production. Returns the sampler the application ran, after the application has stopped.
     */
    private fun boot(enabled: Boolean, overridden: Boolean = true): TelemetrySampler = runBlocking {
        val identity = if (overridden) testIdentity() else ProcessIdentity.detect()
        lateinit var sampler: TelemetrySampler
        lateinit var app: Application
        val asked = CompletableDeferred<Unit>()
        testApplication {
            configureApp()
            switchGate { switch ->
                if (switch == AppSwitch.TELEMETRY) asked.complete(Unit)
                enabled
            }
            application {
                app = this
                attributes.put(
                    TelemetryOverridesKey,
                    TelemetryOverrides(identity = identity.takeIf { overridden }, firstTickDelayMillis = 0),
                )
            }
            startApplication()
            sampler = assertNotNull(app.attributes.getOrNull(TelemetrySamplerKey), "the sampler is published once started")
            if (enabled) {
                val pid = awaitFirstTick { store.processId(identity) }
                val sample = awaitFirstTick { store.samples(pid, metric = "mem.heap_used").firstOrNull() }
                assertEquals("mem.heap_used", sample.metric, "its samples land")
            } else {
                withTimeout(15.seconds) { asked.await() } // the loop's own tick
                sampler.tick()
                assertEquals(null, store.processId(identity), "telemetry off writes nothing, not even the process")
            }
            assertTrue(assertNotNull(sampler.loop).isActive, "the loop is running")
        }
        sampler
    }

    private suspend fun <T : Any> awaitFirstTick(read: suspend () -> T?): T {
        repeat(150) {
            read()?.let { return it }
            delay(100)
        }
        error("the sampler never wrote its first tick")
    }

    @Test
    fun `an enabled application samples itself`() {
        boot(enabled = true)
    }

    @Test
    fun `without an identity override the stored process is the detected one`() {
        boot(enabled = true, overridden = false) // awaits the row under ProcessIdentity.detect()
        val detected = ProcessIdentity.detect()
        val pid = assertNotNull(runBlocking { store.processId(detected) }, "registered under its detected identity")
        val row = runBlocking { store.processView(pid) }
        assertEquals(detected.instance, row.instance)
        assertEquals(detected.startedAt, row.startedAt)
    }

    @Test
    fun `the sampling loop is completed once the application has stopped`() {
        val sampler = boot(enabled = true)
        val loop = assertNotNull(sampler.loop)
        assertTrue(loop.isCompleted, "ApplicationStopping cancelled the loop and joined it")
        assertTrue(loop.isCancelled)
    }

    @Test
    fun `with telemetry off the sampler runs and writes nothing`() {
        boot(enabled = false)
    }
}
