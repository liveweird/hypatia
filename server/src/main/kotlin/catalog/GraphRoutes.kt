package ch.nokillswit.catalog

import ch.nokillswit.infra.paging.optionalBoolean
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.repeatedValues
import io.ktor.http.Parameters
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.isAdmin
import ch.nokillswit.sync.forReader
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.resources.get
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/graph")
class GraphResource

@Serializable
@Resource("/api/v1/overview")
class OverviewResource

/** The two reads over the whole catalog: the graph and the totals. */
fun Application.configureGraphRoutes() {
    val graphs = attributes[GraphServiceKey]
    val overview = attributes[OverviewServiceKey]

    routing {
        authenticate {
            get<GraphResource> {
                val params = call.request.queryParameters
                val level = params.optionalEnum<GraphLevel>("level") ?: GraphLevel.TABLE
                val linkedOnly = params.optionalBoolean("linkedOnly") ?: false
                call.respond(graphs.graph(level, params.linkKinds(), linkedOnly, params.selection(level), call.caller().userId))
            }
            get<OverviewResource> {
                val totals = overview.read()
                val administrator = call.caller().isAdmin()
                call.respond(totals.copy(recentSyncs = totals.recentSyncs.map { it.copy(run = it.run.forReader(administrator)) }))
            }
        }
    }
}

private fun Parameters.linkKinds(): Set<LinkKind> = repeatedValues("linkKind").map { raw ->
    LinkKind.entries.firstOrNull { it.name == raw }
        ?: throw BadRequestException("Unknown linkKind: $raw (allowed: ${LinkKind.entries.joinToString()})")
}.toSet().ifEmpty { LinkKind.entries.toSet() }

private fun Parameters.selection(level: GraphLevel): GraphSelection {
    val depth = optionalString("depth")?.let { raw ->
        raw.toIntOrNull()?.takeIf { it in 1..MAX_GRAPH_DEPTH } ?: throw BadRequestException("depth must be between 1 and $MAX_GRAPH_DEPTH")
    } ?: 1
    optionalId("focusId")?.let { return GraphSelection.Around(it, depth) }
    if (level == GraphLevel.COLUMN) throw BadRequestException("The graph of columns needs a focusId")
    return GraphSelection.Matching(assetFilter(level.kind), optionalString("query"))
}
