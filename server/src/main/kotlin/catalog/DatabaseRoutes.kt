package ch.nokillswit.catalog

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.isAdmin
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.sync.SyncServiceKey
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
@Resource("/api/v1/databases")
class DatabasesResource {
    @Serializable
    @Resource("{id}")
    class Id(val parent: DatabasesResource = DatabasesResource(), val id: UInt) {
        @Serializable
        @Resource("connection-test")
        class ConnectionTest(val parent: Id)

        @Serializable
        @Resource("schema-document")
        class SchemaDocument(val parent: Id)

        @Serializable
        @Resource("sync-runs")
        class SyncRuns(val parent: Id) {
            @Serializable
            @Resource("{runId}")
            class RunId(val parent: SyncRuns, val runId: UInt)
        }
    }
}

/** Everybody sees the databases; only an ADMIN sees and changes how they are reached. */
fun Application.configureDatabaseRoutes() {
    val databases = attributes[DatabaseServiceKey]
    val sync = attributes[SyncServiceKey]

    routing {
        authenticate {
            get<DatabasesResource> {
                val caller = call.caller()
                val parameters = call.request.queryParameters
                val paging = call.parsePaging(DATABASE_SORT_FIELDS, listOf(SortField("name", descending = false)))
                val engine = parameters.optionalEnum<DatabaseEngine>("engine")
                val page = databases.list(parameters.searchText("q"), engine, paging, Reach.EVERYTHING, asAdministrator = caller.isAdmin())
                call.respond(if (caller.isAdmin()) page else page.copy(items = page.items.map { it.withoutConnection() }))
            }
            post<DatabasesResource> {
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<DatabaseRequest>().sanitized()
                val id = databases.create(request, caller.userId, forKey = null).id
                audit(
                    "database.created",
                    "byUserId" to caller.userId.toLong(),
                    "databaseId" to id.toLong(),
                    "tls" to (request.connection?.tls?.name ?: "NONE"),
                    "passwordToUnverifiedServer" to (request.connection?.passwordToUnverifiedServer ?: false),
                    "noPassword" to (request.connection?.noPassword ?: false),
                    // How many, never which: a certificate is public, but nothing of it is needed to know that one was set.
                    "trustedCertificates" to (trustedFingerprints(request.connection?.trustedCertificates)?.size ?: 0),
                )
                call.response.header(HttpHeaders.Location, call.application.href(DatabasesResource.Id(id = id)))
                call.respond(HttpStatusCode.Created, databases.read(id, asAdministrator = true).orNotFound("Database"))
            }
            get<DatabasesResource.Id> { route ->
                val admin = call.caller().isAdmin()
                val found = databases.read(route.id, asAdministrator = admin).orNotFound("Database")
                call.respond(if (admin) found else found.withoutConnection())
            }
            put<DatabasesResource.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<DatabaseRequest>().sanitized()
                val change = try {
                    databases.replace(route.id, request, caller.userId).orNotFound("Database")
                } catch (e: PasswordNotKept) {
                    // Nothing of where the connection leads or who it signs in as.
                    audit(
                        "database.password_not_kept",
                        "byUserId" to caller.userId.toLong(),
                        "databaseId" to route.id.toLong(),
                        "reasons" to e.reasons.joinToString(","),
                    )
                    throw e
                } catch (e: PasswordNeedsGuard) {
                    // A password that would be sent as it is to a server nobody vouched for: refused, and said as such.
                    audit(
                        "database.password_not_kept",
                        "byUserId" to caller.userId.toLong(),
                        "databaseId" to route.id.toLong(),
                        "reasons" to PasswordNotKept.UNGUARDED,
                    )
                    throw e
                }
                audit(
                    "database.updated",
                    "byUserId" to caller.userId.toLong(),
                    "databaseId" to route.id.toLong(),
                    "passwordToUnverifiedServer" to change.passwordToUnverifiedServerNow,
                    *change.fields(),
                )
                call.respond(HttpStatusCode.NoContent)
            }
            delete<DatabasesResource.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                databases.delete(route.id, caller.userId).orNotFound("Database")
                audit("database.deleted", "byUserId" to caller.userId.toLong(), "databaseId" to route.id.toLong())
                call.respond(HttpStatusCode.NoContent)
            }
            post<DatabasesResource.Id.ConnectionTest> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val result = auditedWhenUnreadable(caller.userId, route.parent.id) {
                    sync.testConnection(route.parent.id)
                }.orNotFound("Database")
                audit(
                    "database.connection_tested",
                    "byUserId" to caller.userId.toLong(),
                    "databaseId" to route.parent.id.toLong(),
                    "ok" to result.ok,
                    // The code only, never what the driver or the server said.
                    *listOfNotNull(result.problem?.let { "problem" to it.name }).toTypedArray(),
                )
                call.respond(result)
            }
        }
    }
}

/**
 * Runs what a person asked for over the stored connection. A password that can no longer be opened is a `409` for them, and is said
 * in the audit trail, which holds who tried and on which database, and nothing of where the connection leads.
 */
internal suspend fun <T> auditedWhenUnreadable(userId: UInt, databaseId: UInt, block: suspend () -> T): T = try {
    block()
} catch (e: PasswordUnreadable) {
    audit("database.connection_unreadable", "byUserId" to userId.toLong(), "databaseId" to databaseId.toLong(), "reason" to "password")
    throw e
} catch (e: CertificatesUnreadable) {
    audit("database.connection_unreadable", "byUserId" to userId.toLong(), "databaseId" to databaseId.toLong(), "reason" to "certificates")
    throw e
}

/**
 * What changed about how the password is protected, as audit fields; nothing where nothing did. Whom the connection trusts is told as
 * the fingerprints of the certificates added and of those taken away, comma apart: never a subject, a name or the certificate.
 * Where what was stored no longer parsed, only that is said.
 */
private fun ProtectionChange.fields(): Array<Pair<String, Any?>> = listOfNotNull(
    "tls" to tlsNow,
    "passwordEntered" to passwordEntered,
    "noPassword" to noPassword,
    "storedPasswordUnreadable" to storedPasswordUnreadable,
    tls?.let { "tlsFrom" to it.first },
    tls?.let { "tlsTo" to it.second },
    permission?.let { "passwordToUnverifiedServerFrom" to it.first },
    permission?.let { "passwordToUnverifiedServerTo" to it.second },
    trustAdded.takeIf { it.isNotEmpty() }?.let { "trustedCertificatesAdded" to it.joinToString(",") },
    trustRemoved.takeIf { it.isNotEmpty() }?.let { "trustedCertificatesRemoved" to it.joinToString(",") },
    trustUnreadable.takeIf { it }?.let { "trustedCertificatesUnreadable" to true },
).plus(withoutPassword.sorted().map<String, Pair<String, Any?>> { it to true }).toTypedArray()
