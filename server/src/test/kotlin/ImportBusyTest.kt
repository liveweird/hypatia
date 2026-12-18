package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.sync.SchemaDocumentRequest
import ch.nokillswit.sync.SyncRequest
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.SyncServiceKey
import ch.nokillswit.sync.SyncStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json

/**
 * What a client gets when the server is full of imports: `429` with an `application/problem+json` body, over HTTP, on the three
 * routes that can be turned away (`POST /sync-runs`, `POST /connection-test`, `POST /schema-document`). The service's own limits are
 * `SyncServiceTest`'s; here the whole application answers. Nothing waits for a time: two imports are held at the stub's reader, which
 * a latch lets go of, and the test goes on only when the stub says that both are there.
 */
class ImportBusyTest {
    private fun clickHouseTo(port: Int) =
        connectionTo("127.0.0.1", port, "shop", "reader", "ch-secret", passwordToUnverifiedServer = true)

    private suspend fun HttpClient.assertBusy(response: HttpResponse, what: String) {
        assertEquals(HttpStatusCode.TooManyRequests, response.status, what)
        assertEquals(ContentType.Application.ProblemJson, response.contentType()?.withoutParameters(), what)
        val problem = Json.decodeFromString<ProblemDetail>(response.bodyAsText())
        assertEquals("about:blank", problem.type, what)
        assertEquals("Too Many Requests", problem.title, what)
        assertEquals(429, problem.status, what)
        assertEquals("Other schema imports are running: try again when they finish", problem.detail, what)
    }

    @Test
    fun `every import route answers 429 as a problem while the imports in the process and the readers are all taken`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val release = CountDownLatch(1)
        ClickHouseStub().use { stub ->
            val holds = StubFault.Holds(release)
            stub.fault = holds
            val connection = clickHouseTo(stub.port)
            val busy = (1..2).map { admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = connection) }
            val third = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = connection)
            val document = admin.addDatabase()
            try {
                // Two imports over a connection: each holds one of the two permits and one of the two reader threads.
                val runs = busy.map {
                    val started = admin.postJson("/api/v1/databases/${it.id}/sync-runs", SyncRequest(preview = false))
                    assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
                    it.id to started.body<SyncRunResponse>().id
                }
                withTimeout(30_000) { while (holds.held.get() < 2) delay(25) }
                val service = application.attributes[SyncServiceKey]
                val held = service.pressure()
                assertEquals(
                    listOf(2, 2, 2, 2),
                    listOf(held.running, held.permits, held.connectorActive, held.connectorWorkers),
                    "the telemetry sees both",
                )
                assertEquals(0L, held.refusals)

                admin.assertBusy(admin.postJson("/api/v1/databases/${third.id}/sync-runs", SyncRequest(preview = false)), "sync-runs")
                admin.assertBusy(
                    admin.postJson("/api/v1/databases/${document.id}/schema-document", SchemaDocumentRequest(schemas = emptyList())),
                    "schema-document",
                )

                // Both readers are busy: four connection tests wait for them, and the fifth is turned away. Which one does not matter.
                val refused = CompletableDeferred<HttpResponse>()
                coroutineScope {
                    val tests = (1..5).map {
                        async(Dispatchers.Default) {
                            admin.post("/api/v1/databases/${third.id}/connection-test").also { response ->
                                if (response.status == HttpStatusCode.TooManyRequests) refused.complete(response)
                            }
                        }
                    }
                    // Off the test's clock, so that a regression fails here and does not wait for the latch.
                    val turnedAway = withContext(Dispatchers.IO) { withTimeout(30_000) { refused.await() } }
                    admin.assertBusy(turnedAway, "connection-test")
                    release.countDown()
                    val answers = tests.awaitAll()
                    assertEquals(1, answers.count { it.status == HttpStatusCode.TooManyRequests })
                    assertTrue(answers.filter { it.status != HttpStatusCode.TooManyRequests }.all { it.status == HttpStatusCode.OK })
                }
                for ((databaseId, runId) in runs) {
                    assertEquals(SyncStatus.SUCCEEDED, admin.awaitRun(databaseId, runId).run.status)
                }
                val free = service.pressure()
                assertEquals(3L, free.refusals, "each turned-away import and connection test is counted once")
                // And once the room is free again, the same calls are answered.
                assertEquals(HttpStatusCode.OK, admin.post("/api/v1/databases/${third.id}/connection-test").status)
            } finally {
                release.countDown()
            }
        }
    }
}
