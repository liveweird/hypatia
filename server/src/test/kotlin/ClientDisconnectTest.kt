package ch.nokillswit

import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.plugins.configureErrorHandling
import ch.nokillswit.plugins.configureHypatiaTelemetry
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import io.ktor.http.ContentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.EngineMain
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.util.cio.ChannelWriteException
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.instrumentation.ktor.v3_0.KtorServerTelemetry
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.netty.channel.Channel
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import kotlin.coroutines.cancellation.CancellationException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * A browser that leaves while the server is still answering (it navigates away from a page whose script or API call is on its
 * way) is no server error: `plugins/ErrorHandling.kt` logs one DEBUG line and tries no answer ([clientHasLeft]), where it used to log
 * an ERROR with a stack and attempt a 500 (or a 400) into the dead connection.
 *
 * Runs on the REAL Netty engine, because only it has a connection to lose: a raw socket asks, reads (or not) and closes, with an
 * RST (`SO_LINGER` 0, a crashed or reset tab) or a FIN (an orderly close). The routes wait until the engine has seen the connection
 * close before they fail or answer, so the order is observed, never slept for. The other half of the criterion matters as much: a
 * failure of OUR outbound side (a connector's socket, mail, SSO, the database) keeps its ERROR and 500 whether or not the client
 * is still there, and so does a Ktor channel exception while the client IS still connected.
 *
 * Observed on Ktor 3.6.2 / Netty (see the routes): an answer not yet begun when the client leaves fails with
 * `CancellationException("Response was cancelled")`, one cut mid-body with `ClosedByteChannelException` over
 * `ChannelWriteException` over `IOException("Broken pipe")` (RST) or `ClosedChannelException` (FIN).
 */
class ClientDisconnectTest {

    private class CollectingExporter : SpanExporter {
        val spans = CopyOnWriteArrayList<SpanData>()
        override fun export(spans: MutableCollection<SpanData>): CompletableResultCode {
            this.spans.addAll(spans)
            return CompletableResultCode.ofSuccess()
        }
        override fun flush(): CompletableResultCode = CompletableResultCode.ofSuccess()
        override fun shutdown(): CompletableResultCode = CompletableResultCode.ofSuccess()
    }

    /** What the routes fail with, so a test can say which failure it provokes. */
    private class Probe(val port: Int, val log: LogCapture, val spans: CopyOnWriteArrayList<SpanData>)

    private val pad = List(50) { "value-${UUID.randomUUID()}" }

    private val engineChannel = io.ktor.util.AttributeKey<Channel>("engineChannel")

    /**
     * How many calls have reached the application. A browser that closes before the server has read its request leaves no call at
     * all, so [leave] waits for this to move. A counter, not a latch: the other requests of a test pass the same place.
     */
    private val arrivals = AtomicInteger()

    /** Suspends until the engine has seen this call's connection close (the routes' call is a routing wrapper, so it is kept at Setup). */
    private suspend fun ApplicationCall.untilClientLeaves() {
        val channel = attributes[engineChannel]
        withTimeout(10_000) { while (channel.isActive) delay(10) }
    }

    private fun withServer(block: suspend (Probe) -> Unit) {
        val exporter = CollectingExporter()
        val sdk = OpenTelemetrySdk.builder()
            .setTracerProvider(SdkTracerProvider.builder().addSpanProcessor(SimpleSpanProcessor.create(exporter)).build())
            .build()
        val server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> = embeddedServer(Netty, port = 0) {
            install(KtorServerTelemetry) { configureHypatiaTelemetry(sdk) }
            configureErrorHandling()
            intercept(ApplicationCallPipeline.Setup) {
                call.attributes.put(engineChannel, (call as NettyApplicationCall).context.channel())
                arrivals.incrementAndGet()
            }
            // The application's own pair: a body of 200 bytes or more is compressed, and a compressed answer is the streamed
            // kind that fails with the engine's channel exceptions (a small plain one is swallowed by the engine).
            install(Compression)
            install(ContentNegotiation) { json() }
            routing {
                // The handler is still busy when the browser leaves; the answer then finds nobody.
                get("/answer-late") {
                    call.untilClientLeaves()
                    call.respond(pad)
                }
                // The answer is on its way when the browser leaves: 64 KiB chunks until the write fails.
                get("/answer-cut") {
                    call.respondOutputStream(ContentType.Application.OctetStream) {
                        // Nothing compresses it: all of it has to go through the connection, and no buffer holds that much.
                        val chunk = Random.nextBytes(CHUNK_BYTES)
                        repeat(CHUNKS) { write(chunk) }
                    }
                }
                // An outbound socket (OkHttp, JDBC, SMTP) breaks while the client is still there ...
                get("/outbound-io") { throw IOException("Broken pipe") }
                // ... or after the client has left as well.
                get("/outbound-io-late") {
                    call.untilClientLeaves()
                    throw IOException("Connection reset by peer")
                }
                // A failure of ours that has a failed write somewhere behind it.
                get("/wrapped-late") {
                    call.untilClientLeaves()
                    val write = ChannelWriteException("Cannot write to channel", IOException("Broken pipe"))
                    throw IllegalStateException("the export failed", write)
                }
                // An outbound deadline (withTimeout) expiring after the client left: a CancellationException of our coroutines.
                get("/outbound-timeout-late") {
                    call.untilClientLeaves()
                    withTimeout(1) { delay(60_000) }
                }
                // The engine's own exception types, but the connection is alive: not a browser that left.
                get("/channel-write-open") { throw ChannelWriteException("Cannot write to channel", IOException("Broken pipe")) }
                get("/cancellation-open") { throw CancellationException("Response was cancelled") }
            }
        }
        val appLogger = LoggerFactory.getLogger("io.ktor.server.Application") as Logger
        val originalLevel = appLogger.level
        appLogger.level = Level.DEBUG
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            server.start(wait = false)
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            runBlocking { block(Probe(port, log, exporter.spans)) }
        } finally {
            log.detach()
            appLogger.level = originalLevel
            server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
            sdk.shutdown()
        }
    }

    /**
     * Asks for [path] over a raw socket, optionally reads the first bytes of the answer, then closes: with an RST or a FIN. It closes
     * only once the server has taken the request up: a connection reset before the server read it is no request, and no handler runs.
     */
    private fun leave(port: Int, path: String, rst: Boolean, readFirst: Boolean) {
        val seen = arrivals.get()
        Socket().use { socket ->
            // A small receive window: the server's write buffer fills after kilobytes, not after the whole answer.
            socket.receiveBufferSize = SMALL_WINDOW
            socket.soTimeout = 10_000
            socket.connect(InetSocketAddress("127.0.0.1", port))
            socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: x\r\nAccept-Encoding: gzip\r\n\r\n".toByteArray())
            socket.getOutputStream().flush()
            val deadline = System.nanoTime() + ARRIVAL_WAIT_NANOS
            while (arrivals.get() <= seen) {
                check(System.nanoTime() < deadline) { "the server never saw $path" }
                Thread.sleep(5)
            }
            if (readFirst) socket.getInputStream().read(ByteArray(FIRST_BYTES))
            if (rst) socket.setSoLinger(true, 0)
        }
    }

    private fun ILoggingEvent.isClientLeftLine(path: String) =
        level == Level.DEBUG && formattedMessage.startsWith("Connection closed") && path in formattedMessage

    private fun ILoggingEvent.isFailureLine() = level == Level.ERROR && formattedMessage.startsWith("Unhandled exception while processing")

    private suspend fun Probe.awaitClientLeftLine(path: String): ILoggingEvent {
        val line = log.awaitEvent { it.isClientLeftLine(path) }
        return assertNotNull(line, "the DEBUG line for $path: ${log.events.map { it.formattedMessage }}")
    }

    /** The trace of a call nobody was left to answer reports no 500 (the exception event the instrumentation records itself stays). */
    private suspend fun Probe.assertNoServerErrorStatus(path: String) {
        val span = withTimeoutOrNull(5_000) {
            var found: SpanData? = null
            while (found == null) {
                found = spans.firstOrNull { path in it.name }
                if (found == null) delay(25)
            }
            found
        }
        assertNotNull(span, "the server span of $path: ${spans.map { it.name }}")
        assertTrue(span.attributes.get(AttributeKey.longKey("http.response.status_code")) != 500L, "no 500 on the span of $path")
    }

    private fun Probe.assertQuiet(path: String) {
        val loud = log.events.filter { it.level.isGreaterOrEqual(Level.WARN) && path in it.formattedMessage }
        assertEquals(emptyList(), loud.map { it.formattedMessage })
        assertEquals(emptyList(), log.events.filter { it.isFailureLine() }.map { it.formattedMessage }, "no ERROR for a client that left")
    }

    @Test
    fun `an answer that had not begun when the browser left is a DEBUG line, not an error`() {
        for (rst in listOf(true, false)) {
            withServer { probe ->
                leave(probe.port, "/answer-late", rst = rst, readFirst = false)
                val line = probe.awaitClientLeftLine("/answer-late")
                assertEquals(listOf("CancellationException", "GET", "/answer-late"), line.argumentArray.map { it.toString() })
                probe.assertQuiet("/answer-late")
                probe.assertNoServerErrorStatus("/answer-late")
            }
        }
    }

    @Test
    fun `an answer cut off mid-body by a browser that left is a DEBUG line, not an error`() {
        for (rst in listOf(true, false)) {
            withServer { probe ->
                leave(probe.port, "/answer-cut", rst = rst, readFirst = true)
                val line = probe.awaitClientLeftLine("/answer-cut")
                assertEquals(listOf("ClosedByteChannelException", "GET", "/answer-cut"), line.argumentArray.map { it.toString() })
                probe.assertQuiet("/answer-cut")
                probe.assertNoServerErrorStatus("/answer-cut")
            }
        }
    }

    @Test
    fun `an outbound failure with the client still connected keeps its ERROR and its 500`() {
        withServer { probe ->
            for (path in listOf("/outbound-io", "/channel-write-open", "/cancellation-open")) {
                val response = HttpClient.newHttpClient().use { http ->
                    http.send(
                        HttpRequest.newBuilder(URI("http://127.0.0.1:${probe.port}$path")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(),
                    )
                }
                assertEquals(500, response.statusCode(), path)
                assertEquals("An unexpected error occurred", Json.decodeFromString<ProblemDetail>(response.body()).detail, path)
                assertNotNull(probe.log.awaitEvent { it.isFailureLine() && it.formattedMessage.endsWith(path) }, "ERROR line for $path")
            }
        }
    }

    @Test
    fun `an outbound failure after the browser left keeps its ERROR`() {
        for (path in listOf("/outbound-io-late", "/wrapped-late", "/outbound-timeout-late")) {
            withServer { probe ->
                leave(probe.port, path, rst = true, readFirst = false)
                val line = probe.log.awaitEvent { it.isFailureLine() && it.formattedMessage.endsWith(path) }
                assertNotNull(line, "ERROR line for $path: ${probe.log.events.map { it.formattedMessage }}")
                assertTrue(line.throwableProxy != null, "the stack trace of the real failure is kept")
                val quiet = probe.log.events.filter { it.formattedMessage.startsWith("Connection closed") }
                assertEquals(emptyList(), quiet.map { it.formattedMessage }, "not mistaken for a browser that left")
            }
        }
    }

    @Test
    fun `a script download the browser abandons leaves no error in the production-booted application`() {
        val assets = Files.createTempDirectory("hypatia-static")
        val script = assets.resolve("assets/app.js")
        Files.createDirectories(script.parent)
        Files.write(assets.resolve("index.html"), "<html></html>".toByteArray())
        Files.write(script, ByteArray(SCRIPT_MIB * 1024 * 1024) { 'a'.code.toByte() })
        val server = EngineMain.createServer(
            arrayOf(
                "-port=0",
                "-P:ktor.development=false",
                "-P:postgres.jdbcUrl=${PostgresTestSupport.jdbcUrl}",
                "-P:postgres.r2dbcUrl=${PostgresTestSupport.r2dbcUrl}",
                "-P:postgres.user=${PostgresTestSupport.user}",
                "-P:postgres.password=${PostgresTestSupport.password}",
                "-P:security.csrf.enabled=false",
                "-P:bootstrap.adminInitialPassword=rotated-${UUID.randomUUID()}",
                "-P:jwt.secret=strong-${UUID.randomUUID()}",
                "-P:security.encryption.key=${strongEncryptionKey()}",
                "-P:mail.transport=disabled",
                "-P:http.behindProxy=true",
                "-P:web.staticDir=${assets.toAbsolutePath()}",
            ),
        )
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        val appLogger = LoggerFactory.getLogger(server.application.logName) as Logger
        val originalLevel = appLogger.level
        appLogger.level = Level.DEBUG
        try {
            server.start(wait = false)
            val port = runBlocking { server.engine.resolvedConnectors().first().port }
            // Production mode: HSTS and the HTTPS redirect are installed; the proxy header marks the request secure.
            Socket().use { socket ->
                socket.receiveBufferSize = SMALL_WINDOW
                socket.connect(InetSocketAddress("127.0.0.1", port))
                socket.getOutputStream().write(
                    "GET /assets/app.js HTTP/1.1\r\nHost: x\r\nX-Forwarded-Proto: https\r\n\r\n".toByteArray(),
                )
                socket.getOutputStream().flush()
                socket.getInputStream().read(ByteArray(FIRST_BYTES))
                socket.setSoLinger(true, 0)
            }
            val line = runBlocking {
                log.awaitEvent { it.isClientLeftLine("/assets/app.js") }
            }
            assertNotNull(line, "the DEBUG line: ${log.events.map { it.formattedMessage }}")
            val errors = log.events.filter { it.level == Level.ERROR && it.loggerName == server.application.logName }
            assertEquals(emptyList(), errors.map { it.formattedMessage }, "a script the browser abandoned is no application error")
        } finally {
            log.detach()
            appLogger.level = originalLevel
            server.stop(gracePeriodMillis = 100, timeoutMillis = 1_000)
            runBlocking { TestSeedState.restoreSeedAccounts() }
            assets.toFile().deleteRecursively()
        }
    }

    private val Application.logName: String get() = environment.log.name

    private companion object {
        const val CHUNK_BYTES = 64 * 1024
        const val CHUNKS = 4096
        const val SMALL_WINDOW = 4096
        const val FIRST_BYTES = 1000
        const val SCRIPT_MIB = 48
        const val ARRIVAL_WAIT_NANOS = 10_000_000_000L
    }
}
