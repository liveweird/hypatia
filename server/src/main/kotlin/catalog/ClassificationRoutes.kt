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
@Resource("/api/v1/classifications")
class ClassificationsResource {
    @Serializable
    @Resource("{id}")
    class Id(val parent: ClassificationsResource = ClassificationsResource(), val id: UInt)
}

/** Everybody reads the registry; an ADMIN curates it. */
fun Application.configureClassificationRoutes() {
    val classifications = attributes[ClassificationServiceKey]

    routing {
        authenticate {
            get<ClassificationsResource> {
                call.respond(ClassificationList(classifications.list(Reach.EVERYTHING)))
            }
            post<ClassificationsResource> {
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<ClassificationRequest>().sanitized()
                validateClassification(request)
                val id = classifications.create(request)
                audit("classification.created", *auditedClassification(caller.userId, id, request.key))
                call.response.header(HttpHeaders.Location, call.application.href(ClassificationsResource.Id(id = id)))
                call.respond(HttpStatusCode.Created, classifications.read(id).orNotFound("Classification"))
            }
            get<ClassificationsResource.Id> { route ->
                call.respond(classifications.read(route.id).orNotFound("Classification"))
            }
            put<ClassificationsResource.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<ClassificationRequest>().sanitized()
                validateClassification(request)
                classifications.update(route.id, request).orNotFound("Classification")
                audit("classification.updated", *auditedClassification(caller.userId, route.id, request.key))
                call.respond(HttpStatusCode.NoContent)
            }
            delete<ClassificationsResource.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                classifications.delete(route.id).orNotFound("Classification")
                audit("classification.deleted", "byUserId" to caller.userId.toLong(), "classificationId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun auditedClassification(userId: UInt, id: UInt, key: String): Array<Pair<String, Any?>> =
    arrayOf("byUserId" to userId.toLong(), "classificationId" to id.toLong(), "key" to key)
