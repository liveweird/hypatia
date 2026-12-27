package ch.nokillswit.sync

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.isAdmin
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.DatabasesResource
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.auditedWhenUnreadable
import ch.nokillswit.infra.paging.SortField
import ch.nokillswit.infra.paging.parsePaging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.href
import io.ktor.server.resources.post
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing

fun Application.configureSyncRoutes() {
    val sync = attributes[SyncServiceKey]
    val databases = attributes[DatabaseServiceKey]

    routing {
        authenticate {
            get<DatabasesResource.Id.SyncRuns> { route ->
                val paging = call.parsePaging(SYNC_RUN_SORT_FIELDS, listOf(SortField("id", descending = true)))
                val runs = sync.list(route.parent.id, paging).orNotFound("Database")
                val administrator = call.caller().isAdmin()
                call.respond(runs.copy(items = runs.items.map { it.forReader(administrator) }))
            }
            post<DatabasesResource.Id.SyncRuns> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<SyncRequest>()
                val run = auditedWhenUnreadable(caller.userId, route.parent.id) {
                    sync.start(route.parent.id, request.preview, caller.userId)
                }.orNotFound("Database")
                auditImport(caller.userId, run)
                call.response.header(
                    HttpHeaders.Location,
                    call.application.href(DatabasesResource.Id.SyncRuns.RunId(route, run.id)),
                )
                call.respond(HttpStatusCode.Accepted, run)
            }
            get<DatabasesResource.Id.SyncRuns.RunId> { route ->
                val databaseId = route.parent.parent.id
                databases.read(databaseId).orNotFound("Database")
                call.respond(sync.detail(databaseId, route.runId).orNotFound("Import").forReader(call.caller().isAdmin()))
            }
            post<DatabasesResource.Id.SchemaDocument> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                // An administrator is a person: nothing waits for approval from them.
                // It may also be for a database that has a connection (the contract does not refuse it): only an agent's is refused there.
                val imported = sync.importDocument(
                    route.parent.id, call.receive(), caller.userId, ImportContent.EVERYTHING, Reach.EVERYTHING, refuseConnection = false,
                ).orNotFound("Database")
                auditImport(caller.userId, imported.detail.run)
                call.respond(imported.detail)
            }
        }
    }
}

private fun auditImport(userId: UInt, run: SyncRunResponse) =
    auditImportStarted(userId, run.databaseId, run.id, run.source, run.preview, scheduled = false)

internal fun auditImportStarted(
    userId: UInt,
    databaseId: UInt,
    runId: UInt,
    source: SyncSource,
    preview: Boolean,
    scheduled: Boolean,
) = audit(
    "database.schema_import_started",
    "byUserId" to userId.toLong(),
    "databaseId" to databaseId.toLong(),
    "runId" to runId.toLong(),
    "source" to source.name,
    "preview" to preview,
    "scheduled" to scheduled,
)
