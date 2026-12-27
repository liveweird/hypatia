package ch.nokillswit.catalog

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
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
@Resource("/api/v1/links")
class LinksResource {
    @Serializable
    @Resource("{id}")
    class Id(val parent: LinksResource = LinksResource(), val id: UInt)
}

fun Application.configureLinkRoutes() {
    val links = attributes[LinkServiceKey]

    routing {
        authenticate {
            post<LinksResource> {
                val caller = call.caller()
                val id = links.create(listOf(call.receive<LinkRequest>()), LinkProvenance.USER, caller.userId, Reach.EVERYTHING).single()
                audit("link.created", "byUserId" to caller.userId.toLong(), "linkId" to id.toLong())
                call.response.header(HttpHeaders.Location, call.application.href(LinksResource.Id(id = id)))
                call.respond(HttpStatusCode.Created, links.read(id, Reach.EVERYTHING).orNotFound("Link"))
            }
            get<LinksResource.Id> { route ->
                call.respond(links.read(route.id, Reach.EVERYTHING).orNotFound("Link"))
            }
            put<LinksResource.Id> { route ->
                val caller = call.caller()
                if (links.update(route.id, call.receive(), caller.userId)) {
                    audit("link.updated", "byUserId" to caller.userId.toLong(), "linkId" to route.id.toLong())
                }
                call.respond(HttpStatusCode.NoContent)
            }
            delete<LinksResource.Id> { route ->
                val caller = call.caller()
                links.delete(route.id, caller.userId, Reach.EVERYTHING)
                audit("link.deleted", "byUserId" to caller.userId.toLong(), "linkId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
