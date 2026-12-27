package ch.nokillswit

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedOrigin
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionCounts
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionReopenRequest
import ch.nokillswit.suggestions.SuggestionSkip
import ch.nokillswit.suggestions.SuggestionSkipReason
import ch.nokillswit.suggestions.SuggestionStatus
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlinx.serialization.json.Json

/**
 * Deciding suggestions, the rejecting half: what a person's rejection does and does not touch, what an agent is told when it asks
 * for the same again, what happens to the suggestions of a database that is deleted, and who may decide at all. Suggestions are made
 * through the service (the agent's tool comes later) and decided through the route.
 */
class SuggestionDecisionTest {
    private class Key(val clientId: UInt, val serviceUserId: UInt)

    private class Stored(
        val id: UInt,
        val assetId: UInt,
        val subject: String,
        val status: String,
        val decidedBy: UInt?,
        val decidedAt: Long?,
        val reason: String?,
    )

    private class Shop(val admin: HttpClient, val adminId: UInt, val database: DatabaseResponse) {
        suspend fun id(path: String) = admin.assetAt(database.id, "${database.name}.public.$path").id

        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val (admin, adminId) = catalogAdminAndId()
        block(Shop(admin, adminId, admin.shopDatabase()))
    }

    private suspend fun key(block: suspend (Key) -> Unit) {
        val owner = TestUsers.seed(uniqueEmail("decision-owner"), "pw", role = UserRole.ADMIN)
        val name = "decision-${UUID.randomUUID().toString().take(8)}"
        val created = TestIntegrationClients.service.create(name, owner, IntegrationScope.WRITE)
        try {
            block(Key(created.id, created.serviceUserId))
        } finally {
            TestIntegrationClients.service.revoke(created.id)
        }
    }

    private suspend fun Key.suggest(vararg facts: SuggestedFact) =
        TestSuggestions.service.suggest(clientId, serviceUserId, facts.toList(), Reach.EVERYTHING)

    private suspend fun stored(key: Key): List<Stored> = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT * FROM suggestions WHERE client_id = ").bind(key.clientId).sql(" ORDER BY id").rows {
            Stored(
                it.id("id"), it.id("asset_id"), it.text("subject"), it.text("status"), it.idOrNull("decided_by"),
                it.longOrNull("decided_at"), it.textOrNull("reason"),
            )
        }
    }

    private suspend fun Key.ids(): List<UInt> = stored(this).map { it.id }

    private suspend fun HttpClient.reject(ids: List<UInt>, reason: String? = null): HttpResponse =
        postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(ids, reason))

    private suspend fun HttpClient.rejected(ids: List<UInt>, reason: String? = null): SuggestionDecisionResponse {
        val response = reject(ids, reason)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private fun notPending(vararg ids: UInt) = ids.map { SuggestionSkip(it, SuggestionSkipReason.NOT_PENDING) }

    private suspend fun HttpClient.reopened(id: UInt) {
        val response = reopen(id)
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    /** A `409` whose problem type is `urn:hypatia:suggestion-[why]`. */
    private suspend fun HttpResponse.assertConflict(why: String) {
        val text = bodyAsText()
        assertEquals(HttpStatusCode.Conflict, status, text)
        assertEquals("urn:hypatia:suggestion-$why", Json.decodeFromString<ProblemDetail>(text).type, text)
    }

    private suspend fun Shop.shown(id: UInt, status: String = "PENDING") = list("&status=$status&pageSize=100").items.single { it.id == id }

    private suspend fun HttpClient.waiting(asset: UInt): Int {
        val response = get("/api/v1/suggestions/counts?assetId=$asset")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<SuggestionCounts>().items.single().pending
    }

    private suspend fun Key.own(status: SuggestionStatus) = TestSuggestions.service.listOwn(
        clientId,
        SuggestionFilter(status = status),
        PageRequest(1, 100, listOf(SortField("id", descending = false))),
        Reach.EVERYTHING,
    ).items

    private suspend fun execute(sql: String) = suspendTransaction(sharedDatabaseForTests()) { SqlText(sql).execute() }

    @Test
    fun `a person rejects many suggestions at once with one reason, and the catalog does not notice`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                val name = shop.id("customers.name")
                val total = shop.id("orders.total")
                val classification = shop.admin.addClassification()
                key.suggest(
                    SuggestedDescription(email, "The address"),
                    SuggestedOrigin(name, DataOrigin.API_IMPORT),
                    SuggestedClassification(total, classification.id, add = true),
                    SuggestedDescription(name, "The full name"),
                )
                val ids = key.ids()
                val revisions = listOf(email, name, total).associateWith { shop.admin.assetDetail(it).asset.revision }
                val events = listOf(email, name, total).associateWith { shop.admin.assetEvents(it).size }

                val answer = catalogUser().rejected(ids.take(3), "  Too vague to keep  ")

                assertEquals(SuggestionDecisionResponse(3, 0, emptyList()), answer)
                val rows = stored(key)
                assertEquals(listOf("REJECTED", "REJECTED", "REJECTED", "PENDING"), rows.map { it.status })
                rows.take(3).forEach {
                    assertEquals("Too vague to keep", it.reason)
                    assertNotNull(it.decidedAt)
                    assertNotNull(it.decidedBy)
                    assertTrue(it.decidedBy != key.serviceUserId)
                }
                assertNull(rows.last().decidedAt)
                val rejected = shop.list("&status=REJECTED").items
                assertEquals(3, rejected.size)
                assertTrue(rejected.all { it.reason == "Too vague to keep" && it.decidedByName != null && it.condition == null })
                assertEquals(1L, shop.list().total)
                // Nothing the catalog says changed: no revision, no history line, no metadata.
                for (asset in listOf(email, name, total)) {
                    assertEquals(revisions.getValue(asset), shop.admin.assetDetail(asset).asset.revision)
                    assertEquals(events.getValue(asset), shop.admin.assetEvents(asset).size)
                }
                assertNull(shop.admin.assetDetail(email).asset.description)
                assertTrue(shop.admin.assetDetail(total).asset.classifications.isEmpty())
            }
        }
    }

    @Test
    fun `an id that is decided, replaced, closed, unknown or of a deleted asset is not pending, and the rest still go`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                val name = shop.id("customers.name")
                val total = shop.id("orders.total")
                key.suggest(SuggestedDescription(email, "First"), SuggestedDescription(name, "Name"), SuggestedDescription(total, "Total"))
                val replaced = key.ids().first()
                key.suggest(SuggestedDescription(email, "Second"))
                // The correction replaced the first row by a new one, which has the highest id.
                val (pending, deleted, taken) = key.ids()
                val person = catalogUser()
                person.rejected(listOf(taken))
                // A pending row whose asset is DELETED can only be made by hand: a deleted database closes its rows.
                execute("UPDATE assets SET state = 'DELETED' WHERE id = $total")
                val unknown = 2_000_000_000u

                val answer = person.rejected(listOf(replaced, taken, unknown, pending, deleted, pending), "Not now")

                assertEquals(SuggestionDecisionResponse(1, 0, notPending(replaced, taken, unknown, deleted)), answer)
                val rows = stored(key).associateBy { it.id }
                assertEquals("REJECTED", rows.getValue(pending).status)
                assertEquals("Not now", rows.getValue(pending).reason)
                // A decider cannot tell the ways apart: the deleted one is answered like the unknown one, and stays what it was.
                assertEquals("PENDING", rows.getValue(deleted).status)
                assertEquals(notPending(unknown), person.rejected(listOf(unknown)).skipped)
                assertEquals(notPending(deleted), person.rejected(listOf(deleted)).skipped)
                // What was decided before keeps its own decision, and the reason of this call is the new one's only.
                assertNull(rows.getValue(taken).reason)
            }
        }
    }

    @Test
    fun `a blank reason is none, a reason of 500 characters is kept, and a bad request decides nothing`() = testApplication {
        shop { shop ->
            key { key ->
                val columns = listOf("customers.email", "customers.name", "orders.total", "orders.id").map { shop.id(it) }
                key.suggest(*columns.map { SuggestedDescription(it, "About $it") }.toTypedArray())
                val ids = key.ids()
                val person = catalogUser()

                for (bad in listOf(
                    SuggestionRejectRequest(emptyList()),
                    SuggestionRejectRequest(List(501) { 1u + it.toUInt() }),
                    SuggestionRejectRequest(ids, "x".repeat(501)),
                    SuggestionRejectRequest(ids, "two\nlines"),
                    SuggestionRejectRequest(ids, "tab\tinside"),
                )) {
                    val response = person.postJson("/api/v1/suggestions/reject", bad)
                    assertEquals(HttpStatusCode.BadRequest, response.status, response.bodyAsText())
                }
                assertTrue(stored(key).all { it.status == "PENDING" })

                person.rejected(listOf(ids[0]), "   ")
                person.rejected(listOf(ids[1]), null)
                person.rejected(listOf(ids[2]), "é".repeat(500))
                val rows = stored(key)
                assertNull(rows[0].reason)
                assertNull(rows[1].reason)
                assertEquals("é".repeat(500), rows[2].reason)
                assertEquals("PENDING", rows[3].status)
            }
        }
    }

    @Test
    fun `a service account never decides, whoever calls and whatever the request says`() = testApplication {
        shop { shop ->
            key { key ->
                key { other ->
                    val email = shop.id("customers.email")
                    key.suggest(SuggestedDescription(email, "Mine"))
                    val id = key.ids().single()

                    // Not its own key's suggestion only: the table's check stops that, the service every service account.
                    for (agent in listOf(key.serviceUserId, other.serviceUserId, 2_000_000_000u)) {
                        assertFailsWith<ForbiddenException> { TestSuggestions.service.reject(listOf(id), "no", agent) }
                        // 403 wins over 400: the request is judged only for somebody who may decide.
                        assertFailsWith<ForbiddenException> { TestSuggestions.service.reject(emptyList(), "x".repeat(501), agent) }
                    }
                    assertEquals("PENDING", stored(key).single().status)
                }
            }
        }
    }

    @Test
    fun `an anonymous caller and an integration key may not reject`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "Mine"))
                val request = SuggestionRejectRequest(key.ids())
                assertEquals(HttpStatusCode.Unauthorized, jsonClient().postJson("/api/v1/suggestions/reject", request).status)
                val owner = TestUsers.seed(uniqueEmail("reject-bearer"), "pw")
                val (id, apiKey) = TestIntegrationClients.service.create("reject-bearer", owner, IntegrationScope.WRITE)
                try {
                    val withKey = jsonClient().post("/api/v1/suggestions/reject") {
                        header(HttpHeaders.Authorization, "Bearer $apiKey")
                        contentType(ContentType.Application.Json)
                        setBody(request)
                    }
                    assertEquals(HttpStatusCode.Unauthorized, withKey.status)
                } finally {
                    TestIntegrationClients.service.revoke(id)
                }
                assertEquals("PENDING", stored(key).single().status)
            }
        }
    }

    @Test
    fun `the same content again is refused with the newest reason and when, other content is accepted`() = testApplication {
        shop { shop ->
            key { first ->
                key { second ->
                    val email = shop.id("customers.email")
                    val classification = shop.admin.addClassification()
                    first.suggest(
                        SuggestedDescription(email, "Wrong wording"),
                        SuggestedOrigin(email, DataOrigin.CALCULATED),
                        SuggestedClassification(email, classification.id, add = true),
                    )
                    second.suggest(SuggestedDescription(email, "Wrong wording"))
                    val person = catalogUser()
                    // Both keys have it pending; the second key's row is the later one and is rejected later.
                    person.rejected(listOf(first.ids()[0]), "first thought")
                    person.rejected(second.ids(), "second thought")
                    person.rejected(first.ids().drop(1))
                    val description = stored(first).first()
                    val newest = stored(second).single()

                    // The key whose row was rejected, and every other key, are told, with the newest reason and its time.
                    for (asker in listOf(first, second)) {
                        val outcome = asker.suggest(SuggestedDescription(email, "Wrong wording"))
                        assertEquals(0, outcome.suggested)
                        assertEquals(0, outcome.unchanged)
                        val refusal = outcome.refused.single()
                        assertEquals(email, refusal.assetId)
                        assertEquals(SuggestionKind.DESCRIPTION, refusal.kind)
                        assertEquals("description", refusal.subject)
                        assertEquals("second thought", refusal.reason)
                        assertEquals(newest.decidedAt, refusal.rejectedAt)
                        assertTrue(refusal.rejectedAt >= checkNotNull(description.decidedAt))
                    }
                    assertEquals(1, stored(first).count { it.subject == "description" })

                    // A rejected mark without a reason is refused too, with no reason to give; the classification and the origin
                    // are other facts, each with its own memory.
                    val again = first.suggest(
                        SuggestedOrigin(email, DataOrigin.CALCULATED),
                        SuggestedClassification(email, classification.id, add = true),
                    )
                    assertEquals(listOf(SuggestionKind.ORIGIN, SuggestionKind.CLASSIFICATION), again.refused.map { it.kind })
                    assertTrue(again.refused.all { it.reason == null && it.rejectedAt > 0 })

                    // Other content of the same fact is a new suggestion; so is the same content for another asset.
                    val other = first.suggest(
                        SuggestedDescription(email, "Better wording"),
                        SuggestedOrigin(email, DataOrigin.API_IMPORT),
                        SuggestedDescription(shop.id("customers.name"), "Wrong wording"),
                    )
                    assertEquals(3, other.suggested)
                    assertTrue(other.refused.isEmpty())
                    assertEquals(3, other.pending)
                }
            }
        }
    }

    @Test
    fun `what the catalog already says is not refused, and another asset's rejection is no memory of this one`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                val name = shop.id("customers.name")
                key.suggest(SuggestedDescription(email, "Settled"))
                catalogUser().rejected(key.ids())
                val column = shop.admin.assetAt(shop.database.id, "${shop.database.name}.public.customers.email")
                shop.admin.annotateAsset(column, description = "Settled")

                val outcome = key.suggest(SuggestedDescription(email, "Settled"), SuggestedDescription(name, "Settled"))

                // The catalog says it for the email, so nothing is needed; the name never had it rejected.
                assertEquals(listOf(1, 1, 0), listOf(outcome.suggested, outcome.unchanged, outcome.refused.size))
            }
        }
    }

    @Test
    fun `a refusal leaves the key's pending row for the fact where it is`() = testApplication {
        shop { shop ->
            key { key ->
                key { rival ->
                    val email = shop.id("customers.email")
                    val person = catalogUser()
                    rival.suggest(SuggestedDescription(email, "Refused wording"))
                    person.rejected(rival.ids(), "No")
                    key.suggest(SuggestedDescription(email, "Pending wording"))
                    val pending = key.ids().single()

                    // The agent asks for what was refused, with another pending row of its own for the same fact: that stays.
                    val outcome = key.suggest(SuggestedDescription(email, "Refused wording"))

                    assertEquals(1, outcome.refused.size)
                    assertEquals(listOf(0, 0, 0, 1), listOf(outcome.suggested, outcome.unchanged, outcome.withdrawn, outcome.pending))
                    assertEquals(listOf(pending to "PENDING"), stored(key).map { it.id to it.status })
                    assertEquals(listOf("Pending wording"), shop.list("&clientId=${key.clientId}").items.map { it.text })

                    // The same content as its own pending row, which another key's rejected row also has: still refused, and still pending.
                    val name = shop.id("customers.name")
                    rival.suggest(SuggestedDescription(name, "Same words"))
                    key.suggest(SuggestedDescription(name, "Same words"))
                    person.rejected(listOf(rival.ids().last()))
                    val repeated = key.suggest(SuggestedDescription(name, "Same words"))
                    assertEquals(listOf(0, 0, 1), listOf(repeated.suggested, repeated.unchanged, repeated.refused.size))
                    assertEquals("PENDING", stored(key).last().status)
                }
            }
        }
    }

    @Test
    fun `a repeat that meets a rejection of its own row is refused and not taken for unchanged`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                key.suggest(SuggestedDescription(email, "Repeated"))
                val id = key.ids().single()
                val holder = holdLocks("SELECT id FROM suggestions WHERE id = $id FOR UPDATE")
                try {
                    coroutineScope {
                        val repeat = async(Dispatchers.IO) { key.suggest(SuggestedDescription(email, "Repeated")) }
                        try {
                            awaitBlockedBy(holder.pid)
                            // The person's rejection commits while the repeat waits for the row.
                            withContext(Dispatchers.IO) {
                                holder.connection.createStatement().use {
                                    it.executeUpdate(
                                        "UPDATE suggestions SET status = 'REJECTED', decided_by = ${shop.adminId}, decided_at = 42, " +
                                            "reason = 'Not like this' WHERE id = $id",
                                    )
                                }
                                holder.connection.commit()
                            }
                        } finally {
                            holder.release()
                        }
                        val outcome = repeat.await()
                        assertEquals(listOf(0, 0), listOf(outcome.suggested, outcome.unchanged))
                        val refusal = outcome.refused.single()
                        assertEquals("Not like this", refusal.reason)
                        assertEquals(42L, refusal.rejectedAt)
                    }
                    assertEquals(listOf("REJECTED"), stored(key).map { it.status })
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `deleting a database closes its pending suggestions and decides nothing else`() = testApplication {
        shop { shop ->
            key { key ->
                val elsewhere = shop.admin.shopDatabase()
                val email = shop.id("customers.email")
                val name = shop.id("customers.name")
                val classification = shop.admin.addClassification()
                val kept = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.email").id
                key.suggest(
                    SuggestedDescription(email, "Goes"),
                    SuggestedDescription(name, "Rejected before"),
                    SuggestedOrigin(email, DataOrigin.API_IMPORT),
                    SuggestedClassification(name, classification.id, add = true),
                    SuggestedDescription(kept, "Stays"),
                )
                val ids = key.ids()
                val (goes, rejectedBefore, origin) = ids
                val (mark, stays) = ids.drop(3)
                catalogUser().rejected(listOf(rejectedBefore), "Before the delete")

                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${shop.database.id}").status)

                val rows = stored(key).associateBy { it.id }
                for (closed in listOf(goes, origin, mark)) {
                    val row = rows.getValue(closed)
                    assertEquals("OBSOLETE", row.status)
                    assertEquals(shop.adminId, row.decidedBy)
                    assertNotNull(row.decidedAt)
                    assertNull(row.reason)
                }
                assertEquals("REJECTED", rows.getValue(rejectedBefore).status)
                assertEquals("Before the delete", rows.getValue(rejectedBefore).reason)
                assertEquals("PENDING", rows.getValue(stays).status)
                // Of the database that is gone nothing is listed any more, not even what was decided; the closed ones are not
                // pending for a decider either, and he is not told why.
                assertEquals(0L, shop.list("&status=OBSOLETE").total)
                assertEquals(0L, shop.list("&status=REJECTED").total)
                val again = catalogUser().rejected(listOf(goes, rejectedBefore))
                assertEquals(SuggestionDecisionResponse(0, 0, notPending(goes, rejectedBefore)), again)
                // What is closed no longer counts towards the key's limit: only the one that stays does.
                assertEquals(2, key.suggest(SuggestedDescription(kept, "Stays"), SuggestedOrigin(kept, DataOrigin.CALCULATED)).pending)
            }
        }
    }

    @Test
    fun `deleting a database waits for a decider that shares it, and leaves what that decider decided`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                val name = shop.id("customers.name")
                key.suggest(SuggestedDescription(email, "Being decided"), SuggestedDescription(name, "Left behind"))
                val (deciding, left) = key.ids()
                // What a decision holds in the middle of its work: the database's row shared, then its rows. What the delete waits
                // for is the database's row, which every decider shares first; the row lock itself cannot be met by a delete.
                val holder = holdLocks(
                    "SELECT id FROM databases WHERE id = ${shop.database.id} FOR SHARE",
                    "SELECT id FROM suggestions WHERE id = $deciding FOR UPDATE",
                )
                try {
                    coroutineScope {
                        val deleting = async(Dispatchers.IO) { shop.admin.delete("/api/v1/databases/${shop.database.id}") }
                        try {
                            awaitBlockedBy(holder.pid)
                            withContext(Dispatchers.IO) {
                                holder.connection.createStatement().use {
                                    it.executeUpdate(
                                        "UPDATE suggestions SET status = 'REJECTED', decided_by = ${shop.adminId}, decided_at = 42, " +
                                            "reason = 'Decided first' WHERE id = $deciding",
                                    )
                                }
                                holder.connection.commit()
                            }
                        } finally {
                            holder.release()
                        }
                        assertEquals(HttpStatusCode.NoContent, deleting.await().status)
                    }
                    val rows = stored(key).associateBy { it.id }
                    val decided = rows.getValue(deciding)
                    assertEquals(listOf("REJECTED", 42L, "Decided first"), listOf(decided.status, decided.decidedAt, decided.reason))
                    assertEquals("OBSOLETE", rows.getValue(left).status)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `deciding or suggesting in one database does not wait for the delete of another`() = testApplication {
        shop { shop ->
            key { key ->
                val elsewhere = shop.admin.shopDatabase()
                val email = shop.id("customers.email")
                val here = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.email").id
                val there = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.name").id
                key.suggest(
                    SuggestedDescription(email, "Goes with its database"),
                    SuggestedDescription(here, "Old"),
                    SuggestedDescription(there, "Other"),
                )
                val (_, correctable, rejectable) = key.ids()
                // What the delete of the first database holds in the middle of its work: its row, and the rows that name it.
                val holder = holdLocks(
                    "SELECT id FROM databases WHERE id = ${shop.database.id} FOR UPDATE",
                    "SELECT sg.id FROM suggestions sg JOIN assets a ON a.id = sg.asset_id WHERE sg.status = 'PENDING' " +
                        "AND a.database_id = ${shop.database.id} ORDER BY sg.id FOR UPDATE OF sg",
                )
                try {
                    // Waiting would only end when the lock is released, so the holder is let go before a failure leaves this scope.
                    val outcome = try {
                        withTimeout(15_000) {
                            val corrected = key.suggest(SuggestedDescription(here, "New"))
                            val answer = shop.admin.rejected(listOf(rejectable), "Elsewhere")
                            corrected to answer
                        }
                    } catch (waited: TimeoutCancellationException) {
                        holder.release()
                        throw AssertionError("a suggestion of another database waited for a delete", waited)
                    }
                    assertEquals(1, outcome.first.suggested)
                    assertEquals(SuggestionDecisionResponse(1, 0, emptyList()), outcome.second)
                    val rows = stored(key).associateBy { it.id }
                    assertNull(rows[correctable])
                    assertEquals("REJECTED", rows.getValue(rejectable).status)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a rejection is counted in the audit trail and neither its reason nor the suggested text is`() = testApplication {
        shop { shop ->
            key { key ->
                val columns = listOf("customers.email", "customers.name", "orders.total").map { shop.id(it) }
                val secret = "secret-${UUID.randomUUID()}"
                key.suggest(*columns.map { SuggestedDescription(it, "Suggested $secret wording $it") }.toTypedArray())
                val ids = key.ids()
                val person = catalogUser()
                val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    withAuditCapture { capture ->
                        person.rejected(ids.take(2) + 2_000_000_000u, "Reason with $secret")
                        val event = assertNotNull(capture.awaitEvent { it.message == "suggestion.rejected" })
                        assertTrue(event.hasKeyValue("suggestions", 2))
                        assertTrue(event.hasKeyValue("skipped", 1))
                        assertTrue(event.keyValuePairs.orEmpty().any { it.key == "byUserId" })

                        // A call that decided nothing changed nothing and says nothing.
                        person.rejected(ids.take(2), "Reason with $secret")
                        assertEquals(1, capture.events.count { it.message == "suggestion.rejected" })
                    }
                    val rendered = everything.events.joinToString("\n") { event ->
                        event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                    }
                    assertFalse(secret in rendered, "a reason or a suggested text reached a log")
                } finally {
                    everything.detach()
                }
            }
        }
    }

    @Test
    fun `two deciders with overlapping ids do not decide a row twice, the second waits and then skips it`() = testApplication {
        shop { shop ->
            key { key ->
                val columns = listOf("customers.email", "customers.name", "orders.total").map { shop.id(it) }
                key.suggest(*columns.map { SuggestedDescription(it, "About $it") }.toTypedArray())
                val (shared, own, _) = key.ids()
                // The first decider in the middle of its work: the database shared, the shared row locked.
                val holder = holdLocks(
                    "SELECT id FROM databases WHERE id = ${shop.database.id} FOR SHARE",
                    "SELECT id FROM suggestions WHERE id = $shared FOR UPDATE",
                )
                try {
                    coroutineScope {
                        val second = async(Dispatchers.IO) { catalogUser().rejected(listOf(shared, own), "Second") }
                        try {
                            awaitBlockedBy(holder.pid)
                            withContext(Dispatchers.IO) {
                                holder.connection.createStatement().use {
                                    it.executeUpdate(
                                        "UPDATE suggestions SET status = 'REJECTED', decided_by = ${shop.adminId}, decided_at = 42, " +
                                            "reason = 'First' WHERE id = $shared",
                                    )
                                }
                                holder.connection.commit()
                            }
                        } finally {
                            holder.release()
                        }
                        assertEquals(SuggestionDecisionResponse(1, 0, notPending(shared)), second.await())
                    }
                    val rows = stored(key).associateBy { it.id }
                    assertEquals("First", rows.getValue(shared).reason)
                    assertEquals("Second", rows.getValue(own).reason)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a decider that waits for the database while it is deleted is told not pending, with no error`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                key.suggest(SuggestedDescription(email, "About it"))
                val id = key.ids().single()
                // The delete in the middle of its work: the database's row, held until it commits.
                val holder = holdLocks("SELECT id FROM databases WHERE id = ${shop.database.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val deciding = async(Dispatchers.IO) { shop.admin.reject(listOf(id), "Too late") }
                        try {
                            awaitBlockedBy(holder.pid)
                            withContext(Dispatchers.IO) {
                                holder.connection.createStatement().use {
                                    it.executeUpdate("UPDATE suggestions SET status = 'OBSOLETE', decided_at = 42 WHERE id = $id")
                                    it.executeUpdate("UPDATE assets SET state = 'DELETED' WHERE database_id = ${shop.database.id}")
                                }
                                holder.connection.commit()
                            }
                        } finally {
                            holder.release()
                        }
                        val response = deciding.await()
                        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                        assertEquals(SuggestionDecisionResponse(0, 0, notPending(id)), response.body())
                    }
                    assertEquals("OBSOLETE", stored(key).single().status)
                } finally {
                    holder.release()
                }
            }
        }
    }

    // --- reopening a rejected suggestion -----------------------------------------------------------------------------------

    @Test
    fun `a person reopens a rejected suggestion, which waits again as the same row, and the catalog does not notice`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                key.suggest(SuggestedDescription(email, "The address"))
                val id = key.ids().single()
                val before = shop.shown(id)
                val rejecter = reviewer()
                rejecter.client.rejected(listOf(id), "Not like this")
                assertEquals(0, shop.admin.waiting(email))
                val revision = shop.admin.assetDetail(email).asset.revision
                val events = shop.admin.assetEvents(email).size
                val person = reviewer()

                withAuditCapture { capture ->
                    person.client.reopened(id)
                    val event = assertNotNull(capture.awaitEvent { it.message == "suggestion.reopened" })
                    assertTrue(event.hasKeyValue("byUserId", person.id.toLong()))
                    assertTrue(event.hasKeyValue("suggestionId", id.toLong()))
                    assertTrue(event.hasKeyValue("clientId", key.clientId.toLong()))
                    assertTrue(event.hasKeyValue("rejectedBy", rejecter.id.toLong()))
                }

                val row = stored(key).single()
                assertEquals(listOf(id, "PENDING"), listOf(row.id, row.status))
                assertNull(row.decidedBy)
                assertNull(row.decidedAt)
                assertNull(row.reason)
                val again = shop.shown(id)
                assertEquals(before.createdAt, again.createdAt)
                assertEquals("The address", again.text)
                assertEquals(SuggestionCondition.OK, again.condition)
                assertEquals(0L, shop.list("&status=REJECTED").total)
                assertEquals(1, shop.admin.waiting(email))
                val own = key.own(SuggestionStatus.PENDING).single()
                assertEquals(id, own.id)
                assertNull(own.reason)
                assertNull(own.decidedAt)
                assertEquals(revision, shop.admin.assetDetail(email).asset.revision)
                assertEquals(events, shop.admin.assetEvents(email).size)
                assertNull(shop.admin.assetDetail(email).asset.description)

                // The same content is waiting, not refused, and approving the reopened row enters it with the approver as author.
                val repeated = key.suggest(SuggestedDescription(email, "The address"))
                assertEquals(listOf(0, 1, 0), listOf(repeated.suggested, repeated.alreadyWaiting, repeated.refused.size))
                val approval = person.client.postJson("/api/v1/suggestions/$id/approve", SuggestionApproveOneRequest())
                assertEquals(HttpStatusCode.NoContent, approval.status, approval.bodyAsText())
                assertEquals("The address", shop.admin.assetDetail(email).asset.description)
                assertEquals(person.name, shop.admin.assetDetail(email).asset.annotatedByName)
            }
        }
    }

    @Test
    fun `only a rejected suggestion about an asset that is there can be reopened, and a service account never`() = testApplication {
        shop { shop ->
            key { key ->
                val gone = shop.admin.shopDatabase()
                val lost = shop.admin.assetAt(gone.id, "${gone.name}.public.customers.email").id
                val columns = listOf("customers.email", "customers.name", "orders.total", "orders.id").map { shop.id(it) }
                key.suggest(*(columns + lost).map { SuggestedDescription(it, "About $it") }.toTypedArray())
                val ids = key.ids()
                val (waiting, approved, obsolete) = ids
                val rejected = ids[3]
                val deleted = ids.last()
                val person = catalogUser()
                person.rejected(listOf(rejected, deleted))
                val approval = person.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(approved)))
                assertEquals(HttpStatusCode.OK, approval.status, approval.bodyAsText())
                execute("UPDATE suggestions SET status = 'OBSOLETE', decided_at = 42 WHERE id = $obsolete")
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${gone.id}").status)

                // 403 wins: a service account is refused before anything is read, whatever it asks about.
                for (id in listOf(rejected, waiting, deleted, 2_000_000_000u)) {
                    assertFailsWith<ForbiddenException> { TestSuggestions.service.reopen(id, decidedAtOf(id), key.serviceUserId) }
                }
                for (id in listOf(2_000_000_000u, deleted)) {
                    val response = person.reopen(id)
                    assertEquals(HttpStatusCode.NotFound, response.status, response.bodyAsText())
                }
                for (id in listOf(waiting, approved, obsolete)) person.reopen(id).assertConflict("not-rejected")
                person.reopened(rejected)
                person.reopen(rejected).assertConflict("not-rejected")
                assertEquals(
                    listOf("PENDING", "APPROVED", "OBSOLETE", "PENDING", "REJECTED"),
                    stored(key).map { it.status },
                )
            }
        }
    }

    @Test
    fun `a reopen that names an earlier rejection than the one that stands is refused, and changes nothing`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "The address"))
                val id = key.ids().single()
                val first = reviewer().client
                first.rejected(listOf(id), "Not like this")
                // Moved back, so that the two rejections cannot share a millisecond.
                execute("UPDATE suggestions SET decided_at = 42 WHERE id = $id")
                val seen = assertNotNull(shop.shown(id, "REJECTED").decidedAt)
                val second = reviewer()
                second.client.reopened(id)
                second.client.rejected(listOf(id), "Not this either")
                val standing = stored(key).single()

                withAuditCapture { capture ->
                    val late = first.reopen(id, seen)

                    late.assertConflict("decided-again")
                    assertFalse("Not this either" in late.bodyAsText(), late.bodyAsText())
                    assertFalse(second.name in late.bodyAsText(), late.bodyAsText())
                    assertTrue(capture.events.none { it.message.startsWith("suggestion.") })
                }

                val row = stored(key).single()
                assertEquals(listOf("REJECTED", "Not this either"), listOf(row.status, row.reason))
                assertEquals(second.id, row.decidedBy)
                assertEquals(standing.decidedAt, row.decidedAt)

                // Who has seen the rejection that stands takes it back.
                first.reopened(id)
                assertEquals("PENDING", stored(key).single().status)
            }
        }
    }

    @Test
    fun `a reopen that does not say which rejection was seen is 400, and reopens nothing`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "About it"))
                val id = key.ids().single()
                val person = catalogUser()
                person.rejected(listOf(id))
                for (body in listOf("""{}""", """{"decidedAt":null}""", """{"decidedAt":"soon"}""", """{"decidedAt":1.5}""", """""")) {
                    val response = person.post("/api/v1/suggestions/$id/reopen") {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
                }
                val noBody = person.post("/api/v1/suggestions/$id/reopen")
                assertEquals(HttpStatusCode.BadRequest, noBody.status, noBody.bodyAsText())
                assertEquals("REJECTED", stored(key).single().status)
            }
        }
    }

    @Test
    fun `an anonymous caller and an integration key may not reopen`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "Mine"))
                val id = key.ids().single()
                catalogUser().rejected(listOf(id))
                assertEquals(HttpStatusCode.Unauthorized, jsonClient().reopen(id).status)
                val owner = TestUsers.seed(uniqueEmail("reopen-bearer"), "pw")
                val (client, apiKey) = TestIntegrationClients.service.create("reopen-bearer", owner, IntegrationScope.WRITE)
                try {
                    val withKey = jsonClient().post("/api/v1/suggestions/$id/reopen") {
                        header(HttpHeaders.Authorization, "Bearer $apiKey")
                        contentType(ContentType.Application.Json)
                        setBody(SuggestionReopenRequest(decidedAtOf(id)))
                    }
                    assertEquals(HttpStatusCode.Unauthorized, withKey.status)
                } finally {
                    TestIntegrationClients.service.revoke(client)
                }
                assertEquals("REJECTED", stored(key).single().status)
            }
        }
    }

    @Test
    fun `a link whose other end left the catalog and a fact the key suggests anew are not reopened, and nothing changes`() =
        testApplication {
            shop { shop ->
                key { key ->
                    val other = shop.admin.shopDatabase()
                    val far = shop.admin.assetAt(other.id, "${other.name}.public.customers.email").id
                    val email = shop.id("customers.email")
                    key.suggest(SuggestedLink(LinkRequest(LinkKind.DUPLICATES, email, far)), SuggestedDescription(email, "First value"))
                    val (descriptions, links) = stored(key).partition { it.subject == "description" }
                    val (link, description) = links.single().id to descriptions.single().id
                    val person = catalogUser()
                    person.rejected(listOf(link, description), "Neither")
                    key.suggest(SuggestedDescription(email, "Second value"))
                    val newer = key.ids().max()
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${other.id}").status)

                    // That there is a newer rejection to read is said before what else stands in the way.
                    person.reopen(link, decidedAtOf(link) - 1).assertConflict("decided-again")
                    person.reopen(description, decidedAtOf(description) - 1).assertConflict("decided-again")
                    person.reopen(link).assertConflict("end-gone")
                    person.reopen(description).assertConflict("fact-waiting")

                    val rows = stored(key).associateBy { it.id }
                    val statuses = listOf(link, description, newer).map { rows.getValue(it).status }
                    assertEquals(listOf("REJECTED", "REJECTED", "PENDING"), statuses)
                    assertEquals(listOf("Neither", "Neither"), listOf(link, description).map { rows.getValue(it).reason })
                    // Once the newer one is decided, the older one can wait again.
                    person.rejected(listOf(newer))
                    person.reopened(description)
                }
            }
        }

    @Test
    fun `what a person rejected stays refused for every key while another rejection of it stands, and again after a new one`() =
        testApplication {
            shop { shop ->
                key { first ->
                    key { second ->
                        key { third ->
                            val email = shop.id("customers.email")
                            val name = shop.id("customers.name")
                            first.suggest(SuggestedDescription(email, "Same words"), SuggestedDescription(name, "Name words"))
                            second.suggest(SuggestedDescription(email, "Same words"))
                            val (words, names) = first.ids()
                            val person = reviewer().client
                            person.rejected(listOf(words, names, second.ids().single()), "No")

                            person.reopened(words)

                            assertEquals(SuggestionCondition.REJECTED_BEFORE, shop.shown(words).condition)
                            val bulk = person.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(words)))
                            assertEquals(HttpStatusCode.OK, bulk.status, bulk.bodyAsText())
                            assertEquals(
                                SuggestionDecisionResponse(0, 0, listOf(SuggestionSkip(words, SuggestionSkipReason.REJECTED_BEFORE))),
                                bulk.body(),
                            )
                            assertEquals(1, third.suggest(SuggestedDescription(email, "Same words")).refused.size)

                            // Its own rejection no longer stands once it is reopened, and stands again when it is rejected again.
                            person.reopened(names)
                            assertEquals(SuggestionCondition.OK, shop.shown(names).condition)
                            person.rejected(listOf(names))
                            assertEquals(1, third.suggest(SuggestedDescription(name, "Name words")).refused.size)
                            assertEquals(1, first.suggest(SuggestedDescription(name, "Name words")).refused.size)
                        }
                    }
                }
            }
        }

    @Test
    fun `a reopened suggestion says what changed since it was made`() = testApplication {
        shop { shop ->
            key { key ->
                val changed = shop.admin.assetAt(shop.database.id, "${shop.database.name}.public.customers.email")
                val removed = shop.id("customers.name")
                val marked = shop.id("orders.total")
                val classification = shop.admin.addClassification()
                key.suggest(
                    SuggestedDescription(changed.id, "Stale"),
                    SuggestedDescription(removed, "Of a column that leaves"),
                    SuggestedClassification(marked, classification.id, add = true),
                )
                val (stale, left, mark) = key.ids()
                val person = catalogUser()
                person.rejected(listOf(stale, left, mark))
                settle()
                shop.admin.annotateAsset(changed, description = "By hand, afterwards")
                val customers = CUSTOMERS_TABLE.copy(columns = CUSTOMERS_TABLE.columns.filterNot { it.name == "name" })
                shop.admin.importSchemas(shop.database.id, shopSchema().copy(tables = listOf(customers, ORDERS_TABLE, ORDER_TOTALS_VIEW)))
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${classification.id}").status)

                for (id in listOf(stale, left, mark)) person.reopened(id)

                assertEquals(
                    listOf(SuggestionCondition.CHANGED_SINCE, SuggestionCondition.ASSET_REMOVED, SuggestionCondition.CLASSIFICATION_GONE),
                    listOf(stale, left, mark).map { shop.shown(it).condition },
                )
            }
        }
    }

    @Test
    fun `a rejected suggestion of a revoked key is reopened and approved`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                key.suggest(SuggestedDescription(email, "From a key that left"))
                val id = key.ids().single()
                val person = catalogUser()
                person.rejected(listOf(id))
                TestIntegrationClients.service.revoke(key.clientId)

                person.reopened(id)

                val approval = person.postJson("/api/v1/suggestions/$id/approve", SuggestionApproveOneRequest())
                assertEquals(HttpStatusCode.NoContent, approval.status, approval.bodyAsText())
                assertEquals("From a key that left", shop.admin.assetDetail(email).asset.description)
            }
        }
    }

    @Test
    fun `a reopened suggestion is a waiting row like any other for its key, and another key's does not stand in its way`() =
        testApplication {
            shop { shop ->
                key { key ->
                    key { other ->
                        val email = shop.id("customers.email")
                        key.suggest(SuggestedDescription(email, "Mine"))
                        val id = key.ids().single()
                        val person = catalogUser()
                        person.rejected(listOf(id))
                        other.suggest(SuggestedDescription(email, "Theirs"))

                        person.reopened(id)

                        assertEquals(2, shop.admin.waiting(email))
                        assertEquals(1, TestSuggestions.service.withdraw(key.clientId, listOf(id), Reach.EVERYTHING).withdrawn)
                        // Taken back, so the rejection went with the row: the same content is a new waiting one.
                        assertEquals(1, key.suggest(SuggestedDescription(email, "Mine")).suggested)
                        assertTrue(key.ids().single() != id)
                    }
                }
            }
        }

    @Test
    fun `a negative or non-numeric id and a missing body are 400, and decide nothing`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "About it"))
                val person = catalogUser()
                for (body in listOf("""{"ids":[-1]}""", """{"ids":["abc"]}""", """{"ids":[1.5]}""", """{"ids":"1"}""", """{}""", """""")) {
                    val response = person.post("/api/v1/suggestions/reject") {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
                }
                val noBody = person.post("/api/v1/suggestions/reject")
                assertEquals(HttpStatusCode.BadRequest, noBody.status, noBody.bodyAsText())
                assertEquals("PENDING", stored(key).single().status)
            }
        }
    }
}
