package ch.nokillswit.auth.sso

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.AuthSessionServiceKey
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import io.ktor.http.HttpHeaders
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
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

    @Serializable
    @Resource("settings-test")
    class SettingsTest(val parent: SsoResource = SsoResource())
}

/**
 * The single sign-on settings and the start of their test sign-in, for administrators alone: the guard runs before the body is read
 * (`.claude/docs/authorization.md`). No answer is cached, and none holds the client secret. The test ends at the sign-in callback
 * (`SsoRoutes.kt`).
 */
fun Application.configureSsoSettingsRoutes() {
    val settings = attributes[SsoSettingsServiceKey]
    val sessions = attributes[AuthSessionServiceKey]
    val settingsTest = attributes[SsoSettingsTestKey]
    val cookie = attributes[SsoAttemptCookieKey]
    val hint = attributes[SsoHintKey]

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
                // The sign-in page of this instance is told at once.
                hint.forget()
                audit(
                    "sso.settings_updated",
                    "byUserId" to caller.userId.toLong(),
                    "enabled" to saved.enabled,
                    "autoProvision" to saved.autoProvision,
                    // With accounts created, whoever the provider authenticates gets one.
                    "anyDomain" to saved.anyDomain,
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
            post<SsoResource.SettingsTest> {
                val caller = call.caller()
                requireAdmin(caller)
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val request = call.receive<SsoTestRequest>()
                // The session that the token was accepted for, and the epoch it was minted under: never a later one of the
                // account, so that a password changed since the check cannot be stamped into the test.
                val sessionId = call.principal<JWTPrincipal>()!!.payload.getClaim("sid").asString()
                val epoch = sessions.activeEpoch(sessionId, caller.userId)
                    ?: throw UnauthorizedException("Session expired or revoked — sign in again")
                when (val start = settingsTest.start(request.revision, caller.userId, sessionId, epoch)) {
                    is SsoTestStart.Ready -> {
                        cookie.set(call, start.cookie)
                        call.respond(SsoTestResponse(start.authorizationUrl, problem = null))
                    }
                    is SsoTestStart.Failed -> call.respond(SsoTestResponse(authorizationUrl = null, problem = start.problem))
                }
            }
        }
    }
}

/** The audited `409` of a save that would switch single sign-on on and may not. */
private fun refuseSwitchingOn(byUserId: UInt, reason: String, refusal: TypedConflictException): Nothing {
    audit("sso.enable_refused", "byUserId" to byUserId.toLong(), "reason" to reason)
    throw refusal
}
