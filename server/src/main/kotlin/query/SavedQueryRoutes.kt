package ch.nokillswit.query

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.paging.parsePaging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.href
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/saved-queries")
class SavedQueriesResource {
    @Serializable
    @Resource("{id}")
    class Id(val parent: SavedQueriesResource = SavedQueriesResource(), val id: UInt)
}

fun Application.configureSavedQueryRoutes() {
    val savedQueries = attributes[SavedQueryServiceKey]

    routing {
        authenticate {
            get<SavedQueriesResource> {
                val paging = call.parsePaging(SAVED_QUERY_SORT_FIELDS, SAVED_QUERY_DEFAULT_SORT)
                call.respond(savedQueries.list(call.caller().userId, paging))
            }
            post<SavedQueriesResource> {
                val userId = call.caller().userId
                val request = call.receive<SavedQueryRequest>()
                val id = savedQueries.create(request, userId)
                audit("saved_query.created", *auditedQuery(userId, id, request))
                call.response.header(HttpHeaders.Location, call.application.href(SavedQueriesResource.Id(id = id)))
                call.respond(HttpStatusCode.Created, savedQueries.read(id, userId).orNotFound("Saved query"))
            }
            get<SavedQueriesResource.Id> { route ->
                call.respond(savedQueries.read(route.id, call.caller().userId).orNotFound("Saved query"))
            }
            put<SavedQueriesResource.Id> { route ->
                val userId = call.caller().userId
                savedQueries.requireChangeable(route.id, userId)
                val request = call.receive<SavedQueryRequest>()
                savedQueries.update(route.id, request, userId)
                audit("saved_query.updated", *auditedQuery(userId, route.id, request))
                call.respond(HttpStatusCode.NoContent)
            }
            delete<SavedQueriesResource.Id> { route ->
                val userId = call.caller().userId
                savedQueries.delete(route.id, userId)
                audit("saved_query.deleted", "byUserId" to userId.toLong(), "savedQueryId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun auditedQuery(userId: UInt, id: UInt, request: SavedQueryRequest): Array<Pair<String, Any?>> =
    arrayOf("byUserId" to userId.toLong(), "savedQueryId" to id.toLong(), "visibility" to request.visibility.name)
