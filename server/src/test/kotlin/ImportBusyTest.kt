package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.sync.SchemaDocumentRequest
import ch.nokillswit.sync.SyncRequest
import ch.nokillswit.sync.SyncRunPage
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.SyncServiceKey
import ch.nokillswit.sync.SyncTestPatienceKey
import ch.nokillswit.sync.SyncStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * What a client gets when the server is full of imports: `429` with an `application/problem+json` body, over HTTP, on the three
 * routes that can be turned away (`POST /sync-runs`, `POST /connection-test`, `POST /schema-document`). The service's own limits are
 * `SyncServiceTest`'s; here the whole application answers. An import is held at the stub's reader, which a latch lets go of, and the
 * test goes on only when the stub says that it is there; a second one waits for its turn. The one wait is that of a connection test
 * for the turn and a permit, or of a document for the turn, which is the service's few seconds (`TEST_PATIENCE`), which the tests
 * shorten through `SyncTestPatienceKey`, or lengthen where a document has to still be waiting.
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
        assertEquals("Other schema imports or connection tests are running: try again when they finish", problem.detail, what)
    }

    @Test
    fun `every import route answers 429 as a problem while the imports in the process and the readers are all taken`() = testApplication {
        configureApp()
        // The wait of a connection test for the turn is the service's few seconds; this test has no use for more than a moment of it.
        application { attributes.put(SyncTestPatienceKey, 200.milliseconds) }
        startApplication()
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
                // Two imports over a connection hold the two permits; only the one that has the turn is on a reader thread.
                val runs = busy.map {
                    val started = admin.postJson("/api/v1/databases/${it.id}/sync-runs", SyncRequest(preview = false))
                    assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
                    it.id to started.body<SyncRunResponse>().id
                }
                withTimeout(30_000) { while (holds.held.get() < 1) delay(25) }
                val service = application.attributes[SyncServiceKey]
                val held = service.pressure()
                assertEquals(
                    listOf(2, 2, 1, 2),
                    listOf(held.running, held.permits, held.connectorActive, held.connectorWorkers),
                    "the telemetry sees both imports, and one of them reading",
                )
                assertEquals(0L, held.refusals)

                admin.assertBusy(admin.postJson("/api/v1/databases/${third.id}/sync-runs", SyncRequest(preview = false)), "sync-runs")
                admin.assertBusy(
                    admin.postJson("/api/v1/databases/${document.id}/schema-document", SchemaDocumentRequest(schemas = emptyList())),
                    "schema-document",
                )

                // An import has the turn: a connection test waits for it (its patience, here a moment), then is turned away.
                admin.assertBusy(admin.post("/api/v1/databases/${third.id}/connection-test"), "connection-test")
                release.countDown()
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

    @Test
    fun `beside one import that runs, a document and a connection test are turned away and another import waits`() = testApplication {
        configureApp()
        application { attributes.put(SyncTestPatienceKey, 200.milliseconds) }
        startApplication()
        val admin = catalogAdmin()
        val release = CountDownLatch(1)
        ClickHouseStub().use { slow ->
            ClickHouseStub().use { quick ->
                val holds = StubFault.Holds(release)
                slow.fault = holds
                val running = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = clickHouseTo(slow.port))
                val other = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = clickHouseTo(quick.port))
                val document = admin.addDatabase()
                val schemas = SchemaDocumentRequest(schemas = listOf(SchemaSnapshot("public")))
                suspend fun start(databaseId: UInt): UInt {
                    val started = admin.postJson("/api/v1/databases/$databaseId/sync-runs", SyncRequest(preview = false))
                    assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
                    return started.body<SyncRunResponse>().id
                }
                try {
                    val first = start(running.id)
                    withTimeout(30_000) { while (holds.held.get() < 1) delay(25) }

                    admin.assertBusy(admin.postJson("/api/v1/databases/${document.id}/schema-document", schemas), "schema-document")
                    val runs = admin.get("/api/v1/databases/${document.id}/sync-runs").body<SyncRunPage>()
                    assertEquals(0, runs.total, "a call that is turned away leaves no run")
                    // A test takes the turn too: it connects to nothing beside the import.
                    admin.assertBusy(admin.post("/api/v1/databases/${other.id}/connection-test"), "connection-test")
                    val second = start(other.id)
                    release.countDown()

                    assertEquals(SyncStatus.SUCCEEDED, admin.awaitRun(running.id, first).run.status)
                    assertEquals(SyncStatus.SUCCEEDED, admin.awaitRun(other.id, second).run.status)
                    val again = admin.postJson("/api/v1/databases/${document.id}/schema-document", schemas)
                    assertEquals(HttpStatusCode.OK, again.status, again.bodyAsText())
                    assertEquals(2L, application.attributes[SyncServiceKey].pressure().refusals)
                } finally {
                    release.countDown()
                }
            }
        }
    }

    @Test
    fun `a database deleted while a document for it waits for the turn is not found, and gets no run`() = testApplication {
        configureApp()
        application { attributes.put(SyncTestPatienceKey, 20.seconds) }
        startApplication()
        val admin = catalogAdmin()
        val release = CountDownLatch(1)
        ClickHouseStub().use { stub ->
            val holds = StubFault.Holds(release)
            stub.fault = holds
            val running = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = clickHouseTo(stub.port))
            val document = admin.addDatabase()
            try {
                val started = admin.postJson("/api/v1/databases/${running.id}/sync-runs", SyncRequest(preview = false))
                assertEquals(HttpStatusCode.Accepted, started.status, started.bodyAsText())
                withTimeout(30_000) { while (holds.held.get() < 1) delay(25) }
                coroutineScope {
                    val schemas = SchemaDocumentRequest(schemas = listOf(SchemaSnapshot("public")))
                    val waiting = async { admin.postJson("/api/v1/databases/${document.id}/schema-document", schemas) }
                    // The second permit is the document's: by then it has found its database, and it cannot have the turn.
                    withTimeout(30_000) { while (application.attributes[SyncServiceKey].pressure().running < 2) delay(25) }
                    assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${document.id}").status)
                    release.countDown()
                    val answer = waiting.await()
                    assertEquals(HttpStatusCode.NotFound, answer.status, answer.bodyAsText())
                }
                val runs = suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("SELECT count(*) FROM sync_runs WHERE database_id = ").bind(document.id).long()
                }
                assertEquals(0L, runs)
                assertEquals(SyncStatus.SUCCEEDED, admin.awaitRun(running.id, started.body<SyncRunResponse>().id).run.status)
            } finally {
                release.countDown()
            }
        }
    }
}
