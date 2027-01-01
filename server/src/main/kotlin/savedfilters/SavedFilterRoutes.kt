package ch.nokillswit.savedfilters

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.parsePaging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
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
@Resource("/api/v1/saved-filters")
class SavedFiltersResource {
    @Serializable
    @Resource("{id}")
    class Id(val parent: SavedFiltersResource = SavedFiltersResource(), val id: UInt)
}

fun Application.configureSavedFilterRoutes() {
    val savedFilters = attributes[SavedFilterServiceKey]

    routing {
        authenticate {
            get<SavedFiltersResource> {
                val userId = call.caller().userId
                val paging = call.parsePaging(SAVED_FILTER_SORT_FIELDS, SAVED_FILTER_DEFAULT_SORT)
                val view = call.request.queryParameters.optionalEnum<FilterView>("view")
                    ?: throw BadRequestException("view is required")
                call.respond(savedFilters.list(userId, view, paging))
            }
            post<SavedFiltersResource> {
                val userId = call.caller().userId
                val request = call.receive<SavedFilterRequest>()
                val id = savedFilters.create(request, userId)
                audit("saved_filter.created", *auditedFilter(userId, id, request))
                call.response.header(HttpHeaders.Location, call.application.href(SavedFiltersResource.Id(id = id)))
                call.respond(HttpStatusCode.Created, savedFilters.read(id, userId).orNotFound("Saved filter"))
            }
            get<SavedFiltersResource.Id> { route ->
                call.respond(savedFilters.read(route.id, call.caller().userId).orNotFound("Saved filter"))
            }
            put<SavedFiltersResource.Id> { route ->
                val userId = call.caller().userId
                savedFilters.requireChangeable(route.id, userId)
                val request = call.receive<SavedFilterRequest>()
                savedFilters.update(route.id, request, userId)
                audit("saved_filter.updated", *auditedFilter(userId, route.id, request))
                call.respond(HttpStatusCode.NoContent)
            }
            delete<SavedFiltersResource.Id> { route ->
                val userId = call.caller().userId
                savedFilters.delete(route.id, userId)
                audit("saved_filter.deleted", "byUserId" to userId.toLong(), "savedFilterId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** Never the name or the parameters: they hold what a person typed. */
private fun auditedFilter(userId: UInt, id: UInt, request: SavedFilterRequest): Array<Pair<String, Any?>> = arrayOf(
    "byUserId" to userId.toLong(),
    "savedFilterId" to id.toLong(),
    "view" to request.view.name,
    "visibility" to request.visibility.name,
)
