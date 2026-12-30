package ch.nokillswit.mail

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.infra.mail.MailEnabledHintKey
import ch.nokillswit.users.UserServiceKey
import io.ktor.resources.Resource
import io.ktor.server.application.Application
import io.ktor.server.auth.authenticate
import io.ktor.server.request.receive
import io.ktor.server.resources.get
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import kotlinx.serialization.Serializable

@Serializable
@Resource("/api/v1/mail")
class MailResource {
    @Serializable
    @Resource("settings")
    class Settings(val parent: MailResource = MailResource())

    @Serializable
    @Resource("settings-test")
    class SettingsTest(val parent: MailResource = MailResource())
}

/**
 * The mail settings and their test mail, for administrators alone: the guard runs before the body is read
 * (`.claude/docs/authorization.md`).
 */
fun Application.configureMailRoutes() {
    val settings = attributes[MailSettingsServiceKey]
    val users = attributes[UserServiceKey]
    val check = MailCheck(settings)
    val hint = attributes[MailEnabledHintKey]

    routing {
        authenticate {
            get<MailResource.Settings> {
                requireAdmin(call.caller())
                call.respond(settings.state())
            }
            put<MailResource.Settings> {
                val caller = call.caller()
                requireAdmin(caller)
                val saved = settings.save(call.receive<MailSettingsRequest>(), caller.userId)
                // The sign-in page of this instance is told at once.
                hint.forget()
                audit(
                    "mail.settings_updated",
                    "byUserId" to caller.userId.toLong(),
                    "transport" to saved.transport.name,
                    // Which changed, never what any of them is.
                    "serverChanged" to saved.serverChanged,
                    "passwordChanged" to saved.passwordChanged,
                    "fromChanged" to saved.fromChanged,
                    "publicUrlChanged" to saved.publicUrlChanged,
                )
                call.respond(settings.state())
            }
            post<MailResource.SettingsTest> {
                val caller = call.caller()
                requireAdmin(caller)
                val request = call.receive<MailSettingsTestRequest>()
                // An account that was deleted since its token was checked: its sessions ended with it.
                val recipient = users.read(caller.userId)
                    ?: throw UnauthorizedException("Session expired or revoked — sign in again")
                val tested = check.test(request, recipient)
                audit(
                    "mail.test_sent",
                    "byUserId" to caller.userId.toLong(),
                    "ok" to tested.result.ok,
                    // Where the server was made to connect: the host alone.
                    "host" to tested.host,
                    "storedServer" to tested.storedServer,
                    *listOfNotNull(tested.result.problem?.let { "problem" to it.name }).toTypedArray(),
                )
                call.respond(tested.result)
            }
        }
    }
}
