package ch.nokillswit.catalog

import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.optionalString
import io.ktor.http.Parameters
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.resources.get
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/lineage")
class LineageResource

@Serializable
@Resource("/api/v1/lineage/paths")
class LineagePathsResource

/** The flow of data between tables, as a picture and as a list of paths: reads for any signed-in user, which audit nothing. */
fun Application.configureLineageRoutes() {
    val lineage = attributes[LineageServiceKey]
    // Read at the first request, so that a test can put a service with small bounds in its place.
    val paths by lazy { attributes[LineagePathServiceKey] }

    routing {
        authenticate {
            get<LineageResource> {
                call.respond(lineage.lineage(call.request.queryParameters.lineageSelection()))
            }
            get<LineagePathsResource> {
                val params = call.request.queryParameters
                val level = params.optionalEnum<LineagePathLevel>("level") ?: LineagePathLevel.TABLE
                val fromId = params.optionalId("fromId")
                val toId = params.optionalId("toId")
                call.respond(paths.paths(level, fromId, toId, params.optionalId("databaseId")))
            }
        }
    }
}

private fun Parameters.lineageSelection(): LineageSelection {
    // The depths are judged whether or not there is a focus to walk from.
    val upstream = depth("upstream")
    val downstream = depth("downstream")
    val databaseId = optionalId("databaseId")
    val focusId = optionalId("focusId") ?: return LineageSelection.Everything(databaseId)
    return LineageSelection.Around(focusId, upstream, downstream)
}

private fun Parameters.depth(name: String): Int = optionalString(name)?.let { raw ->
    raw.toIntOrNull()?.takeIf { it in 0..MAX_LINEAGE_DEPTH }
        ?: throw BadRequestException("$name must be between 0 and $MAX_LINEAGE_DEPTH")
} ?: DEFAULT_LINEAGE_DEPTH
