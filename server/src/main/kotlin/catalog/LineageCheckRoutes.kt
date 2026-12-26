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
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/lineage/exemptions")
class LineageExemptionsResource

@Serializable
@Resource("/api/v1/lineage/exemptions/{id}")
class LineageExemptionId(val id: UInt)

/**
 * The decisions about the results to check, open to every signed-in person as metadata edits and links are: removing a
 * classification from a source, which silences more, is open to everybody too. No integration key reaches these routes.
 */
fun Application.configureLineageCheckRoutes() {
    val exemptions = attributes[LineageExemptionServiceKey]

    routing {
        authenticate {
            post<LineageExemptionsResource> {
                val caller = call.caller()
                val id = exemptions.create(call.receive<LineageExemptionRequest>(), caller.userId)
                audit("lineage_exemption.created", "byUserId" to caller.userId.toLong(), "exemptionId" to id.toLong())
                call.response.header(HttpHeaders.Location, call.application.href(LineageExemptionId(id)))
                call.respond(HttpStatusCode.Created, exemptions.read(id).orNotFound("Exemption"))
            }
            get<LineageExemptionId> { route ->
                call.respond(exemptions.read(route.id).orNotFound("Exemption"))
            }
            delete<LineageExemptionId> { route ->
                val caller = call.caller()
                exemptions.delete(route.id, caller.userId)
                audit("lineage_exemption.deleted", "byUserId" to caller.userId.toLong(), "exemptionId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
