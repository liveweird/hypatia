package ch.nokillswit.suggestions

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.repeatedValues
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/suggestions")
class SuggestionsResource {
    @Serializable
    @Resource("reject")
    class Reject(val parent: SuggestionsResource = SuggestionsResource())

    @Serializable
    @Resource("approve")
    class Approve(val parent: SuggestionsResource = SuggestionsResource())

    @Serializable
    @Resource("counts")
    class Counts(val parent: SuggestionsResource = SuggestionsResource())

    @Serializable
    @Resource("{id}")
    class Id(val parent: SuggestionsResource = SuggestionsResource(), val id: UInt) {
        @Serializable
        @Resource("approve")
        class Approve(val parent: Id)

        @Serializable
        @Resource("reopen")
        class Reopen(val parent: Id)
    }
}

/**
 * The lines the graph lays over the nodes it shows: a read, so its own resource under the graph's path,
 * and a `POST` for the ids it takes.
 */
@Serializable
@Resource("/api/v1/graph/suggested-links")
class SuggestedGraphLinksResource

/** The ids of the keys whose suggestions a decision decided, as one field of an audit event: each once, comma apart, in order. */
private fun List<UInt>.toAuditIds(): String = joinToString(",")

/**
 * Reading what agents suggested, and deciding it, is open to every signed-in person, like reading and editing the catalog
 * (`.claude/docs/authorization.md`). An integration key never reaches these routes: `authenticate` takes login tokens only, and the
 * service refuses a service account besides.
 */
fun Application.configureSuggestionRoutes() {
    val suggestions = attributes[SuggestionServiceKey]

    routing {
        authenticate {
            post<SuggestionsResource.Reject> {
                val caller = call.caller()
                val request = call.receive<SuggestionRejectRequest>()
                val rejected = suggestions.reject(request.ids, request.reason, caller.userId)
                val response = rejected.response
                // Counts and the keys' ids only: neither the reason nor what was suggested is ever in an event. A call that decided
                // nothing changed nothing.
                if (response.decided > 0) {
                    audit(
                        "suggestion.rejected",
                        "byUserId" to caller.userId.toLong(),
                        "suggestions" to response.decided,
                        "skipped" to response.skipped.size,
                        "clientIds" to rejected.clientIds.toAuditIds(),
                    )
                }
                call.respond(response)
            }
            post<SuggestionsResource.Approve> {
                val caller = call.caller()
                val request = call.receive<SuggestionApproveRequest>()
                val approval = suggestions.approve(request.ids, caller.userId)
                val response = approval.response
                // Counts and ids only: what was suggested is never in an event. A call that decided nothing changed nothing.
                if (response.decided > 0) {
                    audit(
                        "suggestion.approved",
                        "byUserId" to caller.userId.toLong(),
                        "suggestions" to response.decided,
                        "changed" to response.changed,
                        "skipped" to response.skipped.size,
                        "clientIds" to approval.clientIds.toAuditIds(),
                    )
                }
                if (approval.metadataChanged > 0) {
                    audit(
                        "asset.metadata_bulk_updated",
                        "byUserId" to caller.userId.toLong(),
                        "assets" to approval.metadataChanged,
                        "changed" to approval.metadataChanged,
                    )
                }
                // The events `LinkRoutes` emits for the same writes.
                approval.linksCreated.forEach { audit("link.created", "byUserId" to caller.userId.toLong(), "linkId" to it.toLong()) }
                approval.linksRemoved.forEach { audit("link.deleted", "byUserId" to caller.userId.toLong(), "linkId" to it.toLong()) }
                approval.linksUpdated.forEach { audit("link.updated", "byUserId" to caller.userId.toLong(), "linkId" to it.toLong()) }
                // Those of `ToadieReferenceRoutes`.
                approval.referencesCreated.forEach {
                    audit("toadie_reference.created", "byUserId" to caller.userId.toLong(), "referenceId" to it.toLong())
                }
                approval.referencesRemoved.forEach {
                    audit("toadie_reference.deleted", "byUserId" to caller.userId.toLong(), "referenceId" to it.toLong())
                }
                call.respond(response)
            }
            post<SuggestionsResource.Id.Approve> { route ->
                val caller = call.caller()
                val request = call.receive<SuggestionApproveOneRequest>()
                val approval = suggestions.approveOne(route.parent.id, request, caller.userId)
                // Counts and ids only: neither what was suggested nor what the person changed it to is ever in an event.
                audit(
                    "suggestion.approved",
                    "byUserId" to caller.userId.toLong(),
                    "suggestions" to 1,
                    "changed" to if (approval.changed) 1 else 0,
                    "skipped" to 0,
                    "suggestionId" to route.parent.id.toLong(),
                    "edited" to approval.edited,
                    "forced" to approval.forced,
                    "clientIds" to listOf(approval.clientId).toAuditIds(),
                )
                if (approval.metadataChanged) {
                    audit("asset.metadata_updated", "byUserId" to caller.userId.toLong(), "assetId" to approval.assetId.toLong())
                }
                approval.linkCreated?.let { audit("link.created", "byUserId" to caller.userId.toLong(), "linkId" to it.toLong()) }
                approval.linkRemoved?.let { audit("link.deleted", "byUserId" to caller.userId.toLong(), "linkId" to it.toLong()) }
                approval.linkUpdated?.let { audit("link.updated", "byUserId" to caller.userId.toLong(), "linkId" to it.toLong()) }
                approval.referenceCreated?.let {
                    audit("toadie_reference.created", "byUserId" to caller.userId.toLong(), "referenceId" to it.toLong())
                }
                approval.referenceRemoved?.let {
                    audit("toadie_reference.deleted", "byUserId" to caller.userId.toLong(), "referenceId" to it.toLong())
                }
                call.respond(HttpStatusCode.NoContent)
            }
            post<SuggestionsResource.Id.Reopen> { route ->
                val caller = call.caller()
                val request = call.receive<SuggestionReopenRequest>()
                val reopened = suggestions.reopen(route.parent.id, request.decidedAt, caller.userId)
                // Ids only: neither what was suggested nor why it was rejected is ever in an event.
                audit(
                    "suggestion.reopened",
                    "byUserId" to caller.userId.toLong(),
                    "suggestionId" to route.parent.id.toLong(),
                    "clientId" to reopened.clientId.toLong(),
                    "rejectedBy" to reopened.rejectedBy.toLong(),
                )
                call.respond(HttpStatusCode.NoContent)
            }
            // A read with a body: up to 500 ids do not fit in an address (API-RES-004 is about GET; `POST /query` is the precedent).
            post<SuggestedGraphLinksResource> {
                val request = call.receive<SuggestedGraphLinksRequest>()
                call.respond(suggestions.graphLinks(request.level, request.distinctNodeIds()))
            }
            get<SuggestionsResource.Counts> {
                call.respond(suggestions.counts(call.request.queryParameters.repeatedValues("assetId").toCountedIds()))
            }
            get<SuggestionsResource> {
                val paging = call.parsePaging(SUGGESTION_SORT_FIELDS, SUGGESTION_DEFAULT_SORT)
                call.respond(suggestions.list(call.request.queryParameters.suggestionFilter(), paging))
            }
        }
    }
}
