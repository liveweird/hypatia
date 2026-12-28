package ch.nokillswit.catalog

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.infra.db.EVENT_LOG_DEFAULT_SORT
import ch.nokillswit.infra.db.EVENT_LOG_SORT_FIELDS
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.parsePaging
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/assets")
class AssetsResource {
    @Serializable
    @Resource("metadata")
    class Metadata(val parent: AssetsResource = AssetsResource())

    @Serializable
    @Resource("{id}")
    class Id(val parent: AssetsResource = AssetsResource(), val id: UInt) {
        @Serializable
        @Resource("metadata")
        class Metadata(val parent: Id)

        @Serializable
        @Resource("links")
        class Links(val parent: Id)

        @Serializable
        @Resource("toadie-references")
        class ToadieReferences(val parent: Id)

        @Serializable
        @Resource("events")
        class Events(val parent: Id)

        @Serializable
        @Resource("duplicate-candidates")
        class DuplicateCandidates(val parent: Id)

        @Serializable
        @Resource("lineage-checks")
        class LineageChecks(val parent: Id)
    }
}

@Serializable
@Resource("/api/v1/duplicate-candidates")
class DuplicateCandidatesResource

/** Reading the catalog and editing its metadata is open to every signed-in person (`.claude/docs/authorization.md`). */
fun Application.configureAssetRoutes() {
    val assets = attributes[AssetServiceKey]
    val links = attributes[LinkServiceKey]
    val duplicates = attributes[DuplicateCandidateServiceKey]
    val checks = attributes[LineageCheckServiceKey]

    routing {
        authenticate {
            get<AssetsResource> {
                val paging = call.parsePaging(ASSET_SORT_FIELDS, ASSET_DEFAULT_SORT)
                call.respond(assets.list(call.request.queryParameters.assetListFilter(), paging, Reach.EVERYTHING))
            }
            post<AssetsResource.Metadata> {
                val caller = call.caller()
                val request = call.receive<AssetBulkMetadataRequest>()
                val response = assets.bulkUpdate(request, caller.userId)
                audit(
                    "asset.metadata_bulk_updated",
                    "byUserId" to caller.userId.toLong(),
                    "assets" to request.assetIds.size,
                    "changed" to response.changed,
                )
                call.respond(response)
            }
            get<AssetsResource.Id> { route ->
                call.respond(assets.read(route.id, Reach.EVERYTHING).orNotFound("Asset"))
            }
            put<AssetsResource.Id.Metadata> { route ->
                val caller = call.caller()
                val request = call.receive<AssetMetadataRequest>()
                val changed = assets.updateMetadata(route.parent.id, request.toMetadata(), request.revision, caller.userId)
                if (changed) {
                    audit("asset.metadata_updated", "byUserId" to caller.userId.toLong(), "assetId" to route.parent.id.toLong())
                }
                call.respond(HttpStatusCode.NoContent)
            }
            get<AssetsResource.Id.Links> { route ->
                call.respond(links.listFor(route.parent.id, Reach.EVERYTHING).orNotFound("Asset"))
            }
            get<AssetsResource.Id.Events> { route ->
                val paging = call.parsePaging(EVENT_LOG_SORT_FIELDS, EVENT_LOG_DEFAULT_SORT)
                call.respond(assets.events(route.parent.id, paging).orNotFound("Asset"))
            }
            get<AssetsResource.Id.DuplicateCandidates> { route ->
                call.respond(duplicates.listFor(route.parent.id).orNotFound("Asset"))
            }
            get<AssetsResource.Id.LineageChecks> { route ->
                val role = call.request.queryParameters.optionalEnum<LineageCheckRole>("as") ?: LineageCheckRole.RESULT
                call.respond(checks.ofColumn(route.parent.id, role).orNotFound("Asset"))
            }
            get<DuplicateCandidatesResource> {
                val parameters = call.request.queryParameters
                val paging = call.parsePaging(emptySet())
                call.respond(duplicates.list(parameters.searchText("q"), parameters.optionalId("databaseId"), paging, Reach.EVERYTHING))
            }
        }
    }
}
