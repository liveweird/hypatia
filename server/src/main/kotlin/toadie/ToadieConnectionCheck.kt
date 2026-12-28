package ch.nokillswit.toadie

import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.infra.catchingFailures
import io.ktor.util.AttributeKey
import kotlinx.coroutines.sync.Mutex
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.slf4j.LoggerFactory

val ToadieConnectionCheckKey = AttributeKey<ToadieConnectionCheck>("ToadieConnectionCheck")

private val logger = LoggerFactory.getLogger(ToadieConnectionCheck::class.java)

/** Each test is a request to Toadie that the pause between readings does not count, so there are only so many a minute. */
internal const val TOADIE_TESTS_A_MINUTE = 10
private const val TEST_WINDOW_MILLIS = 60_000L
private const val BUSY_RETRY_SECONDS = 5
private const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_SECOND = 1_000L

/** What a test found, and what the audit trail is told of where it called: the [host] alone. */
class ToadieTested(val result: ToadieConnectionTestResponse, val host: String, val storedAddress: Boolean)

/**
 * "Test connection": asks a Toadie for its revision once, with the client, the limits and the judgement of the host that a reading
 * has, and saves nothing. In an instance one runs at a time, and [TOADIE_TESTS_A_MINUTE] at most in a minute.
 */
class ToadieConnectionCheck(
    private val connections: ToadieConnectionService,
    private val source: (ToadieConnection) -> ToadieSource,
    private val now: () -> Long = { System.nanoTime() / NANOS_PER_MILLI },
) {
    private val running = Mutex()

    /** When the tests of the last minute began, the oldest first. Under [running]. */
    private val recent = ArrayDeque<Long>()

    suspend fun test(request: ToadieConnectionTestRequest): ToadieTested {
        val target = connections.target(request)
        if (!running.tryLock()) {
            throw TooManyRequestsException("A connection test of Toadie is running; try again shortly", BUSY_RETRY_SECONDS)
        }
        return try {
            countTest()
            ToadieTested(ask(target.connection), target.connection.baseUrl.toHttpUrl().host, target.storedAddress)
        } finally {
            running.unlock()
        }
    }

    /** Under [running]. */
    private fun countTest() {
        val at = now()
        while (recent.firstOrNull()?.let { it <= at - TEST_WINDOW_MILLIS } == true) recent.removeFirst()
        if (recent.size >= TOADIE_TESTS_A_MINUTE) {
            val seconds = ((recent.first() + TEST_WINDOW_MILLIS - at + MILLIS_PER_SECOND - 1) / MILLIS_PER_SECOND).toInt()
            throw TooManyRequestsException("Toadie was tested often a moment ago; try again in $seconds s", seconds)
        }
        recent.addLast(at)
    }

    private suspend fun ask(connection: ToadieConnection): ToadieConnectionTestResponse = catchingFailures({
        source(connection).revision()
        ToadieConnectionTestResponse(ok = true, problem = null)
    }) { failure ->
        if (failure !is ToadieReadException) {
            // The class only: a message could hold the address.
            logger.error("A connection test of Toadie failed ({})", failure.javaClass.name)
        }
        val problem = (failure as? ToadieReadException)?.problem ?: ToadieProblem.INTERNAL_FAILURE
        ToadieConnectionTestResponse(ok = false, problem = problem)
    }
}
