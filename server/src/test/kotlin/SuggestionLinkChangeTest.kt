package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetEvents
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkResponse
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.catalog.MAX_NOTE_LENGTH
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.changeEditableLink
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.SuggestedDescription
import ch.nokillswit.suggestions.SuggestedLink
import ch.nokillswit.suggestions.SuggestedLinkRemoval
import ch.nokillswit.suggestions.SuggestionAction
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionCondition
import ch.nokillswit.suggestions.SuggestionCurrent
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.SuggestionKind
import ch.nokillswit.suggestions.SuggestionLinkSeen
import ch.nokillswit.suggestions.SuggestionMailStore
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionResponse
import ch.nokillswit.suggestions.SuggestionSkip
import ch.nokillswit.suggestions.SuggestionSkipReason
import ch.nokillswit.suggestions.SuggestionStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * Suggested corrections of a link (`LINK` with the action `CHANGE`): what a reviewer is shown, the conditions such a row can be in,
 * what an approval (in bulk or alone) does to the link and to its history, and what everything else that reads or decides suggestions
 * makes of it. The rows are inserted by SQL ([correct]), apart from the tool that stores them; they are decided through the routes.
 */
class SuggestionLinkChangeTest {
    private class Shop(val admin: HttpClient, val database: DatabaseResponse) {
        suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, "${database.name}.public.$path")

        suspend fun id(path: String) = asset(path).id

        suspend fun list(query: String = ""): SuggestionPage {
            val response = admin.get("/api/v1/suggestions?databaseId=${database.id}$query")
            assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
            return response.body()
        }

        suspend fun row(id: UInt, query: String = ""): SuggestionResponse = list(query).items.single { it.id == id }

        /** A link a person entered, `source` derived from or referring to `target`. */
        suspend fun link(
            source: String,
            target: String,
            kind: LinkKind = LinkKind.DERIVED_FROM,
            transformation: LinkTransformation? = LinkTransformation.COPY,
            note: String? = "Old words",
        ): LinkResponse {
            val request = LinkRequest(kind, id(source), id(target), transformation.takeIf { kind == LinkKind.DERIVED_FROM }, note)
            val response = admin.postJson("/api/v1/links", request)
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            return response.body<LinkResponse>().also { settle() }
        }
    }

    private class Stored(val status: String, val action: String, val createdAt: Long, val edited: Boolean)

    private suspend fun stored(id: UInt): Stored? = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT status, action, created_at, edited FROM suggestions WHERE id = ").bind(id)
            .rows { Stored(it.text("status"), it.text("action"), it.long("created_at"), it.bool("edited")) }.singleOrNull()
    }

    private suspend fun status(id: UInt): String = assertNotNull(stored(id)).status

    private suspend fun ApplicationTestBuilder.shop(block: suspend (Shop) -> Unit) {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        block(Shop(admin, admin.shopDatabase()))
    }

    private suspend fun HttpClient.approve(ids: List<UInt>): HttpResponse =
        postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids))

    private suspend fun HttpClient.approved(vararg ids: UInt): SuggestionDecisionResponse {
        val response = approve(ids.toList())
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.rejected(vararg ids: UInt, reason: String? = null): SuggestionDecisionResponse {
        val response = postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(ids.toList(), reason))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.approveOne(id: UInt, request: SuggestionApproveOneRequest = SuggestionApproveOneRequest()) =
        postJson("/api/v1/suggestions/$id/approve", asRead(id, request))

    /** The answer must be [status], and for a `409` of a suggestion the problem type must be `urn:hypatia:suggestion-[why]`. */
    private suspend fun HttpResponse.assertRefused(status: HttpStatusCode, why: String? = null) {
        val text = bodyAsText()
        assertEquals(status, this.status, text)
        if (why != null) {
            assertEquals("urn:hypatia:suggestion-$why", kotlinx.serialization.json.Json.decodeFromString<ProblemDetail>(text).type, text)
        }
    }

    private suspend fun HttpClient.linksFrom(assetId: UInt): List<LinkResponse> {
        val response = get("/api/v1/assets/$assetId/links")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<LinkList>().items
    }

    /** The link [before] as it is now, found by its id. */
    private suspend fun HttpClient.now(before: LinkResponse): LinkResponse = linksFrom(before.source.id).single { it.id == before.id }

    private suspend fun HttpClient.changes(asset: UInt) = assetEvents(asset).filter { it.type == AssetEventType.LINK_CHANGED }

    private suspend fun HttpClient.editLink(link: LinkResponse, note: String?, transformation: LinkTransformation? = link.transformation) {
        val response = putJson("/api/v1/links/${link.id}", LinkUpdateRequest(transformation, note))
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    /** A forced approval as a page that shows the link as [seen] sends it. */
    private suspend fun HttpClient.forced(seen: LinkResponse, note: String? = seen.note) = SuggestionApproveOneRequest(
        force = true,
        revision = revision(seen.source.id),
        linkSeen = SuggestionLinkSeen(note, seen.transformation),
    )

    private fun skipped(vararg skips: Pair<UInt, SuggestionSkipReason>) = skips.map { SuggestionSkip(it.first, it.second) }

    @Test
    fun `a correction is approved as a person's edit, and the link keeps what it was and what was decided about its columns`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val link = shop.link("orders.total", "order_totals.total")
                    val from = shop.asset("order_totals.total")
                    val classification = shop.admin.addClassification()
                    shop.admin.annotateAsset(from, classificationIds = listOf(classification.id))
                    val decided = shop.admin.postJson(
                        "/api/v1/lineage/exemptions",
                        LineageExemptionRequest(from.id, link.source.id, classification.id, "Only a sum"),
                    )
                    assertEquals(HttpStatusCode.Created, decided.status, decided.bodyAsText())
                    val exemption = decided.body<LineageExemptionResponse>()
                    settle()
                    val id = key.correct(link, "New words", LinkTransformation.TRANSFORMED)

                    val item = shop.row(id)
                    assertEquals(
                        listOf(SuggestionKind.LINK, SuggestionAction.CHANGE, LinkKind.DERIVED_FROM, link.id),
                        listOf(item.kind, item.action, item.linkKind, item.linkId),
                    )
                    assertEquals(listOf(link.source.id, link.target.id), listOf(item.asset.id, item.target?.id))
                    assertEquals("New words" to LinkTransformation.TRANSFORMED, item.text to item.transformation)
                    assertEquals(
                        SuggestionCurrent("Old words", null, null, LinkTransformation.COPY),
                        item.current,
                        "what the link says now",
                    )
                    assertEquals(SuggestionCondition.OK, item.condition)
                    assertEquals(listOf(id), shop.list("&kind=LINK").items.map { it.id })
                    val ends = listOf(link.source.id, link.target.id)
                    val revisions = ends.map { shop.admin.revision(it) }
                    val person = reviewer()

                    assertEquals(SuggestionDecisionResponse(1, 2, emptyList()), person.client.approved(id))

                    // The id, the provenance, who entered it and when are the link's own still: only what was proposed is new.
                    assertEquals(link.copy(note = "New words", transformation = LinkTransformation.TRANSFORMED), shop.admin.now(link))
                    for ((end, direction) in ends.zip(listOf("OUT", "IN"))) {
                        val event = shop.admin.lastEvent(end)
                        assertEquals(listOf(AssetEventType.LINK_CHANGED, person.id), listOf(event.type, event.userId))
                        assertEquals(
                            listOf(direction, key.name, "TRANSFORMED"),
                            listOf("direction", "suggestedBy", "transformation").map { event.params[it] },
                        )
                        assertFalse("suggestionEdited" in event.params)
                        assertEquals(
                            listOf("transformation,note", "COPY", "TRANSFORMED", "Old words", "New words"),
                            listOf("changed", "transformation.from", "transformation.to", "note.from", "note.to").map { event.params[it] },
                        )
                    }
                    assertEquals(revisions, ends.map { shop.admin.revision(it) })
                    assertEquals("APPROVED", status(id))
                    val after = shop.admin.get("/api/v1/lineage/exemptions/${exemption.id}")
                    assertEquals(HttpStatusCode.OK, after.status, after.bodyAsText())
                    assertEquals(exemption, after.body<LineageExemptionResponse>(), "the decision about the column is still there")
                    // The row keeps what was suggested, and `current` says what the link says now.
                    val approved = shop.row(id, "&status=APPROVED")
                    assertEquals("New words" to "New words", approved.text to approved.current.text)
                    assertNull(approved.condition)
                }
            }
        }

    @Test
    fun `a correction may clear the note and the transformation, and one the link already says writes nothing`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withSuggestingKey { other ->
                    val link = shop.link("orders.total", "order_totals.total")
                    val person = reviewer()

                    assertEquals(SuggestionDecisionResponse(1, 2, emptyList()), person.client.approved(key.correct(link, null)))
                    assertEquals(link.copy(note = null, transformation = null), shop.admin.now(link))
                    val cleared = shop.admin.lastEvent(link.source.id).params
                    assertEquals(
                        listOf("transformation,note", "COPY", null, "Old words", null),
                        listOf("changed", "transformation.from", "transformation.to", "note.from", "note.to").map { cleared[it] },
                    )

                    val same = other.correct(link, null)
                    assertEquals(SuggestionCondition.ALREADY_SO, shop.row(same).condition)
                    val events = shop.admin.eventCount(link.source.id)
                    assertEquals(SuggestionDecisionResponse(1, 0, emptyList()), person.client.approved(same))
                    assertEquals(events, shop.admin.eventCount(link.source.id))
                }
            }
        }
    }

    @Test
    fun `a correction of a link somebody edited since is changed since, and a person may force it over the edit`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withSuggestingKey { other ->
                    val link = shop.link("orders.total", "order_totals.total")
                    val edited = shop.link("orders.id", "customers.id")
                    val id = key.correct(link, "The agent's", LinkTransformation.COPY)
                    val backAgain = key.correct(edited, "The agent's")
                    settle()
                    shop.admin.editLink(link, "By a person")
                    // Changed and changed back: the link says what it did, so a correction of it is as good as before, as for a text.
                    shop.admin.editLink(edited, "For a moment")
                    shop.admin.editLink(edited, "Old words")

                    assertEquals(
                        listOf(SuggestionCondition.CHANGED_SINCE, SuggestionCondition.OK),
                        listOf(id, backAgain).map { shop.row(it).condition },
                    )
                    assertEquals("By a person", shop.row(id).current.text)
                    val person = reviewer()
                    assertEquals(
                        SuggestionDecisionResponse(1, 2, skipped(id to SuggestionSkipReason.CHANGED_SINCE)),
                        person.client.approved(id, backAgain),
                    )
                    assertEquals("The agent's", shop.admin.now(edited).note)
                    person.client.approveOne(id).assertRefused(HttpStatusCode.Conflict, "changed-since")
                    val forced = shop.admin.forced(shop.admin.now(link))
                    assertEquals(HttpStatusCode.NoContent, person.client.approveOne(id, forced).status)
                    assertEquals("The agent's", shop.admin.now(link).note)

                    // A correction made after the edit is a judgement of the link as it is.
                    val fresh = other.correct(shop.admin.now(link), "After it", LinkTransformation.COPY)
                    assertEquals(SuggestionCondition.OK, shop.row(fresh).condition)
                }
            }
        }
    }

    @Test
    fun `a correction of a removed link is LINK_GONE, which nothing approves and a person rejects and may reopen`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val link = shop.link("orders.total", "order_totals.total")
                val id = key.correct(link, "New words", LinkTransformation.COPY)
                assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/links/${link.id}").status)

                val item = shop.row(id)
                assertEquals(SuggestionCondition.LINK_GONE, item.condition)
                assertEquals(SuggestionCurrent(null, null, null, null), item.current)
                assertEquals(listOf(id), shop.list("&condition=LINK_GONE").items.map { it.id })
                val person = reviewer()
                val events = shop.admin.eventCount(link.source.id)
                assertEquals(
                    SuggestionDecisionResponse(0, 0, skipped(id to SuggestionSkipReason.LINK_GONE)),
                    person.client.approved(id),
                )
                val revision = shop.admin.revision(link.source.id)
                person.client.approveOne(id).assertRefused(HttpStatusCode.Conflict, "link-gone")
                val nothing = SuggestionLinkSeen(null, null)
                person.client.approveOne(id, SuggestionApproveOneRequest(force = true, revision = revision, linkSeen = nothing))
                    .assertRefused(HttpStatusCode.Conflict, "link-gone")
                // What `force` cannot pass is said before a revision that is not the asset's any more.
                person.client.approveOne(id, SuggestionApproveOneRequest(force = true, revision = revision + 1, linkSeen = nothing))
                    .assertRefused(HttpStatusCode.Conflict, "link-gone")
                person.client.approveOne(id, SuggestionApproveOneRequest(transformation = LinkTransformation.AGGREGATED))
                    .assertRefused(HttpStatusCode.Conflict, "link-gone")
                assertEquals("PENDING", status(id))
                assertEquals(events, shop.admin.eventCount(link.source.id))
                assertEquals(emptyList(), shop.admin.linksFrom(link.source.id))

                assertEquals(SuggestionDecisionResponse(1, 0, emptyList()), person.client.rejected(id))
                assertEquals(HttpStatusCode.NoContent, person.client.reopen(id).status)
                assertEquals(SuggestionCondition.LINK_GONE, shop.row(id).condition)
            }
        }
    }

    @Test
    fun `corrections that say different things are rivals, the same is applied once, and a removal of the link rivals both`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { first ->
                    withSuggestingKey { second ->
                        val same = shop.link("orders.total", "order_totals.total")
                        val differing = shop.link("orders.id", "customers.id")
                        val removed = shop.link("orders.customer_id", "order_totals.customer_id")
                        val one = first.correct(same, "Agreed", LinkTransformation.COPY)
                        val two = second.correct(same, "Agreed", LinkTransformation.COPY)
                        val mine = first.correct(differing, "Mine", LinkTransformation.COPY)
                        val theirs = second.correct(differing, "Theirs", LinkTransformation.COPY)
                        val correction = first.correct(removed, "Keep it", LinkTransformation.COPY)
                        second.suggest(SuggestedLinkRemoval(removed.id))
                        val removal = second.ids().last()

                        val conditions = shop.list().items.associate { it.id to it.condition }
                        assertEquals(List(2) { SuggestionCondition.OK }, listOf(one, two).map(conditions::getValue))
                        assertEquals(
                            List(4) { SuggestionCondition.RIVAL },
                            listOf(mine, theirs, correction, removal).map(conditions::getValue),
                        )
                        val person = reviewer()
                        assertEquals(
                            SuggestionDecisionResponse(
                                2,
                                2,
                                skipped(*listOf(mine, theirs, correction, removal).map { it to SuggestionSkipReason.RIVAL }.toTypedArray()),
                            ),
                            person.client.approved(one, two, mine, theirs, correction, removal),
                        )
                        // Two rows, one change and one line of history at each end, naming both keys.
                        assertEquals(1, shop.admin.changes(same.source.id).size)
                        assertEquals("${first.name}, ${second.name}", shop.admin.changes(same.source.id).single().params["suggestedBy"])
                        assertEquals("Agreed", shop.admin.now(same).note)
                        assertEquals(removed, shop.admin.now(removed))
                        assertEquals(differing, shop.admin.now(differing))
                    }
                }
            }
        }

    @Test
    fun `an addition that is already so does not make a correction of the edge disputed`() = testApplication {
        shop { shop ->
            withSuggestingKey { adder ->
                withSuggestingKey { corrector ->
                    adder.suggest(SuggestedLink(LinkRequest(LinkKind.REFERENCES, shop.id("orders.id"), shop.id("customers.id"))))
                    val addition = adder.ids().single()
                    val entered = shop.link("orders.id", "customers.id", LinkKind.REFERENCES)
                    val correction = corrector.correct(entered, "What it is for")

                    val conditions = shop.list().items.associate { it.id to it.condition }
                    assertEquals(SuggestionCondition.ALREADY_SO, conditions.getValue(addition))
                    assertEquals(SuggestionCondition.OK, conditions.getValue(correction))
                    assertEquals(SuggestionDecisionResponse(2, 2, emptyList()), reviewer().client.approved(addition, correction))
                    assertEquals("What it is for", shop.admin.now(entered).note)
                }
            }
        }
    }

    @Test
    fun `the note of a correction is its content, so the rejected words stay rejected and other words do not`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    withSuggestingKey { third ->
                        val link = shop.link("orders.total", "order_totals.total")
                        val person = reviewer()
                        val original = first.correct(link, "Wrong words", LinkTransformation.COPY)
                        person.client.rejected(original, reason = "Not what the code does")

                        // Another key, the same words as a reader sees them.
                        val again = second.correct(link, "  Wrong   words ", LinkTransformation.COPY)
                        val row = shop.row(again)
                        assertEquals(SuggestionCondition.REJECTED_BEFORE, row.condition)
                        assertEquals("Not what the code does", row.earlierRejection?.reason)
                        assertEquals(
                            SuggestionDecisionResponse(0, 0, skipped(again to SuggestionSkipReason.REJECTED_BEFORE)),
                            person.client.approved(again),
                        )
                        person.client.rejected(again)

                        val other = third.correct(link, "Other words", LinkTransformation.COPY)
                        assertEquals(SuggestionCondition.OK, shop.row(other).condition)
                        assertNull(shop.row(other).earlierRejection)
                        person.client.rejected(other)

                        // The same words with another transformation are another correction, and a rejected correction says nothing
                        // about taking the link away.
                        val aggregated = third.correct(link, "Wrong words", LinkTransformation.AGGREGATED)
                        assertEquals(SuggestionCondition.OK, shop.row(aggregated).condition)
                        person.client.rejected(aggregated)
                        assertEquals(1, first.suggest(SuggestedLinkRemoval(link.id)).suggested)
                        assertEquals(SuggestionCondition.OK, shop.row(first.ids().last()).condition)
                    }
                }
            }
        }
    }

    @Test
    fun `a person may change the transformation of a correction of a derived link, and nothing else of it`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val link = shop.link("orders.total", "order_totals.total")
                val reference = shop.link("orders.id", "customers.id", LinkKind.REFERENCES)
                val id = key.correct(link, "New words", LinkTransformation.TRANSFORMED)
                val referencing = key.correct(reference, "New words")
                val person = reviewer()

                person.client.approveOne(id, SuggestionApproveOneRequest(text = "Other words")).assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(referencing, SuggestionApproveOneRequest(text = "Other words"))
                    .assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(referencing, SuggestionApproveOneRequest(transformation = LinkTransformation.COPY))
                    .assertRefused(HttpStatusCode.BadRequest)
                val revision = shop.admin.revision(link.source.id)
                val edit = SuggestionApproveOneRequest(transformation = LinkTransformation.AGGREGATED)
                person.client.approveOne(id, edit.copy(revision = revision + 1))
                    .assertRefused(HttpStatusCode.Conflict, "revision-changed")

                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(id, edit.copy(revision = revision)).status)

                assertEquals(link.copy(note = "New words", transformation = LinkTransformation.AGGREGATED), shop.admin.now(link))
                for (end in listOf(link.source.id, link.target.id)) {
                    val event = shop.admin.lastEvent(end)
                    assertEquals(
                        listOf(key.name, "true", "AGGREGATED"),
                        listOf("suggestedBy", "suggestionEdited", "transformation").map { event.params[it] },
                    )
                }
                val row = assertNotNull(stored(id))
                assertEquals("APPROVED" to true, row.status to row.edited)

                // Changed by the person to what the link says already: approved, and nothing is written.
                val back = key.correct(shop.admin.now(link), "New words", LinkTransformation.COPY)
                settle()
                val events = shop.admin.eventCount(link.source.id)
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(back, edit).status)
                assertEquals(events, shop.admin.eventCount(link.source.id))
                assertEquals("APPROVED", status(back))

                // One that is already so as the agent made it is not changed by an edit: the link itself is edited for that.
                val already = key.correct(shop.admin.now(link), "New words", LinkTransformation.AGGREGATED)
                person.client.approveOne(already, SuggestionApproveOneRequest(transformation = LinkTransformation.COPY))
                    .assertRefused(HttpStatusCode.Conflict, "already-so")
                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(already).status)
                assertEquals(events, shop.admin.eventCount(link.source.id))
            }
        }
    }

    @Test
    fun `a correction the app does not write is LINK_GONE, which a bulk approval skips and nothing applies`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val source = shop.id("orders.customer_id")
                val declared = shop.admin.linksFrom(source).single { it.provenance == LinkProvenance.DATABASE }
                val withoutId = shop.link("orders.total", "order_totals.total")
                val otherId = shop.link("orders.id", "customers.id")
                val otherKind = shop.link("order_totals.customer_id", "customers.id")
                val sameEnds = shop.link("order_totals.customer_id", "customers.id", LinkKind.REFERENCES)
                val reference = shop.link("customers.email", "customers.name", LinkKind.REFERENCES)
                val sound = shop.link("orders.customer_id", "order_totals.customer_id")
                val rows = listOf(
                    key.correct(declared, "Not the database's words"),
                    key.correct(withoutId, "No link named", LinkTransformation.COPY),
                    key.correct(otherId, "Another link named", LinkTransformation.COPY),
                    key.correct(otherKind, "A link of another kind named", LinkTransformation.COPY),
                    key.correct(reference, "A transformation on a reference", LinkTransformation.COPY),
                )
                val (nulled, moved, mistaken) = rows.drop(1)
                executeSql("UPDATE suggestions SET link_id = NULL WHERE id = $nulled")
                executeSql("UPDATE suggestions SET link_id = ${withoutId.id} WHERE id = $moved")
                executeSql("UPDATE suggestions SET link_id = ${sameEnds.id} WHERE id = $mistaken")
                val good = key.correct(sound, "A sound one", LinkTransformation.COPY)
                val person = reviewer()
                val before = listOf(declared, withoutId, otherId, otherKind, sameEnds, reference)
                val links = before.map { link -> shop.admin.linksFrom(link.source.id).single { it.id == link.id } }

                for (id in rows) {
                    val item = shop.row(id)
                    assertEquals(SuggestionCondition.LINK_GONE, item.condition, item.text)
                    assertEquals(SuggestionCurrent(null, null, null, null), item.current, item.text)
                    person.client.approveOne(id).assertRefused(HttpStatusCode.Conflict, "link-gone")
                }
                assertEquals(
                    SuggestionDecisionResponse(1, 2, skipped(*rows.map { it to SuggestionSkipReason.LINK_GONE }.toTypedArray())),
                    person.client.approved(*(rows + good).toUIntArray()),
                )

                assertEquals("A sound one", shop.admin.now(sound).note)
                assertEquals(links, before.map { link -> shop.admin.linksFrom(link.source.id).single { it.id == link.id } })
                assertEquals(List(rows.size) { "PENDING" }, rows.map { status(it) })
            }
        }
    }

    @Test
    fun `approving a correction audits what a person's link edit audits, with ids and counts, and never a note`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val secret = "secret-${UUID.randomUUID()}"
                val bulk = shop.link("orders.total", "order_totals.total", note = "Old $secret")
                val alone = shop.link("orders.id", "customers.id", note = "Old $secret")
                val first = key.correct(bulk, "Bulk $secret", LinkTransformation.COPY)
                val second = key.correct(alone, "Alone $secret", LinkTransformation.COPY)
                val person = reviewer()
                val everything = LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)
                try {
                    withAuditCapture { capture ->
                        person.client.approved(first)
                        assertEquals(HttpStatusCode.NoContent, person.client.approveOne(second).status)
                        for (link in listOf(bulk, alone)) {
                            assertNotNull(
                                capture.awaitEvent {
                                    it.message == "link.updated" && it.hasKeyValue("linkId", link.id.toLong()) &&
                                        it.hasKeyValue("byUserId", person.id.toLong())
                                },
                            )
                        }
                        assertEquals(0, capture.events.count { it.message == "link.created" || it.message == "link.deleted" })
                        assertEquals(0, capture.events.count { it.message.startsWith("asset.metadata") })
                        val rendered = capture.events.joinToString("\n") { event ->
                            event.formattedMessage + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" }
                        }
                        assertFalse(secret in rendered)
                    }
                    assertFalse(secret in everything.text(), "a note reached a log")
                } finally {
                    everything.detach()
                }
            }
        }
    }

    @Test
    fun `a forced correction overwrites only the link the person saw`() = testApplication {
        shop { shop ->
            withSuggestingKey { first ->
                withSuggestingKey { second ->
                    val link = shop.link("orders.total", "order_totals.total")
                    val mine = first.correct(link, "Mine", LinkTransformation.COPY)
                    val theirs = second.correct(link, "Theirs", LinkTransformation.COPY)
                    val one = reviewer()
                    val two = reviewer()
                    // Both reviewers look now.
                    val seen = shop.row(theirs)
                    assertEquals(SuggestionCondition.RIVAL, seen.condition)
                    val stale = shop.admin.forced(link)

                    assertEquals(HttpStatusCode.NoContent, one.client.approveOne(mine, stale).status)
                    val events = shop.admin.eventCount(link.source.id)

                    // The edit moved no revision, so the revision the second saw is still the asset's.
                    assertEquals(stale.revision, shop.admin.revision(link.source.id))
                    two.client.approveOne(theirs, stale).assertRefused(HttpStatusCode.Conflict, "revision-changed")
                    assertEquals("Mine", shop.admin.now(link).note)
                    assertEquals("PENDING", status(theirs))
                    assertEquals(events, shop.admin.eventCount(link.source.id))

                    // A hand edit between the read and the click, of the note and of the transformation alone.
                    for ((note, transformation) in listOf(
                        "By hand" to LinkTransformation.COPY,
                        "By hand" to LinkTransformation.AGGREGATED,
                    )) {
                        val read = shop.admin.forced(shop.admin.now(link))
                        shop.admin.editLink(link, note, transformation)
                        two.client.approveOne(theirs, read).assertRefused(HttpStatusCode.Conflict, "revision-changed")
                        assertEquals(note to transformation, shop.admin.now(link).let { it.note to it.transformation })
                    }

                    // Compared exactly: nothing is trimmed, and none is not an empty text.
                    val now = shop.admin.now(link)
                    for (near in listOf("By hand ", "by hand", "", null)) {
                        two.client.approveOne(theirs, shop.admin.forced(now, near))
                            .assertRefused(HttpStatusCode.Conflict, "revision-changed")
                    }
                    assertEquals(HttpStatusCode.NoContent, two.client.approveOne(theirs, shop.admin.forced(now)).status)
                    assertEquals("Theirs", shop.admin.now(link).note)
                }
            }
        }
    }

    @Test
    fun `a forced removal deletes only the link the person saw`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val link = shop.link("orders.total", "order_totals.total")
                key.suggest(SuggestedLinkRemoval(link.id))
                val id = key.ids().single()
                settle()
                shop.admin.editLink(link, "Written meanwhile")
                val person = reviewer()
                val item = shop.row(id)
                assertEquals(SuggestionCondition.CHANGED_SINCE, item.condition)
                assertEquals(
                    SuggestionCurrent("Written meanwhile", null, null, LinkTransformation.COPY),
                    item.current,
                    "what the removal would delete",
                )
                val events = shop.admin.eventCount(link.source.id)

                // What was read before the edit, and then an edit between the read and the click: the transformation alone.
                person.client.approveOne(id, shop.admin.forced(link)).assertRefused(HttpStatusCode.Conflict, "revision-changed")
                val read = shop.admin.forced(shop.admin.now(link))
                shop.admin.editLink(link, "Written meanwhile", LinkTransformation.AGGREGATED)
                person.client.approveOne(id, read).assertRefused(HttpStatusCode.Conflict, "revision-changed")
                // Compared exactly: nothing is trimmed, and none is not an empty text.
                val now = shop.admin.now(link)
                for (near in listOf("Written meanwhile ", "written meanwhile", "", null)) {
                    person.client.approveOne(id, shop.admin.forced(now, near))
                        .assertRefused(HttpStatusCode.Conflict, "revision-changed")
                }
                assertEquals(now, shop.admin.now(link))
                assertEquals("PENDING", status(id))
                assertEquals(events + 1, shop.admin.eventCount(link.source.id), "the one edit, and nothing of a refusal")

                assertEquals(HttpStatusCode.NoContent, person.client.approveOne(id, shop.admin.forced(now)).status)
                assertEquals(emptyList(), shop.admin.linksFrom(link.source.id).filter { it.id == link.id })
                assertEquals(AssetEventType.LINK_REMOVED, shop.admin.lastEvent(link.source.id).type)
                assertEquals(SuggestionCurrent(null, null, null, null), shop.row(id, "&status=APPROVED").current)
            }
        }
    }

    @Test
    fun `a forced removal of a link that went meanwhile is approved with nothing written, and still says what was seen`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val link = shop.link("orders.total", "order_totals.total")
                    key.suggest(SuggestedLinkRemoval(link.id))
                    val id = key.ids().single()
                    val person = reviewer()
                    val seen = shop.admin.forced(link)
                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/links/${link.id}").status)
                    val item = shop.row(id)
                    assertEquals(SuggestionCondition.ALREADY_SO, item.condition)
                    assertEquals(SuggestionCurrent(null, null, null, null), item.current)
                    val events = shop.admin.eventCount(link.source.id)

                    // What a request must say does not depend on what happened to the link since.
                    person.client.approveOne(id, seen.copy(linkSeen = null)).assertRefused(HttpStatusCode.BadRequest)
                    assertEquals(HttpStatusCode.NoContent, person.client.approveOne(id, seen).status)

                    assertEquals("APPROVED", status(id))
                    assertEquals(events, shop.admin.eventCount(link.source.id))
                }
            }
        }

    @Test
    fun `linkSeen is required of a forced correction or removal and refused on everything else`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val link = shop.link("orders.total", "order_totals.total")
                val removed = shop.link("orders.id", "customers.id")
                val column = shop.asset("customers.email")
                val correction = key.correct(link, "New words", LinkTransformation.COPY)
                val added = LinkRequest(LinkKind.REFERENCES, shop.id("orders.customer_id"), shop.id("order_totals.customer_id"))
                key.suggest(SuggestedDescription(column.id, "Words"), SuggestedLinkRemoval(removed.id))
                val (description, removal) = key.ids().takeLast(2)
                key.suggest(SuggestedLink(added))
                val addition = key.ids().last()
                val person = reviewer()
                val forced = shop.admin.forced(link)

                person.client.approveOne(correction, forced.copy(linkSeen = null)).assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(correction, forced.copy(force = false)).assertRefused(HttpStatusCode.BadRequest)
                val ofRemoved = shop.admin.forced(removed)
                person.client.approveOne(removal, ofRemoved.copy(linkSeen = null)).assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(removal, ofRemoved.copy(force = false)).assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(addition, forced.copy(revision = shop.admin.revision(added.sourceId)))
                    .assertRefused(HttpStatusCode.BadRequest)
                person.client.approveOne(description, forced.copy(revision = shop.admin.revision(column.id)))
                    .assertRefused(HttpStatusCode.BadRequest)
                // A field left out is not "none": both are said.
                for (half in listOf("""{"text":"Old words"}""", """{"transformation":"COPY"}""", "{}")) {
                    val response = person.client.post("/api/v1/suggestions/$correction/approve") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"force":true,"revision":${forced.revision},"linkSeen":$half}""")
                    }
                    response.assertRefused(HttpStatusCode.BadRequest)
                }
                val tooLong = SuggestionLinkSeen("x".repeat(MAX_NOTE_LENGTH + 1), LinkTransformation.COPY)
                person.client.approveOne(correction, forced.copy(linkSeen = tooLong)).assertRefused(HttpStatusCode.BadRequest)
                // Without `force` it is wrong on its face: the row is not looked for.
                person.client.approveOne(2_000_000_000u, forced.copy(force = false)).assertRefused(HttpStatusCode.BadRequest)

                assertEquals(List(4) { "PENDING" }, listOf(correction, description, removal, addition).map { status(it) })
                assertEquals(link, shop.admin.now(link))
                assertEquals(removed, shop.admin.now(removed))
            }
        }
    }

    @Test
    fun `a correction edited to what the link already says is approved without force, whatever its condition`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                withSuggestingKey { other ->
                    val changed = shop.link("orders.total", "order_totals.total")
                    val rivalled = shop.link("orders.id", "customers.id")
                    val refused = shop.link("orders.customer_id", "order_totals.customer_id")
                    val person = reviewer()
                    val since = key.correct(changed, "Old words", LinkTransformation.TRANSFORMED)
                    val rival = key.correct(rivalled, "Old words", LinkTransformation.TRANSFORMED)
                    other.correct(rivalled, "Other words", LinkTransformation.COPY)
                    person.client.rejected(key.correct(refused, "Old words", LinkTransformation.TRANSFORMED))
                    val again = key.correct(refused, "Old words", LinkTransformation.TRANSFORMED)
                    settle()
                    shop.admin.editLink(changed, "Old words", LinkTransformation.AGGREGATED)
                    assertEquals(
                        listOf(SuggestionCondition.CHANGED_SINCE, SuggestionCondition.RIVAL, SuggestionCondition.REJECTED_BEFORE),
                        listOf(since, rival, again).map { shop.row(it).condition },
                    )

                    val asTheLinkSays = listOf(
                        since to (changed to LinkTransformation.AGGREGATED),
                        rival to (rivalled to LinkTransformation.COPY),
                        again to (refused to LinkTransformation.COPY),
                    )
                    for ((id, said) in asTheLinkSays) {
                        val (link, transformation) = said
                        val events = shop.admin.eventCount(link.source.id)
                        val edit = SuggestionApproveOneRequest(transformation = transformation)
                        assertEquals(HttpStatusCode.NoContent, person.client.approveOne(id, edit).status, "$transformation")
                        assertEquals(events, shop.admin.eventCount(link.source.id))
                        val row = assertNotNull(stored(id))
                        assertEquals("APPROVED" to true, row.status to row.edited)
                    }
                }
            }
        }
    }

    @Test
    fun `an addition, a removal and a correction of one link in one call leave the link as it is`() = testApplication {
        shop { shop ->
            withSuggestingKey { adder ->
                withSuggestingKey { remover ->
                    withSuggestingKey { corrector ->
                        val source = shop.id("orders.total")
                        val target = shop.id("order_totals.total")
                        val edge = LinkRequest(LinkKind.DERIVED_FROM, source, target, LinkTransformation.COPY, "Added words")
                        adder.suggest(SuggestedLink(edge))
                        val addition = adder.ids().single()
                        val link = shop.link("orders.total", "order_totals.total")
                        val correction = corrector.correct(link, "Corrected words", LinkTransformation.COPY)
                        remover.suggest(SuggestedLinkRemoval(link.id))
                        val removal = remover.ids().single()
                        val person = reviewer()

                        assertEquals(
                            SuggestionDecisionResponse(
                                1, 0, skipped(removal to SuggestionSkipReason.RIVAL, correction to SuggestionSkipReason.RIVAL),
                            ),
                            person.client.approved(addition, removal, correction),
                        )
                        assertEquals(link, shop.admin.now(link))

                        // The addition disputes no correction: with the removal gone, the correction is what is left.
                        person.client.rejected(removal)
                        assertEquals(SuggestionDecisionResponse(1, 2, emptyList()), person.client.approved(correction))
                        assertEquals(link.copy(note = "Corrected words"), shop.admin.now(link))
                    }
                }
            }
        }
    }

    /**
     * A correction approved while a hand edit of its link is under way: the edit has the link's row and has changed it, and waits
     * (for the source asset, which its history line names) when the approval comes to the same row. The request is made of the link
     * as it was before the edit.
     */
    private suspend fun ApplicationTestBuilder.approvalBehindHandEdit(
        force: Boolean,
        removal: Boolean = false,
    ): Pair<HttpResponse, String?> {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = Shop(admin, admin.shopDatabase())
        var result: Pair<HttpResponse, String?>? = null
        withSuggestingKey { key ->
            val link = shop.link("orders.total", "order_totals.total")
            val id = if (removal) {
                key.suggest(SuggestedLinkRemoval(link.id))
                key.ids().single()
            } else {
                key.correct(link, "The agent's", LinkTransformation.COPY)
            }
            settle()
            val person = reviewer()
            val editor = reviewer()
            val request = if (force) admin.forced(link) else SuggestionApproveOneRequest()
            val holder = holdLocks("SELECT id FROM assets WHERE id = ${link.source.id} FOR UPDATE")
            try {
                coroutineScope {
                    val handEdit = async(Dispatchers.IO) {
                        val database = sharedDatabaseForTests()
                        suspendTransaction(database) {
                            changeEditableLink(EventLog(database, AssetEvents), link.id, editor.id, Reach.EVERYTHING) {
                                LinkUpdateRequest(it.transformation, "By hand")
                            }
                        }
                    }
                    awaitBlockedBy(holder.pid)
                    val approving = async(Dispatchers.IO) { person.client.approveOne(id, request) }
                    try {
                        awaitBlockedBehindWaiterOf(holder.pid)
                    } finally {
                        holder.release()
                    }
                    assertTrue(handEdit.await())
                    result = approving.await() to admin.now(link).note
                    assertEquals("PENDING", status(id))
                }
            } finally {
                holder.release()
            }
        }
        return checkNotNull(result)
    }

    @Test
    fun `a hand edit that commits while an approval waits for the link is not overwritten`() = testApplication {
        val (answer, note) = approvalBehindHandEdit(force = false)
        answer.assertRefused(HttpStatusCode.Conflict, "changed-since")
        assertEquals("By hand", note)
    }

    @Test
    fun `a forced approval that waits for a hand edit of the link compares what was seen with what was written`() = testApplication {
        val (answer, note) = approvalBehindHandEdit(force = true)
        answer.assertRefused(HttpStatusCode.Conflict, "revision-changed")
        assertEquals("By hand", note)
    }

    @Test
    fun `a removal that waits for a hand edit of the link does not delete what was written`() = testApplication {
        val (answer, note) = approvalBehindHandEdit(force = false, removal = true)
        answer.assertRefused(HttpStatusCode.Conflict, "changed-since")
        assertEquals("By hand", note)
    }

    @Test
    fun `a forced removal that waits for a hand edit of the link compares what was seen with what was written`() = testApplication {
        val (answer, note) = approvalBehindHandEdit(force = true, removal = true)
        answer.assertRefused(HttpStatusCode.Conflict, "revision-changed")
        assertEquals("By hand", note)
    }

    @Test
    fun `a key reads its correction as a change of the link, takes it back, and its removal of the link replaces it`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val link = shop.link("orders.total", "order_totals.total")
                    val other = shop.link("orders.id", "customers.id")
                    val id = key.correct(link, "New words", LinkTransformation.TRANSFORMED)
                    val taken = key.correct(other, "Never mind", LinkTransformation.COPY)
                    val paging = PageRequest(1, 20, listOf(SortField("id", descending = false)))

                    val own = TestSuggestions.service.listOwn(key.clientId, SuggestionFilter(), paging, Reach.EVERYTHING).items
                        .first()

                    assertEquals("change:${link.id}", own.fact)
                    assertEquals(
                        listOf(SuggestionAction.CHANGE, "New words", LinkTransformation.TRANSFORMED, SuggestionCondition.OK),
                        listOf(own.action, own.text, own.transformation, own.condition),
                    )
                    val withdrawal = TestSuggestions.service.withdraw(key.clientId, listOf(taken), Reach.EVERYTHING)
                    assertEquals(listOf(taken) to 1, withdrawal.deleted to withdrawal.pending)

                    // The same fact of the same link: the removal takes the correction's place and keeps when it was first said.
                    val first = assertNotNull(stored(id)).createdAt
                    val outcome = key.suggest(SuggestedLinkRemoval(link.id))
                    assertEquals(listOf(1, 1), listOf(outcome.suggested, outcome.pending))
                    assertNull(stored(id))
                    val replaced = assertNotNull(stored(key.ids().single()))
                    assertEquals("REMOVE" to first, replaced.action to replaced.createdAt)
                }
            }
        }

    @Test
    fun `a narrowed key is marked on its correction, and the mail and the list count it`() = testApplication {
        shop { shop ->
            withSuggestingKey { key ->
                val link = shop.link("orders.total", "order_totals.total")
                val id = key.correct(link, "New words", LinkTransformation.COPY)
                assertFalse(shop.row(id).keyNarrowed)
                val waiting = SuggestionMailStore(sharedDatabaseForTests()).waitingNow(limit = 10_000)
                assertEquals(1, waiting.largest.single { it.name == shop.database.name }.count)
                assertEquals(1L, shop.list().total)

                val readOnly = KeyAccess(IntegrationScope.READ, true, emptyList(), true, emptyList())
                TestIntegrationClients.service.setAccess(key.clientId, readOnly, 0)

                assertTrue(shop.row(id).keyNarrowed)
                assertEquals(SuggestionCondition.OK, shop.row(id).condition, "what can be approved does not change")
            }
        }
    }

    @Test
    fun `a deleted database closes a correction, and a waiting removal keeps a rejected correction from being reopened`() =
        testApplication {
            shop { shop ->
                withSuggestingKey { key ->
                    val elsewhere = shop.admin.shopDatabase()
                    val there = shop.admin.assetAt(elsewhere.id, "${elsewhere.name}.public.customers.id")
                    val across = shop.admin.addLink(LinkKind.REFERENCES, shop.id("orders.id"), there.id)
                    val here = shop.link("orders.total", "order_totals.total")
                    val closed = key.correct(across, "Across")
                    val rejected = key.correct(here, "Not so", LinkTransformation.COPY)
                    val person = reviewer()
                    person.client.rejected(rejected)

                    key.suggest(SuggestedLinkRemoval(here.id))
                    person.client.reopen(rejected).assertRefused(HttpStatusCode.Conflict, "fact-waiting")

                    assertEquals(HttpStatusCode.NoContent, shop.admin.delete("/api/v1/databases/${elsewhere.id}").status)
                    assertEquals("OBSOLETE", status(closed))
                    val row = shop.row(closed, "&status=${SuggestionStatus.OBSOLETE}")
                    assertNull(row.target)
                    assertEquals(there.path, row.suggestedTargetPath)
                    assertEquals(SuggestionDecisionResponse(0, 0, skipped(closed to SuggestionSkipReason.NOT_PENDING)),
                        person.client.approved(closed))
                }
            }
        }
}
