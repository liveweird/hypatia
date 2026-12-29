package ch.nokillswit.catalog

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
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
@Resource("/api/v1/owners")
class OwnersResource {
    @Serializable
    @Resource("{id}")
    class Id(val parent: OwnersResource = OwnersResource(), val id: UInt) {
        @Serializable
        @Resource("toadie-team")
        class ToadieTeam(val parent: Id)
    }
}

/** Everybody reads the list; an ADMIN keeps it. */
fun Application.configureOwnerRoutes() {
    val owners = attributes[OwnerServiceKey]

    routing {
        authenticate {
            get<OwnersResource> {
                call.respond(OwnerList(owners.list(Reach.EVERYTHING)))
            }
            post<OwnersResource> {
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<OwnerRequest>().sanitized()
                validateOwner(request)
                val id = owners.create(request)
                audit("owner.created", *auditedOwner(caller.userId, id, request.key))
                call.response.header(HttpHeaders.Location, call.application.href(OwnersResource.Id(id = id)))
                call.respond(HttpStatusCode.Created, owners.read(id).orNotFound("Owner"))
            }
            get<OwnersResource.Id> { route ->
                call.respond(owners.read(route.id).orNotFound("Owner"))
            }
            put<OwnersResource.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                // Sanitized and judged by the service, which knows whether the name counts.
                val request = call.receive<OwnerRequest>()
                owners.update(route.id, request).orNotFound("Owner")
                audit("owner.updated", *auditedOwner(caller.userId, route.id, request.key.trim()))
                call.respond(HttpStatusCode.NoContent)
            }
            delete<OwnersResource.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                owners.delete(route.id).orNotFound("Owner")
                audit("owner.deleted", "byUserId" to caller.userId.toLong(), "ownerId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
    configureOwnerTeamRoutes(owners)
}

/** The team of Toadie an owner is tied to: an ADMIN's, as the list is. */
private fun Application.configureOwnerTeamRoutes(owners: OwnerService) {
    routing {
        authenticate {
            put<OwnersResource.Id.ToadieTeam> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val identifier = toadieName(
                    call.receive<OwnerTeamRequest>().identifier, "identifier", MAX_TOADIE_IDENTIFIER_LENGTH,
                )
                val id = route.parent.id
                when (val tie = owners.tie(id, identifier)) {
                    is TeamTie.TakenBy -> throw ToadieTeamTaken(call.application.href(OwnersResource.Id(id = tie.ownerId)))
                    is TeamTie.Tied ->
                        audit("owner.team_tied", *auditedTeam(caller.userId, id, tie.teamId, tie.previousTeamId))
                    TeamTie.Unchanged -> Unit
                }
                // Only now: a request that is cut while the name is taken has lost no event of its tie.
                owners.takeTeamName(id)
                call.respond(HttpStatusCode.NoContent)
            }
            delete<OwnersResource.Id.ToadieTeam> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val team = owners.untie(route.parent.id)
                audit("owner.team_untied", *auditedTeam(caller.userId, route.parent.id, team))
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun auditedOwner(userId: UInt, id: UInt, key: String): Array<Pair<String, Any?>> =
    arrayOf("byUserId" to userId.toLong(), "ownerId" to id.toLong(), "key" to key)

/** Ids only: the identifier and the title of a team are Toadie's. */
private fun auditedTeam(userId: UInt, id: UInt, teamId: Long, previousTeamId: Long? = null): Array<Pair<String, Any?>> =
    listOfNotNull(
        "byUserId" to userId.toLong(),
        "ownerId" to id.toLong(),
        "toadieTeamId" to teamId,
        previousTeamId?.let { "previousToadieTeamId" to it },
    ).toTypedArray()
