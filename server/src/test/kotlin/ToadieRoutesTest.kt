package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieReadingState
import ch.nokillswit.toadie.ToadieRefreshKey
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val TOADIE_PATH = "/api/v1/toadie"
private const val REFRESH_PATH = "/api/v1/toadie/refresh"
private const val SERVER_ADDRESS = "http://127.0.0.1:1"
private const val SERVER_KEY = "toadie-test-key-not-a-secret"

/** A Toadie on a loopback port with one blueprint and two services, as far as the real reader asks. */
private class LoopbackToadie : AutoCloseable {
    val authorizations = CopyOnWriteArrayList<String>()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/integration/graphql") { exchange ->
            authorizations += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val request = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
            val variables = request.getValue("variables").jsonObject
            fun page(field: String, items: List<String>) = """{"data":{"$field":{"items":[${items.joinToString()}],""" +
                """"page":${variables.getValue("page").jsonPrimitive.int},""" +
                """"pageSize":${variables.getValue("pageSize").jsonPrimitive.int},"total":${items.size},"revision":"7"}}}"""
            fun service(id: Int, identifier: String) =
                """{"id":"$id","blueprint":"service","identifier":"$identifier","title":"$identifier","team":null,"relations":{}}"""
            val answer = when (request.getValue("operationName").jsonPrimitive.content) {
                "HypatiaToadieBlueprints" -> page("blueprints", listOf("""{"identifier":"service","relations":{}}"""))
                "HypatiaToadieEntities" -> page("entities", listOf(service(1, "checkout"), service(2, "orders")))
                else -> """{"data":{"blueprints":{"revision":"7"}}}"""
            }.encodeToByteArray()
            exchange.sendResponseHeaders(200, answer.size.toLong())
            exchange.responseBody.use { it.write(answer) }
        }
        start()
    }
    val base = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)
}

/** `GET /api/v1/toadie` and `POST /api/v1/toadie/refresh`, and the wiring behind them. */
class ToadieRoutesTest {
    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    /** An application that reads Toadie, over a database of its own. */
    private suspend fun ApplicationTestBuilder.readingToadie(
        source: OneServiceToadie?,
        refreshSeconds: Int = 0,
        address: String = SERVER_ADDRESS,
    ) {
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
            "toadie.enabled" to "true",
            "toadie.baseUrl" to address,
            "toadie.apiKey" to SERVER_KEY,
            "toadie.refreshSeconds" to "$refreshSeconds",
        )
        if (source != null) application { attributes.put(ToadieSourceKey, source) }
        startApplication()
    }

    private suspend fun ApplicationTestBuilder.seedAdmin(): HttpClient = authedClient("admin@hypatia.local", "changeme")

    private suspend fun ApplicationTestBuilder.plainUser(): HttpClient {
        val email = uniqueEmail("toadie-user")
        UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.USER, language = "en"),
        )
        return authedClient(email, "pw")
    }

    private suspend fun HttpClient.reading(): ToadieReadingState = get(TOADIE_PATH).body<ToadieSettings>().reading

    private suspend fun HttpClient.askWith(body: String): HttpResponse = post(REFRESH_PATH) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.awaitReading(done: (ToadieReadingState) -> Boolean): ToadieReadingState = withTimeout(20.seconds) {
        var state = reading()
        while (!done(state)) {
            delay(50.milliseconds)
            state = reading()
        }
        state
    }

    @Test
    fun `a deployment that does not read Toadie says so, has nothing of it and refuses a read now as not enabled`() = testApplication {
        configureApp()
        startApplication()
        val admin = catalogAdmin()
        val user = catalogUser()

        assertEquals(ToadieSettings(null, ToadieReadingState()), user.get(TOADIE_PATH).body())
        assertNull(application.attributes.getOrNull(ToadieRefreshKey))
        assertNull(application.attributes.getOrNull(ToadieScheduleKey))
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().post(REFRESH_PATH).status)
        assertEquals(HttpStatusCode.Forbidden, user.post(REFRESH_PATH).status)
        assertEquals(HttpStatusCode.Forbidden, user.askWith("{").status)
        val refused = admin.post(REFRESH_PATH)
        assertEquals(HttpStatusCode.ServiceUnavailable, refused.status, refused.bodyAsText())
    }

    @Test
    fun `every person sees the state of the reading, and only an administrator may ask for one`() = testApplication {
        val toadie = OneServiceToadie()
        readingToadie(toadie)
        val admin = seedAdmin()
        val user = plainUser()
        assertNotNull(application.attributes.getOrNull(ToadieRefreshKey))

        assertEquals(ToadieReadingState(enabled = true), user.reading())

        assertEquals(HttpStatusCode.Forbidden, user.askWith("{").status)
        assertEquals(HttpStatusCode.Forbidden, user.askWith("""{"accept":"TIMEOUT"}""").status)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().post(REFRESH_PATH).status)
        for (body in listOf("{", """{"accept":"TIMEOUT"}""", """{"accept":"SOMETHING"}""", """{"force":true}""")) {
            val response = admin.askWith(body)
            assertEquals(HttpStatusCode.BadRequest, response.status, "$body ${response.bodyAsText()}")
        }
        val notSaidToBeJson = admin.post(REFRESH_PATH) {
            setBody(TextContent("""{"accept":"SOURCE_IS_ANOTHER"}""", ContentType.Application.FormUrlEncoded))
        }
        assertTrue(notSaidToBeJson.status.value in listOf(400, 415), "${notSaidToBeJson.status}")
        assertEquals(HttpStatusCode.Conflict, admin.askWith("""{"accept":"SOURCE_IS_ANOTHER"}""").status, "nothing is held")
        assertEquals(0, toadie.reads.get())

        val gate = CompletableDeferred<Unit>()
        toadie.gate = gate
        withAuditCapture { capture ->
            val first = admin.post(REFRESH_PATH)
            assertEquals(HttpStatusCode.Accepted, first.status, first.bodyAsText())
            assertTrue(first.body<ToadieSettings>().reading.running)
            val second = admin.askWith("{}")
            assertEquals(HttpStatusCode.Accepted, second.status, second.bodyAsText())
            assertTrue(second.body<ToadieSettings>().reading.running)
            assertTrue(user.reading().running)

            gate.complete(Unit)
            val after = user.awaitReading { !it.running }
            assertEquals(1, toadie.reads.get())
            assertEquals(1, after.entityCount)
            assertNotNull(after.lastSuccessAt)
            assertNotNull(after.lastAttemptAt)
            assertNull(after.problem)

            val tooSoon = admin.post(REFRESH_PATH)
            assertEquals(HttpStatusCode.TooManyRequests, tooSoon.status, tooSoon.bodyAsText())
            assertNotNull(tooSoon.headers[HttpHeaders.RetryAfter])

            val requested = capture.events.filter { it.message == "toadie.refresh_requested" }
            assertEquals(2, requested.size, "one for each request that was accepted")
            assertTrue(requested.all { event -> event.keyValuePairs.any { it.key == "byUserId" } })
        }
        val body = user.get(TOADIE_PATH).bodyAsText()
        assertFalse(SERVER_KEY in body, body)
        assertFalse("127.0.0.1" in body, body)
    }

    @Test
    fun `an older Toadie is held back until an administrator accepts the hold they saw`() = testApplication {
        val toadie = OneServiceToadie()
        readingToadie(toadie)
        val admin = seedAdmin()
        val refresh = application.attributes[ToadieRefreshKey]
        refresh.refresh(asked = true)
        toadie.revision = 3
        refresh.refresh(asked = true)

        val held = admin.reading()
        assertEquals(ToadieProblem.REVISION_WENT_BACK, held.heldBack)
        assertEquals(ToadieProblem.REVISION_WENT_BACK, held.problem)

        val other = admin.askWith("""{"accept":"SOURCE_IS_ANOTHER"}""")
        assertEquals(HttpStatusCode.Conflict, other.status, other.bodyAsText())

        withAuditCapture { capture ->
            val accepted = admin.askWith("""{"accept":"REVISION_WENT_BACK"}""")
            assertEquals(HttpStatusCode.Accepted, accepted.status, accepted.bodyAsText())
            val after = admin.awaitReading { !it.running }

            assertNull(after.heldBack)
            assertNull(after.problem)
            val event = capture.events.single { it.message == "toadie.refresh_accepted" }
            assertTrue(event.hasKeyValue("hold", "REVISION_WENT_BACK"))
            assertTrue(event.keyValuePairs.any { it.key == "byUserId" })
            assertTrue(capture.events.none { it.message == "toadie.refresh_requested" })
        }
        assertEquals(HttpStatusCode.Conflict, admin.askWith("""{"accept":"REVISION_WENT_BACK"}""").status, "accepted once")
    }

    @Test
    fun `a reading that fails is shown by its code and the last success stays`() = testApplication {
        val toadie = OneServiceToadie()
        readingToadie(toadie)
        val admin = seedAdmin()
        toadie.failure = ToadieProblem.AUTHENTICATION_FAILED

        assertEquals(HttpStatusCode.Accepted, admin.post(REFRESH_PATH).status)
        val state = admin.awaitReading { !it.running }

        assertEquals(ToadieProblem.AUTHENTICATION_FAILED, state.problem)
        assertNull(state.heldBack)
        assertNull(state.lastSuccessAt)
    }

    @Test
    fun `an instance with an interval reads by itself`() = testApplication {
        val toadie = OneServiceToadie()
        readingToadie(toadie, refreshSeconds = 1)
        val admin = seedAdmin()

        val state = admin.awaitReading { it.lastSuccessAt != null }

        assertTrue(state.scheduled)
        assertEquals(1, state.entityCount)
    }

    @Test
    fun `stopping the application gives back the claim of a reading that runs`() {
        val toadie = OneServiceToadie()
        toadie.gate = CompletableDeferred()
        testApplication {
            readingToadie(toadie)
            val admin = seedAdmin()
            assertEquals(HttpStatusCode.Accepted, admin.post(REFRESH_PATH).status)
            withTimeout(20.seconds) { while (toadie.reads.get() == 0) delay(20.milliseconds) }
            assertTrue(ScheduledCopyDatabase.claimed())
        }
        assertFalse(ScheduledCopyDatabase.claimed())
    }

    @Test
    fun `the server reads a Toadie over HTTP with its key and keeps what it says`() = testApplication {
        LoopbackToadie().use { toadie ->
            readingToadie(source = null, address = toadie.base)
            val admin = seedAdmin()

            assertEquals(HttpStatusCode.Accepted, admin.post(REFRESH_PATH).status)
            val state = admin.awaitReading { !it.running }

            assertNull(state.problem)
            assertEquals(2, state.entityCount)
            assertTrue(toadie.authorizations.isNotEmpty())
            assertTrue(toadie.authorizations.all { it == "Bearer $SERVER_KEY" })
        }
    }
}
