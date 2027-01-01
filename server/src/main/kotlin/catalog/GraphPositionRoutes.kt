package ch.nokillswit.catalog

import ch.nokillswit.authz.caller
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.repeatedValues
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

private const val MAX_FORGOTTEN_DATABASES = 100

@Serializable
@Resource("/api/v1/graph/positions")
class GraphPositionsResource

/**
 * Where the caller put the boxes of the graph. No path names a person or a position, so nobody can ask for another's; and there is no
 * audit event, because a save shows nobody else anything and comes with every drop (`observability.md` "Not audit events").
 */
fun Application.configureGraphPositionRoutes() {
    val positions = attributes[GraphPositionServiceKey]

    routing {
        authenticate {
            get<GraphPositionsResource> {
                val userId = call.caller().userId
                call.respond(positions.list(userId, call.request.queryParameters.level()))
            }
            post<GraphPositionsResource> {
                val userId = call.caller().userId
                positions.keep(userId, call.receive<GraphPositionsRequest>())
                call.respond(HttpStatusCode.NoContent)
            }
            delete<GraphPositionsResource> {
                val userId = call.caller().userId
                val params = call.request.queryParameters
                positions.forget(userId, params.level(), params.forgottenDatabases())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun Parameters.level(): GraphLevel = optionalEnum<GraphLevel>("level") ?: throw BadRequestException("level is required")

private fun Parameters.forgottenDatabases(): List<UInt> {
    val values = repeatedValues("databaseId")
    if (values.isEmpty() || values.size > MAX_FORGOTTEN_DATABASES) {
        throw BadRequestException("databaseId must be given between 1 and $MAX_FORGOTTEN_DATABASES times")
    }
    return values.map { it.toUIntOrNull() ?: throw BadRequestException("databaseId must be a non-negative integer") }
}
