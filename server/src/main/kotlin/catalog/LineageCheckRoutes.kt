package ch.nokillswit.catalog

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.paging.optionalBoolean
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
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
@Resource("/api/v1/lineage/checks")
class LineageChecksResource

@Serializable
@Resource("/api/v1/lineage/exemptions")
class LineageExemptionsResource

@Serializable
@Resource("/api/v1/lineage/exemptions/{id}")
class LineageExemptionId(val id: UInt)

/**
 * The list of the results to check and the decisions about them, open to every signed-in person as metadata edits and links are:
 * removing a classification from a source, which silences more, is open to everybody too. No integration key reaches these routes.
 * Reading the list audits nothing.
 */
fun Application.configureLineageCheckRoutes() {
    val exemptions = attributes[LineageExemptionServiceKey]
    val checks = attributes[LineageCheckServiceKey]

    routing {
        authenticate {
            get<LineageChecksResource> {
                val paging = call.parsePaging(emptySet())
                call.respond(checks.list(call.request.queryParameters.lineageCheckFilter(), paging))
            }
            post<LineageExemptionsResource> {
                val caller = call.caller()
                val created = exemptions.create(call.receive<LineageExemptionRequest>(), caller.userId)
                audit("lineage_exemption.created", "byUserId" to caller.userId.toLong(), "exemptionId" to created.id.toLong())
                call.response.header(HttpHeaders.Location, call.application.href(LineageExemptionId(created.id)))
                call.respond(HttpStatusCode.Created, created)
            }
            get<LineageExemptionId> { route ->
                call.respond(exemptions.read(route.id).orNotFound("Exemption"))
            }
            delete<LineageExemptionId> { route ->
                val caller = call.caller()
                val onlySilent = call.request.queryParameters.optionalBoolean("onlySilent") ?: false
                exemptions.delete(route.id, caller.userId, onlySilent)
                audit("lineage_exemption.deleted", "byUserId" to caller.userId.toLong(), "exemptionId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun Parameters.lineageCheckFilter() = LineageCheckFilter(
    classification = optionalString("classification"),
    databaseId = optionalId("databaseId"),
    state = optionalEnum<LineageCheckState>("state") ?: LineageCheckState.TO_CHECK,
)
