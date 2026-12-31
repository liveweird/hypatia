package ch.nokillswit.users

import ch.nokillswit.audit.audit
import ch.nokillswit.auth.hashPassword
import ch.nokillswit.auth.validatePassword
import ch.nokillswit.auth.verifyPassword
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.PasswordNotSetException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.authz.caller
import ch.nokillswit.authz.orNotFound
import ch.nokillswit.authz.requireAdmin
import ch.nokillswit.authz.requireSelf
import ch.nokillswit.authz.requireSelfOrAdmin
import ch.nokillswit.infra.catchingFailures
import ch.nokillswit.infra.mail.mail
import ch.nokillswit.infra.mail.respondMailUnavailable
import ch.nokillswit.infra.db.orVanished
import ch.nokillswit.infra.paging.optionalBoolean
import ch.nokillswit.infra.paging.optionalEnum
import ch.nokillswit.infra.paging.optionalString
import ch.nokillswit.infra.paging.parsePaging
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.resources.Resource
import io.ktor.server.application.*
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.request.receive
import io.ktor.server.resources.delete
import io.ktor.server.resources.get
import io.ktor.server.resources.href
import io.ktor.server.resources.post
import io.ktor.server.resources.put
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.routing
import java.net.URI
import kotlinx.serialization.Serializable

/** Audit format for a roles/features set: comma-joined sorted names, "" = empty set. */
private fun <T : Enum<T>> Set<T>.joinedNames(): String = map { it.name }.sorted().joinToString(",")

/**
 * Name and email are identity/security-relevant (email is the login identifier); the
 * `user.updated` event carries deltas only for the fields that actually changed — and is
 * skipped entirely when neither did.
 */
private fun auditUserUpdated(byUserId: UInt, targetUserId: UInt, existing: User, name: String, email: String) {
    if (name == existing.name && email == existing.email) return
    val fields = mutableListOf<Pair<String, Any?>>(
        "byUserId" to byUserId.toLong(),
        "targetUserId" to targetUserId.toLong(),
    )
    if (name != existing.name) {
        fields += "nameFrom" to existing.name
        fields += "nameTo" to name
    }
    if (email != existing.email) {
        fields += "emailFrom" to existing.email
        fields += "emailTo" to email
    }
    audit("user.updated", *fields.toTypedArray())
}

private const val LAST_PASSWORD_ADMINISTRATOR = "urn:hypatia:last-password-administrator"

/** The audited `409` that keeps one administrator who can sign in with a password; [action] is `delete` or `demote`. */
private fun refuseLastPasswordAdmin(byUserId: UInt, targetUserId: UInt, action: String): Nothing {
    audit(
        "user.last_password_administrator_refused",
        "byUserId" to byUserId.toLong(),
        "targetUserId" to targetUserId.toLong(),
        "action" to action,
    )
    throw TypedConflictException("The last administrator with a password cannot be ${action}d", LAST_PASSWORD_ADMINISTRATOR)
}

@Serializable
@Resource("/api/v1/users")
class Users {
    @Serializable
    @Resource("{id}")
    class Id(val parent: Users = Users(), val id: UInt) {
        @Serializable
        @Resource("password")
        class Password(val parent: Id)

        @Serializable
        @Resource("sso")
        class Sso(val parent: Id)

        @Serializable
        @Resource("features")
        class Features(val parent: Id)

        @Serializable
        @Resource("language")
        class Language(val parent: Id)

        @Resource("suggestion-mail")
        class SuggestionMail(val parent: Id)
    }
}

fun Application.configureUserRoutes() {
    val userService = attributes[UserServiceKey]

    routing {
        authenticate {
            // Management surface: ADMIN-only end to end (list included) — regular users only
            // keep the self password change below.
            get<Users> {
                requireAdmin(call.caller())
                val paging = call.parsePaging(sortable = USER_SORT_FIELDS)
                val params = call.request.queryParameters
                val feature = params.optionalEnum<Feature>("feature")
                val featureEnabled = params.optionalBoolean("featureEnabled")
                // The pair rule: the flag-state filter is meaningless as a lone half.
                if ((feature == null) != (featureEnabled == null)) {
                    throw BadRequestException("feature and featureEnabled must be supplied together")
                }
                val filter = UserListFilter(
                    name = params.optionalString("name"),
                    email = params.optionalString("email"),
                    role = params.optionalEnum<UserRole>("role"),
                    feature = feature,
                    featureEnabled = featureEnabled,
                )
                val result = userService.list(filter, paging)
                call.respond(HttpStatusCode.OK, paging.toPage(result.items, result.total))
            }
            post<Users> {
                val caller = call.caller()
                // Guarded BEFORE the body decodes — the guard needs nothing from the payload,
                // so a non-admin's malformed body stays 403, not the converter's 400.
                requireAdmin(caller)
                val req = call.receive<UserCreateRequest>()
                val name = sanitizeSingleLine(req.name, "Name")
                val email = canonicalEmail(req.email)
                validateNameAndEmail(name, email)
                validatePassword(req.password)
                validateLanguage(req.language)
                validateRoles(req.roles)
                val role = rolesToStored(req.roles)
                // The password arrives client-generated and leaves this handler only as a
                // bcrypt hash — no response ever carries plaintext. A duplicate active email
                // rides the V1 partial index into the central 23505 → 409.
                val user = User(
                    name = name,
                    email = email,
                    passwordHash = hashPassword(req.password),
                    role = role,
                    language = req.language ?: DEFAULT_LANGUAGE,
                )
                val id = userService.create(user)
                audit(
                    "user.created",
                    *buildList<Pair<String, Any?>> {
                        add("byUserId" to caller.userId.toLong())
                        add("newUserId" to id.toLong())
                        add("email" to email)
                        // As STORED (the request set folded through rolesToStored), not as requested.
                        add("roles" to role.asAdditionalRoles().joinedNames())
                        if (user.language != DEFAULT_LANGUAGE) add("language" to user.language)
                    }.toTypedArray(),
                )
                call.response.header(HttpHeaders.Location, call.application.href(Users.Id(id = id)))
                // Re-read for the response: create() seeds the inverted-default MFA-disabled
                // row, which the in-memory `user` object doesn't carry.
                val stored = userService.read(id).orVanished("user", id)
                call.respond(HttpStatusCode.Created, stored.toResponse(id))
            }
            get<Users.Id> { route ->
                // Guard BEFORE read (the documented users idiom): an unauthorized caller gets a
                // uniform 403 whether or not the id exists.
                requireSelfOrAdmin(call.caller(), route.id)
                val user = userService.read(route.id).orNotFound("User")
                call.respond(HttpStatusCode.OK, user.toResponse(route.id))
            }
            put<Users.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                val req = call.receive<UserUpdateRequest>()
                // Payload validation FIRST — 400 wins over 404/409, like the sibling handlers.
                val name = sanitizeSingleLine(req.name, "Name")
                val email = canonicalEmail(req.email)
                validateNameAndEmail(name, email)
                validateRoles(req.roles)
                val requestedRole = rolesToStored(req.roles)
                val existing = when (val result = userService.updateGuarded(route.id, name, email, requestedRole)) {
                    UserService.GuardedUpdate.NotFound -> throw NotFoundException("User not found")
                    UserService.GuardedUpdate.LastAdmin ->
                        throw ConflictException("The last administrator cannot be demoted")
                    UserService.GuardedUpdate.LastPasswordAdmin ->
                        refuseLastPasswordAdmin(caller.userId, route.id, action = "demote")
                    is UserService.GuardedUpdate.Updated -> result.previous
                }
                auditUserUpdated(caller.userId, route.id, existing, name = name, email = email)
                if (requestedRole != existing.role) {
                    audit(
                        "user.roles_changed",
                        "byUserId" to caller.userId.toLong(),
                        "targetUserId" to route.id.toLong(),
                        // As STORED on both sides, and named like user.updated's nameFrom/nameTo.
                        "rolesFrom" to existing.additionalRoles.joinedNames(),
                        "rolesTo" to requestedRole.asAdditionalRoles().joinedNames(),
                    )
                }
                call.respond(HttpStatusCode.NoContent)
            }
            delete<Users.Id> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                // Before the read, so it 403s uniformly: deleting your own account mid-session
                // is a lockout footgun, not a management action.
                if (caller.userId == route.id) {
                    throw ForbiddenException("You cannot delete your own account")
                }
                // Existence (404) and the last-admin state (409) are decided inside ONE
                // transaction — same outcome order as before, without the check/mutate race.
                when (userService.deleteGuarded(route.id)) {
                    UserService.GuardedMutation.NOT_FOUND -> throw NotFoundException("User not found")
                    UserService.GuardedMutation.LAST_ADMIN ->
                        throw ConflictException("The last administrator cannot be deleted")
                    UserService.GuardedMutation.LAST_PASSWORD_ADMIN ->
                        refuseLastPasswordAdmin(caller.userId, route.id, action = "delete")
                    UserService.GuardedMutation.DONE -> Unit
                }
                audit(
                    "user.deleted",
                    "byUserId" to caller.userId.toLong(),
                    "targetUserId" to route.id.toLong(),
                )
                call.respond(HttpStatusCode.NoContent)
            }
            // Registered whether or not SSO is enabled: a row linked while it was on stays releasable after it is switched off.
            delete<Users.Id.Sso> { route ->
                val caller = call.caller()
                requireAdmin(caller)
                // Before any read, like the delete above: releasing your own identity mid-session is a lockout footgun.
                if (caller.userId == route.parent.id) {
                    throw ForbiddenException("You cannot unlink your own single sign-on identity")
                }
                val unlinked = when (val verdict = userService.unlinkSso(route.parent.id)) {
                    SsoUnlink.NotFound -> throw NotFoundException("User not found")
                    SsoUnlink.NotLinked -> throw NotFoundException("No single sign-on identity is linked to this user")
                    // An ADMIN or MFA-enabled account never re-links by email: without a password it would be locked out.
                    SsoUnlink.PasswordRequired -> throw PasswordNotSetException()
                    is SsoUnlink.Unlinked -> verdict
                }
                audit(
                    "user.sso_unlinked",
                    "byUserId" to caller.userId.toLong(),
                    "targetUserId" to route.parent.id.toLong(),
                    // The host of the STORED issuer (the link's own), never the URL.
                    "issuerHost" to unlinked.previous.ssoIssuer?.let { runCatching { URI(it).host }.getOrNull() },
                    "deleted" to unlinked.wasDeleted,
                )
                call.respond(HttpStatusCode.NoContent)
            }
            put<Users.Id.Password> { route ->
                val caller = call.caller()
                requireSelfOrAdmin(caller, route.parent.id)
                val req = call.receive<PasswordUpdateRequest>()
                var expectedAuthVersion: Long? = null
                // Changing one's OWN password always requires the current one (even for an admin);
                // an admin resetting somebody else's does not. Read before update so a wrong
                // current password never mutates anything. Checked BEFORE the length validation
                // so 403 wins over 400 (the convention everywhere else).
                if (caller.userId == route.parent.id) {
                    val existing = userService.read(route.parent.id).orNotFound("User")
                    expectedAuthVersion = existing.authVersion
                    // A passwordless (SSO-only) account has no current password to present: a
                    // typed 409, not the 403 wrong-password denial. Only the SELF path can reach
                    // it — an admin setting another account's password is the audited break-glass.
                    if (!existing.hasPassword) throw PasswordNotSetException()
                    if (req.currentPassword == null || !verifyPassword(req.currentPassword, existing.passwordHash)) {
                        audit(
                            "password.change_denied",
                            "targetUserId" to route.parent.id.toLong(),
                            "byUserId" to caller.userId.toLong(),
                            "reason" to "wrong_current_password",
                        )
                        throw ForbiddenException("Current password is missing or incorrect")
                    }
                }
                validatePassword(req.password)
                val updated = userService.updatePassword(route.parent.id, hashPassword(req.password), expectedAuthVersion)
                if (updated == 0 && expectedAuthVersion != null) {
                    throw ForbiddenException("Credentials changed concurrently — sign in again")
                }
                updated.orNotFound("User")
                audit(
                    "password.changed",
                    "targetUserId" to route.parent.id.toLong(),
                    "byUserId" to caller.userId.toLong(),
                    "selfChange" to (caller.userId == route.parent.id),
                )
                call.respond(HttpStatusCode.NoContent)
            }
            put<Users.Id.Features> { route ->
                val caller = call.caller()
                // Guard before receive: a non-admin's malformed body is 403, not 400. Self-change
                // is deliberately allowed — the users routes are never feature-gated, so an admin
                // can always adjust their own flags back. An unknown feature name fails enum
                // decoding -> BadRequestException -> 400.
                requireAdmin(caller)
                val req = call.receive<UserFeaturesUpdateRequest>()
                val requested = req.disabledFeatures.toSet()
                val existing = userService.setDisabledFeatures(route.parent.id, requested).orNotFound("User")
                if (requested != existing.disabledFeatures) {
                    audit(
                        "user.features_changed",
                        "byUserId" to caller.userId.toLong(),
                        "targetUserId" to route.parent.id.toLong(),
                        // Named like user.updated's nameFrom/nameTo (the audit convention).
                        "featuresFrom" to existing.disabledFeatures.joinedNames(),
                        "featuresTo" to requested.joinedNames(),
                    )
                }
                call.respond(HttpStatusCode.NoContent)
            }
            // Per-user language: self or ADMIN — the header
            // language switcher is the self-service writer (switching while signed in also
            // saves here); an admin may fix a mis-set language. Idempotent; guard before
            // receive/validate so 403 wins over 400.
            put<Users.Id.Language> { route ->
                val caller = call.caller()
                requireSelfOrAdmin(caller, route.parent.id)
                val req = call.receive<UserLanguageUpdateRequest>()
                validateLanguage(req.language)
                val existing = userService.setLanguage(route.parent.id, req.language).orNotFound("User")
                if (req.language != existing.language) {
                    audit(
                        "user.language_changed",
                        "byUserId" to caller.userId.toLong(),
                        "targetUserId" to route.parent.id.toLong(),
                        "from" to existing.language,
                        "to" to req.language,
                    )
                }
                call.respond(HttpStatusCode.NoContent)
            }
            // The mail about suggestions that wait: the person themselves ONLY, an administrator included (nobody may sign somebody else
            // up for mail). Guard before receive, so 403 wins over 400; idempotent; a deployment that cannot send mail does not take it
            // ON (503, the answer of every feature that needs mail, also while the mail settings cannot be read), but always takes it OFF.
            put<Users.Id.SuggestionMail> { route ->
                val caller = call.caller()
                requireSelf(caller, route.parent.id)
                val req = call.receive<UserSuggestionMailRequest>()
                if (req.enabled && !call.application.canSendMail()) {
                    return@put call.respondMailUnavailable("the mail about suggestions")
                }
                val existing = userService.setSuggestionMail(route.parent.id, req.enabled).orNotFound("User")
                if (req.enabled != existing.suggestionMail) {
                    audit(
                        "user.suggestion_mail_changed",
                        "byUserId" to caller.userId.toLong(),
                        "targetUserId" to route.parent.id.toLong(),
                        "from" to existing.suggestionMail,
                        "to" to req.enabled,
                    )
                }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

/** Settings that cannot be read are mail that cannot be sent, as for a sign-in code and a password reset. */
private suspend fun Application.canSendMail(): Boolean = catchingFailures({ mail().now() != null }) { failure ->
    log.error("The mail settings could not be read for the mail about suggestions ({})", failure.javaClass.simpleName)
    false
}
