package ch.nokillswit.catalog

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.singleValue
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
@Resource("/api/v1/toadie")
class ToadieResource

@Serializable
@Resource("/api/v1/toadie-references")
class ToadieReferencesResource

@Serializable
@Resource("/api/v1/toadie-references/{id}")
class ToadieReferenceId(val id: UInt)

/**
 * The references between assets and the entities of Toadie, open to every signed-in person as links are, and the address that links
 * into Toadie start at. Whether that address is set changes only what the SPA shows: the references read and write either way. A bad
 * address refuses the boot (`.claude/docs/security.md` "Toadie").
 */
fun Application.configureToadieReferenceRoutes() {
    val references = attributes[ToadieReferenceServiceKey]
    val settings = ToadieSettings(toadieBrowserUrl(environment.config.propertyOrNull("toadie.browserUrl")?.getString()))

    routing {
        authenticate {
            get<ToadieResource> {
                call.respond(settings)
            }
            get<ToadieReferencesResource> {
                val parameters = call.request.queryParameters
                // A repeated key is a 400 as everywhere; the order is fixed (SAME first, then path), so a `sort` is refused too.
                val paging = call.parsePaging(emptySet())
                val blueprint = lookupName(parameters.singleValue("blueprint"), "blueprint", MAX_TOADIE_BLUEPRINT_LENGTH)
                val identifier = lookupName(parameters.singleValue("identifier"), "identifier", MAX_TOADIE_IDENTIFIER_LENGTH)
                call.respond(references.matching(blueprint, identifier, paging))
            }
            get<AssetsResource.Id.ToadieReferences> { route ->
                call.respond(references.listFor(route.parent.id).orNotFound("Asset"))
            }
            post<AssetsResource.Id.ToadieReferences> { route ->
                val caller = call.caller()
                val id = references.create(route.parent.id, call.receive<ToadieReferenceRequest>(), caller.userId)
                audit("toadie_reference.created", "byUserId" to caller.userId.toLong(), "referenceId" to id.toLong())
                call.response.header(HttpHeaders.Location, call.application.href(ToadieReferenceId(id)))
                call.respond(HttpStatusCode.Created, references.read(id).orNotFound("Reference"))
            }
            get<ToadieReferenceId> { route ->
                call.respond(references.read(route.id).orNotFound("Reference"))
            }
            delete<ToadieReferenceId> { route ->
                val caller = call.caller()
                references.delete(route.id, caller.userId)
                audit("toadie_reference.deleted", "byUserId" to caller.userId.toLong(), "referenceId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
