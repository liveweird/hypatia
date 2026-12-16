package ch.nokillswit.suggestions

import ch.nokillswit.infra.paging.parsePaging
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.resources.get
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/suggestions")
class SuggestionsResource

/**
 * Reading what agents suggested is open to every signed-in person, like reading the catalog (`.claude/docs/authorization.md`). An
 * integration key never reaches this route: `authenticate` takes login tokens only.
 */
fun Application.configureSuggestionRoutes() {
    val suggestions = attributes[SuggestionServiceKey]

    routing {
        authenticate {
            get<SuggestionsResource> {
                val paging = call.parsePaging(SUGGESTION_SORT_FIELDS, SUGGESTION_DEFAULT_SORT)
                call.respond(suggestions.list(call.request.queryParameters.suggestionFilter(), paging))
            }
        }
    }
}
