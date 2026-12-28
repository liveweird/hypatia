package ch.nokillswit

import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.integration.IntegrationClientAccessRequest
import ch.nokillswit.integration.IntegrationClientCreateResponse
import ch.nokillswit.integration.IntegrationClientListResponse
import ch.nokillswit.integration.IntegrationClientRequest
import ch.nokillswit.integration.IntegrationClientResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * A new key and a change of a key's access while somebody else holds the row of a database, as an import and a deletion do. The
 * requests go through the application, whose database makes one attempt for each transaction: three would triple the wait.
 */
class KeyDatabaseBusyTest {
    private val busyType = "urn:hypatia:database-busy"
    private val retry = "Nothing was changed; try again when that is done"
    private val revokeInstead = "To stop the key, revoke it: that does not wait and works at once"

    private suspend fun ApplicationTestBuilder.setUp(count: Int): Pair<HttpClient, List<DatabaseResponse>> {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        return admin to List(count) { admin.addDatabase() }
    }

    private fun name() = "key-busy-${UUID.randomUUID()}"

    private fun request(name: String, sees: List<UInt>) =
        IntegrationClientRequest(name, IntegrationScope.WRITE, seesAll = false, seesDatabaseIds = sees)

    private suspend fun HttpClient.key(sees: List<UInt> = emptyList()): UInt {
        val response = postJson("/api/v1/integration-clients", request(name(), sees))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body<IntegrationClientCreateResponse>().client.id
    }

    private suspend fun HttpClient.sees(id: UInt, databaseIds: List<UInt>, revision: Long = 0) = putJson(
        "/api/v1/integration-clients/$id/access",
        IntegrationClientAccessRequest(IntegrationScope.WRITE, false, databaseIds, true, emptyList(), revision),
    )

    private suspend fun HttpClient.client(id: UInt): IntegrationClientResponse = get("/api/v1/integration-clients/$id").body()

    private suspend fun holdDatabase(id: UInt) = holdLocks("SELECT id FROM databases WHERE id = $id FOR UPDATE")

    private fun CoroutineScope.timed(call: suspend () -> HttpResponse): Deferred<Pair<HttpResponse, Duration>> {
        val started = TimeSource.Monotonic.markNow()
        return async(Dispatchers.IO) {
            val response = call()
            response to started.elapsedNow()
        }
    }

    private suspend fun HttpResponse.assertBusy(names: List<String>, detail: String) {
        assertEquals(HttpStatusCode.Conflict, status, bodyAsText())
        val problem = body<ProblemDetail>()
        assertEquals(busyType, problem.type)
        assertEquals(names, problem.databases)
        assertEquals(detail, problem.detail)
    }

    /** The one wait of five seconds: not cut short, and neither tried again (three of them) nor left to the statement timeout. */
    private fun assertWaitedOnce(took: Duration) = assertTrue(took >= 4.5.seconds && took < 9.seconds, "took $took")

    @Test
    fun `a change gives up on a busy database after five seconds, names it and changes nothing, and a revoke does not wait`() =
        testApplication {
            val (admin, databases) = setUp(2)
            val (busy, free) = databases
            val id = admin.key(listOf(free.id))
            val before = admin.client(id)
            val holder = holdDatabase(busy.id)
            try {
                coroutineScope {
                    val change = timed { admin.sees(id, listOf(busy.id, free.id)) }
                    awaitBlockedBy(holder.pid)
                    val (response, took) = change.await()
                    response.assertBusy(
                        listOf(busy.name),
                        "The database \"${busy.name}\" is being imported or deleted. $retry. $revokeInstead",
                    )
                    assertWaitedOnce(took)
                    assertEquals(before, admin.client(id))

                    val again = timed { admin.sees(id, listOf(busy.id)) }
                    awaitBlockedBy(holder.pid)
                    val revoked = withContext(Dispatchers.IO) { admin.post("/api/v1/integration-clients/$id/revoke") }
                    assertEquals(HttpStatusCode.NoContent, revoked.status)
                    assertFalse(again.isCompleted, "the change ended before the revoke did")
                    assertEquals(HttpStatusCode.Conflict, again.await().first.status)
                }
            } finally {
                holder.release()
            }
            // Every other problem is what it was: the member of this one type is not written at all.
            val refused = admin.sees(id, listOf(busy.id))
            assertEquals(HttpStatusCode.Conflict, refused.status)
            assertFalse("databases" in refused.bodyAsText(), refused.bodyAsText())
        }

    @Test
    fun `the five seconds are for all the busy databases together, and only those still held are named`() = testApplication {
        val (admin, databases) = setUp(2)
        val (first, second) = databases.sortedBy { it.id }
        val id = admin.key()
        val holdsFirst = holdDatabase(first.id)
        val holdsSecond = holdDatabase(second.id)
        try {
            coroutineScope {
                val change = timed { admin.sees(id, listOf(first.id, second.id)) }
                awaitBlockedBy(holdsFirst.pid)
                delay(2.5.seconds)
                holdsFirst.release()
                awaitBlockedBy(holdsSecond.pid)
                val (response, took) = change.await()
                response.assertBusy(
                    listOf(second.name),
                    "The database \"${second.name}\" is being imported or deleted. $retry. $revokeInstead",
                )
                // A limit for each lock would be two and a half seconds and then five more.
                assertTrue(took >= 4.5.seconds && took < 7.4.seconds, "took $took")
            }
        } finally {
            holdsFirst.release()
            holdsSecond.release()
        }
    }

    @Test
    fun `a new key is not made for a busy database, and every held one is named`() = testApplication {
        val (admin, databases) = setUp(2)
        val name = name()
        val holders = databases.map { holdDatabase(it.id) }
        try {
            coroutineScope {
                val create = timed { admin.postJson("/api/v1/integration-clients", request(name, databases.map { it.id })) }
                val (response, took) = create.await()
                val names = databases.map { it.name }.sorted()
                response.assertBusy(
                    names,
                    "The databases ${names.joinToString { "\"$it\"" }} are being imported or deleted. $retry",
                )
                assertWaitedOnce(took)
            }
        } finally {
            holders.forEach { it.release() }
        }
        val newest = admin.get("/api/v1/integration-clients?pageSize=100&sort=-id").body<IntegrationClientListResponse>()
        assertTrue(newest.items.none { it.name == name }, "a refused request made a key")
    }

    @Test
    fun `a wait that ends in time succeeds, and a busy database that no list names delays nothing`() = testApplication {
        val (admin, databases) = setUp(2)
        val (listed, other) = databases
        val id = admin.key()
        val holder = holdDatabase(listed.id)
        try {
            coroutineScope {
                val change = async(Dispatchers.IO) { admin.sees(id, listOf(listed.id)) }
                val create = async(Dispatchers.IO) { admin.postJson("/api/v1/integration-clients", request(name(), listOf(listed.id))) }
                awaitBlockedBy(holder.pid)
                delay(1.seconds)
                holder.release()
                assertEquals(HttpStatusCode.NoContent, change.await().status)
                assertEquals(HttpStatusCode.Created, create.await().status)
            }
        } finally {
            holder.release()
        }
        val elsewhere = holdDatabase(other.id)
        try {
            coroutineScope {
                val (response, took) = timed { admin.sees(id, emptyList(), revision = 1) }.await()
                assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
                assertTrue(took < 4.seconds, "took $took")
                admin.key(listOf(listed.id))
            }
        } finally {
            elsewhere.release()
        }
    }

    /** The limit is for the databases alone: the client's row, locked after them, is waited for as before. */
    @Test
    fun `a change waits for the key's own row for longer than it waits for a database`() = testApplication {
        val (admin, databases) = setUp(1)
        val id = admin.key()
        val holder = holdLocks("SELECT id FROM integration_clients WHERE id = $id FOR UPDATE")
        try {
            coroutineScope {
                val change = async(Dispatchers.IO) { admin.sees(id, databases.map { it.id }) }
                awaitBlockedBy(holder.pid)
                delay(6.seconds)
                assertFalse(change.isCompleted, "the change gave up on the client's row")
                holder.release()
                assertEquals(HttpStatusCode.NoContent, change.await().status)
            }
        } finally {
            holder.release()
        }
    }
}
