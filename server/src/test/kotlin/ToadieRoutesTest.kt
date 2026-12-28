package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieReadingState
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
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
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout

private const val TOADIE_PATH = "/api/v1/toadie"
private const val REFRESH_PATH = "/api/v1/toadie/refresh"
private const val SERVER_ADDRESS = "http://127.0.0.1:1"
private const val SERVER_KEY = "toadie-test-key-not-a-secret"

/** `GET /api/v1/toadie` and `POST /api/v1/toadie/refresh`, and the wiring behind them. */
class ToadieRoutesTest {
    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    /** An application that reads Toadie, over a database of its own. */
    private suspend fun ApplicationTestBuilder.readingToadie(
        source: OneServiceToadie?,
        address: String = SERVER_ADDRESS,
    ) {
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
        )
        if (source != null) application { attributes.put(ToadieSourceKey, source) }
        startApplication()
        application.attributes[ToadieConnectionServiceKey].saveForTest(address, SERVER_KEY)
        ScheduledCopyDatabase.postponeClock()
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
    fun `a server that does not read Toadie says so, has nothing of it and refuses a read now as not enabled`() = testApplication {
        configureApp()
        startApplication()
        val admin = catalogAdmin()
        val user = catalogUser()

        assertEquals(ToadieSettings(null, ToadieReadingState()), user.get(TOADIE_PATH).body())
        assertNull(application.attributes[ToadieScheduleKey].refresher())
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().post(REFRESH_PATH).status)
        assertEquals(HttpStatusCode.Forbidden, user.post(REFRESH_PATH).status)
        assertEquals(HttpStatusCode.Forbidden, user.askWith("{").status)
        val refused = admin.post(REFRESH_PATH)
        assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
        assertEquals("urn:hypatia:toadie-not-enabled", refused.body<ProblemDetail>().type)
    }

    @Test
    fun `every person sees the state of the reading, and only an administrator may ask for one`() = testApplication {
        val toadie = OneServiceToadie()
        readingToadie(toadie)
        val admin = seedAdmin()
        val user = plainUser()
        assertNotNull(application.attributes[ToadieScheduleKey].refresher())

        assertEquals(ToadieReadingState(enabled = true, connectionRevision = 1), user.reading())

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
        val unnamed = admin.askWith("""{"accept":"SOURCE_IS_ANOTHER"}""")
        assertEquals(HttpStatusCode.BadRequest, unnamed.status, unnamed.bodyAsText())
        assertTrue("connectionRevision" in unnamed.bodyAsText(), unnamed.bodyAsText())
        assertEquals(HttpStatusCode.Conflict, admin.askWith(accepting("SOURCE_IS_ANOTHER", 1)).status, "nothing is held")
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
        val refresh = assertNotNull(application.attributes[ToadieScheduleKey].refresher())
        refresh.refresh(asked = true)
        toadie.revision = 3
        refresh.refresh(asked = true)

        val held = admin.reading()
        assertEquals(ToadieProblem.REVISION_WENT_BACK, held.heldBack)
        assertEquals(ToadieProblem.REVISION_WENT_BACK, held.problem)

        val other = admin.askWith(accepting("SOURCE_IS_ANOTHER", held.connectionRevision))
        assertEquals(HttpStatusCode.Conflict, other.status, other.bodyAsText())

        withAuditCapture { capture ->
            val accepted = admin.askWith(accepting("REVISION_WENT_BACK", held.connectionRevision))
            assertEquals(HttpStatusCode.Accepted, accepted.status, accepted.bodyAsText())
            val after = admin.awaitReading { !it.running }

            assertNull(after.heldBack)
            assertNull(after.problem)
            val event = capture.events.single { it.message == "toadie.refresh_accepted" }
            assertTrue(event.hasKeyValue("hold", "REVISION_WENT_BACK"))
            assertTrue(event.keyValuePairs.any { it.key == "byUserId" })
            assertTrue(capture.events.none { it.message == "toadie.refresh_requested" })
        }
        val again = admin.askWith(accepting("REVISION_WENT_BACK", held.connectionRevision))
        assertEquals(HttpStatusCode.Conflict, again.status, "accepted once")
    }

    @Test
    fun `an acceptance is for the connection the person saw, and publishes nothing once that was saved over`() = testApplication {
        val toadie = OneServiceToadie()
        readingToadie(toadie)
        val admin = seedAdmin()
        val connections = application.attributes[ToadieConnectionServiceKey]
        val schedule = application.attributes[ToadieScheduleKey]
        assertNotNull(schedule.refresher()).refresh(asked = true)
        connections.saveForTest("http://127.0.0.1:2", SERVER_KEY)
        ScheduledCopyDatabase.postponeClock()
        assertNotNull(schedule.refresher()).refresh(asked = true)
        val seen = admin.reading()
        assertEquals(ToadieProblem.SOURCE_IS_ANOTHER, seen.heldBack)

        connections.saveForTest("http://127.0.0.1:3", SERVER_KEY)
        ScheduledCopyDatabase.postponeClock()
        val copy = copy()
        val reads = toadie.reads.get()

        val refused = admin.askWith(accepting("SOURCE_IS_ANOTHER", seen.connectionRevision))

        assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
        assertEquals(copy, copy())
        assertEquals(reads, toadie.reads.get())
        val now = admin.reading()
        assertEquals(seen.connectionRevision + 1, now.connectionRevision)
        assertEquals(ToadieProblem.SOURCE_IS_ANOTHER, now.heldBack)
        val accepted = admin.askWith(accepting("SOURCE_IS_ANOTHER", now.connectionRevision))
        assertEquals(HttpStatusCode.Accepted, accepted.status, accepted.bodyAsText())
        assertNull(admin.awaitReading { !it.running }.heldBack)
        assertNotEquals(copy, copy())
    }

    /** Where the copy came from and as of when. */
    private fun copy(): String = ScheduledCopyDatabase.connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT source_address_sha256, last_success_at FROM toadie_status").use {
                it.next()
                "${it.getString(1)} ${it.getString(2)}"
            }
        }
    }

    private fun accepting(hold: String, revision: Long) = """{"accept":"$hold","connectionRevision":$revision}"""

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
    fun `a saved connection is read at once, and then by the clock, without a restart`() = testApplication {
        val toadie = OneServiceToadie()
        readingToadie(toadie)
        val admin = seedAdmin()
        assertEquals(0, toadie.reads.get())

        val saved = admin.saveConnection(admin.connection().request(SERVER_ADDRESS, refreshSeconds = 1))
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())

        val first = admin.awaitReading { it.lastSuccessAt != null && !it.running }
        assertEquals(1, first.entityCount)
        // Nobody asks: the next one is the clock's, a second later.
        admin.awaitReading { toadie.probes.get() > 0 }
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
