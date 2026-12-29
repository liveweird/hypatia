package ch.nokillswit

import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceList
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.suggestions.OwnSuggestion
import ch.nokillswit.suggestions.SUGGESTION_DEFAULT_SORT
import ch.nokillswit.suggestions.SuggestOutcome
import ch.nokillswit.suggestions.SuggestedFact
import ch.nokillswit.suggestions.SuggestedReferenceAddition
import ch.nokillswit.suggestions.SuggestionApproveOneRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionFilter
import ch.nokillswit.suggestions.SuggestionPage
import ch.nokillswit.suggestions.SuggestionRejectRequest
import ch.nokillswit.suggestions.SuggestionResponse
import ch.nokillswit.suggestions.SuggestionService
import ch.nokillswit.suggestions.SuggestionServiceKey
import ch.nokillswit.toadie.ToadieEntity
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.assertEquals
import kotlinx.serialization.json.Json

/*
 * What the tests of suggested references to Toadie share. `suggest` is called here as the tools of a key do
 * (`McpToadieWriteTest`), over the database that has a copy of Toadie to ask ([ToadieOwnerFixture]).
 */

/** A shop whose administrator decides, and keys that suggest about it. */
internal class ReferenceShop(
    private val fixture: ToadieOwnerFixture,
    private val builder: ApplicationTestBuilder,
    val admin: HttpClient,
    val adminId: UInt,
    val database: DatabaseResponse,
) {
    val service: SuggestionService get() = fixture.app.attributes[SuggestionServiceKey]

    suspend fun asset(path: String): AssetResponse = admin.assetAt(database.id, "${database.name}.public.$path")

    suspend fun key(): McpAgent = with(fixture) { builder.agent(adminId) }

    suspend fun list(query: String = ""): SuggestionPage {
        val response = admin.get("/api/v1/suggestions?databaseId=${database.id}&pageSize=100$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    suspend fun only(): SuggestionResponse = list().items.single()

    suspend fun of(key: McpAgent): SuggestionResponse = list("&clientId=${key.clientId}").items.single()

    suspend fun McpAgent.suggest(vararg facts: SuggestedFact, reach: Reach = Reach.EVERYTHING): SuggestOutcome =
        service.suggest(clientId, serviceUserId, facts.toList(), reach)

    suspend fun McpAgent.own(): List<OwnSuggestion> =
        service.listOwn(clientId, SuggestionFilter(), PageRequest(1, 100, SUGGESTION_DEFAULT_SORT), Reach.EVERYTHING).items

    suspend fun reject(id: UInt, reason: String? = null) {
        val response = admin.postJson("/api/v1/suggestions/reject", SuggestionRejectRequest(listOf(id), reason))
        assertEquals(1, response.body<SuggestionDecisionResponse>().decided)
    }

    suspend fun approve(vararg ids: UInt): SuggestionDecisionResponse {
        val response = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(ids.toList()))
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    suspend fun approveAll(): SuggestionDecisionResponse = approve(*list().items.map { it.id }.toUIntArray())

    /** As `asRead`, but from this shop's own list: its application has a database of its own. */
    suspend fun approveOne(id: UInt, request: SuggestionApproveOneRequest = SuggestionApproveOneRequest()): HttpResponse {
        val sent = if (request.force && request.conditionStamp == null) {
            request.copy(conditionStamp = list().items.singleOrNull { it.id == id }?.conditionStamp ?: "no-row")
        } else {
            request
        }
        return admin.postJson("/api/v1/suggestions/$id/approve", sent)
    }

    /** Approves [id] over its condition, with the revision its asset has now. */
    suspend fun force(id: UInt): HttpResponse {
        val revision = list().items.single { it.id == id }.assetRevision
        return approveOne(id, SuggestionApproveOneRequest(force = true, revision = revision))
    }

    /** An import that finds the table `orders` and nothing else. */
    suspend fun keepOnlyOrders() {
        val orders = TableSnapshot("orders", columns = listOf(columnOf("id", "integer")))
        admin.importSchemas(database.id, SchemaSnapshot("public", null, listOf(orders)), complete = true)
    }

    suspend fun references(asset: UInt) = admin.get("/api/v1/assets/$asset/toadie-references").body<ToadieReferenceList>().items
}

/** Runs [block] on an application whose Toadie is read, unless [reads] is false. */
internal fun ToadieOwnerFixture.referenceShop(reads: Boolean = true, block: suspend ToadieOwnerFixture.(ReferenceShop) -> Unit) =
    testApplication {
        readingToadie("integration.enabled" to "true")
        if (!reads) connections().saveForTest(apiKey = null, enabled = false)
        val (admin, adminId) = administratorAndId()
        block(ReferenceShop(this@referenceShop, this, admin, adminId, admin.shopDatabase()))
    }

/** A reference of [asset] to [entity] to suggest. */
internal fun adding(
    asset: UInt,
    entity: ToadieEntity,
    kind: ToadieReferenceKind = ToadieReferenceKind.SAME,
    note: String? = null,
) = SuggestedReferenceAddition(asset, ToadieReferenceRequest(kind, entity.blueprint, entity.identifier, note))

/** Holds back the reading of Toadie for [problem], or lets it go. */
internal fun hold(problem: String?) =
    ScheduledCopyDatabase.sql("UPDATE toadie_status SET held_back = ${problem?.let { "'$it'" } ?: "NULL"} WHERE id = 1")

/** The `409` of a decision that was refused for [why]; its text is returned. */
internal suspend fun HttpResponse.assertConflict(why: String): String {
    val text = bodyAsText()
    assertEquals(HttpStatusCode.Conflict, status, text)
    val problem = Json.decodeFromString<ProblemDetail>(text)
    assertEquals("urn:hypatia:suggestion-$why", problem.type, text)
    return problem.detail.orEmpty()
}
