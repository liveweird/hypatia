package ch.nokillswit

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedClassification
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedOrigin
import ch.nokillswit.suggestions.SuggestedOriginNote
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Approving ONE suggestion: the edit, `force` with the revision the person saw, what each condition does with and without them, and
 * the answers (`404`, `409` with a problem type that names why). Suggestions are made through the service and decided through the
 * route; the bulk approval's own behaviour is `SuggestionApprovalTest`.
 */
class SuggestionApproveOneTest {
    private class Stored(val status: String, val edited: Boolean, val text: String?, val origin: String?, val decidedBy: UInt?)

    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, "${database.name}.public.$path")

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

    private suspend fun stored(id: UInt): Stored = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT status, edited, text_value, origin, decided_by FROM suggestions WHERE id = ").bind(id).rows {
            Stored(it.text("status"), it.bool("edited"), it.textOrNull("text_value"), it.textOrNull("origin"), it.idOrNull("decided_by"))
        }.single()
    }

    private suspend fun HttpClient.approveOne(
        id: UInt,
        request: SuggestionApproveOneRequest = SuggestionApproveOneRequest(),
    ): HttpResponse =
        postJson("/api/v1/suggestions/$id/approve", asRead(id, request))

    private suspend fun HttpClient.approvedOne(id: UInt, request: SuggestionApproveOneRequest = SuggestionApproveOneRequest()) {
        val response = approveOne(id, request)
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    /** The answer must be [status], and for a `409` the problem type must be `urn:hypatia:suggestion-[why]`. */
    private suspend fun HttpResponse.assertRefused(status: HttpStatusCode, why: String? = null) {
        val text = bodyAsText()
        assertEquals(status, this.status, text)
        if (why != null) {
            assertEquals("urn:hypatia:suggestion-$why", kotlinx.serialization.json.Json.decodeFromString<ProblemDetail>(text).type, text)
        }
    }

    @Test
    fun `an edited description is applied under the approver's name, and the row keeps what the agent suggested`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                key.suggest(SuggestedDescription(column.id, "The agent's words"))
                val id = key.ids().single()
                val person = reviewer()
                val revision = shop.admin.revision(column.id)
                val events = shop.admin.eventCount(column.id)

                person.client.approvedOne(id, SuggestionApproveOneRequest(text = "  The person's words  "))

                val detail = shop.admin.assetDetail(column.id).asset
                assertEquals("The person's words", detail.description)
                assertEquals(person.name, detail.annotatedByName)
                assertEquals(revision + 1, detail.revision)
                assertEquals(events + 1, shop.admin.eventCount(column.id))
                val event = shop.admin.lastEvent(column.id)
                assertEquals(listOf(AssetEventType.METADATA_CHANGED, person.id), listOf(event.type, event.userId))
                assertEquals(key.name, event.params["suggestedBy"])
                val row = stored(id)
                assertEquals(
                    listOf("APPROVED", true, "The agent's words", person.id),
                    listOf(row.status, row.edited, row.text, row.decidedBy),
                )
                val listed = shop.list("&status=APPROVED").items.single()
                assertEquals(listOf("The agent's words", true), listOf(listed.text, listed.edited))
            }
        }
    }

    @Test
    fun `an origin and an origin note are edited the same way, and an edit may turn a clearing into a setting`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val origin = shop.asset("customers.email")
                val note = shop.asset("customers.name")
                val cleared = shop.asset("orders.total")
                shop.admin.annotateAsset(cleared, description = "Old words")
                settle()
                key.suggest(
                    SuggestedOrigin(origin.id, DataOrigin.API_IMPORT),
                    SuggestedOriginNote(note.id, "Imported nightly"),
                    SuggestedDescription(cleared.id, null),
                )
                val (originId, noteId, clearId) = key.ids()
                val person = reviewer().client

                person.approvedOne(originId, SuggestionApproveOneRequest(origin = DataOrigin.CALCULATED))
                person.approvedOne(noteId, SuggestionApproveOneRequest(text = "Imported by hand"))
                person.approvedOne(clearId, SuggestionApproveOneRequest(text = "New words"))

                assertEquals(DataOrigin.CALCULATED, shop.admin.assetDetail(origin.id).asset.origin)
                assertEquals("Imported by hand", shop.admin.assetDetail(note.id).asset.originNote)
                assertEquals("New words", shop.admin.assetDetail(cleared.id).asset.description)
                // What the rows say is what the agent said: a clearing, an origin and a note.
                assertEquals(listOf(null, "API_IMPORT"), stored(originId).let { listOf(it.text, it.origin) })
                assertEquals("Imported nightly", stored(noteId).text)
                assertNull(stored(clearId).text)
                assertEquals(listOf(true, true, true), key.ids().map { stored(it).edited })
            }
        }
    }

    @Test
    fun `a value that is the agent's own is no edit, nor is nothing`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val described = shop.asset("customers.email")
                val origin = shop.asset("customers.name")
                val plain = shop.asset("orders.total")
                key.suggest(
                    SuggestedDescription(described.id, "Same words"),
                    SuggestedOrigin(origin.id, DataOrigin.COPIED),
                    SuggestedDescription(plain.id, "Plain"),
                )
                val (descriptionId, originId, plainId) = key.ids()
                val person = reviewer().client

                person.approvedOne(descriptionId, SuggestionApproveOneRequest(text = "  Same words "))
                person.approvedOne(originId, SuggestionApproveOneRequest(origin = DataOrigin.COPIED))
                person.approvedOne(plainId)

                assertEquals(listOf(false, false, false), key.ids().map { stored(it).edited })
                assertEquals("Same words", shop.admin.assetDetail(described.id).asset.description)
                assertEquals(DataOrigin.COPIED, shop.admin.assetDetail(origin.id).asset.origin)
            }
        }
    }

    @Test
    fun `an edit that does not fit the kind, or would not be accepted by hand, is a 400 and nothing is decided`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val described = shop.asset("customers.email")
                val origin = shop.asset("customers.name")
                val note = shop.asset("orders.total")
                val marked = shop.asset("orders.id")
                val classification = shop.admin.addClassification()
                key.suggest(
                    SuggestedDescription(described.id, "Words"),
                    SuggestedOrigin(origin.id, DataOrigin.COPIED),
                    SuggestedOriginNote(note.id, "A note"),
                    SuggestedClassification(marked.id, classification.id, add = true),
                )
                val (description, originId, noteId) = key.ids()
                val mark = key.ids().last()
                val person = reviewer().client
                val bad = listOf(
                    description to SuggestionApproveOneRequest(origin = DataOrigin.CALCULATED),
                    description to SuggestionApproveOneRequest(transformation = LinkTransformation.COPY),
                    description to SuggestionApproveOneRequest(text = "   "),
                    noteId to SuggestionApproveOneRequest(text = ""),
                    mark to SuggestionApproveOneRequest(text = "   "),
                    description to SuggestionApproveOneRequest(text = "x".repeat(10_001)),
                    description to SuggestionApproveOneRequest(text = "a\u0001b"),
                    originId to SuggestionApproveOneRequest(text = "Words"),
                    originId to SuggestionApproveOneRequest(transformation = LinkTransformation.COPY),
                    noteId to SuggestionApproveOneRequest(text = "x".repeat(2_001)),
                    noteId to SuggestionApproveOneRequest(origin = DataOrigin.CALCULATED),
                    mark to SuggestionApproveOneRequest(text = "Words"),
                    mark to SuggestionApproveOneRequest(origin = DataOrigin.CALCULATED),
                    mark to SuggestionApproveOneRequest(transformation = LinkTransformation.COPY),
                    // On its face wrong: no asset is read for this one.
                    description to SuggestionApproveOneRequest(force = true),
                )
                for ((id, request) in bad) person.approveOne(id, request).assertRefused(HttpStatusCode.BadRequest)
                for (id in key.ids()) assertEquals("PENDING", stored(id).status)
                // What is wrong on the face of a request is a 400 whether or not the id is there; what needs the row is not judged for an
                // id that is not (a 404, whatever the edit would have been): whether a blank text says something depends on the row.
                for (text in listOf("a\u0001b", "x".repeat(10_001))) {
                    person.approveOne(2_000_000_000u, SuggestionApproveOneRequest(text = text)).assertRefused(HttpStatusCode.BadRequest)
                }
                person.approveOne(2_000_000_000u, SuggestionApproveOneRequest(text = "   ")).assertRefused(HttpStatusCode.NotFound)
                person.approveOne(2_000_000_000u, SuggestionApproveOneRequest(force = true)).assertRefused(HttpStatusCode.BadRequest)
                val unfit = SuggestionApproveOneRequest(transformation = LinkTransformation.COPY)
                person.approveOne(2_000_000_000u, unfit).assertRefused(HttpStatusCode.NotFound)
                for (asset in listOf(described, origin, note, marked)) {
                    val detail = shop.admin.assetDetail(asset.id).asset
                    assertEquals(listOf(null, null, null), listOf(detail.description, detail.origin, detail.originNote))
                    assertTrue(detail.classifications.isEmpty())
                }
            }
        }
    }

    @Test
    fun `without force only a ready suggestion goes, and every other condition is a 409 that names it`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val changed = shop.asset("customers.email")
                    val rival = shop.asset("customers.name")
                    val removed = shop.asset("orders.total")
                    val gone = shop.asset("orders.id")
                    val classification = shop.admin.addClassification()
                    first.suggest(
                        SuggestedDescription(changed.id, "Stale"),
                        SuggestedDescription(rival.id, "From the first"),
                        SuggestedDescription(removed.id, "Of a column that left"),
                        SuggestedClassification(gone.id, classification.id, add = true),
                    )
                    second.suggest(SuggestedDescription(rival.id, "From the second"))
                    shop.admin.annotateAsset(changed, description = "By hand, afterwards")
                    executeSql("UPDATE assets SET state = 'REMOVED' WHERE id = ${removed.id}")
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${classification.id}").status)
                    val (stale, firstRival, leftColumn) = first.ids()
                    val mark = first.ids().last()
                    val secondRival = second.ids().single()
                    val revisions = listOf(changed, rival, removed, gone).associate { it.id to shop.admin.revision(it.id) }
                    val person = reviewer().client

                    person.approveOne(stale).assertRefused(HttpStatusCode.Conflict, "changed-since")
                    person.approveOne(firstRival).assertRefused(HttpStatusCode.Conflict, "rival")
                    person.approveOne(secondRival).assertRefused(HttpStatusCode.Conflict, "rival")
                    person.approveOne(leftColumn).assertRefused(HttpStatusCode.Conflict, "asset-removed")
                    person.approveOne(mark).assertRefused(HttpStatusCode.Conflict, "classification-gone")

                    for (id in first.ids() + secondRival) assertEquals("PENDING", stored(id).status)
                    for ((asset, revision) in revisions) assertEquals(revision, shop.admin.revision(asset))
                    assertEquals("By hand, afterwards", shop.admin.assetDetail(changed.id).asset.description)
                    assertNull(shop.admin.assetDetail(rival.id).asset.description)
                }
            }
        }
    }

    @Test
    fun `force carries a person over a newer value, a rival and a removed asset, and over nothing else`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val changed = shop.asset("customers.email")
                    val rival = shop.asset("customers.name")
                    val removed = shop.asset("orders.total")
                    val gone = shop.asset("orders.id")
                    val classification = shop.admin.addClassification()
                    first.suggest(
                        SuggestedDescription(changed.id, "Stale"),
                        SuggestedDescription(rival.id, "From the first"),
                        SuggestedDescription(removed.id, "Of a column that left"),
                        SuggestedClassification(gone.id, classification.id, add = true),
                    )
                    second.suggest(SuggestedDescription(rival.id, "From the second"))
                    shop.admin.annotateAsset(changed, description = "By hand, afterwards")
                    executeSql("UPDATE assets SET state = 'REMOVED' WHERE id = ${removed.id}")
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${classification.id}").status)
                    val (stale, firstRival, leftColumn) = first.ids()
                    val mark = first.ids().last()
                    val secondRival = second.ids().single()
                    val person = reviewer()

                    suspend fun force(id: UInt, asset: AssetResponse) =
                        person.client.approveOne(id, SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(asset.id)))

                    assertEquals(HttpStatusCode.NoContent, force(stale, changed).status)
                    assertEquals(HttpStatusCode.NoContent, force(firstRival, rival).status)
                    assertEquals(HttpStatusCode.NoContent, force(leftColumn, removed).status)
                    force(mark, gone).assertRefused(HttpStatusCode.Conflict, "classification-gone")

                    assertEquals("Stale", shop.admin.assetDetail(changed.id).asset.description)
                    assertEquals("From the first", shop.admin.assetDetail(rival.id).asset.description)
                    assertEquals("Of a column that left", shop.admin.assetDetail(removed.id).asset.description)
                    assertEquals(person.name, shop.admin.assetDetail(rival.id).asset.annotatedByName)
                    assertTrue(shop.admin.assetDetail(gone.id).asset.classifications.isEmpty())
                    assertEquals(listOf("APPROVED", "APPROVED", "APPROVED", "PENDING"), first.ids().map { stored(it).status })
                    // The rival that was not approved is still waiting, and now reads as a suggestion made against something else.
                    val waiting = shop.list().items.single { it.id == secondRival }
                    assertEquals("CHANGED_SINCE", waiting.condition?.name)
                    assertEquals("PENDING", stored(secondRival).status)
                    // Forced, the row is still an unedited approval of the agent's own content.
                    assertFalse(stored(stale).edited)
                }
            }
        }
    }

    @Test
    fun `force needs the revision the person saw, and a revision that is sent is checked with or without force`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                val other = shop.asset("customers.name")
                key.suggest(SuggestedDescription(column.id, "Stale"), SuggestedDescription(other.id, "Fine"))
                val (stale, fine) = key.ids()
                shop.admin.annotateAsset(column, description = "By hand")
                val seen = shop.admin.revision(column.id)
                shop.admin.annotateAsset(column, description = "By hand again")
                val person = reviewer().client

                person.approveOne(stale, SuggestionApproveOneRequest(force = true, revision = seen))
                    .assertRefused(HttpStatusCode.Conflict, "revision-changed")
                // Even a suggestion that would be ready is held to the revision once force is asked for: the person says what they saw.
                person.approveOne(fine, SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(other.id) + 1))
                    .assertRefused(HttpStatusCode.Conflict, "revision-changed")
                assertEquals(listOf("PENDING", "PENDING"), key.ids().map { stored(it).status })
                assertEquals("By hand again", shop.admin.assetDetail(column.id).asset.description)

                // Without force too: what is sent is what the person saw, and it is not what is there.
                person.approveOne(fine, SuggestionApproveOneRequest(revision = shop.admin.revision(other.id) + 1))
                    .assertRefused(HttpStatusCode.Conflict, "revision-changed")
                person.approvedOne(fine, SuggestionApproveOneRequest(revision = shop.admin.revision(other.id)))
                person.approvedOne(stale, SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(column.id)))
                assertEquals("Stale", shop.admin.assetDetail(column.id).asset.description)
            }
        }
    }

    @Test
    fun `what the catalog already says is approved and changes nothing, and an edit is judged against what is there`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val same = shop.asset("customers.email")
                val typedSince = shop.asset("customers.name")
                val sameAndEdited = shop.asset("orders.total")
                key.suggest(
                    SuggestedDescription(same.id, "Same words"),
                    SuggestedDescription(typedSince.id, "Agent's words"),
                    SuggestedDescription(sameAndEdited.id, "Agent's words"),
                )
                val (sameId, typedId, replacedId) = key.ids()
                shop.admin.annotateAsset(same, description = "Same words")
                shop.admin.annotateAsset(typedSince, description = "Typed since")
                shop.admin.annotateAsset(sameAndEdited, description = "Agent's words")
                val person = reviewer().client
                val revisions = listOf(same, typedSince, sameAndEdited).associate { it.id to shop.admin.revision(it.id) }
                val events = listOf(same, typedSince, sameAndEdited).associate { it.id to shop.admin.eventCount(it.id) }

                // Already so: marked approved, no event, no revision.
                person.approvedOne(sameId)
                // The person's own value is what is there: also nothing to change, though it is not the agent's.
                person.approvedOne(typedId, SuggestionApproveOneRequest(text = "Typed since"))
                assertEquals(listOf("APPROVED", false), stored(sameId).let { listOf(it.status, it.edited) })
                assertEquals(listOf("APPROVED", true, "Agent's words"), stored(typedId).let { listOf(it.status, it.edited, it.text) })
                for ((asset, revision) in revisions.filterKeys { it != sameAndEdited.id }) {
                    assertEquals(revision, shop.admin.revision(asset))
                    assertEquals(events.getValue(asset), shop.admin.eventCount(asset))
                }

                // The agent's value is already there, and the person wants another: that replaces what somebody typed since.
                val edit = SuggestionApproveOneRequest(text = "Better words")
                person.approveOne(replacedId, edit).assertRefused(HttpStatusCode.Conflict, "changed-since")
                val forced = edit.copy(force = true, revision = shop.admin.revision(sameAndEdited.id))
                person.approvedOne(replacedId, forced)
                assertEquals("Better words", shop.admin.assetDetail(sameAndEdited.id).asset.description)
                assertEquals(listOf("APPROVED", true), stored(replacedId).let { listOf(it.status, it.edited) })
            }
        }
    }

    @Test
    fun `a classification that would pass the limit of 50 is a 409, forced or not`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withFillers(51) { classifications ->
                    val column = shop.asset("customers.email")
                    shop.admin.annotateAsset(column, classificationIds = classifications.take(50))
                    settle()
                    key.suggest(SuggestedClassification(column.id, classifications.last(), add = true))
                    val id = key.ids().single()
                    val person = reviewer().client
                    val revision = shop.admin.revision(column.id)

                    person.approveOne(id).assertRefused(HttpStatusCode.Conflict, "limit")
                    val forced = SuggestionApproveOneRequest(force = true, revision = revision)
                    person.approveOne(id, forced).assertRefused(HttpStatusCode.Conflict, "limit")

                    assertEquals("PENDING", stored(id).status)
                    assertEquals(50, shop.admin.assetDetail(column.id).asset.classifications.size)
                    assertEquals(revision, shop.admin.revision(column.id))
                }
            }
        }
    }

    @Test
    fun `a classification is approved with the approver as who gave it`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                val classification = shop.admin.addClassification()
                key.suggest(SuggestedClassification(column.id, classification.id, add = true))
                val id = key.ids().single()
                val person = reviewer()

                person.client.approvedOne(id)

                assertEquals(listOf(classification.id), shop.admin.assetDetail(column.id).asset.classifications.map { it.id })
                assertEquals(person.id, shop.admin.lastEvent(column.id).userId)
                assertEquals(key.name, shop.admin.lastEvent(column.id).params["suggestedBy"])
                assertFalse(stored(id).edited)
            }
        }
    }

    @Test
    fun `an id that never existed, was replaced or is about a deleted database is a 404, one decided is a 409`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                val approved = shop.asset("customers.name")
                val rejected = shop.asset("orders.total")
                val closed = shop.asset("orders.id")
                key.suggest(
                    SuggestedDescription(column.id, "First wording"),
                    SuggestedDescription(approved.id, "Approved"),
                    SuggestedDescription(rejected.id, "Rejected"),
                )
                val (replaced, approvedId, rejectedId) = key.ids()
                // A correction takes the old row back and stores a new one: the old id is gone.
                key.suggest(SuggestedDescription(column.id, "Second wording"))
                val person = reviewer().client

                // An edit that does not fit is judged only for a suggestion that is pending: before that, the answer is about the id.
                val unfit = SuggestionApproveOneRequest(transformation = LinkTransformation.COPY)
                val forced = SuggestionApproveOneRequest(force = true, revision = 1)
                person.approveOne(2_000_000_000u).assertRefused(HttpStatusCode.NotFound)
                person.approveOne(2_000_000_000u, unfit).assertRefused(HttpStatusCode.NotFound)
                person.approveOne(replaced).assertRefused(HttpStatusCode.NotFound)
                person.approveOne(replaced, unfit).assertRefused(HttpStatusCode.NotFound)
                person.approvedOne(approvedId)
                person.approveOne(approvedId).assertRefused(HttpStatusCode.Conflict, "not-pending")
                person.approveOne(approvedId, unfit).assertRefused(HttpStatusCode.Conflict, "not-pending")
                person.approveOne(approvedId, forced).assertRefused(HttpStatusCode.Conflict, "not-pending")
                val rejection = person.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(rejectedId)))
                assertEquals(HttpStatusCode.OK, rejection.status)
                person.approveOne(rejectedId).assertRefused(HttpStatusCode.Conflict, "not-pending")
                assertEquals("REJECTED", stored(rejectedId).status)

                key.suggest(SuggestedDescription(closed.id, "Closed with its database"))
                val closedId = key.ids().max()
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${shop.database.id}").status)
                // As one that never existed, whatever the body: nothing tells them apart.
                person.approveOne(closedId).assertRefused(HttpStatusCode.NotFound)
                person.approveOne(closedId, unfit).assertRefused(HttpStatusCode.NotFound)
                person.approveOne(closedId, forced).assertRefused(HttpStatusCode.NotFound)
                assertEquals("OBSOLETE", stored(closedId).status)
            }
        }
    }

    @Test
    fun `a service account never approves, whoever calls, and the refusal wins over a bad request`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withSuggestingKey { other ->
                    val email = shop.asset("customers.email").id
                    key.suggest(SuggestedDescription(email, "Mine"))
                    val id = key.ids().single()
                    for (agent in listOf(key.serviceUserId, other.serviceUserId, 2_000_000_000u)) {
                        assertFailsWith<ForbiddenException> { TestSuggestions.service.approveOne(id, SuggestionApproveOneRequest(), agent) }
                        assertFailsWith<ForbiddenException> {
                            TestSuggestions.service.approveOne(id, SuggestionApproveOneRequest(force = true), agent)
                        }
                    }
                    assertEquals("PENDING", stored(id).status)
                    assertNull(shop.admin.assetDetail(email).asset.description)
                }
            }
        }
    }

    @Test
    fun `an anonymous caller and an integration key may not approve one, a malformed id or body is a 400`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                key.suggest(SuggestedDescription(shop.asset("customers.email").id, "Mine"))
                val id = key.ids().single()
                assertEquals(HttpStatusCode.Unauthorized, jsonClient().approveOne(id).status)
                val owner = TestUsers.seed(uniqueEmail("approve-one-bearer"), "pw")
                val (clientId, apiKey) = TestIntegrationClients.service.create("approve-one-bearer", owner, IntegrationScope.WRITE)
                try {
                    val withKey = jsonClient().post("/api/v1/suggestions/$id/approve") {
                        header(HttpHeaders.Authorization, "Bearer $apiKey")
                        contentType(ContentType.Application.Json)
                        setBody(SuggestionApproveOneRequest())
                    }
                    assertEquals(HttpStatusCode.Unauthorized, withKey.status)
                } finally {
                    TestIntegrationClients.service.revoke(clientId)
                }
                val person = reviewer().client
                for (path in listOf("abc", "-1", "1.5")) {
                    val response = person.post("/api/v1/suggestions/$path/approve") {
                        contentType(ContentType.Application.Json)
                        setBody("{}")
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$path: ${response.bodyAsText()}")
                }
                for (body in listOf("""{"force":"yes"}""", """{"origin":"NOWHERE"}""", """{"revision":"x"}""", "[]", "")) {
                    val response = person.post("/api/v1/suggestions/$id/approve") {
                        contentType(ContentType.Application.Json)
                        setBody(body)
                    }
                    assertEquals(HttpStatusCode.BadRequest, response.status, "$body: ${response.bodyAsText()}")
                }
                assertEquals(HttpStatusCode.BadRequest, person.post("/api/v1/suggestions/$id/approve").status)
                assertEquals("PENDING", stored(id).status)
                // An empty object and the same with the fields that mean "keep" are an approval as it is.
                person.approvedOne(id)
            }
        }
    }

    @Test
    fun `an approval a person edited does not outweigh a rejection of what the agent said, an unedited one does`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val edited = shop.asset("customers.email")
                    val plain = shop.asset("customers.name")
                    val facts = listOf(edited, plain).map { SuggestedDescription(it.id, "Agent's words") }.toTypedArray()
                    first.suggest(*facts)
                    second.suggest(*facts)
                    val person = reviewer().client
                    val (firstEdited, firstPlain) = first.ids()
                    val (secondEdited, secondPlain) = second.ids()
                    val rejection = SuggestionRejectRequest(listOf(firstEdited, firstPlain), "No")
                    assertEquals(HttpStatusCode.OK, person.postJson("/api/v1/suggestions/reject", rejection).status)

                    // Both rows have content a person rejected, so each is approved over that, with `force`: an edit does not lift it.
                    person.approveOne(secondEdited, SuggestionApproveOneRequest(text = "The person's words")).assertRefused(
                        HttpStatusCode.Conflict, "rejected-before",
                    )
                    person.approvedOne(
                        secondEdited,
                        SuggestionApproveOneRequest(text = "The person's words", force = true, revision = shop.admin.revision(edited.id)),
                    )
                    person.approvedOne(secondPlain, SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(plain.id)))
                    shop.admin.annotateAsset(plain, description = "Changed by hand")

                    // The person did not approve the agent's content for the first: it stays refused, with the reason.
                    val again = first.suggest(SuggestedDescription(edited.id, "Agent's words"))
                    assertEquals(listOf("No"), again.refused.map { it.reason })
                    assertEquals(0, again.suggested)
                    // They did for the second: asking for it again is a new suggestion.
                    val newer = first.suggest(SuggestedDescription(plain.id, "Agent's words"))
                    assertEquals(listOf(0, 1), listOf(newer.refused.size, newer.suggested))
                }
            }
        }
    }

    @Test
    fun `an approval of one is counted in the audit trail, and neither the suggestion nor the edit is in a log`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                val same = shop.asset("customers.name")
                val secret = "secret-${UUID.randomUUID()}"
                key.suggest(SuggestedDescription(column.id, "Agent $secret"), SuggestedDescription(same.id, "Same $secret"))
                val (changing, already) = key.ids()
                shop.admin.annotateAsset(same, description = "Same $secret")
                val person = reviewer()
                val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    withAuditCapture { capture ->
                        person.client.approvedOne(changing, SuggestionApproveOneRequest(text = "Person $secret"))
                        val approved = assertNotNull(capture.awaitEvent { it.message == "suggestion.approved" })
                        assertTrue(approved.hasKeyValue("suggestions", 1))
                        assertTrue(approved.hasKeyValue("changed", 1))
                        assertTrue(approved.hasKeyValue("skipped", 0))
                        assertTrue(approved.hasKeyValue("suggestionId", changing.toLong()))
                        assertTrue(approved.hasKeyValue("edited", true))
                        assertTrue(approved.hasKeyValue("forced", false))
                        assertTrue(approved.hasKeyValue("byUserId", person.id.toLong()))
                        val updated = assertNotNull(
                            capture.awaitEvent { it.message == "asset.metadata_updated" && it.hasKeyValue("assetId", column.id.toLong()) },
                        )
                        assertTrue(updated.hasKeyValue("byUserId", person.id.toLong()))

                        // What the catalog already said changes nothing and so says no more than that it was decided.
                        val updates = capture.events.count { it.message == "asset.metadata_updated" }
                        person.client.approvedOne(already)
                        assertNotNull(
                            capture.awaitEvent { it.message == "suggestion.approved" && it.hasKeyValue("suggestionId", already.toLong()) },
                        )
                        assertEquals(updates, capture.events.count { it.message == "asset.metadata_updated" })
                    }
                    val rendered = everything.events.joinToString("\n") { event ->
                        event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                    }
                    assertFalse(secret in rendered, "a suggested text reached a log")
                    assertFalse(shop.admin.lastEvent(column.id).params.values.any { secret in it })
                } finally {
                    everything.detach()
                }
            }
        }
    }

    @Test
    fun `an edit over a newer value, a rival or a removed asset needs force, applies the person's value and is marked edited`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { first ->
                    withSuggestingKey { second ->
                        val changed = shop.asset("customers.email")
                        val rival = shop.asset("customers.name")
                        val removed = shop.asset("orders.total")
                        first.suggest(
                            SuggestedDescription(changed.id, "Stale"),
                            SuggestedDescription(rival.id, "From the first"),
                            SuggestedDescription(removed.id, "Of a column that left"),
                        )
                        second.suggest(SuggestedDescription(rival.id, "From the second"))
                        shop.admin.annotateAsset(changed, description = "By hand, afterwards")
                        executeSql("UPDATE assets SET state = 'REMOVED' WHERE id = ${removed.id}")
                        val (staleId, rivalId, removedId) = first.ids()
                        val person = reviewer()
                        val ids = mapOf(changed to staleId, rival to rivalId, removed to removedId)

                        for ((asset, id) in ids) {
                            val edit = SuggestionApproveOneRequest(text = "The person's words")
                            val why = if (asset == changed) "changed-since" else if (asset == rival) "rival" else "asset-removed"
                            person.client.approveOne(id, edit).assertRefused(HttpStatusCode.Conflict, why)
                            person.client.approvedOne(id, edit.copy(force = true, revision = shop.admin.revision(asset.id)))
                            assertEquals("The person's words", shop.admin.assetDetail(asset.id).asset.description)
                            assertEquals(listOf("APPROVED", true), stored(id).let { listOf(it.status, it.edited) })
                            assertEquals("true", shop.admin.lastEvent(asset.id).params["suggestionEdited"])
                        }
                        assertEquals("From the first", stored(rivalId).text)
                    }
                }
            }
        }

    @Test
    fun `an edit to the value the catalog has is approved over a rival and a newer value, and changes nothing`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val rival = shop.asset("customers.email")
                    val changed = shop.asset("customers.name")
                    first.suggest(SuggestedDescription(rival.id, "From the first"), SuggestedDescription(changed.id, "Stale"))
                    second.suggest(SuggestedDescription(rival.id, "From the second"))
                    shop.admin.annotateAsset(rival, description = "Typed by hand")
                    shop.admin.annotateAsset(changed, description = "Typed by hand")
                    val (rivalId, changedId) = first.ids()
                    assertEquals(listOf("CHANGED_SINCE", "CHANGED_SINCE"), listOf(rivalId, changedId).map { id ->
                        shop.list().items.single { it.id == id }.condition?.name
                    })
                    val person = reviewer().client
                    val revisions = listOf(rival, changed).associate { it.id to shop.admin.revision(it.id) }
                    val events = listOf(rival, changed).associate { it.id to shop.admin.eventCount(it.id) }
                    val same = SuggestionApproveOneRequest(text = "Typed by hand")

                    person.approvedOne(rivalId, same)
                    person.approvedOne(changedId, same)

                    for (asset in listOf(rival, changed)) {
                        assertEquals(revisions.getValue(asset.id), shop.admin.revision(asset.id))
                        assertEquals(events.getValue(asset.id), shop.admin.eventCount(asset.id))
                    }
                    assertEquals(listOf(true, true), listOf(rivalId, changedId).map { stored(it).edited })
                    // The rival that nobody decided is still waiting.
                    assertEquals("PENDING", stored(second.ids().single()).status)
                }
            }
        }
    }

    @Test
    fun `a clearing whose field is empty already is already so, and an edit of it is a newer value`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                shop.admin.annotateAsset(column, description = "To be cleared")
                settle()
                key.suggest(SuggestedDescription(column.id, null))
                val id = key.ids().single()
                shop.admin.annotateAsset(column)
                assertEquals("ALREADY_SO", shop.list().items.single().condition?.name)
                val person = reviewer().client
                val edit = SuggestionApproveOneRequest(text = "Something instead")

                person.approveOne(id, edit).assertRefused(HttpStatusCode.Conflict, "changed-since")
                person.approvedOne(id, edit.copy(force = true, revision = shop.admin.revision(column.id)))

                assertEquals("Something instead", shop.admin.assetDetail(column.id).asset.description)
                assertEquals(listOf(true, null), stored(id).let { listOf(it.edited, it.text) })
            }
        }
    }

    @Test
    fun `what force cannot pass is answered before a stale revision, a stale revision before what force can pass`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withFillers(51) { classifications ->
                    val gone = shop.asset("customers.email")
                    val full = shop.asset("customers.name")
                    val removedGone = shop.asset("orders.total")
                    val changed = shop.asset("orders.id")
                    val deleted = shop.admin.addClassification()
                    val alsoDeleted = shop.admin.addClassification()
                    shop.admin.annotateAsset(full, classificationIds = classifications.take(50))
                    settle()
                    key.suggest(
                        SuggestedClassification(gone.id, deleted.id, add = true),
                        SuggestedClassification(full.id, classifications.last(), add = true),
                        SuggestedClassification(removedGone.id, alsoDeleted.id, add = true),
                        SuggestedDescription(changed.id, "Stale"),
                    )
                    val (goneId, fullId, removedGoneId) = key.ids()
                    val changedId = key.ids().last()
                    shop.admin.annotateAsset(changed, description = "By hand")
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${deleted.id}").status)
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/classifications/${alsoDeleted.id}").status)
                    executeSql("UPDATE assets SET state = 'REMOVED' WHERE id = ${removedGone.id}")
                    val person = reviewer().client
                    suspend fun stale(id: UInt, asset: AssetResponse, force: Boolean) =
                        person.approveOne(id, SuggestionApproveOneRequest(force = force, revision = shop.admin.revision(asset.id) + 1))

                    for (force in listOf(false, true)) {
                        stale(goneId, gone, force).assertRefused(HttpStatusCode.Conflict, "classification-gone")
                        stale(fullId, full, force).assertRefused(HttpStatusCode.Conflict, "limit")
                        // The condition ranks a removed asset first, but a classification that is gone is gone, forced or not.
                        stale(removedGoneId, removedGone, force).assertRefused(HttpStatusCode.Conflict, "classification-gone")
                        stale(changedId, changed, force).assertRefused(HttpStatusCode.Conflict, "revision-changed")
                    }
                    // The right revision: the conditions force can pass are then refused without it, applied with it.
                    val seen = shop.admin.revision(changed.id)
                    person.approveOne(changedId, SuggestionApproveOneRequest(revision = seen))
                        .assertRefused(HttpStatusCode.Conflict, "changed-since")
                    person.approvedOne(changedId, SuggestionApproveOneRequest(force = true, revision = seen))
                    for (id in listOf(goneId, fullId, removedGoneId)) assertEquals("PENDING", stored(id).status)
                }
            }
        }
    }

    @Test
    fun `one approval and the bulk approval write the same history line for the same kind of row, and an edit says so`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val single = shop.asset("customers.email")
                val bulk = shop.asset("customers.name")
                val edited = shop.asset("orders.total")
                key.suggest(
                    SuggestedDescription(single.id, "Same kind of row"),
                    SuggestedDescription(bulk.id, "Same kind of row"),
                    SuggestedDescription(edited.id, "Same kind of row"),
                )
                val (singleId, bulkId, editedId) = key.ids()
                val person = reviewer()

                person.client.approvedOne(singleId)
                val answer = person.client.post("/api/v1/suggestions/approve") {
                    contentType(ContentType.Application.Json)
                    setBody(ch.nokillswit.suggestions.SuggestionApproveRequest(listOf(bulkId)))
                }
                assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
                person.client.approvedOne(editedId, SuggestionApproveOneRequest(text = "The person's words"))

                val one = shop.admin.lastEvent(single.id)
                val many = shop.admin.lastEvent(bulk.id)
                assertEquals(
                    listOf(one.type, one.userId, one.byAgent, one.params),
                    listOf(many.type, many.userId, many.byAgent, many.params),
                )
                assertEquals(mapOf("changed" to "description", "suggestedBy" to key.name), one.params)
                // Only the person's own words are marked: the words of an agent that a person approved as they were are not.
                val marked = mapOf("changed" to "description", "suggestedBy" to key.name, "suggestionEdited" to "true")
                assertEquals(marked, shop.admin.lastEvent(edited.id).params)
            }
        }
    }

    @Test
    fun `the stamp stays while nothing changes, and it comes with force and with nothing else`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                key.suggest(SuggestedDescription(column.id, "Words"))
                val id = key.ids().single()
                shop.admin.annotateAsset(column, description = "By hand")
                val person = reviewer().client

                val stamp = assertNotNull(shop.list().items.single().conditionStamp)
                assertEquals(stamp, shop.list().items.single().conditionStamp)
                val forced = SuggestionApproveOneRequest(force = true, revision = shop.admin.revision(column.id), conditionStamp = stamp)
                val wrong = listOf(forced.copy(conditionStamp = null), forced.copy(force = false))
                for (request in wrong) {
                    person.postJson("/api/v1/suggestions/$id/approve", request).assertRefused(HttpStatusCode.BadRequest)
                }
                assertEquals("PENDING", stored(id).status)

                person.approvedOne(id, forced)
                assertNull(shop.list("&status=APPROVED").items.single().conditionStamp, "a decided one has none")
            }
        }
    }

    @Test
    fun `force does not pass what came up since the person looked, though the condition keeps or changes its name`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withSuggestingKey { rival ->
                    withSuggestingKey { third ->
                        val changed = shop.asset("customers.email")
                        val argued = shop.asset("customers.name")
                        key.suggest(SuggestedDescription(changed.id, "Words"), SuggestedDescription(argued.id, "Words"))
                        rival.suggest(SuggestedDescription(argued.id, "Other words"))
                        val (changedId, arguedId) = key.ids()
                        shop.admin.annotateAsset(changed, description = "By hand")
                        val person = reviewer().client
                        suspend fun seen(id: UInt, asset: AssetResponse) = SuggestionApproveOneRequest(
                            force = true,
                            revision = shop.admin.revision(asset.id),
                            conditionStamp = person.listedStamp(id),
                        )
                        val overChange = seen(changedId, changed)
                        val overRival = seen(arguedId, argued)
                        suspend fun condition(id: UInt) = shop.list().items.single { it.id == id }.condition
                        assertEquals(SuggestionCondition.CHANGED_SINCE, condition(changedId))
                        assertEquals(SuggestionCondition.RIVAL, condition(arguedId))
                        val events = shop.admin.eventCount(changed.id)

                        // A person says no to the same words, which another key suggests for both columns.
                        third.suggest(SuggestedDescription(changed.id, "Words"), SuggestedDescription(argued.id, "Words"))
                        val rejected = person.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(third.ids()))
                        assertEquals(HttpStatusCode.OK, rejected.status, rejected.bodyAsText())

                        assertEquals(SuggestionCondition.CHANGED_SINCE, condition(changedId), "the name hides the rejection")
                        assertEquals(SuggestionCondition.REJECTED_BEFORE, condition(arguedId))
                        for ((id, request) in listOf(changedId to overChange, arguedId to overRival)) {
                            person.approveOne(id, request).assertRefused(HttpStatusCode.Conflict, "condition-changed")
                            assertEquals("PENDING", stored(id).status)
                        }
                        assertEquals("By hand", shop.admin.assetDetail(changed.id).asset.description)
                        assertNull(shop.admin.assetDetail(argued.id).asset.description)
                        assertEquals(events, shop.admin.eventCount(changed.id))

                        // Looked at again.
                        person.approvedOne(changedId, seen(changedId, changed))
                        person.approvedOne(arguedId, seen(arguedId, argued))
                        assertEquals("Words", shop.admin.assetDetail(changed.id).asset.description)
                        assertEquals("Words", shop.admin.assetDetail(argued.id).asset.description)
                    }
                }
            }
        }
    }

    @Test
    fun `force does not pass a rejection that was reopened and made again since the person looked`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val column = shop.asset("customers.email")
                    first.suggest(SuggestedDescription(column.id, "Words"))
                    second.suggest(SuggestedDescription(column.id, "Words"))
                    val refused = first.ids().single()
                    val id = second.ids().single()
                    val person = reviewer().client
                    suspend fun reject(reason: String) {
                        val request = SuggestionRejectRequest(listOf(refused), reason)
                        val answer = person.postJson("/api/v1/suggestions/reject", request)
                        assertEquals(HttpStatusCode.OK, answer.status, answer.bodyAsText())
                    }
                    suspend fun seen() = SuggestionApproveOneRequest(
                        force = true,
                        revision = shop.admin.revision(column.id),
                        conditionStamp = person.listedStamp(id),
                    )
                    reject("Not now")
                    val before = seen()
                    val decidedAt = decidedAtOf(refused)

                    // The same row, so the same id: only when it was decided tells the second "no" from the first.
                    assertEquals(HttpStatusCode.NoContent, person.reopen(refused).status)
                    while (System.currentTimeMillis() <= decidedAt) delay(1)
                    reject("Wrong words")

                    person.approveOne(id, before).assertRefused(HttpStatusCode.Conflict, "condition-changed")
                    assertEquals("PENDING", stored(id).status)
                    assertNull(shop.admin.assetDetail(column.id).asset.description)

                    person.approvedOne(id, seen())
                    assertEquals("Words", shop.admin.assetDetail(column.id).asset.description)
                }
            }
        }
    }

    @Test
    fun `force does not pass a rival that arrived while the suggestion was changed since already`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withSuggestingKey { rival ->
                    val column = shop.asset("customers.email")
                    key.suggest(SuggestedDescription(column.id, "Words"))
                    val id = key.ids().single()
                    shop.admin.annotateAsset(column, description = "By hand")
                    val person = reviewer().client
                    suspend fun seen() = SuggestionApproveOneRequest(
                        force = true,
                        revision = shop.admin.revision(column.id),
                        conditionStamp = person.listedStamp(id),
                    )
                    val before = seen()
                    val events = shop.admin.eventCount(column.id)

                    rival.suggest(SuggestedDescription(column.id, "Other words"))
                    val condition = shop.list().items.single { it.id == id }.condition
                    assertEquals(SuggestionCondition.CHANGED_SINCE, condition, "the same name as before")
                    assertEquals(events, shop.admin.eventCount(column.id), "nothing of it is in the history")

                    person.approveOne(id, before).assertRefused(HttpStatusCode.Conflict, "condition-changed")
                    assertEquals("PENDING", stored(id).status)
                    assertEquals("By hand", shop.admin.assetDetail(column.id).asset.description)

                    person.approvedOne(id, seen())
                    assertEquals("Words", shop.admin.assetDetail(column.id).asset.description)
                }
            }
        }
    }

    @Test
    fun `the stamp is not compared where force passes nothing by then`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val restored = shop.asset("customers.email")
                val typed = shop.asset("customers.name")
                key.suggest(SuggestedDescription(restored.id, "Words"), SuggestedDescription(typed.id, "Words"))
                val (restoredId, typedId) = key.ids()
                shop.admin.annotateAsset(restored, description = "By hand")
                val person = reviewer().client
                val stamps = shop.list().items.associate { it.id to it.conditionStamp }
                // One is as it was when it was suggested, the other says what was suggested.
                shop.admin.annotateAsset(restored)
                shop.admin.annotateAsset(typed, description = "Words")
                assertEquals(
                    listOf(SuggestionCondition.OK, SuggestionCondition.ALREADY_SO),
                    shop.list().items.associate { it.id to it.condition }.let { listOf(it[restoredId], it[typedId]) },
                )

                for ((id, asset) in listOf(restoredId to restored, typedId to typed)) {
                    val revision = shop.admin.revision(asset.id)
                    val request = SuggestionApproveOneRequest(force = true, revision = revision, conditionStamp = stamps.getValue(id))
                    person.approvedOne(id, request)
                }
                assertEquals("Words", shop.admin.assetDetail(restored.id).asset.description)
            }
        }
    }

    @Test
    fun `an edit over a value that is already so passes only the history the person saw`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                key.suggest(SuggestedDescription(column.id, "Words"))
                val id = key.ids().single()
                shop.admin.annotateAsset(column, description = "Words")
                val person = reviewer().client
                suspend fun seen() = SuggestionApproveOneRequest(
                    text = "The person's words",
                    force = true,
                    revision = shop.admin.revision(column.id),
                    conditionStamp = person.listedStamp(id),
                )
                val before = seen()
                // Somebody changes it and changes it back.
                shop.admin.annotateAsset(column, description = "Something else")
                shop.admin.annotateAsset(column, description = "Words")

                val stale = before.copy(revision = shop.admin.revision(column.id))
                person.approveOne(id, stale).assertRefused(HttpStatusCode.Conflict, "condition-changed")
                assertEquals("Words", shop.admin.assetDetail(column.id).asset.description)

                person.approvedOne(id, seen())
                assertEquals("The person's words", shop.admin.assetDetail(column.id).asset.description)
            }
        }
    }

    /** A hand edit stalls behind a held classification while an approval queues behind it; returns what the approval answered. */
    private suspend fun ApplicationTestBuilder.approvalBehindHandEdit(force: Boolean): Triple<HttpResponse, Shop, AssetResponse> {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = Shop(admin, admin.shopDatabase())
        var answer: HttpResponse? = null
        val column = shop.asset("customers.email")
        withSuggestingKey { key ->
            val classification = admin.addClassification()
            key.suggest(SuggestedDescription(column.id, "The agent's words"))
            val id = key.ids().single()
            val person = reviewer()
            val seen = admin.revision(column.id)
            // What stalls the hand edit midway: it holds the asset row and waits for the classification it hands out.
            val holder = holdLocks("SELECT id FROM classifications WHERE id = ${classification.id} FOR UPDATE")
            try {
                coroutineScope {
                    val handEdit = async(Dispatchers.IO) {
                        admin.annotateAsset(column, description = "By hand", classificationIds = listOf(classification.id))
                    }
                    awaitBlockedBy(holder.pid)
                    val request = SuggestionApproveOneRequest(force = force, revision = if (force) seen else null)
                    val approving = async(Dispatchers.IO) { person.client.approveOne(id, request) }
                    try {
                        awaitBlockedBehindWaiterOf(holder.pid)
                    } finally {
                        holder.release()
                    }
                    handEdit.await()
                    answer = approving.await()
                }
            } finally {
                holder.release()
            }
        }
        return Triple(checkNotNull(answer), shop, column)
    }

    @Test
    fun `a hand edit that commits while an approval waits for the asset is not overwritten`() = testApplication {
        val (answer, shop, column) = approvalBehindHandEdit(force = false)
        answer.assertRefused(HttpStatusCode.Conflict, "changed-since")
        assertEquals("By hand", shop.admin.assetDetail(column.id).asset.description)
    }

    @Test
    fun `a forced approval whose revision a hand edit overtook while it waited is a 409, not an overwrite`() = testApplication {
        val (answer, shop, column) = approvalBehindHandEdit(force = true)
        answer.assertRefused(HttpStatusCode.Conflict, "revision-changed")
        assertEquals("By hand", shop.admin.assetDetail(column.id).asset.description)
    }

    @Test
    fun `two people approving the same suggestion at once, the second finds it decided`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val column = shop.asset("customers.email")
                val classification = shop.admin.addClassification()
                key.suggest(SuggestedClassification(column.id, classification.id, add = true))
                val id = key.ids().single()
                val first = reviewer()
                val second = reviewer()
                val events = shop.admin.eventCount(column.id)
                // The first has its rows and its asset and waits for the classification, which is held.
                val holder = holdLocks("SELECT id FROM classifications WHERE id = ${classification.id} FOR UPDATE")
                try {
                    coroutineScope {
                        val firstApproving = async(Dispatchers.IO) { first.client.approveOne(id) }
                        awaitBlockedBy(holder.pid)
                        val secondApproving = async(Dispatchers.IO) { second.client.approveOne(id) }
                        try {
                            awaitBlockedBehindWaiterOf(holder.pid)
                        } finally {
                            holder.release()
                        }
                        assertEquals(HttpStatusCode.NoContent, firstApproving.await().status)
                        secondApproving.await().assertRefused(HttpStatusCode.Conflict, "not-pending")
                    }
                } finally {
                    holder.release()
                }
                assertEquals(first.id, stored(id).decidedBy)
                assertEquals(events + 1, shop.admin.eventCount(column.id))
            }
        }
    }
}
