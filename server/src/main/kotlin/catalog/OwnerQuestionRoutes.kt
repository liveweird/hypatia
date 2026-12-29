package ch.nokillswit.catalog

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.parsePaging
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/owner-questions")
class OwnerQuestionsResource

@Serializable
@Resource("/api/v1/assets/{id}/owner-question/keep")
class OwnerQuestionKeepResource(val id: UInt)

@Serializable
@Resource("/api/v1/assets/{id}/owner-question/follow")
class OwnerQuestionFollowResource(val id: UInt)

/**
 * The questions which owner counts and their two answers, open to every signed-in person as metadata edits are: following Toadie
 * takes away an owner, which everybody may do, and keeping changes none. There is no role guard, so `401` comes before `400`. No
 * integration key reaches these routes. Reading the list audits nothing.
 */
fun Application.configureOwnerQuestionRoutes() {
    val questions = attributes[OwnerQuestionServiceKey]

    routing {
        authenticate {
            get<OwnerQuestionsResource> {
                val paging = call.parsePaging(emptySet())
                val parameters = call.request.queryParameters
                val state = parameters.optionalEnum<OwnerQuestionState>("state") ?: OwnerQuestionState.OPEN
                call.respond(questions.list(state, parameters.optionalId("databaseId"), paging))
            }
            post<OwnerQuestionKeepResource> { route ->
                val caller = call.caller()
                val seen = call.receive<OwnerQuestionAnswerRequest>()
                questions.keep(route.id, seen, caller.userId)
                audit("asset.owner_kept", *answerFields(caller.userId, route.id, seen))
                call.respond(HttpStatusCode.NoContent)
            }
            post<OwnerQuestionFollowResource> { route ->
                val caller = call.caller()
                val seen = call.receive<OwnerQuestionAnswerRequest>()
                questions.follow(route.id, seen, caller.userId)
                audit("asset.owner_followed_toadie", *answerFields(caller.userId, route.id, seen))
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** Ids only. */
private fun answerFields(userId: UInt, assetId: UInt, seen: OwnerQuestionAnswerRequest): Array<Pair<String, Any>> = arrayOf(
    "byUserId" to userId.toLong(),
    "assetId" to assetId.toLong(),
    "ownerId" to seen.ownerId.toLong(),
    "toadieOwnerId" to seen.toadieOwnerId.toLong(),
)
