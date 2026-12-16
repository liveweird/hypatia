package ch.nokillswit

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetMetadataRequest
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestedOrigin
import ch.nokillswit.suggestions.SuggestedOriginNote
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionSkip
import ch.nokillswit.suggestions.SuggestionSkipReason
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Deciding suggestions, the approving half: what becomes metadata and under whose name, what is only marked, what is left and why,
 * what happens to the rows of one batch among themselves, and that an approval and a hand edit of the same field meet in the
 * lock order the persistence document promises, in both orders. Suggestions are made through the service (the agent's tool comes
 * later) and decided through the route.
 */
class SuggestionApprovalTest {
    private class Key(val clientId: UInt, val serviceUserId: UInt, val name: String)

    private class Reviewer(val client: HttpClient, val id: UInt, val name: String)

    private class Stored(
        val id: UInt,
        val status: String,
        val decidedBy: UInt?,
        val decidedAt: Long?,
        val reason: String?,
    )

    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        fun path(path: String) = "${database.name}.public.$path"

        suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, path(path))

        suspend fun id(path: String) = asset(path).id

        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }
    }

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        block(Shop(admin, admin.shopDatabase()))
    }

    private suspend fun ApplicationTestBuilder.reviewer(): Reviewer {
        val email = uniqueEmail("approver")
        val name = "Reviewer ${UUID.randomUUID().toString().take(8)}"
        val id = TestUsers.seed(email, "pw", name = name, role = UserRole.USER)
        return Reviewer(authedClient(email, "pw"), id, name)
    }

    private suspend fun key(block: suspend (Key) -> Unit) {
        val owner = TestUsers.seed(uniqueEmail("approval-owner"), "pw", role = UserRole.ADMIN)
        val name = "approval-${UUID.randomUUID().toString().take(8)}"
        val created = TestIntegrationClients.service.create(name, owner, IntegrationScope.WRITE)
        try {
            block(Key(created.id, created.serviceUserId, name))
        } finally {
            TestIntegrationClients.service.revoke(created.id)
        }
    }

    private suspend fun Key.suggest(vararg facts: SuggestedFact) = TestSuggestions.service.suggest(clientId, serviceUserId, facts.toList())

    private suspend fun stored(key: Key): List<Stored> = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT * FROM suggestions WHERE client_id = ").bind(key.clientId).sql(" ORDER BY id").rows {
            Stored(it.id("id"), it.text("status"), it.idOrNull("decided_by"), it.longOrNull("decided_at"), it.textOrNull("reason"))
        }
    }

    private suspend fun Key.ids(): List<UInt> = stored(this).map { it.id }

    private suspend fun execute(sql: String) = suspendTransaction(sharedDatabaseForTests()) { SqlText(sql).execute() }

    private suspend fun HttpClient.approve(ids: List<UInt>): HttpResponse =
        postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))

    private suspend fun HttpClient.approved(ids: List<UInt>): SuggestionDecisionResponse {
        val response = approve(ids)
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.rejected(ids: List<UInt>, reason: String? = null): SuggestionDecisionResponse {
        val response = postJson("/api/v1/suggestions/reject", ch.nokillswit.suggestions.SuggestionRejectRequest(ids, reason))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private fun skipped(vararg skips: Pair<UInt, SuggestionSkipReason>) = skips.map { SuggestionSkip(it.first, it.second) }

    private fun notPending(ids: List<UInt>) = ids.map { SuggestionSkip(it, SuggestionSkipReason.NOT_PENDING) }

    /**
     * What a hand edit leaves behind is its event, which a classification suggestion is judged by when the event is at or after the
     * suggestion (same millisecond included, to fail closed); so a test lets a millisecond pass between its setup and its suggestions.
     */
    private suspend fun settle() = delay(5)

    /**
     * [count] classifications inserted by SQL, so that the registry of a hundred, which every test of the suite shares, is not used
     * up through the route, with keys [keyLength] characters long (a long key makes a short list of them too long for a history
     * line). They are removed again with everything that names them, which no route does for a suggestion.
     */
    private suspend fun <T> withFillers(count: Int, keyLength: Int = 20, block: suspend (List<UInt>) -> T): T {
        val prefix = "appr-${UUID.randomUUID().toString().take(8)}-"
        try {
            suspendTransaction(sharedDatabaseForTests()) {
                for (n in 0 until count) {
                    val key = (prefix + "n$n").padEnd(keyLength, 'x')
                    SqlText("INSERT INTO classifications (key, name, category, color) VALUES (").bind(key).sql(", ")
                        .bind("Filler $n").sql(", 'OTHER', 'gray')").execute()
                }
            }
            val ids = suspendTransaction(sharedDatabaseForTests()) {
                SqlText("SELECT id FROM classifications WHERE key LIKE ").bind("$prefix%").sql(" ORDER BY id").rows { it.id("id") }
            }
            return block(ids)
        } finally {
            suspendTransaction(sharedDatabaseForTests()) {
                val named = SqlText("SELECT id FROM classifications WHERE key LIKE ").bind("$prefix%").rows { it.id("id") }
                if (named.isNotEmpty()) {
                    SqlText("DELETE FROM suggestions WHERE classification_id = ").bindAnyId(named).execute()
                    SqlText("DELETE FROM asset_classifications WHERE classification_id = ").bindAnyId(named).execute()
                    SqlText("DELETE FROM classifications WHERE id = ").bindAnyId(named).execute()
                }
            }
        }
    }

    private suspend fun HttpClient.revision(asset: UInt) = assetDetail(asset).asset.revision

    private suspend fun HttpClient.eventCount(asset: UInt) = assetEvents(asset).size

    /** The newest history line of [asset]. */
    private suspend fun HttpClient.lastEvent(asset: UInt) = assetEvents(asset).first()

    private suspend fun status(id: UInt): String = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT status FROM suggestions WHERE id = ").bind(id).rows { it.text("status") }.single()
    }

    @Test
    fun `a person approves many at once, ready rows become metadata under the approver's name, one event per asset names the keys`() =
        testApplication {
            shop { shop ->
                key { first ->
                    key { second ->
                        val email = shop.asset("customers.email")
                        val name = shop.asset("customers.name")
                        val total = shop.asset("orders.total")
                        val classification = shop.admin.addClassification()
                        first.suggest(
                            SuggestedDescription(email.id, "The address"),
                            SuggestedOrigin(email.id, DataOrigin.API_IMPORT),
                            SuggestedDescription(name.id, "The full name"),
                            SuggestedClassification(total.id, classification.id, add = true),
                        )
                        second.suggest(SuggestedOriginNote(name.id, "Imported nightly"))
                        val ids = first.ids() + second.ids()
                        val person = reviewer()
                        val assets = listOf(email.id, name.id, total.id)
                        val revisions = assets.associateWith { shop.admin.revision(it) }
                        val events = assets.associateWith { shop.admin.eventCount(it) }

                        val answer = person.client.approved(ids)

                        assertEquals(SuggestionDecisionResponse(5, 3, emptyList()), answer)
                        // One revision and one history line per asset, however many facts it took.
                        for (asset in assets) {
                            assertEquals(revisions.getValue(asset) + 1, shop.admin.revision(asset))
                            assertEquals(events.getValue(asset) + 1, shop.admin.eventCount(asset))
                            val event = shop.admin.lastEvent(asset)
                            assertEquals(AssetEventType.METADATA_CHANGED, event.type)
                            // The approver is the author; the keys are named by what they suggested.
                            assertEquals(person.id, event.userId)
                            assertFalse(event.byAgent)
                        }
                        assertEquals(first.name, shop.admin.lastEvent(email.id).params["suggestedBy"])
                        assertEquals("description,origin", shop.admin.lastEvent(email.id).params["changed"])
                        assertEquals("${first.name}, ${second.name}", shop.admin.lastEvent(name.id).params["suggestedBy"])
                        assertEquals(first.name, shop.admin.lastEvent(total.id).params["suggestedBy"])
                        val detail = shop.admin.assetDetail(email.id).asset
                        assertEquals("The address", detail.description)
                        assertEquals(DataOrigin.API_IMPORT, detail.origin)
                        assertEquals(person.name, detail.annotatedByName)
                        assertEquals("Imported nightly", shop.admin.assetDetail(name.id).asset.originNote)
                        val added = suspendTransaction(sharedDatabaseForTests()) {
                            SqlText("SELECT added_by FROM asset_classifications WHERE asset_id = ").bind(total.id)
                                .rows { it.id("added_by") }
                        }
                        assertEquals(listOf(person.id), added)
                        // What was approved is metadata like any other: the asset shows it, the classification filter finds it.
                        assertEquals(listOf(classification.id), shop.admin.assetDetail(total.id).asset.classifications.map { it.id })
                        val query = "kind=COLUMN&databaseId=${shop.database.id}&classification=${classification.key}"
                        val found = shop.admin.get("/api/v1/assets?$query")
                        assertEquals(listOf(total.id), found.body<AssetPage>().items.map { it.id })
                        // The rows say who decided; nothing is pending any more.
                        for (row in stored(first) + stored(second)) {
                            assertEquals(listOf("APPROVED", person.id), listOf(row.status, row.decidedBy))
                            assertNotNull(row.decidedAt)
                            assertNull(row.reason)
                        }
                        assertEquals(0L, shop.list().total)
                        assertEquals(5L, shop.list("&status=APPROVED").total)

                        // A second go at the same ids decides nothing and writes nothing.
                        assertEquals(SuggestionDecisionResponse(0, 0, notPending(ids)), person.client.approved(ids))
                        assertEquals(events.getValue(email.id) + 1, shop.admin.eventCount(email.id))
                    }
                }
            }
        }

    @Test
    fun `what the catalog already says is marked approved with no event and no revision`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.asset("customers.email")
                val total = shop.asset("orders.total")
                val classification = shop.admin.addClassification()
                key.suggest(SuggestedDescription(email.id, "Same words"), SuggestedClassification(total.id, classification.id, add = true))
                shop.admin.annotateAsset(email, description = "Same words")
                shop.admin.annotateAsset(total, classificationIds = listOf(classification.id))
                val revisions = listOf(email.id, total.id).associateWith { shop.admin.revision(it) }
                val events = listOf(email.id, total.id).associateWith { shop.admin.eventCount(it) }
                val person = reviewer()
                // A pending row the catalog already says is shown so, and an approval takes it as such.
                assertEquals(listOf("ALREADY_SO", "ALREADY_SO"), shop.list().items.map { it.condition?.name })

                assertEquals(SuggestionDecisionResponse(2, 0, emptyList()), person.client.approved(key.ids()))

                for (asset in listOf(email.id, total.id)) {
                    assertEquals(revisions.getValue(asset), shop.admin.revision(asset))
                    assertEquals(events.getValue(asset), shop.admin.eventCount(asset))
                }
                assertEquals(listOf("APPROVED", "APPROVED"), stored(key).map { it.status })
                assertEquals(person.id, stored(key).first().decidedBy)
            }
        }
    }

    @Test
    fun `every other condition is skipped with its reason and stays pending, while the ready rows still apply`() = testApplication {
        shop { shop ->
            key { first ->
                key { second ->
                    val changed = shop.asset("customers.email")
                    val rival = shop.asset("customers.name")
                    val removed = shop.asset("orders.total")
                    val gone = shop.asset("orders.id")
                    val ready = shop.asset("customers.id")
                    val goneClassification = shop.admin.addClassification()
                    first.suggest(
                        SuggestedDescription(changed.id, "Stale"),
                        SuggestedDescription(rival.id, "From the first"),
                        SuggestedDescription(removed.id, "Of a column that left"),
                        SuggestedClassification(gone.id, goneClassification.id, add = true),
                        SuggestedDescription(ready.id, "Fine"),
                    )
                    second.suggest(SuggestedDescription(rival.id, "From the second"))
                    shop.admin.annotateAsset(changed, description = "By hand, afterwards")
                    execute("UPDATE assets SET state = 'REMOVED' WHERE id = ${removed.id}")
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${goneClassification.id}").status)
                    val (stale, firstRival, leftColumn) = first.ids()
                    val (mark, fine) = first.ids().drop(3)
                    val secondRival = second.ids().single()
                    val before = listOf(changed, rival, removed, gone).associate { it.id to shop.admin.revision(it.id) }
                    val person = reviewer()

                    val answer = person.client.approved(listOf(stale, firstRival, secondRival, leftColumn, mark, fine))

                    assertEquals(
                        SuggestionDecisionResponse(
                            1, 1,
                            skipped(
                                stale to SuggestionSkipReason.CHANGED_SINCE,
                                firstRival to SuggestionSkipReason.RIVAL,
                                secondRival to SuggestionSkipReason.RIVAL,
                                leftColumn to SuggestionSkipReason.ASSET_REMOVED,
                                mark to SuggestionSkipReason.CLASSIFICATION_GONE,
                            ),
                        ),
                        answer,
                    )
                    assertEquals("Fine", shop.admin.assetDetail(ready.id).asset.description)
                    assertEquals("By hand, afterwards", shop.admin.assetDetail(changed.id).asset.description)
                    assertNull(shop.admin.assetDetail(rival.id).asset.description)
                    for ((asset, revision) in before) assertEquals(revision, shop.admin.revision(asset))
                    // What was skipped is still waiting, and is judged again on its own: once the rival goes, the other one is ready.
                    assertEquals(listOf("PENDING", "PENDING", "PENDING", "PENDING", "APPROVED"), stored(first).map { it.status })
                    person.client.rejected(listOf(firstRival))
                    assertEquals(SuggestionDecisionResponse(1, 1, emptyList()), person.client.approved(listOf(secondRival)))
                    assertEquals("From the second", shop.admin.assetDetail(rival.id).asset.description)
                }
            }
        }
    }

    @Test
    fun `a suggested link is skipped with its own reason and nothing else of the batch is held back`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.id("customers.email")
                val name = shop.id("customers.name")
                key.suggest(SuggestedDescription(email, "Fine"))
                // A link suggestion cannot be made yet; the row is what a later step will store.
                execute(
                    """INSERT INTO suggestions (client_id, suggested_by, asset_id, asset_path, kind, action, subject, link_kind, target_id,
                           target_path, status, created_at)
                       VALUES (${key.clientId}, ${key.serviceUserId}, $email, 'p', 'LINK', 'ADD', 'link:DUPLICATES:$name', 'DUPLICATES',
                           $name, 'q', 'PENDING', 1)""",
                )
                val (description, link) = key.ids()

                val answer = reviewer().client.approved(listOf(link, description))

                assertEquals(SuggestionDecisionResponse(1, 1, skipped(link to SuggestionSkipReason.LINK_REFUSED)), answer)
                assertEquals("PENDING", status(link))
                assertEquals("Fine", shop.admin.assetDetail(email).asset.description)
            }
        }
    }

    @Test
    fun `the same id twice counts once, and two rivals sent together are both skipped`() = testApplication {
        shop { shop ->
            key { first ->
                key { second ->
                    val email = shop.asset("customers.email")
                    val name = shop.asset("customers.name")
                    first.suggest(SuggestedDescription(email.id, "Once"), SuggestedDescription(name.id, "From the first"))
                    second.suggest(SuggestedDescription(name.id, "From the second"))
                    val (once, firstRival) = first.ids()
                    val secondRival = second.ids().single()
                    val events = shop.admin.eventCount(email.id)
                    val person = reviewer()

                    val answer = person.client.approved(listOf(once, once, firstRival, secondRival, once))

                    assertEquals(
                        SuggestionDecisionResponse(
                            1, 1,
                            skipped(firstRival to SuggestionSkipReason.RIVAL, secondRival to SuggestionSkipReason.RIVAL),
                        ),
                        answer,
                    )
                    assertEquals(events + 1, shop.admin.eventCount(email.id))
                    assertNull(shop.admin.assetDetail(name.id).asset.description)
                    // A rival that was NOT sent holds the one that was back all the same: the person has not seen to it.
                    assertEquals(skipped(firstRival to SuggestionSkipReason.RIVAL), person.client.approved(listOf(firstRival)).skipped)
                }
            }
        }
    }

    @Test
    fun `classifications that pass the limit of 50 only together, the first fits, the second is skipped, a removal makes room`() =
        testApplication {
            shop { shop ->
                key { key ->
                    withFillers(51) { classifications ->
                        val column = shop.asset("customers.email")
                        val held = classifications.take(49)
                        shop.admin.annotateAsset(column, classificationIds = held)
                        settle()
                        val (fits, tooMany) = classifications.drop(49)
                        key.suggest(
                            SuggestedClassification(column.id, fits, add = true),
                            SuggestedClassification(column.id, tooMany, add = true),
                        )
                        val (fitsRow, tooManyRow) = key.ids()
                        val person = reviewer()

                        // Sent in the other order, still the lower id fits.
                        val answer = person.client.approved(listOf(tooManyRow, fitsRow))

                        assertEquals(SuggestionDecisionResponse(1, 1, skipped(tooManyRow to SuggestionSkipReason.LIMIT)), answer)
                        assertEquals(50, shop.admin.assetDetail(column.id).asset.classifications.size)
                        assertEquals("PENDING", status(tooManyRow))

                        // At the limit an addition alone is skipped, and what else the asset was to get still goes in, as its one change.
                        key.suggest(SuggestedDescription(column.id, "Words"))
                        val words = key.ids().last()
                        val revision = shop.admin.revision(column.id)
                        val alone = person.client.approved(listOf(tooManyRow, words))
                        assertEquals(SuggestionDecisionResponse(1, 1, skipped(tooManyRow to SuggestionSkipReason.LIMIT)), alone)
                        assertEquals(revision + 1, shop.admin.revision(column.id))
                        assertEquals(50, shop.admin.assetDetail(column.id).asset.classifications.size)

                        // With a removal in the same batch both go, the removal first.
                        key.suggest(SuggestedClassification(column.id, held.first(), add = false))
                        val removal = key.ids().last()
                        assertEquals(SuggestionDecisionResponse(2, 1, emptyList()), person.client.approved(listOf(tooManyRow, removal)))
                        val now = shop.admin.assetDetail(column.id).asset.classifications.map { it.id }.toSet()
                        assertEquals(50, now.size)
                        assertTrue(tooMany in now && held.first() !in now)
                    }
                }
            }
        }

    @Test
    fun `the newest decision wins, an approval outweighs an earlier rejection and a rejection an earlier approval`() = testApplication {
        shop { shop ->
            key { first ->
                key { second ->
                    val email = shop.asset("customers.email")
                    val person = reviewer()
                    // Both keys have the same words pending; the person turns the first down and takes the second.
                    first.suggest(SuggestedDescription(email.id, "Settled wording"))
                    second.suggest(SuggestedDescription(email.id, "Settled wording"))
                    person.client.rejected(first.ids(), "Not yet")
                    assertEquals(SuggestionDecisionResponse(1, 1, emptyList()), person.client.approved(second.ids()))
                    shop.admin.annotateAsset(email, description = "Changed by hand")

                    // The rejection is older than the approval of the same content, so asking again is no longer refused.
                    val again = first.suggest(SuggestedDescription(email.id, "Settled wording"))
                    assertEquals(listOf(1, 0), listOf(again.suggested, again.refused.size))

                    // Rejected now, it is the newest decision, and the same words are refused again.
                    person.client.rejected(first.ids().takeLast(1), "No, really")
                    shop.admin.annotateAsset(email, description = "Changed again")
                    val refused = first.suggest(SuggestedDescription(email.id, "Settled wording"))
                    assertEquals(listOf(0, 1), listOf(refused.suggested, refused.refused.size))
                    assertEquals("No, really", refused.refused.single().reason)
                    // Other words were never decided.
                    assertEquals(1, first.suggest(SuggestedDescription(email.id, "Other wording")).suggested)
                }
            }
        }
    }

    @Test
    fun `an approval that a person edited is not an approval of the content, so it outweighs no rejection`() = testApplication {
        shop { shop ->
            key { first ->
                key { second ->
                    val email = shop.asset("customers.email")
                    val person = reviewer()
                    first.suggest(SuggestedDescription(email.id, "Edited later"))
                    second.suggest(SuggestedDescription(email.id, "Edited later"))
                    person.client.rejected(first.ids())
                    person.client.approved(second.ids())
                    // The step that edits before approving marks the row so; nothing makes such a row yet.
                    execute("UPDATE suggestions SET edited = TRUE WHERE id = ${second.ids().single()}")
                    shop.admin.annotateAsset(email, description = "Changed by hand")

                    val again = first.suggest(SuggestedDescription(email.id, "Edited later"))

                    assertEquals(listOf(0, 1), listOf(again.suggested, again.refused.size))
                }
            }
        }
    }

    @Test
    fun `a service account never approves, whoever calls, and the refusal wins over a bad request`() = testApplication {
        shop { shop ->
            key { key ->
                key { other ->
                    val email = shop.id("customers.email")
                    key.suggest(SuggestedDescription(email, "Mine"))
                    val id = key.ids().single()
                    for (agent in listOf(key.serviceUserId, other.serviceUserId, 2_000_000_000u)) {
                        assertFailsWith<ForbiddenException> { TestSuggestions.service.approve(listOf(id), agent) }
                        assertFailsWith<ForbiddenException> { TestSuggestions.service.approve(emptyList(), agent) }
                    }
                    assertEquals("PENDING", status(id))
                    assertNull(shop.admin.assetDetail(email).asset.description)
                }
            }
        }
    }

    @Test
    fun `an anonymous caller and an integration key may not approve, and a plain user may`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "Mine"))
                val request = SuggestionApproveRequest(key.ids())
                assertEquals(HttpStatusCode.Unauthorized, jsonClient().postJson("/api/v1/suggestions/approve", request).status)
                val owner = TestUsers.seed(uniqueEmail("approve-bearer"), "pw")
                val (id, apiKey) = TestIntegrationClients.service.create("approve-bearer", owner, IntegrationScope.WRITE)
                try {
                    val withKey = jsonClient().post("/api/v1/suggestions/approve") {
                        header(HttpHeaders.Authorization, "Bearer $apiKey")
                        contentType(ContentType.Application.Json)
                        setBody(request)
                    }
                    assertEquals(HttpStatusCode.Unauthorized, withKey.status)
                } finally {
                    TestIntegrationClients.service.revoke(id)
                }
                assertEquals("PENDING", stored(key).single().status)
                assertEquals(1, catalogUser().approved(key.ids()).decided)
            }
        }
    }

    @Test
    fun `a bad request decides nothing`() = testApplication {
        shop { shop ->
            key { key ->
                key.suggest(SuggestedDescription(shop.id("customers.email"), "About it"))
                val person = reviewer().client
                for (bad in listOf(SuggestionApproveRequest(emptyList()), SuggestionApproveRequest(List(501) { 1u + it.toUInt() }))) {
                    assertEquals(HttpStatusCode.BadRequest, person.approve(bad.ids).status)
                }
                for (body in listOf("""{"ids":[-1]}""", """{"ids":["abc"]}""", """{"ids":[1.5]}""", """{"ids":"1"}""", """{}""", "")) {
                    val response = person.post("/api/v1/suggestions/approve") {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
                }
                assertEquals(HttpStatusCode.BadRequest, person.post("/api/v1/suggestions/approve").status)
                assertEquals("PENDING", stored(key).single().status)
                // 500 ids is the limit and fine; unknown ones are only not pending.
                assertEquals(500, person.approved(List(500) { 2_000_000_000u + it.toUInt() }).skipped.size)
            }
        }
    }

    @Test
    fun `an approval is counted in the audit trail, with the change it made, and the text is not in it`() = testApplication {
        shop { shop ->
            key { key ->
                val columns = listOf("customers.email", "customers.name", "orders.total").map { shop.id(it) }
                val secret = "secret-${UUID.randomUUID()}"
                key.suggest(*columns.map { SuggestedDescription(it, "Suggested $secret wording $it") }.toTypedArray())
                val ids = key.ids()
                val person = reviewer()
                val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    withAuditCapture { capture ->
                        person.client.approved(ids.take(2) + 2_000_000_000u)
                        val approved = assertNotNull(capture.awaitEvent { it.message == "suggestion.approved" })
                        assertTrue(approved.hasKeyValue("suggestions", 2))
                        assertTrue(approved.hasKeyValue("changed", 2))
                        assertTrue(approved.hasKeyValue("skipped", 1))
                        assertTrue(approved.hasKeyValue("byUserId", person.id.toLong()))
                        val bulk = assertNotNull(capture.awaitEvent { it.message == "asset.metadata_bulk_updated" })
                        assertTrue(bulk.hasKeyValue("assets", 2))
                        assertTrue(bulk.hasKeyValue("changed", 2))

                        // A call that decided nothing changed nothing and says nothing; one that only marked rows is not a change.
                        person.client.approved(ids.take(2))
                        assertEquals(1, capture.events.count { it.message == "suggestion.approved" })
                        shop.admin.annotateAsset(shop.asset("orders.total"), description = "Suggested $secret wording ${columns[2]}")
                        val bulks = capture.events.count { it.message == "asset.metadata_bulk_updated" }
                        person.client.approved(ids.takeLast(1))
                        assertEquals(2, capture.events.count { it.message == "suggestion.approved" })
                        assertEquals(bulks, capture.events.count { it.message == "asset.metadata_bulk_updated" })
                    }
                    val rendered = everything.events.joinToString("\n") { event ->
                        event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                    }
                    assertFalse(secret in rendered, "a suggested text reached a log")
                    // Nor is the text in the history it wrote: an event names the fields, never their words.
                    assertFalse(shop.admin.lastEvent(columns[0]).params.values.any { secret in it })
                } finally {
                    everything.detach()
                }
            }
        }
    }

    @Test
    fun `a hand edit that commits while an approval waits for the asset is not overwritten`() = testApplication {
        shop { shop ->
            key { key ->
                val column = shop.asset("customers.email")
                val classification = shop.admin.addClassification()
                key.suggest(SuggestedDescription(column.id, "The agent's words"))
                val id = key.ids().single()
                val person = reviewer()
                // What stalls the hand edit midway: it holds the asset row and waits for the classification it hands out.
                val holder = holdLocks("SELECT id FROM classifications WHERE id = ${classification.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val handEdit = async(Dispatchers.IO) {
                            shop.admin.annotateAsset(column, description = "By hand", classificationIds = listOf(classification.id))
                        }
                        awaitBlockedBy(holder.pid)
                        val approving = async(Dispatchers.IO) { person.client.approved(listOf(id)) }
                        try {
                            // The approval is queued behind the hand edit, which is stuck behind the holder: it is the second to go.
                            awaitBlockedBehindWaiterOf(holder.pid)
                        } finally {
                            holder.release()
                        }
                        handEdit.await()
                        assertEquals(SuggestionDecisionResponse(0, 0, skipped(id to SuggestionSkipReason.CHANGED_SINCE)), approving.await())
                    }
                    assertEquals("By hand", shop.admin.assetDetail(column.id).asset.description)
                    assertEquals("PENDING", status(id))
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `an approval that is ahead of a hand edit of the same field makes the hand edit's revision stale`() = testApplication {
        shop { shop ->
            key { key ->
                val column = shop.asset("customers.email")
                val classification = shop.admin.addClassification()
                key.suggest(
                    SuggestedDescription(column.id, "The agent's words"),
                    SuggestedClassification(column.id, classification.id, add = true),
                )
                val person = reviewer()
                val revision = shop.admin.revision(column.id)
                // What stalls the approval in the middle of its work: it holds the asset row and waits for the classification.
                val holder = holdLocks("SELECT id FROM classifications WHERE id = ${classification.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val approving = async(Dispatchers.IO) { person.client.approved(key.ids()) }
                        awaitBlockedBy(holder.pid)
                        val handEdit = async(Dispatchers.IO) {
                            shop.admin.putJson(
                                "/api/v1/assets/${column.id}/metadata",
                                AssetMetadataRequest("By hand", null, null, emptyList(), revision),
                            )
                        }
                        try {
                            awaitBlockedBehindWaiterOf(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(SuggestionDecisionResponse(2, 1, emptyList()), approving.await())
                        assertEquals(HttpStatusCode.Conflict, handEdit.await().status)
                    }
                    val detail = shop.admin.assetDetail(column.id).asset
                    assertEquals("The agent's words", detail.description)
                    assertEquals(revision + 1, detail.revision)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `two approvers of overlapping ids, the second waits for the row, then skips it, and the asset gets one event`() = testApplication {
        shop { shop ->
            key { key ->
                val email = shop.asset("customers.email")
                val name = shop.asset("customers.name")
                val total = shop.asset("orders.total")
                val classification = shop.admin.addClassification()
                key.suggest(
                    SuggestedDescription(email.id, "Shared"),
                    SuggestedDescription(name.id, "Own of the second"),
                    SuggestedClassification(total.id, classification.id, add = true),
                )
                val (shared, own, mark) = key.ids()
                val first = reviewer()
                val second = reviewer()
                val events = shop.admin.eventCount(email.id)
                // The first approver has its rows and its assets and waits for the classification, which is held.
                val holder = holdLocks("SELECT id FROM classifications WHERE id = ${classification.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val firstApproving = async(Dispatchers.IO) { first.client.approved(listOf(mark, shared)) }
                        awaitBlockedBy(holder.pid)
                        val secondApproving = async(Dispatchers.IO) { second.client.approved(listOf(shared, own)) }
                        try {
                            awaitBlockedBehindWaiterOf(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(SuggestionDecisionResponse(2, 2, emptyList()), firstApproving.await())
                        assertEquals(SuggestionDecisionResponse(1, 1, notPending(listOf(shared))), secondApproving.await())
                    }
                    val rows = stored(key).associateBy { it.id }
                    assertEquals(first.id, rows.getValue(shared).decidedBy)
                    assertEquals(first.id, rows.getValue(mark).decidedBy)
                    assertEquals(second.id, rows.getValue(own).decidedBy)
                    assertEquals(events + 1, shop.admin.eventCount(email.id))
                    assertEquals(first.id, shop.admin.lastEvent(email.id).userId)
                } finally {
                    holder.release()
                }
            }
        }
    }

    @Test
    fun `a suggestion about an asset of a deleted database is told not pending, and nothing is applied`() = testApplication {
        shop { shop ->
            key { key ->
                val column = shop.id("customers.email")
                key.suggest(SuggestedDescription(column, "Too late"))
                val id = key.ids().single()
                val person = reviewer()
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${shop.database.id}").status)
                assertEquals(SuggestionDecisionResponse(0, 0, notPending(listOf(id))), person.client.approved(listOf(id)))
                assertEquals("OBSOLETE", status(id))
            }
        }
    }

    @Test
    fun `a mark that somebody took off and put back is not taken off in bulk, and another classification's change does not matter`() =
        testApplication {
            shop { shop ->
                key { key ->
                    val column = shop.asset("customers.email")
                    val (x, y, z) = (1..3).map { shop.admin.addClassification().id }
                    shop.admin.annotateAsset(column, classificationIds = listOf(x, y))
                    settle()
                    key.suggest(SuggestedClassification(column.id, x, add = false), SuggestedClassification(column.id, y, add = false))
                    val (removeX, removeY) = key.ids()
                    // A person takes X off and puts it back on purpose, then gives another mark: the asset is as it was, and the removal
                    // of X is not what they wanted. The removal of Y never was touched.
                    shop.admin.annotateAsset(column, classificationIds = listOf(y))
                    shop.admin.annotateAsset(column, classificationIds = listOf(x, y))
                    shop.admin.annotateAsset(column, classificationIds = listOf(x, y, z))
                    assertEquals(listOf("CHANGED_SINCE", "OK"), shop.list().items.sortedBy { it.id }.map { it.condition?.name })

                    val answer = reviewer().client.approved(listOf(removeX, removeY))

                    assertEquals(SuggestionDecisionResponse(1, 1, skipped(removeX to SuggestionSkipReason.CHANGED_SINCE)), answer)
                    assertEquals(setOf(x, z), shop.admin.assetDetail(column.id).asset.classifications.map { it.id }.toSet())
                    assertEquals("PENDING", status(removeX))
                }
            }
        }

    @Test
    fun `a mark that somebody put on and took off again is not put on in bulk`() = testApplication {
        shop { shop ->
            key { key ->
                val column = shop.asset("customers.email")
                val (x, y) = (1..2).map { shop.admin.addClassification().id }
                key.suggest(SuggestedClassification(column.id, x, add = true), SuggestedClassification(column.id, y, add = true))
                val (addX, addY) = key.ids()
                // Somebody gave X, and took it off again as a decision: the asset is as it was when the agent suggested it.
                shop.admin.annotateAsset(column, classificationIds = listOf(x))
                shop.admin.annotateAsset(column)
                assertEquals(listOf("CHANGED_SINCE", "OK"), shop.list().items.sortedBy { it.id }.map { it.condition?.name })

                val answer = reviewer().client.approved(listOf(addX, addY))

                assertEquals(SuggestionDecisionResponse(1, 1, skipped(addX to SuggestionSkipReason.CHANGED_SINCE)), answer)
                assertEquals(listOf(y), shop.admin.assetDetail(column.id).asset.classifications.map { it.id })
            }
        }
    }

    @Test
    fun `a history line that withholds its classifications counts as touching every classification suggestion`() = testApplication {
        shop { shop ->
            key { key ->
                withFillers(8, keyLength = 40) { fillers ->
                    val column = shop.asset("customers.email")
                    val own = shop.admin.addClassification().id
                    key.suggest(SuggestedClassification(column.id, own, add = true))
                    // Eight keys of 40 characters are more than a history line lists; it names the field and nothing else.
                    shop.admin.annotateAsset(column, classificationIds = fillers)
                    val event = shop.admin.lastEvent(column.id)
                    assertEquals("classifications", event.params["changed"])
                    assertNull(event.params["classifications.added"])

                    val answer = reviewer().client.approved(key.ids())
                    val expected = SuggestionDecisionResponse(0, 0, skipped(key.ids().single() to SuggestionSkipReason.CHANGED_SINCE))
                    assertEquals(expected, answer)
                }
            }
        }
    }

    @Test
    fun `two keys that suggest the same are no rivals and one approval takes both as one change, naming both`() = testApplication {
        shop { shop ->
            key { first ->
                key { second ->
                    val column = shop.asset("customers.email")
                    val classification = shop.admin.addClassification()
                    for (suggesting in listOf(first, second)) {
                        suggesting.suggest(
                            SuggestedDescription(column.id, "Agreed wording"),
                            SuggestedOrigin(column.id, DataOrigin.CALCULATED),
                            SuggestedClassification(column.id, classification.id, add = true),
                        )
                    }
                    assertEquals(List(6) { "OK" }, shop.list().items.map { it.condition?.name })
                    val events = shop.admin.eventCount(column.id)
                    val revision = shop.admin.revision(column.id)

                    val answer = reviewer().client.approved(first.ids() + second.ids())

                    assertEquals(SuggestionDecisionResponse(6, 1, emptyList()), answer)
                    assertEquals(events + 1, shop.admin.eventCount(column.id))
                    assertEquals(revision + 1, shop.admin.revision(column.id))
                    assertEquals("${first.name}, ${second.name}", shop.admin.lastEvent(column.id).params["suggestedBy"])
                    assertEquals("Agreed wording", shop.admin.assetDetail(column.id).asset.description)
                    assertEquals((first.ids() + second.ids()).map { "APPROVED" }, (stored(first) + stored(second)).map { it.status })
                }
            }
        }
    }

    @Test
    fun `of two contradicting suggestions the one that is already so is marked, the other waits and is then judged on its own`() =
        testApplication {
            shop { shop ->
                key { first ->
                    key { second ->
                        val column = shop.asset("customers.email")
                        val classification = shop.admin.addClassification()
                        shop.admin.annotateAsset(column, classificationIds = listOf(classification.id))
                        settle()
                        second.suggest(SuggestedClassification(column.id, classification.id, add = false))
                        // A person takes it off meanwhile, so the removal says what the catalog says; then another key wants it on.
                        shop.admin.annotateAsset(column)
                        settle()
                        first.suggest(SuggestedClassification(column.id, classification.id, add = true))
                        val removal = second.ids().single()
                        val addition = first.ids().single()
                        val person = reviewer()
                        assertEquals(listOf("ALREADY_SO", "RIVAL"), shop.list().items.sortedBy { it.id }.map { it.condition?.name })

                        assertEquals(
                            SuggestionDecisionResponse(1, 0, skipped(addition to SuggestionSkipReason.RIVAL)),
                            person.client.approved(listOf(addition, removal)),
                        )
                        assertTrue(shop.admin.assetDetail(column.id).asset.classifications.isEmpty())

                        // Once the one that was already so is decided, the other is judged on its own, and a person approves it knowingly.
                        assertEquals(SuggestionDecisionResponse(1, 1, emptyList()), person.client.approved(listOf(addition)))
                        assertEquals(listOf(classification.id), shop.admin.assetDetail(column.id).asset.classifications.map { it.id })
                    }
                }
            }
        }

    @Test
    fun `a classification that is deleted while an approval waits for it is gone, and the rest of the batch goes in`() = testApplication {
        shop { shop ->
            key { key ->
                val column = shop.asset("customers.email")
                val classification = shop.admin.addClassification()
                key.suggest(SuggestedDescription(column.id, "The words"), SuggestedClassification(column.id, classification.id, add = true))
                val (words, mark) = key.ids()
                // A deletion in the middle of its work: the classification row is changed and not yet committed. An approval that took no
                // lock on it would read the old row, judge the mark ready, and fail on it at the write.
                val holder = holdLocks("UPDATE classifications SET marked_as_deleted = TRUE WHERE id = ${classification.id}")
                try {
                    coroutineScope {
                        val approving = async(Dispatchers.IO) { reviewer().client.approve(listOf(words, mark)) }
                        awaitBlockedBy(holder.pid)
                        withContext(Dispatchers.IO) { holder.connection.commit() }
                        val response = approving.await()
                        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                        assertEquals(
                            SuggestionDecisionResponse(1, 1, skipped(mark to SuggestionSkipReason.CLASSIFICATION_GONE)),
                            response.body<SuggestionDecisionResponse>(),
                        )
                    }
                } finally {
                    holder.release()
                }
                assertEquals("The words", shop.admin.assetDetail(column.id).asset.description)
                assertEquals("PENDING", status(mark))
            }
        }
    }

    @Test
    fun `an approval can clear a description, an origin and an origin note`() = testApplication {
        shop { shop ->
            key { key ->
                val column = shop.asset("customers.email")
                shop.admin.annotateAsset(column, "Old words", DataOrigin.CALCULATED, "Old note")
                settle()
                key.suggest(SuggestedDescription(column.id, "  "), SuggestedOrigin(column.id, null), SuggestedOriginNote(column.id, null))

                val answer = reviewer().client.approved(key.ids())

                assertEquals(SuggestionDecisionResponse(3, 1, emptyList()), answer)
                val detail = shop.admin.assetDetail(column.id).asset
                assertEquals(listOf(null, null, null), listOf(detail.description, detail.origin, detail.originNote))
                assertEquals("description,origin,originNote", shop.admin.lastEvent(column.id).params["changed"])
            }
        }
    }
}
