package ch.nokillswit.toadie

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.catalog.ToadieSettings
import ch.nokillswit.infra.db.DatabaseKey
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
import io.ktor.server.resources.put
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

    @Serializable
    @Resource("connection")
    class Connection(val parent: ToadieResource = ToadieResource())

    @Serializable
    @Resource("connection-test")
    class ConnectionTest(val parent: ToadieResource = ToadieResource())

    /** The names of the relations in the copy. */
    @Serializable
    @Resource("relations")
    class Relations(val parent: ToadieResource = ToadieResource())
}

/** What can wait for an administrator to accept it. */
private val TOADIE_HOLDS = listOf(ToadieProblem.REVISION_WENT_BACK, ToadieProblem.SOURCE_IS_ANOTHER)

/** What is known about reading Toadie; the defaults are what is answered while it is not read. */
@Serializable
data class ToadieReadingState(
    val enabled: Boolean = false,
    val running: Boolean = false,
    val lastSuccessAt: Long? = null,
    val lastAttemptAt: Long? = null,
    val problem: ToadieProblem? = null,
    /** The kind of reading that waits for an administrator to accept it, or null. */
    val heldBack: ToadieProblem? = null,
    val entityCount: Int = 0,
    /** The connection that this state belongs to, which an acceptance names; 0 where nothing is read. */
    val connectionRevision: Long = 0,
)

/**
 * The optional body of "read now": [accept] is the hold the administrator saw and accepts, [connectionRevision] the
 * `reading.connectionRevision` it was seen with.
 */
@Serializable
data class ToadieRefreshRequest(val accept: ToadieProblem? = null, val connectionRevision: Long? = null)

private fun ApplicationCall.hasBody(): Boolean =
    (request.contentLength() ?: 0) > 0 || request.headers[HttpHeaders.TransferEncoding] != null

private suspend fun ApplicationCall.refreshRequest(): ToadieRefreshRequest? =
    try {
        receive<ToadieRefreshRequest?>()
    } catch (failure: CannotTransformContentToTypeException) {
        // A POST with no body and no Content-Type never enters ContentNegotiation. Nor does a body that is not said to be JSON:
        // that one is refused, or a hold somebody accepts would be dropped without a word.
        if (hasBody()) throw failure
        null
    }

/** What is accepted, null for an ordinary "read now", which is also what no body at all asks for. */
private suspend fun ApplicationCall.acceptance(): ToadieAcceptance? {
    val request = refreshRequest()
    val hold = request?.accept ?: return null
    if (hold !in TOADIE_HOLDS) throw BadRequestException("accept must be ${TOADIE_HOLDS.joinToString(" or ")}")
    val revision = request.connectionRevision ?: throw BadRequestException("connectionRevision is required with accept")
    return ToadieAcceptance(hold, revision)
}

/**
 * Toadie as a whole: the address that links into it start at, the state of the copy and a search of its entities, for every
 * signed-in person; and, for an administrator, "read now", the connection, its test and the relation names of the copy. Whether the
 * address of links is set changes only what the SPA shows: the references read and write either way (`.claude/docs/security.md`
 * "Toadie" and "Reading Toadie").
 */
fun Application.configureToadieRoutes() {
    val connections = attributes[ToadieConnectionServiceKey]
    val schedule = attributes[ToadieScheduleKey]
    val search = ToadieSearch(attributes[DatabaseKey])
    val check = attributes[ToadieConnectionCheckKey]

    routing {
        authenticate {
            get<ToadieResource.Entities> { call.respond(search.search(call.request.queryParameters.toadieSearchRequest())) }
            get<ToadieResource> { call.respond(ToadieSettings(connections.browserUrl(), schedule.state())) }
            post<ToadieResource.Refresh> {
                val caller = call.caller()
                requireAdmin(caller)
                val accept = call.acceptance()
                val reading = schedule.readNow(caller.userId, accept)
                if (accept == null) {
                    audit("toadie.refresh_requested", "byUserId" to caller.userId.toLong())
                } else {
                    audit("toadie.refresh_accepted", "byUserId" to caller.userId.toLong(), "hold" to accept.hold.name)
                }
                call.respond(HttpStatusCode.Accepted, ToadieSettings(connections.browserUrl(), reading))
            }
        }
    }
    configureToadieConnectionRoutes(connections, schedule, check, search)
}

/** The connection itself, for administrators: the guard runs before the body is read. */
private fun Application.configureToadieConnectionRoutes(
    connections: ToadieConnectionService,
    schedule: ToadieSchedule,
    check: ToadieConnectionCheck,
    search: ToadieSearch,
) {
    routing {
        authenticate {
            get<ToadieResource.Relations> {
                requireAdmin(call.caller())
                call.respond(search.relations())
            }
            get<ToadieResource.Connection> {
                requireAdmin(call.caller())
                call.respond(connections.state())
            }
            put<ToadieResource.Connection> {
                val caller = call.caller()
                requireAdmin(caller)
                val saved = connections.save(call.receive<ToadieConnectionRequest>(), caller.userId)
                audit(
                    "toadie.connection_updated",
                    "byUserId" to caller.userId.toLong(),
                    "enabled" to saved.enabled,
                    "refreshSeconds" to saved.refreshSeconds,
                    // Which of the four changed, never what any of them is.
                    "addressChanged" to saved.addressChanged,
                    "keyChanged" to saved.keyChanged,
                    "browserUrlChanged" to saved.browserUrlChanged,
                    "usageRelationsChanged" to saved.usageRelationsChanged,
                )
                // Saved whatever becomes of this: a round that could not be started is the clock's.
                if (saved.readingChanged) toadieRound { schedule.connectionChanged(saved.revision) }
                call.respond(connections.state())
            }
            post<ToadieResource.ConnectionTest> {
                val caller = call.caller()
                requireAdmin(caller)
                val tested = check.test(call.receive<ToadieConnectionTestRequest>())
                audit(
                    "toadie.connection_tested",
                    "byUserId" to caller.userId.toLong(),
                    "ok" to tested.result.ok,
                    // Where the server was made to call: the host alone, never the address.
                    "host" to tested.host,
                    "storedAddress" to tested.storedAddress,
                    *listOfNotNull(tested.result.problem?.let { "problem" to it.name }).toTypedArray(),
                )
                call.respond(tested.result)
            }
        }
    }
}
