package ch.nokillswit

import ch.nokillswit.infra.fetch.OperatorHttp
import ch.nokillswit.toadie.PageSizes
import ch.nokillswit.toadie.ToadieConnection
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieGraphqlSource
import ch.nokillswit.toadie.ToadieProblem
import ch.nokillswit.toadie.ToadieQuery
import ch.nokillswit.toadie.ToadieReadException
import ch.nokillswit.toadie.ToadieReadLimits
import ch.nokillswit.toadie.ToadieReading
import ch.nokillswit.toadie.ToadieRelationEnd
import ch.nokillswit.toadie.ToadieSink
import ch.nokillswit.toadie.judgedDns
import ch.nokillswit.toadie.toadieSource
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Dns
import org.slf4j.LoggerFactory

private const val KEY = "toadie_SECRET-key-of-hypatia-0123456789"

private class AskedToadie(
    val query: String,
    val operation: String,
    val variables: JsonObject,
    val authorization: String?,
    val path: String,
) {
    val blueprint: String? get() = variables["blueprint"]?.jsonPrimitive?.content
    val page: Int get() = variables.getValue("page").jsonPrimitive.int
    val pageSize: Int get() = variables.getValue("pageSize").jsonPrimitive.int
}

private class ToadieAnswerStub(val status: Int = 200, val body: String = "{}", val headers: Map<String, String> = emptyMap())

private class ToadieRow(
    val id: Int,
    val blueprint: String,
    val identifier: String,
    val title: String = "Title $id",
    val team: JsonElement = JsonNull,
    val relations: JsonObject = JsonObject(emptyMap()),
) {
    fun json() = buildJsonObject {
        put("id", id.toString())
        put("blueprint", blueprint)
        put("identifier", identifier)
        put("title", title)
        put("team", team)
        put("relations", relations)
    }
}

/** Answers the three queries as Toadie does, from what a test puts in it; [intercept] answers something else. */
private class FakeToadie : AutoCloseable {
    val blueprints = LinkedHashMap<String, Map<String, String>>()
    val rows = mutableListOf<ToadieRow>()
    var revision = 7L
    val asked = CopyOnWriteArrayList<AskedToadie>()
    var intercept: (Int, AskedToadie) -> ToadieAnswerStub? = { _, _ -> null }

    private val handlers = Executors.newCachedThreadPool()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = handlers
        createContext("/") { exchange -> handle(exchange) }
        start()
    }
    val port = server.address.port
    val base = "http://127.0.0.1:$port"

    fun blueprint(name: String, vararg relations: Pair<String, String>) {
        blueprints[name] = relations.toMap()
    }

    fun many(blueprint: String, count: Int, from: Int = 1) {
        if (blueprint !in blueprints) blueprint(blueprint)
        repeat(count) { rows += ToadieRow(from + it, blueprint, "$blueprint-${from + it}") }
    }

    private fun handle(exchange: HttpExchange) {
        try {
            val body = Json.parseToJsonElement(exchange.requestBody.readBytes().decodeToString()).jsonObject
            val request = AskedToadie(
                body.getValue("query").jsonPrimitive.content,
                body.getValue("operationName").jsonPrimitive.content,
                body.getValue("variables").jsonObject,
                exchange.requestHeaders.getFirst("Authorization"),
                exchange.requestURI.path,
            )
            asked += request
            val reply = intercept(asked.size, request) ?: ToadieAnswerStub(body = answer(request))
            reply.headers.forEach { (name, value) -> exchange.responseHeaders.add(name, value) }
            // UTF-8 cannot carry half of a pair, so it travels as the escape that JSON has for it.
            val escaped = reply.body.replace(Regex("[\\uD800-\\uDFFF]")) { "\\u%04x".format(it.value.single().code) }
            val bytes = escaped.encodeToByteArray()
            exchange.sendResponseHeaders(reply.status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            if (bytes.isNotEmpty()) exchange.responseBody.write(bytes)
        } catch (_: IOException) {
            // The client hung up, which some tests mean it to.
        } finally {
            exchange.close()
        }
    }

    fun answer(request: AskedToadie): String = when (request.operation) {
        ToadieQuery.REVISION.operation -> data("blueprints", buildJsonObject { put("revision", revision.toString()) })
        ToadieQuery.BLUEPRINTS.operation -> page(
            request,
            "blueprints",
            blueprints.map { (name, relations) ->
                buildJsonObject {
                    put("identifier", name)
                    putJsonObject("relations") { relations.forEach { (key, target) -> putJsonObject(key) { put("target", target) } } }
                }
            },
        )
        else -> page(request, "entities", rows.filter { it.blueprint == request.blueprint }.sortedBy { it.id }.map { it.json() })
    }

    fun page(request: AskedToadie, field: String, all: List<JsonElement>, revision: Long = this.revision): String = data(
        field,
        buildJsonObject {
            put("items", JsonArray(all.drop((request.page - 1) * request.pageSize).take(request.pageSize)))
            put("page", request.page)
            put("pageSize", request.pageSize)
            put("total", all.size)
            put("revision", revision.toString())
        },
    )

    fun entityRequests(): List<AskedToadie> = asked.filter { it.operation == ToadieQuery.ENTITIES.operation }

    override fun close() {
        server.stop(0)
        handlers.shutdownNow()
    }
}

private fun data(field: String, value: JsonElement) = buildJsonObject { putJsonObject("data") { put(field, value) } }.toString()

private fun graphQlError(message: String) = ToadieAnswerStub(body = """{"data":null,"errors":[{"message":"$message"}]}""")

private class ToadieClock {
    var now = 0L
    val pauses = mutableListOf<Long>()

    fun pause(millis: Long) {
        pauses += millis
        now += millis
    }
}

private class RecordingSink : ToadieSink {
    val pages = mutableListOf<List<ToadieEntity>>()
    var forgets = 0
    var then: suspend () -> Unit = {}
    val entities get() = pages.flatten()

    override suspend fun accept(entities: List<ToadieEntity>) {
        assertTrue(entities.isNotEmpty())
        pages += entities
        then()
    }

    override suspend fun forget() {
        forgets++
        pages.clear()
    }
}

/** The reader of Toadie (`toadie/ToadieGraphqlSource.kt`) against a fake on a loopback port; no test waits for a pause. */
class ToadieClientTest {
    private val toadie = FakeToadie()
    private val clock = ToadieClock()

    @AfterTest
    fun stop() = toadie.close()

    private fun source(
        limits: ToadieReadLimits = ToadieReadLimits(),
        http: OperatorHttp = OperatorHttp.forToadie(true, Dns.SYSTEM),
        base: String = toadie.base,
        lookup: (String) -> Array<InetAddress> = InetAddress::getAllByName,
    ) = ToadieGraphqlSource(ToadieConnection(base, KEY), http, limits, lookup, { clock.now }, { clock.pause(it) })

    private fun read(limits: ToadieReadLimits = ToadieReadLimits()): Pair<ToadieReading, RecordingSink> = runBlocking {
        val sink = RecordingSink()
        source(limits).read(sink) to sink
    }

    private fun failure(block: suspend () -> Unit): ToadieReadException {
        val failure = assertFailsWith<ToadieReadException> { runBlocking { block() } }
        assertNull(failure.cause)
        assertEquals("Reading Toadie failed: ${failure.problem.name}", failure.message)
        val everything = failure.stackTraceToString()
        listOf(KEY, "127.0.0.1", toadie.port.toString().let { ":$it" }, "upstream").forEach {
            assertFalse(everything.contains(it), "a failure shows $it")
        }
        return failure
    }

    private fun problem(limits: ToadieReadLimits = ToadieReadLimits()) = failure { source(limits).read(RecordingSink()) }.problem

    private fun assertProblem(expected: ToadieProblem, reply: (AskedToadie) -> ToadieAnswerStub?) {
        toadie.asked.clear()
        toadie.intercept = { _, request -> reply(request) }
        assertEquals(expected, problem())
    }

    /** Answers the entity pages with [items] instead of the fake's rows. */
    private fun entityPage(items: List<JsonElement>): (AskedToadie) -> ToadieAnswerStub? = { request ->
        if (request.operation == ToadieQuery.ENTITIES.operation) ToadieAnswerStub(body = toadie.page(request, "entities", items)) else null
    }

    private fun item(vararg changed: Pair<String, JsonElement>) =
        JsonObject(ToadieRow(1, "service", "checkout").json() + changed.toMap())

    @Test
    fun `a reading hands over every entity but the users, a page at a time`() {
        toadie.blueprint("_user", "teams" to "_team")
        toadie.blueprint("_team", "members" to "_user")
        toadie.blueprint("service", "uses" to "service", "runsOn" to "host", "owner" to "_User")
        toadie.blueprint("host")
        toadie.many("_user", 3, from = 900)
        toadie.many("_team", 1, from = 800)
        toadie.many("service", 249)
        toadie.rows += ToadieRow(
            id = 250,
            blueprint = "service",
            identifier = "checkout",
            title = "Checkout",
            team = JsonArray(listOf(JsonPrimitive("payments"), JsonPrimitive("core"), JsonPrimitive("payments"))),
            relations = buildJsonObject {
                put("uses", JsonArray(listOf(JsonPrimitive("service-1"), JsonPrimitive("service-1"), JsonPrimitive("service-2"))))
                put("runsOn", "h1")
                put("owner", "jan@example.com")
            },
        )

        val (reading, sink) = read()

        assertEquals(ToadieReading(7, 251, 3, 0), reading)
        assertEquals(listOf(1, 100, 100, 50), sink.pages.map { it.size })
        assertEquals(251, sink.entities.map { it.id }.toSet().size)
        assertEquals(
            ToadieEntity(
                250u,
                "service",
                "checkout",
                "Checkout",
                listOf("payments", "core"),
                listOf(
                    ToadieRelationEnd("uses", "service", "service-1"),
                    ToadieRelationEnd("uses", "service", "service-2"),
                    ToadieRelationEnd("runsOn", "host", "h1"),
                ),
            ),
            sink.entities.last(),
        )
        assertEquals(listOf("_team", "service", "service", "service", "host"), toadie.entityRequests().map { it.blueprint })
        assertFalse(sink.entities.any { it.blueprint == "_user" || it.relations.any { end -> "example.com" in end.targetIdentifier } })
        assertEquals(List(toadie.asked.size - 1) { 600L }, clock.pauses)
        assertEquals(0, sink.forgets)
    }

    @Test
    fun `the queries are fixed texts that select no property, and only they are sent`() {
        assertEquals(
            listOf(
                "query HypatiaToadieRevision { blueprints(page: 1, pageSize: 1) { revision } }",
                "query HypatiaToadieBlueprints(\$page: Int!, \$pageSize: Int!) { " +
                    "blueprints(page: \$page, pageSize: \$pageSize) { items { identifier relations } page pageSize total revision } }",
                "query HypatiaToadieEntities(\$blueprint: String!, \$page: Int!, \$pageSize: Int!) { " +
                    "entities(blueprint: \$blueprint, page: \$page, pageSize: \$pageSize) " +
                    "{ items { id blueprint identifier title team relations } page pageSize total revision } }",
            ),
            ToadieQuery.entries.map { it.text },
        )
        toadie.many("service", 2)

        runBlocking {
            source().revision()
            source().read(RecordingSink())
        }

        toadie.asked.forEach { request ->
            assertEquals(ToadieQuery.entries.single { it.operation == request.operation }.text, request.query)
            assertEquals("Bearer $KEY", request.authorization)
            assertEquals("/integration/graphql", request.path)
        }
        assertEquals(3, toadie.asked.size)
    }

    @Test
    fun `the revision is asked for in one request`() {
        toadie.revision = 42

        assertEquals(42L, runBlocking { source().revision() })
        assertEquals(listOf(ToadieQuery.REVISION.operation), toadie.asked.map { it.operation })
        assertEquals(emptyList(), clock.pauses)
    }

    @Test
    fun `a change in Toadie while it is read starts the reading again, once`() {
        toadie.many("service", 150)
        // The second page of the first pass carries a newer revision.
        toadie.intercept = { number, _ ->
            if (number == 3) toadie.revision = 8
            null
        }

        val (reading, sink) = read()

        assertEquals(1, sink.forgets)
        assertEquals(ToadieReading(8, 150, 0, 0), reading)
        assertEquals(listOf(100, 50), sink.pages.map { it.size })
    }

    @Test
    fun `a second change fails the reading`() {
        toadie.many("service", 150)
        toadie.intercept = { number, _ ->
            toadie.revision = number.toLong()
            null
        }
        val sink = RecordingSink()

        assertEquals(ToadieProblem.SOURCE_CHANGED, failure { source().read(sink) }.problem)
        assertEquals(1, sink.forgets)
    }

    /** 30 blueprints named `b0` and on, each with one entity: two pages of them. */
    private fun twoPagesOfBlueprints() = repeat(30) { toadie.many("b$it", 1, from = it + 1) }

    /** What was asked, in order: the blueprint whose entities, or else the page of blueprints. */
    private fun askedInOrder() = toadie.asked.map { it.blueprint ?: "page ${it.page} of ${it.pageSize}" }

    @Test
    fun `the entities of a page of blueprints are read before the next page is asked for`() {
        // The first blueprint points at one of the second page: its own definition is all that a relation end needs.
        toadie.blueprint("b0", "uses" to "b29")
        twoPagesOfBlueprints()
        val uses = buildJsonObject { put("uses", "b29-30") }
        toadie.rows += ToadieRow(100, "b0", "a", relations = uses)

        val (reading, sink) = read()

        assertEquals(ToadieReading(7, 31, 1, 0), reading)
        val expected = listOf("page 1 of 25") + (0 until 25).map { "b$it" } + "page 2 of 25" + (25 until 30).map { "b$it" }
        assertEquals(expected, askedInOrder())
        assertEquals(listOf(ToadieRelationEnd("uses", "b29", "b29-30")), sink.entities.single { it.id == 100u }.relations)

        // A page of blueprints that cannot be taken whole is asked for again, smaller, and none is read twice.
        toadie.asked.clear()
        toadie.intercept = { _, request -> if (request.blueprint == null && request.pageSize > 5) graphQlError("budget") else null }
        assertEquals(31, read().first.entities)
        assertEquals((0 until 30).map { "b$it" }, toadie.entityRequests().map { it.blueprint })
    }

    @Test
    fun `a change that only a later page of blueprints shows starts the reading again`() {
        twoPagesOfBlueprints()
        // Added: the second page has another total. Removed: the rows move, and the second page starts past a blueprint never seen.
        val changes = listOf<Pair<Int, () -> Unit>>(
            31 to { toadie.many("late", 1, from = 100) },
            30 to {
                toadie.blueprints.remove("b0")
                toadie.rows.removeAll { it.blueprint == "b0" }
            },
        )
        changes.forEach { (left, change) ->
            toadie.asked.clear()
            var changed = false
            toadie.intercept = { _, request ->
                if (!changed && request.blueprint == null && request.page == 2) {
                    changed = true
                    change()
                    toadie.revision++
                }
                null
            }

            val (reading, sink) = read()

            assertEquals(1, sink.forgets)
            assertEquals(ToadieReading(toadie.revision, left, 0, 0), reading)
            assertEquals(toadie.rows.map { it.id.toUInt() }.toSet(), sink.entities.map { it.id }.toSet())
            // The first pass got as far as the second page, and the next request starts over.
            assertEquals(listOf("page 2 of 25", "page 1 of 25"), askedInOrder().drop(26).take(2))
        }
    }

    @Test
    fun `limits and duplicates are judged over every page of blueprints`() {
        repeat(30) {
            toadie.blueprint("b$it", "on" to "b0")
            val on = buildJsonObject { put("on", "e") }
            toadie.rows += ToadieRow(it + 1, "b$it", "e", team = JsonPrimitive("t"), relations = on)
        }
        val exact =
            ToadieReadLimits(entities = 30, relationEnds = 30, blueprints = 30, requests = 32, relationDefinitions = 30, teams = 30)
        assertEquals(30, read(exact).first.entities)
        listOf(
            exact.copy(entities = 29),
            exact.copy(relationEnds = 29),
            exact.copy(blueprints = 29),
            exact.copy(requests = 31),
            exact.copy(relationDefinitions = 29),
            exact.copy(teams = 29),
        ).forEach { assertEquals(ToadieProblem.LIMIT_EXCEEDED, problem(it), "$it") }

        // An id of the first page again on the second.
        toadie.rows[29] = ToadieRow(1, "b29", "e")
        assertEquals(ToadieProblem.INVALID_RESPONSE, problem())
        // And a name of the first page, in another case.
        toadie.rows.removeLast()
        toadie.blueprint("B0")
        assertEquals(ToadieProblem.INVALID_RESPONSE, problem())
    }

    @Test
    fun `an HTTP status is its own failure, for the probe as for a reading`() {
        toadie.many("service", 1)
        val expected = mapOf(
            401 to ToadieProblem.AUTHENTICATION_FAILED,
            403 to ToadieProblem.AUTHENTICATION_FAILED,
            408 to ToadieProblem.TIMEOUT,
            302 to ToadieProblem.UPSTREAM_UNAVAILABLE,
            404 to ToadieProblem.UPSTREAM_UNAVAILABLE,
            500 to ToadieProblem.UPSTREAM_UNAVAILABLE,
            503 to ToadieProblem.UPSTREAM_UNAVAILABLE,
        )
        expected.forEach { (status, problem) ->
            val elsewhere = mapOf("Location" to "${toadie.base}/other")
            assertProblem(problem) { ToadieAnswerStub(status, """{"detail":"upstream secret"}""", elsewhere) }
            assertEquals(1, toadie.asked.size, "$status is not repeated")
            assertEquals(problem, failure { source().revision() }.problem)
        }
    }

    @Test
    fun `a 429 is waited for as long as Toadie asks, or five seconds`() {
        toadie.many("service", 1)
        listOf(mapOf("Retry-After" to "7") to 7_000L, emptyMap<String, String>() to 5_000L).forEach { (headers, wait) ->
            clock.pauses.clear()
            toadie.asked.clear()
            toadie.intercept = { number, _ -> if (number == 1) ToadieAnswerStub(429, headers = headers) else null }

            assertEquals(1, read().first.entities)
            assertEquals(wait, clock.pauses.first())
        }
    }

    @Test
    fun `a 429 that asks too much, too often or past the deadline fails the reading`() {
        toadie.intercept = { _, _ -> ToadieAnswerStub(429, headers = mapOf("Retry-After" to "61")) }
        assertEquals(ToadieProblem.RATE_LIMITED, problem())
        assertEquals(1, toadie.asked.size)
        assertEquals(emptyList(), clock.pauses)

        toadie.asked.clear()
        toadie.intercept = { _, _ -> ToadieAnswerStub(429, headers = mapOf("Retry-After" to "1")) }
        assertEquals(ToadieProblem.RATE_LIMITED, problem())
        assertEquals(6, toadie.asked.size)

        toadie.asked.clear()
        toadie.intercept = { _, _ -> ToadieAnswerStub(429, headers = mapOf("Retry-After" to "30")) }
        assertEquals(ToadieProblem.RATE_LIMITED, problem(ToadieReadLimits(timeMillis = 20_000)))
        assertEquals(1, toadie.asked.size)

        toadie.asked.clear()
        assertEquals(ToadieProblem.RATE_LIMITED, failure { source().revision() }.problem)
        assertEquals(1, toadie.asked.size)
    }

    @Test
    fun `a Toadie that does not answer is a timeout`() {
        val release = CountDownLatch(1)
        toadie.intercept = { _, _ ->
            release.await(10, TimeUnit.SECONDS)
            null
        }
        val handlers = Executors.newCachedThreadPool { Thread(it).apply { isDaemon = true } }
        val http = OperatorHttp(allowHttp = true, timeout = Duration.ofMillis(300), executor = handlers)

        try {
            assertEquals(ToadieProblem.TIMEOUT, failure { source(http = http).read(RecordingSink()) }.problem)
        } finally {
            release.countDown()
            handlers.shutdownNow()
        }
    }

    @Test
    fun `a reading that takes too long is a timeout, between requests or inside the sink`() {
        toadie.many("service", 250)
        assertEquals(ToadieProblem.TIMEOUT, problem(ToadieReadLimits(timeMillis = 1_500)))
        assertEquals(3, toadie.asked.size)

        val sink = RecordingSink().apply { then = { awaitCancellation() } }
        assertEquals(ToadieProblem.TIMEOUT, failure { source(ToadieReadLimits(timeMillis = 2_000)).read(sink) }.problem)
    }

    @Test
    fun `a GraphQL error is tried with smaller pages, then fails the reading`() {
        toadie.many("service", 1)
        toadie.intercept = { _, _ -> graphQlError("upstream: Internal error") }

        assertEquals(ToadieProblem.GRAPHQL_ERROR, problem())
        // A page of blueprints starts smaller than one of entities: its definitions can be large.
        assertEquals(listOf(25, 5, 1), toadie.asked.map { it.pageSize })
        assertEquals(ToadieProblem.GRAPHQL_ERROR, failure { source().revision() }.problem)

        assertProblem(ToadieProblem.GRAPHQL_ERROR) { request -> request.blueprint?.let { graphQlError("upstream") } }
        assertEquals(listOf(100, 50, 25, 5, 1), toadie.entityRequests().map { it.pageSize })
    }

    @Test
    fun `a page that Toadie or we cannot take is asked for again, smaller, and nothing is taken twice`() {
        toadie.many("service", 120)
        val tooLarge = "x".repeat(1_100_000)
        val tooMany = """{"data":[${"0,".repeat(160_000)}0]}"""
        val refusals = listOf(
            graphQlError("Ontology read exceeds the document budget; reduce pageSize or document size"),
            ToadieAnswerStub(body = """{"data":"$tooLarge"}"""),
            ToadieAnswerStub(413),
            ToadieAnswerStub(body = tooMany),
        )
        refusals.forEach { refusal ->
            toadie.asked.clear()
            toadie.intercept = { _, request -> if (request.blueprint != null && request.pageSize > 25) refusal else null }

            val (reading, sink) = read()

            assertEquals(120, reading.entities)
            assertEquals((1..120).map { it.toUInt() }, sink.entities.map { it.id })
            assertTrue(sink.pages.all { it.size <= 25 })
        }
    }

    @Test
    fun `an answer that is too large for one row fails the reading with the limit`() {
        toadie.many("service", 1)
        val huge = ToadieAnswerStub(body = "x".repeat(1_100_000))
        assertProblem(ToadieProblem.LIMIT_EXCEEDED) { huge }
        assertProblem(ToadieProblem.LIMIT_EXCEEDED) { ToadieAnswerStub(413) }
        assertEquals(ToadieProblem.LIMIT_EXCEEDED, failure { source().revision() }.problem)
    }

    @Test
    fun `whole pages return after a stretch that needed small ones`() {
        toadie.many("service", 500)
        // One row, at offset 110, is too heavy for a page of more than five.
        toadie.intercept = { _, request ->
            val heavy = request.blueprint != null && 110 in (request.page - 1) * request.pageSize until request.page * request.pageSize
            if (heavy && request.pageSize > 5) graphQlError("budget") else null
        }

        val (reading, sink) = read()

        assertEquals(500, reading.entities)
        assertEquals((1..500).map { it.toUInt() }, sink.entities.map { it.id })
        assertEquals(100, toadie.entityRequests().last().pageSize)
        assertTrue(toadie.asked.size < 25, "${toadie.asked.size} requests")
    }

    @Test
    fun `a larger page that keeps failing is tried ever more rarely`() {
        val sizes = PageSizes()
        var offset = 0L
        var refused = 0
        var requests = 0
        while (offset < 2_000) {
            requests++
            if (sizes.current > 25) {
                sizes.refused()
                refused++
            } else {
                offset += sizes.current
                sizes.accepted(offset)
            }
        }
        assertTrue(refused <= 8, "$refused refused of $requests")
    }

    @Test
    fun `an answer that only a broken Toadie can give fails the reading`() {
        toadie.many("service", 1)
        val deep = "[".repeat(200) + "]".repeat(200)
        val whole = listOf(
            "not JSON",
            "{\"data\":",
            "[]",
            "{}",
            """{"data":null}""",
            """{"errors":"upstream","data":null}""",
            """{"data":{"blueprints":$deep}}""",
            data("blueprints", JsonArray(emptyList())),
        )
        whole.forEach { body -> assertProblem(ToadieProblem.INVALID_RESPONSE) { ToadieAnswerStub(body = body) } }

        fun page(vararg changed: Pair<String, JsonElement?>): (AskedToadie) -> ToadieAnswerStub? = { request ->
            val good = Json.parseToJsonElement(toadie.answer(request)).jsonObject.getValue("data").jsonObject
            val field = good.keys.single()
            val fields = good.getValue(field).jsonObject.toMutableMap()
            changed.forEach { (name, value) -> if (value == null) fields.remove(name) else fields[name] = value }
            ToadieAnswerStub(body = data(field, JsonObject(fields)))
        }
        listOf(
            page("revision" to JsonPrimitive(7)),
            page("revision" to JsonPrimitive("07")),
            page("revision" to JsonPrimitive("-1")),
            page("revision" to null),
            page("total" to JsonPrimitive("1")),
            page("total" to JsonPrimitive(-1)),
            page("total" to JsonPrimitive(5)),
            page("page" to JsonPrimitive(2)),
            page("pageSize" to JsonPrimitive(20)),
            page("items" to JsonPrimitive("none")),
            page("items" to JsonArray(emptyList())),
        ).forEach { assertProblem(ToadieProblem.INVALID_RESPONSE, it) }
    }

    @Test
    fun `an entity that Toadie would not have accepted fails the reading, and nothing of its page is handed over`() {
        toadie.blueprint("service")
        val wrong = listOf(
            "id" to JsonPrimitive(1),
            "id" to JsonPrimitive("0"),
            "id" to JsonPrimitive("01"),
            "id" to JsonPrimitive("4294967296"),
            "blueprint" to JsonPrimitive("_user"),
            "blueprint" to JsonPrimitive("Service"),
            "identifier" to JsonPrimitive(" "),
            "identifier" to JsonPrimitive("a\uD800b"),
            "identifier" to JsonPrimitive("x".repeat(201)),
            "identifier" to JsonNull,
            "title" to JsonPrimitive("x".repeat(201)),
            "title" to JsonPrimitive(3),
            "team" to JsonPrimitive(3),
            "team" to buildJsonObject {},
            "team" to JsonArray(listOf(JsonPrimitive(3))),
            "relations" to JsonArray(emptyList()),
            "relations" to JsonNull,
        )
        wrong.forEach { change ->
            val sink = RecordingSink()
            toadie.intercept = { _, request -> entityPage(listOf(item(change)))(request) }

            assertEquals(ToadieProblem.INVALID_RESPONSE, failure { source().read(sink) }.problem, "$change")
            assertTrue(sink.pages.isEmpty())
        }
        assertProblem(ToadieProblem.INVALID_RESPONSE, entityPage(listOf(item(), item("identifier" to JsonPrimitive("other")))))
        assertProblem(ToadieProblem.INVALID_RESPONSE, entityPage(listOf(item("id" to JsonPrimitive("2")), item())))
        assertProblem(ToadieProblem.INVALID_RESPONSE, entityPage(listOf(item(), item("id" to JsonPrimitive("2")))))
    }

    @Test
    fun `one id under two blueprints fails the reading`() {
        toadie.many("service", 1)
        toadie.many("host", 1)

        assertEquals(ToadieProblem.INVALID_RESPONSE, problem())
    }

    @Test
    fun `a blueprint that Toadie would not have accepted fails the reading before any entity is asked for`() {
        val broken = listOf<Map<String, Map<String, String>>>(
            mapOf("" to emptyMap()),
            mapOf("  " to emptyMap()),
            mapOf("x".repeat(101) to emptyMap()),
            mapOf("service" to emptyMap(), "SERVICE" to emptyMap()),
            mapOf("service" to mapOf("" to "host")),
            mapOf("service" to mapOf("uses" to "")),
        )
        broken.forEach { blueprints ->
            toadie.blueprints.clear()
            toadie.blueprints.putAll(blueprints)
            toadie.asked.clear()

            assertEquals(ToadieProblem.INVALID_RESPONSE, problem(), "$blueprints")
            assertTrue(toadie.entityRequests().isEmpty())
        }
    }

    @Test
    fun `what a sound Toadie may hold in a document is left out and counted, and the reading goes on`() {
        toadie.blueprint("service", "uses" to "service", "on" to "host")
        toadie.rows += ToadieRow(
            id = 1,
            blueprint = "service",
            identifier = "Checkout",
            title = "",
            team = JsonArray(listOf("", "  ", "a\u0000", "t".repeat(201), "t".repeat(200)).map(::JsonPrimitive)),
            relations = buildJsonObject {
                put(
                    "uses",
                    JsonArray(
                        listOf(JsonPrimitive(1), buildJsonObject {}, JsonNull, JsonPrimitive("b\uD800"), JsonPrimitive("x".repeat(201))),
                    ),
                )
                put("on", JsonArray(listOf(JsonPrimitive("h1"))))
                put("removed", "gone")
                put("unset", JsonNull)
            },
        )
        // 200 characters that are 400 units of a Java string.
        toadie.rows += ToadieRow(2, "service", "checkout")
        toadie.rows += ToadieRow(3, "service", "\uD835\uDC00".repeat(200), title = "\uD835\uDC00".repeat(200), team = JsonPrimitive("one"))

        val (reading, sink) = read()

        assertEquals(ToadieReading(7, 3, 1, 10), reading)
        // Names that differ by case only may both be in a sound Toadie, and the copy takes both.
        assertEquals(listOf("Checkout", "checkout"), sink.entities.take(2).map { it.identifier })
        assertEquals(listOf("t".repeat(200)), sink.entities[0].teams)
        assertEquals(listOf(ToadieRelationEnd("on", "host", "h1")), sink.entities[0].relations)
        assertEquals(listOf("one"), sink.entities[2].teams)
    }

    @Test
    fun `a control or invisible character is never handed over, and one odd name stops nothing`() {
        // U+200B and U+202E are invisible, U+0000 and U+0007 are controls; U+200D, which emoji need, is neither.
        toadie.blueprint("service", "uses" to "service", "od\u200Bd" to "service", "on" to "ho\u202Est")
        toadie.blueprint("ho\u202Est")
        fun texts(vararg values: String) = JsonArray(values.map(::JsonPrimitive))
        toadie.rows += ToadieRow(
            id = 1,
            blueprint = "service",
            identifier = "a",
            title = "Pay\u202Ement\u0000s \u200D",
            team = texts("core", "co\u200Bre", "a\nb"),
            relations = buildJsonObject {
                put("uses", texts("b", "b\u2066", "c\u0007"))
                put("od\u200Bd", "b")
                put("on", "h1")
            },
        )
        toadie.rows += ToadieRow(2, "service", "b", title = "\u200B\uFEFF")
        toadie.rows += ToadieRow(3, "service", "c\u200B", team = texts("x\u0000"))
        // Blank as well as hidden: left out like the others, not a broken answer.
        toadie.rows += ToadieRow(4, "service", "\u2028")
        toadie.rows += ToadieRow(5, "service", "d\u0000")
        toadie.rows += ToadieRow(6, "ho\u202Est", "h1")

        val (reading, sink) = read()

        // Six values of the first entity, and four whole entities, each counted once.
        assertEquals(ToadieReading(7, 2, 1, 10), reading)
        assertEquals(listOf("Payments \u200D", "b"), sink.entities.map { it.title })
        assertEquals(listOf("core"), sink.entities[0].teams)
        assertEquals(listOf(ToadieRelationEnd("uses", "service", "b")), sink.entities[0].relations)
    }

    @Test
    fun `a failing reading writes neither the key nor the address to the log`() {
        toadie.many("service", 1)
        val root = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as ch.qos.logback.classic.Logger
        val level = root.level
        val capture = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
        try {
            root.level = ch.qos.logback.classic.Level.TRACE
            listOf(
                ToadieAnswerStub(401),
                ToadieAnswerStub(500, "upstream"),
                ToadieAnswerStub(body = "not JSON"),
                graphQlError("upstream"),
            ).forEach { reply ->
                toadie.intercept = { _, _ -> reply }
                failure { source().read(RecordingSink()) }
            }
            // Nobody listens on port 1.
            failure { source(base = "http://127.0.0.1:1/path-of-toadie").read(RecordingSink()) }
            val refused = source(base = "http://toadie.test:${toadie.port}", lookup = { arrayOf(InetAddress.getByName("0.0.0.0")) })
            failure { refused.read(RecordingSink()) }
        } finally {
            capture.detach()
            root.level = level
        }
        val log = capture.text()
        listOf(KEY, toadie.base, "127.0.0.1:${toadie.port}", "127.0.0.1:1/", "path-of-toadie", "toadie.test").forEach {
            assertFalse(it in log, "the log shows $it")
        }
    }

    @Test
    fun `each limit of a reading fails it`() {
        toadie.blueprint("host")
        toadie.blueprint("service", "on" to "host")
        toadie.many("service", 2)
        toadie.many("host", 2, from = 10)
        toadie.blueprint("app", "uses" to "host")
        val two = JsonArray(listOf("x", "y").map(::JsonPrimitive))
        toadie.rows += ToadieRow(20, "app", "a", team = JsonPrimitive("t"), relations = buildJsonObject { put("uses", two) })
        toadie.rows[0] = ToadieRow(1, "service", "service-1", team = JsonPrimitive("t"))

        val exact = ToadieReadLimits(entities = 5, relationEnds = 2, blueprints = 3, requests = 4, relationDefinitions = 2, teams = 2)
        assertEquals(5, read(exact).first.entities)
        listOf(
            ToadieReadLimits(entities = 3),
            ToadieReadLimits(relationEnds = 1),
            ToadieReadLimits(blueprints = 2),
            ToadieReadLimits(requests = 3),
            ToadieReadLimits(relationDefinitions = 1),
            ToadieReadLimits(teams = 1),
        ).forEach { assertEquals(ToadieProblem.LIMIT_EXCEEDED, problem(it), "$it") }
        assertEquals(ToadieReadLimits(10_000, 100_000, 1_000, 400, 300_000, 600, 20_000, 100_000), ToadieReadLimits())
    }

    @Test
    fun `requests used up by a restart are the change's fault`() {
        toadie.many("service", 150)
        toadie.intercept = { number, _ ->
            if (number == 3) toadie.revision = 8
            null
        }

        assertEquals(ToadieProblem.SOURCE_CHANGED, problem(ToadieReadLimits(requests = 4)))
    }

    @Test
    fun `cancelling half way stops the asking`() = runBlocking {
        toadie.many("service", 500)
        val reached = CompletableDeferred<Unit>()
        val sink = RecordingSink()
        sink.then = {
            if (sink.pages.size == 2) {
                reached.complete(Unit)
                awaitCancellation()
            }
        }
        val reading = async { source().read(sink) }
        reached.await()
        reading.cancelAndJoin()

        assertFailsWith<CancellationException> { reading.await() }
        assertEquals(3, toadie.asked.size)
    }

    @Test
    fun `cancelling a request in flight ends the reading`() = runBlocking {
        val arrived = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        toadie.intercept = { _, _ ->
            arrived.complete(Unit)
            release.await(10, TimeUnit.SECONDS)
            null
        }
        val reading = async { source().read(RecordingSink()) }
        arrived.await()
        reading.cancelAndJoin()
        release.countDown()

        assertFailsWith<CancellationException> { reading.await() }
        assertEquals(1, toadie.asked.size)
    }

    @Test
    fun `what the sink throws passes through`() {
        toadie.many("service", 1)
        val sink = RecordingSink().apply { then = { error("the database is away") } }

        val thrown = assertFailsWith<IllegalStateException> { runBlocking { source().read(sink) } }

        assertEquals("the database is away", thrown.message)
    }

    @Test
    fun `a host that no Toadie has is refused before anything is sent`() {
        listOf("169.254.169.254", "0.0.0.0", "100.100.100.200", "224.0.0.1").forEach { address ->
            val source = source(base = "http://toadie.test:${toadie.port}", lookup = { arrayOf(InetAddress.getByName(address)) })

            assertEquals(ToadieProblem.UPSTREAM_UNAVAILABLE, failure { source.read(RecordingSink()) }.problem, address)
            assertEquals(ToadieProblem.UPSTREAM_UNAVAILABLE, failure { source.revision() }.problem, address)
        }
        val unknown = source(lookup = { throw UnknownHostException(it) })
        assertEquals(ToadieProblem.UPSTREAM_UNAVAILABLE, failure { unknown.revision() }.problem)
        assertTrue(toadie.asked.isEmpty())
    }

    @Test
    fun `the address that is connected to is the one that is judged`() {
        val good = arrayOf(InetAddress.getByName("127.0.0.1"))
        val base = "http://toadie.test:${toadie.port}"
        val through = source(http = OperatorHttp.forToadie(true, judgedDns { good }), base = base, lookup = { good })
        assertEquals(7L, runBlocking { through.revision() })

        // The name passes the first look and answers a metadata address to the connection.
        val rebound = judgedDns { arrayOf(InetAddress.getByName("169.254.169.254")) }
        val caught = source(http = OperatorHttp.forToadie(true, rebound), base = base, lookup = { good })
        assertEquals(ToadieProblem.UPSTREAM_UNAVAILABLE, failure { caught.revision() }.problem)
        assertEquals(1, toadie.asked.size)
    }

    @Test
    fun `production wiring reads a Toadie on this machine in development, and no http one otherwise`() {
        val connection = ToadieConnection("http://localhost:${toadie.port}", KEY)

        assertEquals(7L, runBlocking { toadieSource(connection, developmentMode = true).revision() })
        val strict = toadieSource(connection, developmentMode = false)
        assertEquals(ToadieProblem.UPSTREAM_UNAVAILABLE, failure { strict.revision() }.problem)
        assertFalse(connection.toString().contains(KEY))
    }
}
