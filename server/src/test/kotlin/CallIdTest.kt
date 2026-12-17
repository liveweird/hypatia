package ch.nokillswit

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.auth.LoginRequest
import ch.nokillswit.plugins.isPlainCallId
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.slf4j.LoggerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The call id (`X-Request-Id`, `.claude/docs/observability.md`) is in the MDC of every log line of a request, audit events included,
 * and an id that came from a client is only used when it is a plain token: anything else is replaced, never an error.
 */
class CallIdTest {
    private val probeLog = LoggerFactory.getLogger("ch.nokillswit.CallIdProbe")
    private val ids = Regex("[A-Za-z0-9._-]{1,64}")

    /** A route of the test that logs before a suspension, after one on another dispatcher, and from within a transaction. */
    private fun ApplicationTestBuilder.probeRoute() {
        routing {
            get("/test/call-id") {
                probeLog.info("probe-before")
                withContext(Dispatchers.Default) { delay(5) }
                probeLog.info("probe-after-suspension")
                suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("SELECT 1").long()
                    probeLog.info("probe-in-transaction")
                }
                call.respondText("ok")
            }
        }
    }

    private suspend fun HttpClient.probe(id: String? = null): HttpResponse =
        get("/test/call-id") { id?.let { header(HttpHeaders.XRequestId, it) } }

    private fun LogCapture.mdcOf(message: String): Map<String, String> =
        events.single { it.message == message }.mdcPropertyMap

    @Test
    fun `a client's id is in the MDC of every line of its request, after a suspension and inside a transaction`() = testApplication {
        probeRoute()
        usePostgresTestcontainer()
        val capture = LogCapture("ch.nokillswit.CallIdProbe")
        try {
            val id = "client-${UUID.randomUUID()}".take(40)
            val response = jsonClient().probe(id)
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(id, response.headers[HttpHeaders.XRequestId])
            for (line in listOf("probe-before", "probe-after-suspension", "probe-in-transaction")) {
                assertEquals(id, capture.mdcOf(line)["callId"], line)
            }
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `an id that is no plain token is replaced, not refused, and reaches no log line`() = testApplication {
        probeRoute()
        usePostgresTestcontainer()
        val client = jsonClient()
        val refused = listOf(
            "x".repeat(65),
            "has space",
            "line\u2028break",
            "bidi\u202eid",
            "zero\u200bwidth",
            "caf\u00e9",
            "\u0661\u0662\u0663",
            "a/b",
        )
        for (id in refused) {
            val capture = LogCapture("ch.nokillswit.CallIdProbe")
            try {
                val response = client.probe(id)
                assertEquals(HttpStatusCode.OK, response.status, id.take(8))
                val given = assertNotNull(response.headers[HttpHeaders.XRequestId], "a replacement is sent: ${id.take(8)}")
                assertNotEquals(id, given)
                assertTrue(ids.matches(given), "the replacement is a plain token")
                assertEquals(given, capture.mdcOf("probe-in-transaction")["callId"])
                for (event in capture.events) assertFalse(event.mdcPropertyMap.values.any { it == id }, "the refused id is in a line")
            } finally {
                capture.detach()
            }
        }
    }

    @Test
    fun `no control character, line break, space or oversized id is a plain call id`() {
        for (id in listOf("", "x".repeat(65), "a\nb", "a\rb", "a\u0000b", "a\u0007b", "a\u007Fb", "a\tb", "a b", "a\u0085b", "a\u2029b")) {
            assertFalse(isPlainCallId(id), id.take(8).replace(Regex("\\p{Cntrl}"), "?"))
        }
        for (id in listOf("a", "x".repeat(64), "9f1c0a2e-33d1-4c3e-9a6b-1d4b5a0c7e11", "0af7651916cd43dd8448eb211c80319c", "a_b.c-D")) {
            assertTrue(isPlainCallId(id), id)
        }
    }

    @Test
    fun `a request without an id gets its own, which differs from the next request's`() = testApplication {
        probeRoute()
        usePostgresTestcontainer()
        val client = jsonClient()
        val first = assertNotNull(client.probe().headers[HttpHeaders.XRequestId])
        val second = assertNotNull(client.probe().headers[HttpHeaders.XRequestId])
        assertTrue(ids.matches(first))
        assertNotEquals(first, second)
    }

    @Test
    fun `an audit event of a request carries the call id`() = testApplication {
        usePostgresTestcontainer()
        val email = uniqueEmail("callid-audit")
        TestUsers.seed(email = email, password = "right-pw")
        val id = "audit-${UUID.randomUUID()}".take(40)
        withAuditCapture { capture ->
            val response = jsonClient().post("/api/v1/login") {
                header(HttpHeaders.XRequestId, id)
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(LoginRequest(email, "wrong-pw")))
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            val event = capture.awaitEvent { it.message == "login.failure" && it.hasKeyValue("email", email) }
            assertNotNull(event, "expected a login.failure audit event for $email")
            assertEquals(id, event.mdcPropertyMap["callId"])
        }
    }

    @Test
    fun `the plugin that carries the id adds no access line, so no query string is logged`() = testApplication {
        probeRoute()
        usePostgresTestcontainer()
        val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            val response = jsonClient().get("/test/call-id?q=search-text-that-must-stay-out")
            assertEquals(HttpStatusCode.OK, response.status)
            assertFalse(everything.text().contains("search-text-that-must-stay-out"))
            assertFalse(everything.events.any { it.formattedMessage.contains("/test/call-id") }, "a request line was logged")
        } finally {
            everything.detach()
        }
    }

    @Test
    fun `no call id is left on the threads of the pools a request used`() = testApplication {
        probeRoute()
        usePostgresTestcontainer()
        val client = jsonClient()
        val capture = LogCapture("ch.nokillswit.CallIdProbe")
        try {
            repeat(20) { assertEquals(HttpStatusCode.OK, client.probe("pooled-$it").status) }
            // Many tasks, so that every thread of each pool takes some: a thread that kept an id would log it.
            for (pool in listOf(Dispatchers.Default, Dispatchers.IO)) {
                coroutineScope {
                    (1..200).map { n -> async(pool) { delay(1); probeLog.info("pool-$n") } }.awaitAll()
                }
            }
            val pooled = capture.events.filter { it.message.startsWith("pool-") }
            assertEquals(400, pooled.size)
            assertEquals(emptyList(), pooled.filter { "callId" in it.mdcPropertyMap })
        } finally {
            capture.detach()
        }
    }

    @Test
    fun `an error answer carries the call id too`() = testApplication {
        usePostgresTestcontainer()
        val client = jsonClient()
        val given = client.get("/api/v1/databases") { header(HttpHeaders.XRequestId, "unauthorised-1") }
        assertEquals(HttpStatusCode.Unauthorized, given.status)
        assertEquals("unauthorised-1", given.headers[HttpHeaders.XRequestId])
        val generated = client.get("/api/v1/databases")
        assertEquals(HttpStatusCode.Unauthorized, generated.status)
        assertTrue(ids.matches(assertNotNull(generated.headers[HttpHeaders.XRequestId])))
    }

    @Test
    fun `an application that runs leaves System out and err as they were`() = testApplication {
        // Ktor's CallLogging switches Jansi on for both streams of the whole process unless its colours are off.
        val out = System.out
        val err = System.err
        probeRoute()
        usePostgresTestcontainer()
        assertEquals(HttpStatusCode.OK, jsonClient().probe().status)
        assertSame(out, System.out)
        assertSame(err, System.err)
    }

    @Test
    fun `a line outside any request has no call id`() = testApplication {
        usePostgresTestcontainer()
        val capture = LogCapture("ch.nokillswit.CallIdProbe")
        try {
            probeLog.info("outside")
            assertEquals(null, capture.mdcOf("outside")["callId"])
            // And the request before it did not leave its id on the thread.
            assertEquals(HttpStatusCode.OK, jsonClient().get("/healthz").status)
            probeLog.info("outside-again")
            assertEquals(null, capture.mdcOf("outside-again")["callId"])
        } finally {
            capture.detach()
        }
    }
}
