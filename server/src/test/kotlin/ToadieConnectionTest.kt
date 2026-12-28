package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.PasswordSeal
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnection
import ch.nokillswit.toadie.ToadieConnectionCheck
import ch.nokillswit.toadie.ToadieConnectionRequest
import ch.nokillswit.toadie.ToadieConnectionService
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieConnectionState
import ch.nokillswit.toadie.ToadieConnectionTestRequest
import ch.nokillswit.toadie.ToadieConnectionTestResponse
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieNow
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieReading
import ch.nokillswit.toadie.ToadieReadingState
import ch.nokillswit.toadie.ToadieRefresh
import ch.nokillswit.toadie.ToadieSchedule
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSink
import ch.nokillswit.toadie.ToadieSource
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.toadie.toadieKeySeal
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

private const val ELSEWHERE = "https://toadie.elsewhere.example"
private val DEFAULT_USAGE = listOf("uses", "produces_datasets", "consumes_datasets")
private const val READING = "/api/v1/toadie"
private const val READ_NOW = "/api/v1/toadie/refresh"
private const val ROW = "SELECT base_url, browser_url, api_key_enc, enabled, refresh_seconds, revision, updated_at, updated_by " +
    "FROM toadie_connection"

/** Asked for its revision, it waits for [gate]. */
private class SlowToAnswer : ToadieSource {
    val asked = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()

    override suspend fun revision(): Long {
        asked.complete(Unit)
        gate.await()
        return 1
    }

    override suspend fun read(sink: ToadieSink) = error("a test reads nothing")
}

/** Its reading waits for [gate]; the coroutine that reads is kept, and whether a page was taken from it. */
private class HeldToadie : ToadieSource {
    val reading = CompletableDeferred<Job>()
    val gate = CompletableDeferred<Unit>()

    @Volatile var handedOver = false

    override suspend fun revision() = 1L

    override suspend fun read(sink: ToadieSink): ToadieReading {
        reading.complete(currentCoroutineContext().job)
        gate.await()
        sink.accept(listOf(service(1u)))
        handedOver = true
        return ToadieReading(1, 1, 0, 0)
    }
}

/** Two pages with [gate] between them; [wentOn] says that the second was taken. */
private class PagedToadie : ToadieSource {
    val first = CompletableDeferred<Unit>()
    val gate = CompletableDeferred<Unit>()

    @Volatile var wentOn = false

    override suspend fun revision() = 1L

    override suspend fun read(sink: ToadieSink): ToadieReading {
        sink.accept(listOf(service(1u)))
        first.complete(Unit)
        gate.await()
        sink.accept(listOf(service(2u)))
        wentOn = true
        return ToadieReading(1, 2, 0, 0)
    }
}

private fun service(id: UInt) = ToadieEntity(id, "service", "service-$id", "Service $id", emptyList(), emptyList())

/**
 * The connection to Toadie that an administrator sets (`toadie/ToadieConnectionService.kt`): what is stored, what takes it over, and
 * what a save does to the reading. The row is one for a database, so these tests have the schedule's own.
 */
class ToadieConnectionTest {
    private val toadie = OneServiceToadie()

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private suspend fun ApplicationTestBuilder.started(source: ToadieSource? = toadie, vararg extra: Pair<String, String>) {
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
            *extra,
        )
        if (source != null) application { attributes.put(ToadieSourceKey, source) }
        startApplication()
    }

    private suspend fun ApplicationTestBuilder.signedIn(role: UserRole): HttpClient {
        val email = uniqueEmail("toadie-connection")
        UserService(ScheduledCopyDatabase.database).create(
            User(name = "Ada $role", email = email, passwordHash = hashPassword("pw", cost = 4), role = role, language = "en"),
        )
        return authedClient(email, "pw")
    }

    private suspend fun ApplicationTestBuilder.administrator() = signedIn(UserRole.ADMIN)

    private fun ApplicationTestBuilder.connections(): ToadieConnectionService = application.attributes[ToadieConnectionServiceKey]

    private fun service(developmentMode: Boolean = true) =
        ToadieConnectionService(ScheduledCopyDatabase.database, FieldCipher(strongEncryptionKey()), developmentMode)

    /** Each row as its columns with a bar between them. */
    private fun rows(query: String): List<String> = ScheduledCopyDatabase.connect().use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery(query).use { result ->
                val width = result.metaData.columnCount
                generateSequence {
                    if (result.next()) (1..width).joinToString("|") { result.getString(it) ?: "-" } else null
                }.toList()
            }
        }
    }

    private fun row() = rows(ROW).single()

    private fun storedKey() = rows("SELECT api_key_enc FROM toadie_connection").single()

    private suspend fun HttpClient.test(baseUrl: String, apiKey: String? = null): HttpResponse = post(TOADIE_CONNECTION_TEST_PATH) {
        contentType(ContentType.Application.Json)
        setBody(ToadieConnectionTestRequest(baseUrl, apiKey))
    }

    private suspend fun HttpClient.sendRaw(method: String, body: String): HttpResponse =
        if (method == "put") {
            put(TOADIE_CONNECTION_PATH) { contentType(ContentType.Application.Json); setBody(body) }
        } else {
            post(TOADIE_CONNECTION_TEST_PATH) { contentType(ContentType.Application.Json); setBody(body) }
        }

    private suspend fun HttpResponse.refusedNaming(member: String): String {
        val body = bodyAsText()
        assertEquals(HttpStatusCode.BadRequest, status, body)
        assertTrue(member in body, body)
        return body
    }

    private suspend fun awaitUntil(done: () -> Boolean) = withTimeout(20.seconds) { while (!done()) delay(20.milliseconds) }

    @Test
    fun `nothing is set at first, and a save answers what it stored with who saved it and never the key`() = testApplication {
        started()
        val admin = administrator()

        val first = admin.connection()
        assertEquals(
            ToadieConnectionState(null, null, false, false, false, 300, 1, true, 0, null, null, DEFAULT_USAGE),
            first,
        )

        val response = admin.saveConnection(
            first.request(" $TOADIE_TEST_ADDRESS/ ", apiKey = " $TOADIE_TEST_KEY ", browserUrl = "https://links.example/t/"),
        )

        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val saved = response.body<ToadieConnectionState>()
        assertEquals(TOADIE_TEST_ADDRESS, saved.baseUrl)
        assertEquals("https://links.example/t", saved.browserUrl)
        assertTrue(saved.hasApiKey)
        assertFalse(saved.apiKeyUnreadable)
        assertEquals(1, saved.revision)
        assertEquals("Ada ADMIN", saved.updatedByName)
        assertTrue(checkNotNull(saved.updatedAt) > 0)
        assertEquals(saved, admin.connection())
        assertTrue(storedKey().startsWith("enc:v1:"), "encrypted")
    }

    @Test
    fun `the key is in no answer, log or audit event, and neither is an address in the audit trail`() = testApplication {
        val key = "secret-${UUID.randomUUID()}"
        val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            withAuditCapture { audit ->
                started()
                val admin = administrator()
                val state = admin.connection()
                val answers = mutableListOf(
                    admin.saveConnection(state.request(TOADIE_TEST_ADDRESS, apiKey = key, enabled = true)),
                    admin.get(TOADIE_CONNECTION_PATH),
                    admin.test(TOADIE_TEST_ADDRESS),
                    admin.test(ELSEWHERE, key),
                    admin.saveConnection(state.request(ELSEWHERE, apiKey = key, enabled = true)),
                    admin.saveConnection(admin.connection().request(ELSEWHERE, enabled = true)),
                    admin.saveConnection(admin.connection().request(apiKey = "$key with spaces")),
                    admin.sendRaw("put", """{"apikey":"$key"}"""),
                    admin.sendRaw("test", """{"baseUrl":"$TOADIE_TEST_ADDRESS","apiKey":"$key","more":1}"""),
                    admin.sendRaw("put", """{"apiKey":"$key","enabled":"""),
                    admin.get(READING),
                )
                answers.forEach { answer -> assertFalse(key in answer.bodyAsText(), "${answer.status} ${answer.bodyAsText()}") }
                assertTrue(log.text().isNotEmpty())
                assertFalse(key in log.text(), "no key in any log line")
                assertFalse(key in storedKey())

                val told = audit.events.filter { it.message.startsWith("toadie.connection_") }
                assertEquals(
                    listOf("toadie.connection_updated", "toadie.connection_tested", "toadie.connection_tested"),
                    told.map { it.message }.take(3),
                )
                val members = audit.events.flatMap { it.keyValuePairs.orEmpty() }
                val values = members.filter { it.key != "host" }.joinToString { "${it.key}=${it.value}" }
                assertFalse(key in values || "example" in values || key in audit.text(), values)
                val hosts = members.filter { it.key == "host" }.map { it.value }
                assertEquals(listOf<Any>("toadie.example", "toadie.elsewhere.example"), hosts, "the host alone")
                val updated = told.first()
                assertTrue(updated.hasKeyValue("enabled", true))
                assertTrue(updated.hasKeyValue("refreshSeconds", 300))
                assertTrue(updated.hasKeyValue("addressChanged", true))
                assertTrue(updated.hasKeyValue("keyChanged", true))
                assertTrue(updated.hasKeyValue("browserUrlChanged", false))
                assertTrue(updated.hasKeyValue("usageRelationsChanged", false))
                assertTrue(updated.keyValuePairs.any { it.key == "byUserId" })
            }
        } finally {
            log.detach()
        }
    }

    @Test
    fun `the relations that mean use are saved as given, and a refusal names the member and never a name`() = testApplication {
        started()
        val admin = administrator()
        connections().saveForTest()
        assertEquals(DEFAULT_USAGE, admin.connection().usageRelations)

        withAuditCapture { audit ->
            suspend fun saved(names: List<String>): ToadieConnectionState {
                val response = admin.saveConnection(admin.connection().request(usageRelations = names))
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                return response.body()
            }
            // Compared exactly, so two spellings are two names, and any name may be given, in whatever order.
            val longest = "x".repeat(100)
            val twenty = (1..19).map { "r$it" } + longest
            for (names in listOf(listOf("owns", "uses", "Uses"), listOf("Uses", "owns", "uses"), emptyList(), twenty)) {
                assertEquals(names, saved(names).usageRelations)
                assertEquals(names, admin.connection().usageRelations)
            }
            val changed = audit.events.filter { it.message == "toadie.connection_updated" }
                .map { event -> event.keyValuePairs.single { it.key == "usageRelationsChanged" }.value }
            assertEquals(listOf<Any>(true, false, true, true), changed, "another order of the same names changes nothing")
        }

        val state = admin.connection()
        val before = row()
        val secret = "s3cret"
        // The form finds the field by the member's name, which every one of these starts with.
        val spaced = "usageRelations: each name must not contain a space, a control character or an invisible character"
        val refused = listOf(
            (1..21).map { "$secret$it" } to "usageRelations must name at most 20 relations",
            listOf(secret, secret) to "usageRelations must not name a relation twice",
            listOf("") to "usageRelations: each name must not be empty",
            listOf("$secret name") to spaced,
            listOf("$secret\u0009") to spaced,
            listOf("$secret\u0000") to spaced,
            listOf("$secret\u200B") to spaced,
            listOf(secret + "x".repeat(101 - secret.length)) to "usageRelations: each name must be at most 100 characters",
        )
        suspend fun HttpResponse.detail(): String {
            val body = refusedNaming("usageRelations")
            assertFalse(secret in body, body)
            return Json.parseToJsonElement(body).jsonObject.getValue("detail").jsonPrimitive.content
        }
        for ((names, detail) in refused) {
            assertEquals(detail, admin.saveConnection(state.request(usageRelations = names)).detail())
        }
        val without = """"baseUrl":"$TOADIE_TEST_ADDRESS","browserUrl":null,"enabled":true,"refreshSeconds":3600"""
        suspend fun sent(body: String) = admin.sendRaw("put", """{$without,"revision":${state.revision}$body}""")
        // Half a character can only be written as an escape: a client turns it into a question mark on the way.
        assertEquals(
            "usageRelations: each name must not contain a character that is cut in two",
            sent(""","usageRelations":["$secret\ud800"]""").detail(),
        )
        // What is no list of names at all is refused as the body of any request is, before the list is judged.
        for (body in listOf("", ""","usageRelations":null""", ""","usageRelations":["$secret",null]""")) {
            val response = sent(body)
            val answer = response.bodyAsText()
            assertEquals(HttpStatusCode.BadRequest, response.status, "$body $answer")
            assertFalse(secret in answer, answer)
            assertContains(answer, "Request body is invalid or does not match the expected schema")
        }
        assertEquals(before, row(), "nothing was written")
        assertEquals(twentyOf(state), admin.connection().usageRelations)
    }

    private fun twentyOf(state: ToadieConnectionState) = state.usageRelations.also { assertEquals(20, it.size) }

    @Test
    fun `a save of the relations alone leaves a running reading and a hold as they are`() = testApplication {
        val held = HeldToadie()
        started(held)
        val admin = administrator()
        connections().saveForTest()
        ScheduledCopyDatabase.postponeClock()
        fun status() = rows("SELECT reading, claimed_until, next_reading_at, problem, held_back FROM toadie_status").single()
        suspend fun save(vararg relations: String) {
            val response = admin.saveConnection(admin.connection().request(usageRelations = relations.toList()))
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        }
        assertEquals(HttpStatusCode.Accepted, admin.post(READ_NOW).status)
        val reading = withTimeout(20.seconds) { held.reading.await() }
        val running = status()

        save("owns")

        assertEquals(running, status(), "the claim and its number stay")
        assertTrue(reading.isActive, "nothing cancelled it")
        held.gate.complete(Unit)
        withTimeout(20.seconds) { reading.join() }
        assertTrue(held.handedOver)
        awaitUntil { !ScheduledCopyDatabase.claimed() }
        assertEquals(listOf("1"), rows("SELECT entity_count FROM toadie_status"), "and what it read was published")

        ScheduledCopyDatabase.sql(
            "UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK', problem = 'REVISION_WENT_BACK', " +
                "next_reading_at = ${Long.MAX_VALUE / 2}",
        )
        val standing = status()
        save("uses")
        assertEquals(standing, status(), "what waits for a person stays, and nothing is due")
    }

    @Test
    fun `a request and a connection print neither the key nor more of the address than the host`() {
        val address = "$TOADIE_TEST_ADDRESS/secret-prefix"
        val printed = listOf(
            ToadieConnectionRequest(address, address, "hunter2", true, 300, 1, DEFAULT_USAGE).toString(),
            ToadieConnectionTestRequest(address, "hunter2").toString(),
            ToadieConnection(address, "hunter2").toString(),
        )
        printed.forEach { assertFalse("hunter2" in it || "secret-prefix" in it, it) }
    }

    @Test
    fun `a blank or absent key keeps the stored one while the server is the same`() = testApplication {
        started()
        val admin = administrator()
        connections().saveForTest("https://toadie.example/t")

        withAuditCapture { audit ->
            for ((address, key) in listOf("HTTPS://TOADIE.example:443/t/" to null, "https://toadie.example/t" to "   ")) {
                val response = admin.saveConnection(admin.connection().request(address, apiKey = key))
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                val now = assertIs<ToadieNow.On>(connections().current())
                assertEquals(TOADIE_TEST_KEY, now.connection.apiKey)
            }
            assertEquals(3, admin.connection().revision)
            val told = audit.events.filter { it.message == "toadie.connection_updated" }
            assertEquals(2, told.size)
            assertTrue(told.all { it.hasKeyValue("addressChanged", false) && it.hasKeyValue("keyChanged", false) })
        }
    }

    @Test
    fun `a new server address needs the key in the same request, and no address has none`() = testApplication {
        started()
        val admin = administrator()
        connections().saveForTest()
        val before = row()
        val state = admin.connection()

        for (address in listOf(ELSEWHERE, "$TOADIE_TEST_ADDRESS:8443", "$TOADIE_TEST_ADDRESS/path")) {
            for (enabled in listOf(true, false)) {
                admin.saveConnection(state.request(address, enabled = enabled)).refusedNaming("apiKey")
            }
        }
        admin.saveConnection(state.request("  ", enabled = true)).refusedNaming("baseUrl")
        admin.saveConnection(state.request(null, apiKey = TOADIE_TEST_KEY, enabled = false)).refusedNaming("apiKey")
        assertEquals(before, row(), "nothing was written")

        val cleared = admin.saveConnection(state.request("", enabled = false)).body<ToadieConnectionState>()
        assertNull(cleared.baseUrl)
        assertFalse(cleared.hasApiKey, "an empty address removes the key")
        admin.saveConnection(cleared.request(TOADIE_TEST_ADDRESS, enabled = true)).refusedNaming("apiKey")
    }

    @Test
    fun `an address or an interval that cannot be used is refused naming the member and never the value`() = runBlocking<Unit> {
        val development = service()
        val production = service(developmentMode = false)
        suspend fun refused(service: ToadieConnectionService, address: String, seconds: Int = 300): String =
            assertFailsWith<BadRequestException> { service.saveForTest(address, refreshSeconds = seconds) }.message.orEmpty()

        for (value in listOf(
            "toadie.internal.test",
            "ftp://toadie.internal.test",
            "https://user:hunter2@toadie.internal.test",
            "https://toadie.internal.test?x=hunter2",
            "https://toadie.internal.test/#hunter2",
            "https://[::1%25lo0]/hunter2",
            "https://169.254.169.254/hunter2",
            "https://0.0.0.0/hunter2",
            "https://224.0.0.1/hunter2",
            "https://100.100.100.200/hunter2",
            "https://[fe80::1]/hunter2",
            "https://[fd00:ec2::254]/hunter2",
            "https://[::ffff:169.254.169.254]/hunter2",
            // The same addresses, and others, written as numbers that are not four decimal ones.
            "https://2852039166/hunter2",
            "https://2852039166./hunter2",
            "https://0xA9FEA9FE/hunter2",
            "https://0xa9.0xfe.0xa9.0xfe/hunter2",
            "https://0251.0376.0251.0376/hunter2",
            "https://0251.254.169.254/hunter2",
            "https://169.254.43518/hunter2",
            "https://169.254.169.254./hunter2",
            "https://2130706433/hunter2",
            "https://127.0.0.0x1/hunter2",
            "https://10.0.0.010/hunter2",
            "https://256.0.0.1/hunter2",
        )) {
            for (each in listOf(development, production)) {
                val message = refused(each, value)
                assertTrue(message.startsWith("baseUrl "), message)
                assertFalse("hunter2" in message || "internal" in message || "169" in message, message)
            }
        }
        assertTrue("https" in refused(production, "http://toadie.internal.test"))
        assertTrue("refreshSeconds" in refused(production, TOADIE_TEST_ADDRESS, seconds = 59))
        for (seconds in listOf(0, 3_601)) assertTrue("refreshSeconds" in refused(development, TOADIE_TEST_ADDRESS, seconds))
        val links = assertFailsWith<BadRequestException> { development.saveForTest(browserUrl = "ftp://hunter2.example") }
        assertTrue(links.message.orEmpty().startsWith("browserUrl "), links.message)
        assertFalse("hunter2" in links.message.orEmpty())
        val key = assertFailsWith<BadRequestException> { development.saveForTest(apiKey = "hunter2\r\nX-Other: 1") }
        assertFalse("hunter2" in key.message.orEmpty())
        assertEquals("0", rows("SELECT revision FROM toadie_connection").single(), "nothing was written")

        // Loopback and private addresses are where a sister app usually is, and a name is not looked up at a save.
        for (value in listOf("https://127.0.0.1", "https://10.1.2.3:8443", "https://[::1]:8082", "https://no-such-host.invalid")) {
            production.saveForTest(value, apiKey = "k".repeat(512), refreshSeconds = 60)
        }
        development.saveForTest("http://toadie:8080", refreshSeconds = 1)
    }

    @Test
    fun `the key opens for the server address it was entered with only, and the app starts where it does not`() {
        testApplication {
            started()
            val admin = administrator()
            connections().saveForTest()
            ScheduledCopyDatabase.sql("UPDATE toadie_connection SET base_url = '$ELSEWHERE'")

            val state = admin.connection()
            assertTrue(state.apiKeyUnreadable)
            assertTrue(state.hasApiKey)
            assertIs<ToadieNow.Unusable>(connections().current())
            val refused = admin.post(READ_NOW)
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertEquals("urn:hypatia:toadie-connection-unusable", refused.body<ProblemDetail>().type)
            application.attributes[ToadieScheduleKey].tick()
            assertEquals(0, toadie.reads.get() + toadie.probes.get(), "the key is sent nowhere")
            admin.test(ELSEWHERE).refusedNaming("apiKey")
        }

        testApplication {
            val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            try {
                started()
                assertTrue("the stored Toadie API key cannot be read" in log.text(), log.text())
                assertFalse("elsewhere" in log.text(), "no address")
            } finally {
                log.detach()
            }
            val admin = administrator()
            admin.saveConnection(admin.connection().request(enabled = true)).refusedNaming("apiKey")
            val entered = admin.saveConnection(admin.connection().request(apiKey = TOADIE_TEST_KEY))
            assertFalse(entered.body<ToadieConnectionState>().apiKeyUnreadable)
            assertIs<ToadieNow.On>(connections().current())
        }
    }

    @Test
    fun `the key is encrypted under the new key at startup while the old key is the previous one`() {
        val keyA = strongEncryptionKey()
        val keyB = strongEncryptionKey()
        val seal = toadieKeySeal(TOADIE_TEST_ADDRESS)
        var underA = ""
        testApplication {
            started(toadie, "security.encryption.key" to keyA)
            connections().saveForTest()
            underA = storedKey()
            assertEquals(TOADIE_TEST_KEY, FieldCipher(keyA).decrypt(underA, seal))
        }

        testApplication {
            started(toadie, "security.encryption.key" to keyB, "security.encryption.previousKey" to keyA)

            val underB = storedKey()
            assertNotEquals(underA, underB)
            assertEquals(TOADIE_TEST_KEY, FieldCipher(keyB).decrypt(underB, seal), "readable with the new key alone")
            assertEquals("1", rows("SELECT revision FROM toadie_connection").single(), "not a save")
        }

        testApplication {
            val log = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
            val stored = storedKey()
            try {
                started(toadie, "security.encryption.key" to strongEncryptionKey())
                assertTrue("the stored Toadie API key cannot be read" in log.text(), log.text())
            } finally {
                log.detach()
            }
            assertEquals(stored, storedKey(), "left as it was: the right key may come back")
        }
    }

    @Test
    fun `only an administrator may see, save or test the connection, whatever is sent`() = testApplication {
        started()
        val person = signedIn(UserRole.USER)

        assertEquals(HttpStatusCode.Forbidden, person.get(TOADIE_CONNECTION_PATH).status)
        for (body in listOf("{", "{}", """{"baseUrl":"$ELSEWHERE","apiKey":"k","enabled":true,"refreshSeconds":1,"revision":0}""")) {
            assertEquals(HttpStatusCode.Forbidden, person.sendRaw("put", body).status, body)
            assertEquals(HttpStatusCode.Forbidden, person.sendRaw("test", body).status, body)
        }
        val anonymous = jsonClient()
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(TOADIE_CONNECTION_PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.sendRaw("put", "{").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.sendRaw("test", "{").status)
        assertEquals(0, toadie.probes.get())
        assertEquals("0", rows("SELECT revision FROM toadie_connection").single())
    }

    @Test
    fun `a save over one made meanwhile is a conflict and writes nothing`() = testApplication {
        started()
        val admin = administrator()
        val loaded = admin.connection()
        connections().saveForTest()
        val before = row()

        val response = admin.saveConnection(loaded.request(ELSEWHERE, apiKey = "other", enabled = true))

        assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
        assertEquals("urn:hypatia:toadie-connection-changed", response.body<ProblemDetail>().type)
        assertEquals(before, row())
    }

    @Test
    fun `a test asks Toadie once, says what happened and saves nothing`() = testApplication {
        started()
        val admin = administrator()
        connections().saveForTest(enabled = false)
        ScheduledCopyDatabase.postponeClock()
        val before = row()

        withAuditCapture { audit ->
            val fine = admin.test(TOADIE_TEST_ADDRESS)
            assertEquals(ToadieConnectionTestResponse(ok = true, problem = null), fine.body())
            toadie.failure = ToadieProblem.AUTHENTICATION_FAILED
            val failed = admin.test("$ELSEWHERE:8443/secret-prefix", "another-key")
            assertEquals(ToadieConnectionTestResponse(false, ToadieProblem.AUTHENTICATION_FAILED), failed.body())

            val told = audit.events.filter { it.message == "toadie.connection_tested" }
            assertTrue(told.first().hasKeyValue("ok", true))
            assertTrue(told.first().keyValuePairs.none { it.key == "problem" })
            assertTrue(told.last().hasKeyValue("ok", false))
            assertTrue(told.last().hasKeyValue("problem", "AUTHENTICATION_FAILED"))
            assertTrue(told.all { event -> event.keyValuePairs.any { it.key == "byUserId" } })
            assertTrue(told.first().hasKeyValue("host", "toadie.example"))
            assertTrue(told.first().hasKeyValue("storedAddress", true))
            assertTrue(told.last().hasKeyValue("host", "toadie.elsewhere.example"))
            assertTrue(told.last().hasKeyValue("storedAddress", false))
            val members = told.flatMap { it.keyValuePairs }.joinToString { "${it.key}=${it.value}" }
            assertFalse("secret-prefix" in members || "8443" in members || "https" in members, members)
        }
        admin.test(ELSEWHERE).refusedNaming("apiKey")
        admin.test("ftp://toadie.example", "k").refusedNaming("baseUrl")
        assertEquals(2, toadie.probes.get())
        assertEquals(0, toadie.reads.get())
        assertEquals(before, row())
        assertEquals("0|-|-", rows("SELECT entity_count, last_attempt_at, problem FROM toadie_status").single())
    }

    @Test
    fun `a test sends the stored key to the stored server only, and a real one answers it`() = testApplication {
        LoopbackToadie().use { server ->
            started(source = null)
            val admin = administrator()
            connections().saveForTest(server.base, enabled = false)

            assertTrue(admin.test(server.base).body<ToadieConnectionTestResponse>().ok)
            assertTrue(admin.test(server.base, "typed-key").body<ToadieConnectionTestResponse>().ok)
            assertEquals(listOf("Bearer $TOADIE_TEST_KEY", "Bearer typed-key"), server.authorizations.toList())
            LoopbackToadie().use { other ->
                admin.test(other.base).refusedNaming("apiKey")
                assertEquals(emptyList(), other.authorizations.toList())
            }
            server.status = 401
            assertEquals(ToadieProblem.AUTHENTICATION_FAILED, admin.test(server.base).body<ToadieConnectionTestResponse>().problem)
        }
    }

    @Test
    fun `one connection test runs at a time on an instance`() = testApplication {
        val slow = SlowToAnswer()
        started(slow)
        val admin = administrator()

        coroutineScope {
            val first = async(Dispatchers.IO) { admin.test(TOADIE_TEST_ADDRESS, TOADIE_TEST_KEY) }
            withTimeout(20.seconds) { slow.asked.await() }
            val second = admin.test(TOADIE_TEST_ADDRESS, TOADIE_TEST_KEY)
            assertEquals(HttpStatusCode.TooManyRequests, second.status, second.bodyAsText())
            slow.gate.complete(Unit)
            assertEquals(HttpStatusCode.OK, first.await().status)
        }
    }

    @Test
    fun `ten connection tests are run in a minute on an instance, and a refused one is not counted`() = runBlocking<Unit> {
        var clock = 5_000L
        val connections = service()
        val check = ToadieConnectionCheck(connections, { toadie }) { clock }
        val request = ToadieConnectionTestRequest(TOADIE_TEST_ADDRESS, TOADIE_TEST_KEY)
        suspend fun refusedFor() = assertFailsWith<TooManyRequestsException> { check.test(request) }.retryAfterSeconds

        repeat(10) {
            assertTrue(check.test(request).result.ok)
            clock += 1_000
        }
        assertEquals(50, refusedFor())
        assertFailsWith<BadRequestException> { check.test(ToadieConnectionTestRequest("ftp://toadie.example", "k")) }
        clock = 5_000L + 59_999
        assertEquals(1, refusedFor())
        clock += 1
        check.test(request)
        assertEquals(1, refusedFor(), "the second of the ten is a second younger")
        assertEquals(11, toadie.probes.get())
    }

    @Test
    fun `the eleventh connection test of a minute is a 429 that says when to try again`() = testApplication {
        started()
        val admin = administrator()
        repeat(10) { assertEquals(HttpStatusCode.OK, admin.test(TOADIE_TEST_ADDRESS, TOADIE_TEST_KEY).status) }

        val refused = admin.test(TOADIE_TEST_ADDRESS, TOADIE_TEST_KEY)

        assertEquals(HttpStatusCode.TooManyRequests, refused.status, refused.bodyAsText())
        assertTrue(checkNotNull(refused.headers[HttpHeaders.RetryAfter]).toInt() in 1..60)
        assertEquals(10, toadie.probes.get())
    }

    @Test
    fun `a database password's ciphertext put in place of the key does not open`() = runBlocking<Unit> {
        val cipher = FieldCipher(strongEncryptionKey())
        val connections = ToadieConnectionService(ScheduledCopyDatabase.database, cipher, developmentMode = true)
        connections.saveForTest()
        val seal = PasswordSeal.of(DatabaseEngine.POSTGRESQL, "toadie.example", 443, "hypatia", TlsMode.VERIFIED, false, null)
        val password = cipher.encrypt("a-database-password", seal)
        ScheduledCopyDatabase.sql("UPDATE toadie_connection SET api_key_enc = '$password'")

        assertTrue(connections.state().apiKeyUnreadable)
        assertIs<ToadieNow.Unusable>(connections.current())
        assertFailsWith<BadRequestException> { connections.target(ToadieConnectionTestRequest(TOADIE_TEST_ADDRESS)) }
    }

    @Test
    fun `a stored http address is used in development mode only`() = runBlocking<Unit> {
        val cipher = FieldCipher(strongEncryptionKey())
        val development = ToadieConnectionService(ScheduledCopyDatabase.database, cipher, developmentMode = true)
        val production = ToadieConnectionService(ScheduledCopyDatabase.database, cipher, developmentMode = false)
        // Sealed to the http address, so that the key opens and the address alone is what refuses.
        development.saveForTest("http://toadie.internal.test", refreshSeconds = 60)

        assertIs<ToadieNow.On>(development.current())
        assertIs<ToadieNow.Unusable>(production.current())
        assertFailsWith<BadRequestException> {
            production.target(ToadieConnectionTestRequest("http://toadie.internal.test"))
        }

        production.saveForTest("https://toadie.internal.test", refreshSeconds = 60)
        ScheduledCopyDatabase.sql("UPDATE toadie_connection SET base_url = 'http://toadie.internal.test'")
        assertIs<ToadieNow.Unusable>(production.current())
    }

    @Test
    fun `the stored address spelled another way is tested and saved with the stored key`() = runBlocking<Unit> {
        val connections = service()
        connections.saveForTest()

        for (spelling in listOf("HTTPS://TOADIE.Example", "https://toadie.example:443", "https://toadie.example/")) {
            val target = connections.target(ToadieConnectionTestRequest(spelling))
            assertTrue(target.storedAddress, spelling)
            assertEquals(TOADIE_TEST_KEY, target.connection.apiKey, spelling)
            connections.saveForTest(spelling, apiKey = null)
            assertEquals(TOADIE_TEST_KEY, assertIs<ToadieNow.On>(connections.current()).connection.apiKey, spelling)
        }
    }

    @Test
    fun `a save takes effect at once, switched on or off`() = testApplication {
        started()
        val admin = administrator()

        val on = admin.saveConnection(admin.connection().request(TOADIE_TEST_ADDRESS, apiKey = TOADIE_TEST_KEY, enabled = true))
        assertEquals(HttpStatusCode.OK, on.status, on.bodyAsText())
        awaitUntil { rows("SELECT entity_count, claimed_until FROM toadie_status").single() == "1|-" }
        assertEquals(1, toadie.reads.get(), "nobody asked for it")

        assertEquals(HttpStatusCode.OK, admin.saveConnection(admin.connection().request(enabled = false)).status)
        assertEquals(ToadieReadingState(), admin.get(READING).body<ToadieSettings>().reading)
        assertEquals("urn:hypatia:toadie-not-enabled", admin.post(READ_NOW).body<ProblemDetail>().type)
        application.attributes[ToadieScheduleKey].tick()
        assertEquals(1, toadie.reads.get() + toadie.probes.get())
    }

    @Test
    fun `a change of the address of links leaves the reading alone, and any other overtakes it and keeps what is held`() =
        testApplication {
            started()
            val admin = administrator()
            connections().saveForTest()
            ScheduledCopyDatabase.sql(
                "UPDATE toadie_status SET reading = 5, claimed_until = ${Long.MAX_VALUE / 4}, next_reading_at = ${Long.MAX_VALUE / 2}, " +
                    "problem = 'TIMEOUT', held_back = 'REVISION_WENT_BACK', revision = 9, source_address_sha256 = repeat('a', 64)",
            )
            val status = "SELECT reading, claimed_until IS NOT NULL, next_reading_at > 0, problem, held_back, revision, " +
                "source_address_sha256, connection_revision FROM toadie_status"

            val digest = "a".repeat(64)

            admin.saveConnection(admin.connection().request(browserUrl = "https://links.example"))
            assertEquals("5|t|t|TIMEOUT|REVISION_WENT_BACK|9|$digest|2", rows(status).single())
            assertEquals("https://links.example", admin.get(READING).body<ToadieSettings>().browserUrl)

            // Switched off, so that no reading of this instance follows.
            admin.saveConnection(admin.connection().request(enabled = false))
            assertEquals("6|f|f|-|REVISION_WENT_BACK|9|$digest|3", rows(status).single())
        }

    @Test
    fun `a save while a reading runs here stops it, and nothing it reads arrives`() = testApplication {
        val held = HeldToadie()
        started(held)
        val admin = administrator()
        connections().saveForTest()
        ScheduledCopyDatabase.postponeClock()
        assertEquals(HttpStatusCode.Accepted, admin.post(READ_NOW).status)
        val round = withTimeout(20.seconds) { held.reading.await() }
        val claimed = rows("SELECT reading FROM toadie_status").single().toLong()

        val saved = admin.saveConnection(admin.connection().request(enabled = false))
        assertEquals(HttpStatusCode.OK, saved.status, saved.bodyAsText())

        // While Toadie has not answered: the round is over, and was cancelled.
        withTimeout(10.seconds) { round.join() }
        assertTrue(round.isCancelled)
        assertEquals(claimed + 1, rows("SELECT reading FROM toadie_status").single().toLong(), "overtaken, for other instances")
        held.gate.complete(Unit)
        delay(500.milliseconds)
        assertFalse(held.handedOver)
        assertEquals("0|-|-", rows("SELECT entity_count, claimed_until, last_success_at FROM toadie_status").single())
        assertEquals(emptyList(), rows("SELECT id FROM toadie_entities"))
        assertEquals(emptyList(), rows("SELECT id FROM toadie_staged_entities"))
    }

    @Test
    fun `a save while another instance reads overtakes that reading, and it publishes nothing`() = runBlocking<Unit> {
        val connections = service()
        connections.saveForTest()
        val gate = CompletableDeferred<Unit>()
        toadie.gate = gate
        val other = ToadieRefresh(
            ScheduledCopyDatabase.database, toadie, TOADIE_TEST_ADDRESS, 300, connections.state().revision,
        )

        coroutineScope {
            val reading = async(Dispatchers.IO) { other.refresh(asked = true) }
            awaitUntil { toadie.reads.get() == 1 }
            connections.saveForTest(refreshSeconds = 600)
            gate.complete(Unit)
            assertEquals(ToadieAttempt.Overtaken, reading.await())
        }
        assertEquals(emptyList(), rows("SELECT id FROM toadie_entities"))
        assertEquals("0|-|-", rows("SELECT entity_count, claimed_until, last_success_at FROM toadie_status").single())
    }

    @Test
    fun `an overtaken reading of another instance stops at its next page`() = runBlocking<Unit> {
        val connections = service()
        connections.saveForTest()
        val paged = PagedToadie()
        val other = ToadieRefresh(
            ScheduledCopyDatabase.database, paged, TOADIE_TEST_ADDRESS, 300, connections.state().revision,
        )

        coroutineScope {
            val reading = async(Dispatchers.IO) { other.refresh(asked = true) }
            withTimeout(20.seconds) { paged.first.await() }
            assertEquals("1", rows("SELECT count(*) FROM toadie_staged_entities").single())
            connections.saveForTest(refreshSeconds = 600)
            paged.gate.complete(Unit)
            assertEquals(ToadieAttempt.Overtaken, reading.await())
        }
        assertFalse(paged.wentOn, "Toadie is asked for no further page")
        assertEquals("0", rows("SELECT count(*) FROM toadie_staged_entities").single())
        assertEquals("0|-|-", rows("SELECT entity_count, claimed_until, problem FROM toadie_status").single())
    }

    @Test
    fun `a reading built from the connection as it was cannot claim after a save, also one that waited behind it`() =
        runBlocking<Unit> {
            val connections = service()
            connections.saveForTest()
            val old = ToadieRefresh(
                ScheduledCopyDatabase.database, toadie, TOADIE_TEST_ADDRESS, 300, connections.state().revision,
            )
            val holder = holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
            try {
                coroutineScope {
                    // The save has the connection's row and waits for the status row; the claim queues up behind it.
                    val saving = async(Dispatchers.IO) { connections.saveForTest(refreshSeconds = 600) }
                    awaitBlockedBy(holder.pid)
                    val claiming = async(Dispatchers.IO) { old.refresh(asked = true) }
                    awaitBlockedBehindWaiterOf(holder.pid)
                    holder.release()
                    saving.await()
                    assertEquals(ToadieAttempt.NotClaimed, claiming.await())
                }
            } finally {
                holder.release()
            }
            assertEquals(0, toadie.reads.get() + toadie.probes.get())
            assertEquals("-", rows("SELECT claimed_until FROM toadie_status").single())

            // Nor may it ask whether a hold still stands.
            ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK'")
            assertEquals(ToadieAttempt.NotClaimed, old.refresh(asked = true))
            assertEquals("-", rows("SELECT last_attempt_at FROM toadie_status").single())
        }

    @Test
    fun `a save that cannot have the status row in time is a busy conflict and changes nothing`() = testApplication {
        started()
        val admin = administrator()
        connections().saveForTest()
        ScheduledCopyDatabase.postponeClock()
        val before = row()
        val request = admin.connection().request(refreshSeconds = 600)
        val holder = holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)
        try {
            val started = TimeSource.Monotonic.markNow()
            val response = admin.saveConnection(request)
            assertEquals(HttpStatusCode.Conflict, response.status, response.bodyAsText())
            assertEquals("urn:hypatia:database-busy", response.body<ProblemDetail>().type)
            assertTrue(started.elapsedNow() in 4.seconds..30.seconds, "${started.elapsedNow()}")
        } finally {
            holder.release()
        }
        assertEquals(before, row())
    }

    @Test
    fun `another instance picks a change up at its next round, and an address of another Toadie is held back`() = runBlocking<Unit> {
        val cipher = FieldCipher(strongEncryptionKey())
        val here = ToadieConnectionService(ScheduledCopyDatabase.database, cipher, developmentMode = true)
        val there = ToadieConnectionService(ScheduledCopyDatabase.database, cipher, developmentMode = true)
        val asked = mutableListOf<String>()
        var clock = 1_000_000L
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val other = ToadieSchedule(
            ScheduledCopyDatabase.database, there, { asked += "${it.baseUrl} ${it.apiKey}"; toadie }, scope,
        ) { clock }
        try {
            other.tick()
            assertEquals(ToadieReadingState(), other.state())

            here.saveForTest()
            other.tick()
            assertEquals(1, other.state().entityCount)

            here.saveForTest(enabled = false)
            clock += 3_600_000
            other.tick()
            assertEquals(ToadieReadingState(), other.state())
            assertEquals(1, toadie.reads.get() + toadie.probes.get())

            here.saveForTest(ELSEWHERE, apiKey = "second-key")
            other.tick()
            assertEquals(listOf("$TOADIE_TEST_ADDRESS $TOADIE_TEST_KEY", "$ELSEWHERE second-key"), asked)
            assertEquals(ToadieProblem.SOURCE_IS_ANOTHER, other.state().heldBack)
            assertEquals(1, other.state().entityCount, "what was read stays until somebody accepts")
        } finally {
            scope.cancel()
        }
    }
}
