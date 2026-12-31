package ch.nokillswit.integration

import io.ktor.util.AttributeKey
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The encoded size one tool result may have; a larger one is refused with `RESULT_TOO_LARGE` instead of being buffered whole. */
internal const val MAX_RESPONSE_BYTES = 4 * 1024 * 1024

/** Authentication (and a read tool's own work) must finish within this. */
internal const val EXECUTION_TIMEOUT_MILLIS = 5_000L
private const val MAX_CONCURRENT_REQUESTS = 4

/** Of those, the most one key holds: never all of them. */
private const val MAX_CONCURRENT_REQUESTS_PER_KEY = 2

/** How long a request waits for its turn before it answers that the server is busy. */
private val ADMISSION_PATIENCE = 5.seconds
internal const val CLIENT_REQUESTS_PER_MINUTE = 120
private const val CLIENT_BUCKET_CAPACITY = 1_024
private const val WINDOW_MILLIS = 60_000L
private const val MILLIS_PER_SECOND = 1_000L

/**
 * A per-client fixed-window allowance: [unitsPerWindow] units a minute per client, in a map bounded to [capacity] clients (the
 * least recently used is evicted). The clock going backwards restarts the window. Only authenticated clients ever become keys
 * (the caller's rule), so the map is bounded by the keys that exist and by [capacity].
 */
internal class ClientBudget(
    private val nowMillis: () -> Long,
    private val unitsPerWindow: Int,
    private val capacity: Int,
) {
    private val windows = LinkedHashMap<UInt, Window>(16, 0.75f, true)

    private data class Window(var startedAt: Long, var used: Int)

    /** Spends one unit of [clientId]'s current window, or answers false (nothing spent) when the window is used up. */
    @Synchronized
    fun take(clientId: UInt): Boolean {
        val now = nowMillis()
        val window = windows[clientId]
        if (window == null) {
            if (windows.size >= capacity) {
                val eldest = windows.entries.iterator()
                if (eldest.hasNext()) {
                    eldest.next()
                    eldest.remove()
                }
            }
            windows[clientId] = Window(now, 1)
            return true
        }
        if (now - window.startedAt >= WINDOW_MILLIS || now < window.startedAt) {
            window.startedAt = now
            window.used = 1
            return true
        }
        if (window.used >= unitsPerWindow) return false
        window.used += 1
        return true
    }

    /** Whole seconds (1..60) until [clientId]'s current window reopens — the `Retry-After` of a refusal. */
    @Synchronized
    fun retryAfterSeconds(clientId: UInt): Int {
        val window = windows[clientId] ?: return 1
        val remainingMillis = window.startedAt + WINDOW_MILLIS - nowMillis()
        val seconds = ((remainingMillis + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
        return seconds.coerceIn(1, (WINDOW_MILLIS / MILLIS_PER_SECOND).toInt())
    }

    @Synchronized
    fun count(): Int = windows.size
}

/**
 * What the integration API's limits hold at this moment, for the telemetry panel: the admission permits taken of [permits], and the
 * requests turned away since the process started ([refusals]: no turn in time or a client's allowance used up). Counts only.
 */
class IntegrationPressure(val inUse: Int, val permits: Int, val refusals: Long)

/** Published by `configureIntegration`, whether agent access is on or not: the telemetry sampler and its read API are the readers. */
val IntegrationPressureKey = AttributeKey<() -> IntegrationPressure>("IntegrationPressure")

/**
 * Bounded admission, shared fairly among the keys and taken after authentication ([FairAdmission]), and a bounded request allowance.
 * Only an authenticated client ever becomes a map key or waits.
 */
internal class IntegrationLimits(
    nowMillis: () -> Long = System::currentTimeMillis,
    private val concurrentRequests: Int = MAX_CONCURRENT_REQUESTS,
    requestsPerMinute: Int = CLIENT_REQUESTS_PER_MINUTE,
    bucketCapacity: Int = CLIENT_BUCKET_CAPACITY,
    patience: Duration = ADMISSION_PATIENCE,
) {
    private val admission = FairAdmission(concurrentRequests, MAX_CONCURRENT_REQUESTS_PER_KEY, patience)
    private val overAllowance = AtomicLong()
    private val requestWindows = ClientBudget(nowMillis, requestsPerMinute, bucketCapacity)

    /** Runs [block] when it is [clientId]'s turn; a `429` when that does not come in time. */
    suspend fun <T> admitted(clientId: UInt, block: suspend () -> T): T = admission.withPlace(clientId, block)

    fun allow(clientId: UInt): Boolean = requestWindows.take(clientId).also { if (!it) overAllowance.incrementAndGet() }

    fun pressure(): IntegrationPressure =
        IntegrationPressure(admission.inUse(), concurrentRequests, admission.refusals + overAllowance.get())

    /** Whole seconds (1..60) until [clientId]'s request window reopens — the `Retry-After` of a per-key refusal. */
    fun retryAfterSeconds(clientId: UInt): Int = requestWindows.retryAfterSeconds(clientId)

    internal fun bucketCount(): Int = requestWindows.count()
}

internal fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size
