package ch.nokillswit.switches

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.put
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/switches")
class AppSwitchesResource {
    @Serializable
    @Resource("{name}")
    class Name(val parent: AppSwitchesResource = AppSwitchesResource(), val name: String)
}

/**
 * The switches of the application, for administrators alone: the guard runs before the name and the body are judged
 * (`.claude/docs/authorization.md`).
 */
fun Application.configureAppSwitchRoutes() {
    val switches = attributes[AppSwitchServiceKey]

    routing {
        authenticate {
            get<AppSwitchesResource> {
                requireAdmin(call.caller())
                call.respond(AppSwitchList(switches.states()))
            }
            put<AppSwitchesResource.Name> { resource ->
                val caller = call.caller()
                requireAdmin(caller)
                val switch = AppSwitch.entries.find { it.name == resource.name } ?: throw NotFoundException("Switch not found")
                val enabled = call.receive<AppSwitchRequest>().enabled
                val previous = switches.set(switch, enabled, caller.userId)
                if (previous != enabled) {
                    audit(
                        "settings.switch_changed",
                        "byUserId" to caller.userId.toLong(),
                        "switch" to switch.name,
                        "from" to previous,
                        "to" to enabled,
                    )
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}
