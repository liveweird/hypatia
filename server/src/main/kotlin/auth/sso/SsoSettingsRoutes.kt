package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import io.ktor.http.HttpHeaders
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.put
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/sso")
class SsoResource {
    @Serializable
    @Resource("settings")
    class Settings(val parent: SsoResource = SsoResource())
}

/**
 * The single sign-on settings, for administrators alone: the guard runs before the body is read
 * (`.claude/docs/authorization.md`). No answer is cached, and none holds the client secret.
 */
fun Application.configureSsoSettingsRoutes() {
    val settings = attributes[SsoSettingsServiceKey]

    routing {
        authenticate {
            get<SsoResource.Settings> {
                requireAdmin(call.caller())
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respond(settings.state())
            }
            put<SsoResource.Settings> {
                val caller = call.caller()
                requireAdmin(caller)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val request = call.receive<SsoSettingsRequest>()
                val saved = try {
                    settings.save(request, caller.userId)
                } catch (refusal: SsoNotTested) {
                    refuseSwitchingOn(caller.userId, "not_tested", refusal)
                } catch (refusal: SsoNeedsPasswordAdministrator) {
                    refuseSwitchingOn(caller.userId, "no_password_administrator", refusal)
                }
                audit(
                    "sso.settings_updated",
                    "byUserId" to caller.userId.toLong(),
                    "enabled" to saved.enabled,
                    "autoProvision" to saved.autoProvision,
                    // Which changed, never what any of them is.
                    "enabledChanged" to saved.enabledChanged,
                    "autoProvisionChanged" to saved.autoProvisionChanged,
                    "connectionChanged" to saved.connectionChanged,
                    "secretChanged" to saved.secretChanged,
                    "labelChanged" to saved.labelChanged,
                    "domainsChanged" to saved.domainsChanged,
                )
                call.respond(settings.state())
            }
        }
    }
}

/** The audited `409` of a save that would switch single sign-on on and may not. */
private fun refuseSwitchingOn(byUserId: UInt, reason: String, refusal: TypedConflictException): Nothing {
    audit("sso.enable_refused", "byUserId" to byUserId.toLong(), "reason" to reason)
    throw refusal
}
