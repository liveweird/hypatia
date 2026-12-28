package ch.nokillswit.toadie

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.catalog.toadieBrowserUrl
import ch.nokillswit.infra.db.DatabaseKey
import ch.nokillswit.plugins.respondProblem
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/toadie")
class ToadieResource {
    @Serializable
    @Resource("refresh")
    class Refresh(val parent: ToadieResource = ToadieResource())

    /** `q` and `blueprint` are read from the call, where a repeated one is refused. */
    @Serializable
    @Resource("entities")
    class Entities(val parent: ToadieResource = ToadieResource())
}

/** What can wait for an administrator to accept it. */
private val TOADIE_HOLDS = listOf(ToadieProblem.REVISION_WENT_BACK, ToadieProblem.SOURCE_IS_ANOTHER)

/** What is known about reading Toadie; the defaults are what a deployment that does not read it answers. */
@Serializable
data class ToadieReadingState(
    val enabled: Boolean = false,
    /** Whether this instance reads by itself (`TOADIE_REFRESH_SECONDS` above 0). */
    val scheduled: Boolean = false,
    val running: Boolean = false,
    val lastSuccessAt: Long? = null,
    val lastAttemptAt: Long? = null,
    val problem: ToadieProblem? = null,
    /** The kind of reading that waits for an administrator to accept it, or null. */
    val heldBack: ToadieProblem? = null,
    val entityCount: Int = 0,
)

/** The optional body of "read now": [accept] is the hold the administrator saw and accepts. */
@Serializable
data class ToadieRefreshRequest(val accept: ToadieProblem? = null)

private fun ApplicationCall.hasBody(): Boolean =
    (request.contentLength() ?: 0) > 0 || request.headers[HttpHeaders.TransferEncoding] != null

/** The hold that is accepted, null for an ordinary "read now", which is also what no body at all asks for. */
private suspend fun ApplicationCall.acceptedHold(): ToadieProblem? {
    val accept = try {
        receive<ToadieRefreshRequest?>()?.accept
    } catch (failure: CannotTransformContentToTypeException) {
        // A POST with no body and no Content-Type never enters ContentNegotiation. Nor does a body that is not said to be JSON:
        // that one is refused, or a hold somebody accepts would be dropped without a word.
        if (hasBody()) throw failure
        null
    }
    if (accept != null && accept !in TOADIE_HOLDS) {
        throw BadRequestException("accept must be ${TOADIE_HOLDS.joinToString(" or ")}")
    }
    return accept
}

/**
 * Toadie as a whole: the address that links into it start at, the state of the copy and a search of its entities, for every
 * signed-in person, and an administrator's "read now". Whether the address is set changes only what the SPA shows: the references
 * read and write either way. A bad address refuses the boot (`.claude/docs/security.md` "Toadie").
 */
fun Application.configureToadieRoutes() {
    val browserUrl = toadieBrowserUrl(environment.config.propertyOrNull("toadie.browserUrl")?.getString())

    // Read per request, and from the application (a route has attributes of its own): it is published once the application started.
    val application = this
    fun schedule() = application.attributes.getOrNull(ToadieScheduleKey)

    val search = ToadieSearch(attributes[DatabaseKey], attributes[ToadieConfigKey].connection != null)

    routing {
        authenticate {
            get<ToadieResource.Entities> { call.respond(search.search(call.request.queryParameters.toadieSearchRequest())) }
            get<ToadieResource> {
                val reading = schedule()?.state() ?: ToadieReadingState()
                call.respond(ToadieSettings(browserUrl, reading))
            }
            post<ToadieResource.Refresh> {
                val caller = call.caller()
                requireAdmin(caller)
                val schedule = schedule()
                if (schedule == null) {
                    call.respondProblem(HttpStatusCode.ServiceUnavailable, "Reading Toadie is not enabled on this deployment")
                    return@post
                }
                val accept = call.acceptedHold()
                val reading = schedule.readNow(caller.userId, accept)
                if (accept == null) {
                    audit("toadie.refresh_requested", "byUserId" to caller.userId.toLong())
                } else {
                    audit("toadie.refresh_accepted", "byUserId" to caller.userId.toLong(), "hold" to accept.name)
                }
                call.respond(HttpStatusCode.Accepted, ToadieSettings(browserUrl, reading))
            }
        }
    }
}
