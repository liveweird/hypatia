package ch.nokillswit.integration

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.href
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/integration-clients")
class IntegrationClients {
    @Serializable
    @Resource("{id}")
    class Id(val parent: IntegrationClients = IntegrationClients(), val id: UInt) {
        @Serializable
        @Resource("access")
        class Access(val parent: Id)

        @Serializable
        @Resource("revoke")
        class Revoke(val parent: Id)
    }
}

/** The problem type of a change of access made from a client that was changed since it was read. */
private const val ACCESS_CHANGED_PROBLEM_TYPE = "urn:hypatia:access-changed"

/**
 * Admin management of the MCP endpoint's technical clients — ADMIN-only INCLUDING reads. A client's key and name never change;
 * what it may do, its scope and lists, does (PUT {id}/access), and POST {id}/revoke is the terminal disable. Deliberately NOT
 * gated by the agent access switch, so an admin can prepare keys before switching the endpoint on.
 */
fun Application.configureIntegrationClientRoutes() {
    val clientService = attributes[IntegrationClientServiceKey]

    routing {
        authenticate {
            get<IntegrationClients> {
                requireAdmin(call.caller())
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(HttpStatusCode.OK, clientService.list(call.parsePaging(setOf("id"))))
            }
            post<IntegrationClients> {
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<IntegrationClientRequest>()
                    .let { it.copy(name = sanitizeSingleLine(it.name, "Client name")) }
                validateIntegrationClientName(request.name)
                // The contract's `maxItems` counts the entries as sent; the service counts each database once.
                val access = request.access().also { it.requireListLengths() }
                val created = clientService.create(request.name, caller.userId, access)
                val client = checkNotNull(clientService.read(created.id)) { "just-created client ${created.id} must exist" }
                // What the key was given, not what is read back: a database may have left the catalog since.
                val given = access.normalized()
                audit(
                    "integration_client.created",
                    "byUserId" to caller.userId.toLong(),
                    "clientId" to created.id.toLong(),
                    "name" to request.name,
                    "scope" to request.scope.name.lowercase(),
                    "serviceUserId" to created.serviceUserId.toLong(),
                    // Every id, here and at every change, so that what a key was given can always be told again.
                    "sees" to listSummary(given.seesAll, given.seesDatabaseIds),
                    "changes" to listSummary(given.changesAll, given.changesDatabaseIds),
                    "seesDatabaseIds" to auditedIds(given.seesDatabaseIds),
                    "changesDatabaseIds" to auditedIds(given.changesDatabaseIds),
                )
                call.response.header(HttpHeaders.Location, call.application.href(IntegrationClients.Id(id = created.id)))
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(
                    HttpStatusCode.Created,
                    IntegrationClientCreateResponse(client = client, apiKey = created.apiKey),
                )
            }
            get<IntegrationClients.Id> { route ->
                requireAdmin(call.caller())
                val client = clientService.read(route.id)
                    ?: throw NotFoundException("Integration client not found")
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(HttpStatusCode.OK, client)
            }
            put<IntegrationClients.Id.Access> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<IntegrationClientAccessRequest>()
                val clientId = route.parent.id
                val access = request.access().also { it.requireListLengths() }
                val change = clientService.setAccess(clientId, access, request.revision)
                when (change.outcome) {
                    AccessOutcome.NOT_FOUND -> throw NotFoundException("Integration client not found")
                    AccessOutcome.REVOKED -> throw ConflictException("Client is revoked")
                    AccessOutcome.STALE_REVISION -> throw TypedConflictException(
                        "The key's access was changed in the meantime; read the client again",
                        ACCESS_CHANGED_PROBLEM_TYPE,
                    )
                    AccessOutcome.UNKNOWN_DATABASE ->
                        throw BadRequestException("Unknown database: ${change.unknownDatabaseIds.joinToString()}")
                    AccessOutcome.CHANGED -> {
                        // The revision the change made: the one it was asked with was the stored one, or it would not have happened.
                        val made = request.revision + 1
                        auditAccessChange(caller.userId, clientId, checkNotNull(change.before), checkNotNull(change.after), made)
                    }
                    AccessOutcome.UNCHANGED -> Unit
                }
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(HttpStatusCode.NoContent)
            }
            post<IntegrationClients.Id.Revoke> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val result = clientService.revoke(route.parent.id)
                when (result.outcome) {
                    RevokeOutcome.NOT_FOUND -> throw NotFoundException("Integration client not found")
                    RevokeOutcome.ALREADY_REVOKED -> throw ConflictException("Client is already revoked")
                    RevokeOutcome.REVOKED -> {
                        audit(
                            "integration_client.revoked",
                            "byUserId" to caller.userId.toLong(),
                            "clientId" to route.parent.id.toLong(),
                            "serviceUserId" to result.serviceUserId?.toLong(),
                        )
                        call.respond(HttpStatusCode.NoContent)
                    }
                }
            }
        }
    }
}

/** A list as the audit trail tells it: `all`, or how many databases a chosen one names. */
private fun listSummary(all: Boolean, databaseIds: List<UInt>): String = if (all) "all" else "chosen:${databaseIds.size}"

/** The ids an audit event names, all of them, comma apart; a list that is "all" names none, which its summary tells. */
private fun auditedIds(databaseIds: List<UInt>): String = databaseIds.joinToString(",")

private fun auditAccessChange(byUserId: UInt, clientId: UInt, before: KeyAccess, after: KeyAccess, revision: Long) {
    val seesAdded = after.seesDatabaseIds - before.seesDatabaseIds.toSet()
    val seesRemoved = before.seesDatabaseIds - after.seesDatabaseIds.toSet()
    val changesAdded = after.changesDatabaseIds - before.changesDatabaseIds.toSet()
    val changesRemoved = before.changesDatabaseIds - after.changesDatabaseIds.toSet()
    audit(
        "integration_client.access_changed",
        "byUserId" to byUserId.toLong(),
        "clientId" to clientId.toLong(),
        "scopeFrom" to before.scope.name.lowercase(),
        "scopeTo" to after.scope.name.lowercase(),
        "seesFrom" to listSummary(before.seesAll, before.seesDatabaseIds),
        "seesTo" to listSummary(after.seesAll, after.seesDatabaseIds),
        "changesFrom" to listSummary(before.changesAll, before.changesDatabaseIds),
        "changesTo" to listSummary(after.changesAll, after.changesDatabaseIds),
        "seesAdded" to auditedIds(seesAdded),
        "seesAddedCount" to seesAdded.size,
        "seesRemoved" to auditedIds(seesRemoved),
        "seesRemovedCount" to seesRemoved.size,
        "changesAdded" to auditedIds(changesAdded),
        "changesAddedCount" to changesAdded.size,
        "changesRemoved" to auditedIds(changesRemoved),
        "changesRemovedCount" to changesRemoved.size,
        "accessRevision" to revision,
    )
}
