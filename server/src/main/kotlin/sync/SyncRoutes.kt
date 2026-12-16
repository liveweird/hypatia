package ch.nokillswit.sync

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.catalog.DatabaseServiceKey
import ch.nokillswit.catalog.DatabasesResource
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
                call.respond(sync.list(route.parent.id, paging).orNotFound("Database"))
            }
            post<DatabasesResource.Id.SyncRuns> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<SyncRequest>()
                val run = sync.start(route.parent.id, request.preview, caller.userId).orNotFound("Database")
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
                call.respond(sync.detail(databaseId, route.runId).orNotFound("Import"))
            }
            post<DatabasesResource.Id.SchemaDocument> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val detail = sync.importDocument(route.parent.id, call.receive(), caller.userId).orNotFound("Database")
                auditImport(caller.userId, detail.run)
                call.respond(detail)
            }
        }
    }
}

private fun auditImport(userId: UInt, run: SyncRunResponse) = audit(
    "database.schema_import_started",
    "byUserId" to userId.toLong(),
    "databaseId" to run.databaseId.toLong(),
    "runId" to run.id.toLong(),
    "source" to run.source.name,
    "preview" to run.preview,
)
