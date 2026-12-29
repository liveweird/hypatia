package ch.nokillswit.query

import ch.nokillswit.authz.caller
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.paging.validatedPage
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
@Resource("/api/v1/query")
class QueryResource {
    @Serializable
    @Resource("check")
    class Check(val parent: QueryResource = QueryResource())

    @Serializable
    @Resource("vocabulary")
    class Vocabulary(val parent: QueryResource = QueryResource())
}

fun Application.configureQueryRoutes() {
    val queries = attributes[QueryServiceKey]

    routing {
        authenticate {
            post<QueryResource> {
                val request = call.receive<QueryRequest>()
                val paging = validatedPage(request.page, request.pageSize)
                call.respond(queries.run(request.query, paging, call.caller().userId, Reach.EVERYTHING, teams = true))
            }
            post<QueryResource.Check> {
                val diagnostics = queries.check(call.receive<QueryCheckRequest>().query, call.caller().userId)
                call.respond(QueryCheckResponse(diagnostics.isEmpty(), diagnostics))
            }
            get<QueryResource.Vocabulary> {
                call.respond(queries.vocabulary())
            }
        }
    }
}
