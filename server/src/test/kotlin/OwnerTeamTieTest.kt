package ch.nokillswit

import ch.nokillswit.auth.hashPassword
import ch.nokillswit.catalog.OwnerList
import ch.nokillswit.catalog.OwnerRequest
import ch.nokillswit.catalog.OwnerResponse
import ch.nokillswit.catalog.OwnerTeamRequest
import ch.nokillswit.catalog.OwnerToadieTeam
import ch.nokillswit.catalog.ToadieTeamState
import ch.nokillswit.integration.IntegrationClientServiceKey
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnectionServiceKey
import ch.nokillswit.toadie.ToadieEntity
import ch.nokillswit.toadie.ToadieScheduleKey
import ch.nokillswit.toadie.ToadieSourceKey
import ch.nokillswit.users.User
import ch.nokillswit.users.UserRole
import ch.nokillswit.users.UserService
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Tying an owner to a team of Toadie (`catalog/OwnerService.kt`). The copy and the connection are one for a whole database, so these
 * tests have the schedule's own, empty it before each of them, and give every entity an id and a name of its own.
 */
class OwnerTeamTieTest {
    private companion object {
        const val TAKEN = "urn:hypatia:toadie-team-taken"
        const val NOT_READY = "urn:hypatia:toadie-not-ready"
        const val TIED = "urn:hypatia:owner-tied"
    }

    private val toadie = ChangingToadie()
    private lateinit var app: Application
    private val tag = freshName("tie")
    private val ids = AtomicInteger(Random.nextInt(1_000_000, 2_000_000_000))

    @BeforeTest
    fun emptyCopy() {
        ScheduledCopyDatabase.emptyCopy()
    }

    private suspend fun ApplicationTestBuilder.readingToadie(vararg extra: Pair<String, String>) {
        configureApp(
            "postgres.jdbcUrl" to ScheduledCopyDatabase.jdbcUrl,
            "postgres.r2dbcUrl" to ScheduledCopyDatabase.r2dbcUrl,
            *extra,
        )
        application {
            attributes.put(ToadieSourceKey, toadie)
            app = this
        }
        startApplication()
        app.attributes[ToadieConnectionServiceKey].saveForTest()
        ScheduledCopyDatabase.postponeClock()
    }

    private suspend fun ApplicationTestBuilder.administratorAndId(): Pair<HttpClient, UInt> {
        val email = uniqueEmail("owner-tie")
        val id = UserService(ScheduledCopyDatabase.database).create(
            User(name = "Test", email = email, passwordHash = hashPassword("pw", cost = 4), role = UserRole.ADMIN, language = "en"),
        )
        return authedClient(email, "pw") to id
    }

    private suspend fun ApplicationTestBuilder.administrator() = administratorAndId().first

    private fun team(identifier: String, title: String = "The $identifier", blueprint: String = "_team") =
        ToadieEntity(ids.incrementAndGet().toUInt(), blueprint, identifier, title, emptyList(), emptyList())

    private suspend fun toadieSays(vararg entities: ToadieEntity) {
        toadie.says(entities.toList())
        val attempt = checkNotNull(app.attributes[ToadieScheduleKey].refresher()).refresh(asked = true)
        assertTrue(attempt is ToadieAttempt.Published, "$attempt")
    }

    private suspend fun HttpClient.addOwner(): OwnerResponse {
        val key = freshName("o")
        val response = postJson("/api/v1/owners", OwnerRequest(key, "Name of $key"))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        return response.body()
    }

    private fun path(owner: UInt) = "/api/v1/owners/$owner/toadie-team"

    private suspend fun HttpClient.tie(owner: UInt, identifier: String): HttpResponse = putJson(path(owner), OwnerTeamRequest(identifier))

    private suspend fun HttpClient.tied(owner: UInt, identifier: String) {
        val response = tie(owner, identifier)
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.untie(owner: UInt): HttpResponse = delete(path(owner))

    /** What the owner says of its team, the same read by itself and in the list. */
    private suspend fun HttpClient.teamOf(owner: UInt): OwnerToadieTeam? {
        val read: OwnerResponse = get("/api/v1/owners/$owner").body()
        assertEquals(read, get("/api/v1/owners").body<OwnerList>().items.single { it.id == owner })
        return read.toadieTeam
    }

    private fun current(entity: ToadieEntity) = OwnerToadieTeam(entity.identifier, entity.title, ToadieTeamState.CURRENT, null, true)

    /** A problem without a `type` of its own says `about:blank`. */
    private suspend fun HttpResponse.assertProblem(status: HttpStatusCode, detail: String, type: String = "about:blank"): ProblemDetail {
        assertEquals(status, this.status, bodyAsText())
        val problem = body<ProblemDetail>()
        assertContains(problem.detail.orEmpty(), detail)
        assertEquals(type, problem.type)
        return problem
    }

    /** As an accepted reading leaves a tie that it cannot tell the team of. */
    private fun setAside(owner: UInt, entity: ToadieEntity) = ScheduledCopyDatabase.sql(
        "UPDATE owners SET toadie_team_id = NULL, toadie_team_last_id = ${entity.id}, " +
            "toadie_team_last_identifier = '${entity.identifier}', toadie_team_last_title = '${entity.title}' WHERE id = $owner",
    )

    @Test
    fun `an owner is tied to a team of the copy and says so, and follows the entity through a rename`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        assertNull(admin.teamOf(owner.id))

        admin.tied(owner.id, payments.identifier)

        assertEquals(current(payments), admin.teamOf(owner.id))
        val renamed = payments.copy(identifier = "$tag-money", title = "Money")
        toadieSays(renamed)
        assertEquals(current(renamed), admin.teamOf(owner.id))
    }

    @Test
    fun `tying again is the same, and another identifier replaces the tie`() = testApplication {
        readingToadie()
        val admin = administrator()
        val first = team("$tag-first")
        val second = team("$tag-second")
        toadieSays(first, second)
        val owner = admin.addOwner()
        admin.tied(owner.id, first.identifier)

        admin.tied(owner.id, first.identifier)
        assertEquals(current(first), admin.teamOf(owner.id))

        admin.tied(owner.id, second.identifier)
        assertEquals(current(second), admin.teamOf(owner.id))
        // The team that was left is free.
        admin.tied(admin.addOwner().id, first.identifier)
    }

    @Test
    fun `a team belongs to one owner, and the refusal points at it`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        val other = admin.addOwner()
        admin.tied(owner.id, payments.identifier)

        val problem = admin.tie(other.id, payments.identifier)
            .assertProblem(HttpStatusCode.Conflict, "Another owner has this team", TAKEN)

        assertEquals("/api/v1/owners/${owner.id}", problem.instance)
        assertNull(admin.teamOf(other.id))
        // A deleted owner holds none, whatever its row says.
        ScheduledCopyDatabase.sql("UPDATE owners SET marked_as_deleted = TRUE WHERE id = ${owner.id}")
        admin.tied(other.id, payments.identifier)
        assertEquals(current(payments), admin.teamOf(other.id))
    }

    /** The other tie is not seen by this one before it writes: the index refuses it, and the answer still points at the winner. */
    @Test
    fun `the loser of two ties of one free team at once is pointed at the winner`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val winner = admin.addOwner()
        val loser = admin.addOwner()
        val first = holdLocks(
            "UPDATE owners SET toadie_team_id = ${payments.id} WHERE id = ${winner.id}",
            url = ScheduledCopyDatabase.jdbcUrl,
        )
        try {
            coroutineScope {
                val second = async { admin.tie(loser.id, payments.identifier) }
                awaitWaitingFor(first.pid)
                withContext(Dispatchers.IO) { first.connection.commit() }
                val problem = second.await().assertProblem(HttpStatusCode.Conflict, "Another owner has this team", TAKEN)
                assertEquals("/api/v1/owners/${winner.id}", problem.instance)
            }
        } finally {
            first.release()
        }
        assertNull(admin.teamOf(loser.id))
    }

    /**
     * As above, and the winner gives the team up before it is looked for: a lock on the table that queues behind the two ties is
     * granted when the loser's transaction ends, and so comes before the lookup.
     */
    @Test
    fun `a winner that can no longer be found leaves the refusal without instance`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val winner = admin.addOwner()
        val loser = admin.addOwner()
        val first = holdLocks(
            "UPDATE owners SET toadie_team_id = ${payments.id} WHERE id = ${winner.id}",
            url = ScheduledCopyDatabase.jdbcUrl,
        )
        try {
            coroutineScope {
                val second = async { admin.tie(loser.id, payments.identifier) }
                awaitWaitingFor(first.pid)
                val givenUp = async(Dispatchers.IO) {
                    ScheduledCopyDatabase.connect().use { db ->
                        db.autoCommit = false
                        db.createStatement().use { statement ->
                            statement.execute("LOCK TABLE owners IN ACCESS EXCLUSIVE MODE")
                            statement.execute("UPDATE owners SET toadie_team_id = NULL WHERE id = ${winner.id}")
                        }
                        db.commit()
                    }
                }
                awaitAny("SELECT count(*) FROM pg_stat_activity WHERE query LIKE 'LOCK TABLE owners %' AND wait_event_type = 'Lock'")
                withContext(Dispatchers.IO) { first.connection.commit() }
                givenUp.await()
                val problem = second.await().assertProblem(HttpStatusCode.Conflict, "Another owner has this team", TAKEN)
                assertNull(problem.instance)
            }
        } finally {
            first.release()
        }
    }

    @Test
    fun `only a team that is in the copy can be tied, and only to an owner there is`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        val gone = team("$tag-gone")
        val service = team("$tag-service", blueprint = "service")
        toadieSays(payments, gone, service)
        ScheduledCopyDatabase.sql("UPDATE toadie_entities SET gone_since = 1 WHERE id = ${gone.id}")
        val owner = admin.addOwner()

        for (identifier in listOf("$tag-nobody", gone.identifier, service.identifier, payments.identifier.uppercase())) {
            admin.tie(owner.id, identifier).assertProblem(HttpStatusCode.BadRequest, "identifier must be that of a team in Toadie")
        }
        admin.tie(owner.id, "").assertProblem(HttpStatusCode.BadRequest, "identifier must not be empty")
        admin.tie(owner.id, "two words").assertProblem(HttpStatusCode.BadRequest, "identifier must not contain")
        admin.tie(owner.id, "i".repeat(201)).assertProblem(HttpStatusCode.BadRequest, "at most 200")
        admin.tie(999_999_999u, payments.identifier).assertProblem(HttpStatusCode.NotFound, "Owner not found")
        assertNull(admin.teamOf(owner.id))

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${owner.id}").status)
        admin.tie(owner.id, payments.identifier).assertProblem(HttpStatusCode.NotFound, "Owner not found")
        admin.untie(owner.id).assertProblem(HttpStatusCode.NotFound, "Owner not found")
    }

    @Test
    fun `nothing is tied while Toadie is not read or a reading is held back`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        val owner = admin.addOwner()

        admin.tie(owner.id, payments.identifier).assertProblem(HttpStatusCode.Conflict, "Toadie has not been read yet", NOT_READY)

        toadieSays(payments)
        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")
        admin.tie(owner.id, payments.identifier)
            .assertProblem(HttpStatusCode.Conflict, "A reading of Toadie is held back", NOT_READY)

        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = NULL WHERE id = 1")
        app.attributes[ToadieConnectionServiceKey].saveForTest(apiKey = null, enabled = false)
        admin.tie(owner.id, payments.identifier)
            .assertProblem(HttpStatusCode.Conflict, "not switched on", "urn:hypatia:toadie-not-enabled")
        assertNull(admin.teamOf(owner.id))
    }

    @Test
    fun `a tie waits for a publish that holds the status row and judges what that committed`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        val publish = holdLocks(
            "UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1",
            url = ScheduledCopyDatabase.jdbcUrl,
        )
        try {
            coroutineScope {
                val tie = async { admin.tie(owner.id, payments.identifier) }
                awaitWaitingFor(publish.pid)
                // The status row first: whoever waits for it holds no owner, which the publish may still want.
                assertOwnerRowFree(owner.id)
                withContext(Dispatchers.IO) { publish.connection.commit() }
                tie.await().assertProblem(HttpStatusCode.Conflict, "A reading of Toadie is held back", NOT_READY)
            }
        } finally {
            publish.release()
        }
    }

    @Test
    fun `an untie waits for a publish that holds the status row, holding no owner meanwhile`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        admin.tied(owner.id, payments.identifier)
        val publish = holdStatusRow()
        try {
            coroutineScope {
                val untie = async { admin.untie(owner.id) }
                awaitWaitingFor(publish.pid)
                assertOwnerRowFree(owner.id)
                publish.release()
                assertEquals(HttpStatusCode.NoContent, untie.await().status)
            }
        } finally {
            publish.release()
        }
    }

    /** Takes the 5 s that the share is waited for. */
    @Test
    fun `a tie goes on with the copy of before when the status row stays held`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        val publish = holdStatusRow()
        try {
            val waited = measureTime { admin.tied(owner.id, payments.identifier) }
            assertTrue(waited >= 4.seconds, "the share was not waited for: $waited")
            assertEquals(current(payments), admin.teamOf(owner.id))
        } finally {
            publish.release()
        }
    }

    private suspend fun holdStatusRow() =
        holdLocks("SELECT id FROM toadie_status WHERE id = 1 FOR UPDATE", url = ScheduledCopyDatabase.jdbcUrl)

    /** Fails at once where somebody holds the owner. */
    private fun assertOwnerRowFree(owner: UInt) =
        ScheduledCopyDatabase.sql("SELECT id FROM owners WHERE id = $owner FOR UPDATE NOWAIT")

    private suspend fun awaitWaitingFor(holder: Int) =
        awaitAny("SELECT count(*) FROM pg_stat_activity WHERE $holder = ANY(pg_blocking_pids(pid))")

    private suspend fun awaitAny(count: String) = withContext(Dispatchers.IO) {
        withTimeout(20.seconds) {
            ScheduledCopyDatabase.connect().use { db ->
                while (db.createStatement().use { s -> s.executeQuery(count).use { it.next() && it.getInt(1) == 0 } }) {
                    delay(20.milliseconds)
                }
            }
        }
    }

    @Test
    fun `untying takes the tie off, also while a reading is held back or Toadie is not read, and then finds none`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        val retail = team("$tag-retail")
        toadieSays(payments, retail)
        val held = admin.addOwner()
        val owner = admin.addOwner()
        admin.tied(held.id, retail.identifier)
        admin.tied(owner.id, payments.identifier)

        ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = 'REVISION_WENT_BACK' WHERE id = 1")
        assertEquals(HttpStatusCode.NoContent, admin.untie(held.id).status)
        assertNull(admin.teamOf(held.id))
        app.attributes[ToadieConnectionServiceKey].saveForTest(apiKey = null, enabled = false)

        assertEquals(HttpStatusCode.NoContent, admin.untie(owner.id).status)

        assertNull(admin.teamOf(owner.id))
        admin.untie(owner.id).assertProblem(HttpStatusCode.NotFound, "The owner is tied to no team")
        admin.untie(999_999_999u).assertProblem(HttpStatusCode.NotFound, "Owner not found")
    }

    @Test
    fun `an owner that is tied cannot be deleted until it is untied`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        admin.tied(owner.id, payments.identifier)

        admin.delete("/api/v1/owners/${owner.id}").assertProblem(HttpStatusCode.Conflict, "untie it first", TIED)
        assertEquals(current(payments), admin.teamOf(owner.id))

        assertEquals(HttpStatusCode.NoContent, admin.untie(owner.id).status)
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/owners/${owner.id}").status)
    }

    @Test
    fun `a team that is gone or set aside reads as gone, and a set aside one is in nobody's way`() = testApplication {
        readingToadie()
        val admin = administrator()
        val payments = team("$tag-payments")
        toadieSays(payments)
        val owner = admin.addOwner()
        admin.tied(owner.id, payments.identifier)

        ScheduledCopyDatabase.sql("UPDATE toadie_entities SET gone_since = 7 WHERE id = ${payments.id}")
        val gone = OwnerToadieTeam(payments.identifier, payments.title, ToadieTeamState.GONE, 7, true)
        assertEquals(gone, admin.teamOf(owner.id))

        ScheduledCopyDatabase.sql("UPDATE toadie_entities SET gone_since = NULL WHERE id = ${payments.id}")
        setAside(owner.id, payments)
        assertEquals(gone.copy(goneSince = null), admin.teamOf(owner.id))
        admin.delete("/api/v1/owners/${owner.id}").assertProblem(HttpStatusCode.Conflict, "untie it first", TIED)
        val other = admin.addOwner()
        admin.tied(other.id, payments.identifier)

        assertEquals(HttpStatusCode.NoContent, admin.untie(owner.id).status)
        assertNull(admin.teamOf(owner.id))
        // The first owner keeps the name it took, so the second cannot have it.
        assertEquals(current(payments).copy(nameFollows = false), admin.teamOf(other.id))
    }

    @Test
    fun `changes of a tie are audited with ids, also the team given up, and never with what Toadie calls a team`() = testApplication {
        readingToadie()
        val (admin, adminId) = administratorAndId()
        val payments = team("$tag-payments", title = "$tag-title")
        val retail = team("$tag-retail", title = "$tag-other")
        toadieSays(payments, retail)
        val owner = admin.addOwner()
        withAuditCapture { capture ->
            suspend fun event(name: String, teamId: UInt) = assertNotNull(
                capture.awaitEvent {
                    it.message == name && it.hasKeyValue("ownerId", owner.id.toLong()) &&
                        it.hasKeyValue("toadieTeamId", teamId.toLong())
                },
                name,
            ).also { assertTrue(it.hasKeyValue("byUserId", adminId.toLong()), name) }

            fun ofThisOwner(name: String) =
                capture.events.filter { it.message == name && it.hasKeyValue("ownerId", owner.id.toLong()) }

            admin.tied(owner.id, payments.identifier)
            val first = event("owner.team_tied", payments.id)
            assertFalse(first.keyValuePairs.orEmpty().any { it.key == "previousToadieTeamId" }, "there was no team before")
            admin.tied(owner.id, payments.identifier)
            admin.tied(owner.id, retail.identifier)
            val replaced = event("owner.team_tied", retail.id)
            assertTrue(replaced.hasKeyValue("previousToadieTeamId", payments.id.toLong()))
            assertEquals(2, ofThisOwner("owner.team_tied").size, "tying the same team again changed nothing")
            assertEquals(HttpStatusCode.NoContent, admin.untie(owner.id).status)
            event("owner.team_untied", retail.id)

            val values = capture.events.flatMap { e -> e.keyValuePairs.orEmpty().map { it.value.toString() } + e.formattedMessage }
            val names = listOf(payments, retail).flatMap { listOf(it.identifier, it.title) }
            assertFalse(values.any { value -> names.any { it in value } }, "a name of a team in the audit trail")
        }
    }

    @Test
    fun `list_owners says nothing of the team of a tied owner but the name it took`() = testApplication {
        readingToadie("integration.enabled" to "true")
        val (admin, adminId) = administratorAndId()
        val payments = team("$tag-payments", title = "$tag-title")
        toadieSays(payments)
        val owner = admin.addOwner()
        admin.tied(owner.id, payments.identifier)
        // A key of this application's own database, which the shared test clients do not write to.
        val name = "agent-$tag"
        val created = app.attributes[IntegrationClientServiceKey].create(name, adminId, KeyAccess.toEverything(IntegrationScope.READ))
        val agent = McpAgent(jsonClient(), created.apiKey, created.id, name, created.serviceUserId)

        var page = 1
        var listed: JsonObject? = null
        while (listed == null) {
            val arguments = mcpArgs("page" to page++, "pageSize" to 100)
            val answer = agent.answer("list_owners", arguments)
            for (word in listOf(payments.identifier, "toadie")) {
                assertFalse(word in answer, "list_owners says $word")
            }
            val items = agent.call("list_owners", arguments).items
            assertTrue(items.isNotEmpty(), "the owner is not listed")
            listed = items.singleOrNull { it["key"]?.jsonPrimitive?.content == owner.key }
        }
        assertEquals(setOf("key", "name", "assets"), listed.keys)
        assertEquals(payments.title, listed["name"]?.jsonPrimitive?.content)
    }
}
