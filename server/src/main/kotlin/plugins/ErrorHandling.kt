package ch.nokillswit.plugins

import ch.nokillswit.audit.audit
import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.PasswordNotSetException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.authz.UnauthorizedException
import ch.nokillswit.auth.sso.SSO_CALLBACK_PATH
import ch.nokillswit.auth.sso.SSO_ERROR_FAILED
import ch.nokillswit.auth.sso.ssoErrorLocation
import ch.nokillswit.catalog.DUPLICATE_LINEAGE_EXEMPTION
import ch.nokillswit.catalog.DUPLICATE_LINK
import ch.nokillswit.catalog.DUPLICATE_TOADIE_REFERENCE
import ch.nokillswit.catalog.TOADIE_TEAM_INDEX
import ch.nokillswit.catalog.TOADIE_TEAM_TAKEN
import ch.nokillswit.infra.validation.InvalidPayloadException
import ch.nokillswit.sync.SYNC_RUNNING
import io.ktor.server.auth.jwt.JWTPrincipal
import io.ktor.server.auth.principal
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.content.TextContent
import io.ktor.http.withCharset
import io.ktor.serialization.ContentConvertException
import io.ktor.server.application.*
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.CannotTransformContentToTypeException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.path
import io.ktor.util.cio.ChannelWriteException
import io.ktor.utils.io.ClosedByteChannelException
import io.ktor.utils.io.ClosedWriteChannelException
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.r2dbc.spi.R2dbcException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.exceptions.ExposedSQLException
import kotlin.coroutines.cancellation.CancellationException

/**
 * RFC 7807 problem detail. Serialized as `application/problem+json`.
 *
 * `type` defaults to `about:blank`, in which case `title` is the standard reason phrase for
 * `status` (per the RFC). `detail` is the occurrence-specific message.
 */
@Serializable
data class ProblemDetail(
    val type: String = "about:blank",
    val title: String,
    val status: Int,
    val detail: String? = null,
    val instance: String? = null,
    /** An extension member of `urn:hypatia:database-busy` alone: absent from every other problem, as a null is not written. */
    val databases: List<String>? = null,
)

/** RFC 7807 media type for error bodies. */
val ProblemJson: ContentType = ContentType("application", "problem+json")

private val problemSerializer = Json { encodeDefaults = true; explicitNulls = false }

/**
 * Respond with an RFC 7807 `application/problem+json` body. Goes through [TextContent] explicitly
 * so ContentNegotiation does not relabel it as `application/json`. Usable from anywhere — including
 * the JWT `challenge`, which runs outside [StatusPages].
 */
suspend fun ApplicationCall.respondProblem(
    status: HttpStatusCode,
    detail: String? = null,
    title: String = status.description,
    instance: String? = null,
    type: String = "about:blank",
    databases: List<String>? = null,
) {
    val problem = ProblemDetail(type, title, status.value, detail, instance, databases)
    respond(
        TextContent(
            problemSerializer.encodeToString(ProblemDetail.serializer(), problem),
            ProblemJson.withCharset(Charsets.UTF_8),
            status,
        )
    )
}

private const val PG_UNIQUE_VIOLATION = "23505"

// character_not_in_repertoire: PostgreSQL rejects NUL (0x00) inside text values — a client
// error (nothing legitimate contains NUL), not a server fault.
private const val PG_CHARACTER_NOT_IN_REPERTOIRE = "22021"

// untranslatable_character: the same NUL inside a JSON parameter (a list of values travels as one).
private const val PG_UNTRANSLATABLE_CHARACTER = "22P05"

// query_canceled: the server ended a statement that ran past its timeout.
private const val PG_QUERY_CANCELED = "57014"
private const val PG_INVALID_REGULAR_EXPRESSION = "2201B"

// lock_not_available: a lock was waited for longer than `lock_timeout`, or asked for with NOWAIT.
private const val PG_LOCK_NOT_AVAILABLE = "55P03"

// configuration_limit_exceeded: a statement wrote more temporary files than `temp_file_limit` lets one process have.
private const val PG_CONFIGURATION_LIMIT_EXCEEDED = "53400"

// disk_full: the same without such a limit, or with one that the disk has no room for.
private const val PG_DISK_FULL = "53100"

/** One cause-chain walk for every predicate below (self included). */
private inline fun Throwable.anyInChain(predicate: (Throwable) -> Boolean): Boolean {
    var cur: Throwable? = this
    while (cur != null) {
        if (predicate(cur)) return true
        cur = cur.cause
    }
    return false
}

private fun Throwable.hasSqlState(state: String): Boolean =
    anyInChain { it is R2dbcException && it.sqlState == state }

private const val MAX_LOGGED_CAUSE_DEPTH = 16

/**
 * Stand-in logged INSTEAD of a database failure. `ExposedR2dbcException.getMessage()` appends the
 * statements that failed (`causedByQueries()` — Exposed 1.6.0 R2DBC renders an unexpandable placeholder
 * there, but nothing pins that), and the driver's own message can quote the offending row, so a
 * database message may carry document contents — the never-log-document-contents rule
 * (`.claude/docs/observability.md`) therefore never lets one through. It
 * carries only the exception classes along the cause chain and the SQLSTATE, plus the ORIGINAL stack
 * trace (so the failing call site stays diagnosable), and never a message.
 */
internal class DatabaseFailureLogged(description: String, original: Throwable) : RuntimeException(description) {
    init {
        stackTrace = original.stackTrace
    }
}

/**
 * What to hand a logger for this throwable: itself, unless a database exception (R2DBC or Exposed) sits
 * in its cause chain, in which case a [DatabaseFailureLogged] with the classes and the SQLSTATE only.
 * Every site that logs a throwable which may come from a query goes through this (`respondInternalError`,
 * the readiness probe's WARN).
 */
internal fun Throwable.safeForLog(): Throwable {
    val classes = ArrayList<String>()
    var sqlState: String? = null
    var hasDatabaseException = false
    var cur: Throwable? = this
    while (cur != null && classes.size < MAX_LOGGED_CAUSE_DEPTH) {
        classes += cur.javaClass.name
        if (cur is R2dbcException) {
            hasDatabaseException = true
            sqlState = sqlState ?: cur.sqlState
        }
        if (cur is ExposedSQLException) {
            hasDatabaseException = true
            sqlState = sqlState ?: cur.sqlState
        }
        cur = cur.cause
    }
    if (!hasDatabaseException) return this
    return DatabaseFailureLogged("database failure (sqlState=${sqlState ?: "none"}, causes=${classes.joinToString(" <- ")})", this)
}

// Internal (not private): the user-import loop classifies per-row duplicates with it.
internal fun Throwable.isUniqueViolation(): Boolean = hasSqlState(PG_UNIQUE_VIOLATION)

/** A unique violation of that very index, for whoever can say more about it than [uniqueViolationDetail]. */
internal fun Throwable.violatesUnique(index: String): Boolean =
    isUniqueViolation() && anyInChain { index in it.message.orEmpty() }

internal fun Throwable.isCharacterNotInRepertoire(): Boolean =
    hasSqlState(PG_CHARACTER_NOT_IN_REPERTOIRE) || hasSqlState(PG_UNTRANSLATABLE_CHARACTER)

internal fun Throwable.isQueryCanceled(): Boolean = hasSqlState(PG_QUERY_CANCELED)

internal fun Throwable.isLockNotAvailable(): Boolean = hasSqlState(PG_LOCK_NOT_AVAILABLE)

/** Whether a READ found no more room for its temporary files. A write can fill the disk with what it stores: do not ask it there. */
internal fun Throwable.isOutOfTemporarySpace(): Boolean =
    hasSqlState(PG_CONFIGURATION_LIMIT_EXCEEDED) || hasSqlState(PG_DISK_FULL)

internal fun Throwable.isInvalidRegex(): Boolean = hasSqlState(PG_INVALID_REGULAR_EXPRESSION)

// Per-constraint 409 wording: Postgres names the violated unique index in its error message
// ('duplicate key value violates unique constraint "uq_…"'), so the detail can say WHAT
// already exists instead of the generic fallback. Keyed by the partial unique indexes the
// migrations define; an unmapped constraint (a future migration) falls back to the generic.
private val UNIQUE_CONSTRAINT_DETAILS = mapOf(
    "uq_users_email_active" to "A user with this email already exists",
    "uq_users_sso_identity" to "This single sign-on identity is already linked to an account",
    "uq_integration_clients_key_hash" to "An integration client with this key already exists",
    "uq_integration_clients_service_user" to "This service account already belongs to an integration client",
    "uq_databases_name_active" to "A database with this name already exists",
    "uq_classifications_key_active" to "A classification with this key already exists",
    "uq_classifications_name_active" to "A classification with this name already exists",
    "uq_owners_key_active" to "An owner with this key already exists",
    "uq_owners_name_active" to "An owner with this name already exists",
    TOADIE_TEAM_INDEX to TOADIE_TEAM_TAKEN,
    "uq_asset_links_edge" to DUPLICATE_LINK,
    "uq_asset_toadie_references_names" to DUPLICATE_TOADIE_REFERENCE,
    "uq_asset_toadie_references_ids" to DUPLICATE_TOADIE_REFERENCE,
    "uq_lineage_exemptions_flow" to DUPLICATE_LINEAGE_EXEMPTION,
    "uq_saved_queries_owner_name_active" to "You already have a saved query with this name",
    "uq_saved_filters_owner_view_name_active" to "You already have saved filters with this name on this page",
    "uq_sync_runs_running" to SYNC_RUNNING,
    "uq_suggestions_pending_fact" to "A suggestion of this key for the same fact is already waiting",
)

// Internal (not private) only so UniqueConstraintDetailsTest can pin the whole map without a database.
internal fun Throwable.uniqueViolationDetail(): String {
    var found: String? = null
    anyInChain { t ->
        val message = t.message ?: return@anyInChain false
        found = UNIQUE_CONSTRAINT_DETAILS.entries.firstOrNull { (name, _) -> name in message }?.value
        found != null
    }
    return found ?: "Resource already exists"
}

private suspend fun ApplicationCall.respondConflict(cause: Throwable) =
    respondProblem(HttpStatusCode.Conflict, cause.uniqueViolationDetail())

private suspend fun ApplicationCall.respondDbFailure(cause: Throwable) = when {
    cause.isUniqueViolation() -> respondConflict(cause)
    cause.isCharacterNotInRepertoire() ->
        respondProblem(HttpStatusCode.BadRequest, "Text must not contain the NUL character")
    else -> respondInternalError(cause)
}

/**
 * Whether [cause] is the failure of an answer whose BROWSER is gone: the user navigated away, closed the tab or lost the line while
 * a script or an API answer was on its way. Both halves have to hold:
 *
 * - the call's OWN connection is closed (`isActive` of its Netty channel, the engine's own test for "nobody is listening"; a call
 *   that is not on the Netty engine, the test host, is never gone), and
 * - the exception is one the engine raises for exactly that, as seen on Ktor 3.6.2 (`ClientDisconnectTest`): a body cut off
 *   mid-write is a `ClosedByteChannelException` over a `ChannelWriteException` (Netty's "Broken pipe", "Connection reset by peer" or
 *   `ClosedChannelException`), both Ktor server-side channel types; one whose answer had not begun is the engine's plain
 *   `CancellationException` ("Response was cancelled") that `NettyApplicationResponse` throws when its channel is not active.
 *
 * The exception itself, not one somewhere in its chain: a failure of ours that wraps such a one is judged by the branches below,
 * as if the browser were still there.
 * Not "any `IOException`": an outbound failure (a connector's socket, mail, SSO, the database) is neither a Ktor channel exception
 * nor met on a closed client connection by design, so it keeps its ERROR and its 500. The cancellation is taken only when it is
 * EXACTLY the plain class all along its chain (a `JobCancellationException` or `TimeoutCancellationException` is our own coroutines')
 * and this handler's coroutine is still active: one that is itself being cancelled keeps the normal path, so cancellation
 * is never turned into a quiet success.
 */
internal suspend fun ApplicationCall.clientHasLeft(cause: Throwable): Boolean {
    val connection = (this as? NettyApplicationCall)?.context?.channel()
    return connection != null && !connection.isActive &&
        (
            cause is ChannelWriteException || cause is ClosedByteChannelException ||
                (currentCoroutineContext().isActive && cause.isPlainCancellation())
            )
}

private fun Throwable.isPlainCancellation(): Boolean =
    generateSequence(this) { it.cause }.all { it.javaClass == CancellationException::class.java }

/** Nobody is there to answer, which is no error: one DEBUG line, the path only (as the 500 line's rule). */
private fun ApplicationCall.logClientLeft(cause: Throwable) {
    application.log.debug(
        "Connection closed before the response was complete ({}): {} {}",
        cause.javaClass.simpleName,
        request.local.method.value,
        request.path(),
    )
}

// Internal (not private): the JWT `validate`/`challenge` pair in plugins/Security.kt answers a
// revocation-lookup failure with this same catch-all 500 instead of a 401 (the 500-not-401 rule —
// see "An outage reads as 500, never 401" in .claude/docs/security.md).
internal suspend fun ApplicationCall.respondInternalError(cause: Throwable) {
    application.log.error(
        // The PATH only: the query string can carry user data (a search text, filters).
        "Unhandled exception while processing ${request.local.method.value} ${request.path()}",
        cause.safeForLog(),
    )
    respondProblem(HttpStatusCode.InternalServerError, "An unexpected error occurred")
}

// ContentNegotiation wraps every converter failure in BadRequestException("Failed to convert
// request body to class ch.nokillswit...", JsonConvertException) — the FQCN is internal
// structure in a client-facing body (MT-007; API-ERR-003) and the text is Ktor-version
// -dependent, so it is replaced with fixed vocabulary. The wrap always carries a
// ContentConvertException in its cause chain; our own validators throw BadRequestException
// with no such cause, so their intentional messages pass through untouched.
private fun Throwable.hasContentConvertCause(): Boolean =
    // Starts at the CAUSE on purpose: a validator's own BadRequestException has no wrap.
    cause?.anyInChain { it is ContentConvertException } == true

// The Resources plugin's path/query decode failures arrive as BadRequestException with this
// exact message (an overflowing id, a non-numeric segment) — equally internal vocabulary.
private const val RESOURCE_DECODE_MESSAGE = "Can't transform call to resource"

// ContentNegotiation's own wrap text ("Failed to convert request body to class <FQCN>"): whatever the cause behind it, a
// body-read or decode failure included, the client never sees the class name (the fixed vocabulary, `authorization.md`).
private const val CONVERT_WRAP_PREFIX = "Failed to convert request body"

private fun clientSafeBadRequestDetail(cause: BadRequestException): String = when {
    cause.hasContentConvertCause() || cause.message?.startsWith(CONVERT_WRAP_PREFIX) == true ->
        "Request body is invalid or does not match the expected schema"
    cause.message == RESOURCE_DECODE_MESSAGE -> "Path or query parameter is malformed"
    else -> cause.message ?: "Bad request"
}

// Path ids are unsigned (UInt) end-to-end, but kotlinx's UInt decoding parses via
// toInt().toUInt() — a negative segment like /users/-1 silently WRAPPED to 4294967295 and
// flowed into the normal lookup instead of failing (MT-005), contradicting the spec's
// `minimum: 0`. No legitimate /api/ path has a negative-integer segment.
private val NEGATIVE_ID_SEGMENT = Regex("""^-\d+$""")

private fun ApplicationCall.hasNegativeIdSegment(): Boolean {
    val path = request.normalizedPath()
    return path.startsWith("/api/") &&
        // The segments of normalizedPath() are already decoded: decoding again would turn `%25` into a lone `%` and throw.
        path.split('/').any { NEGATIVE_ID_SEGMENT.matches(it) }
}

/** The fixed `400` detail for a malformed percent-escape in a query string or a cookie: never the input itself. */
const val MALFORMED_ESCAPE = "Request contains a malformed percent-encoding"

fun Application.configureErrorHandling() {
    install(StatusPages) {
        // The per-IP RateLimit plugin rejects with a bodiless 429; give it the same RFC 7807
        // body every other error carries. NOTE: this status handler intercepts EVERY 429 that
        // StatusPages itself didn't produce — so caller-specific 429s (the login lockout) must
        // go through TooManyRequestsException below (handled calls are marked and skipped),
        // never a direct respondProblem, or their specific detail would be replaced.
        status(HttpStatusCode.TooManyRequests) { call, status ->
            // The SSO callback is a browser navigation from the IdP: EVERY outcome, a throttled one included, ends at the
            // login page's error redirect, never a JSON page (auth/sso/SsoRoutes.kt).
            if (call.request.normalizedPath() == SSO_CALLBACK_PATH) {
                call.respondRedirect(ssoErrorLocation(SSO_ERROR_FAILED))
            } else {
                call.respondProblem(status, "Rate limit exceeded — retry later")
            }
        }
        // Routing's wrong-method-on-an-existing-path rejection is a bodiless 405; give it the
        // RFC 7807 body every other error carries (MT-004; API-ERR-001). No `Allow` header —
        // Ktor does not surface the allowed-method set at this point (noted in the guidelines).
        status(HttpStatusCode.MethodNotAllowed) { call, status ->
            call.respondProblem(status, "Method not allowed for this resource")
        }
        exception<TooManyRequestsException> { call, cause ->
            cause.retryAfterSeconds?.let { call.response.headers.append(HttpHeaders.RetryAfter, it.toString()) }
            call.respondProblem(HttpStatusCode.TooManyRequests, cause.message ?: "Too many requests")
        }
        // The global RequestBodyLimit plugin (plugins/Http.kt) rejects oversized bodies with
        // this exception; give the 413 the RFC 7807 body every other error carries.
        exception<PayloadTooLargeException> { call, _ ->
            call.respondProblem(HttpStatusCode.PayloadTooLarge, "Request body exceeds the size limit")
        }
        // A malformed percent-escape in a query string or a cookie (`?q=%zz`, a cookie `%`) is thrown by Ktor's lazy decoding
        // wherever a handler first reads it: the client's doing, so a fixed-text 400, never a 500 with an ERROR stack that
        // would also carry the raw input (the path's own escapes are `normalizedPath()`'s, plugins/RequestPath.kt).
        exception<URLDecodeException> { call, _ ->
            call.respondProblem(HttpStatusCode.BadRequest, MALFORMED_ESCAPE)
        }
        exception<BadRequestException> { call, cause ->
            // A body ceiling hit WHILE ContentNegotiation reads the channel (the decoded size of a Content-Encoding body,
            // Compression's maxDecodedContentLength) arrives wrapped in the converter's BadRequestException: still the 413.
            if (cause.cause?.anyInChain { it is PayloadTooLargeException } == true) {
                call.respondProblem(HttpStatusCode.PayloadTooLarge, "Request body exceeds the size limit")
            } else {
                call.respondProblem(HttpStatusCode.BadRequest, clientSafeBadRequestDetail(cause))
            }
        }
        // The one findings-bearing 400 shape: every strict-save rejection that must
        // surface its FULL list of violated checks on the RFC 7807 body — not just an
        // aggregated `detail` string — goes through this ONE handler regardless of feature.
        // Each subtype encodes its OWN problem DTO (declared in the OpenAPI
        // contract) via `problemJson`, so the SPA can paint per-field errors without re-parsing
        // `detail` or asking a sibling `/check` endpoint.
        exception<InvalidPayloadException> { call, cause ->
            call.respond(
                TextContent(
                    cause.problemJson(
                        title = HttpStatusCode.BadRequest.description,
                        status = HttpStatusCode.BadRequest.value,
                        instance = null,
                    ),
                    ProblemJson.withCharset(Charsets.UTF_8),
                    HttpStatusCode.BadRequest,
                ),
            )
        }
        // A POST/PUT with NO Content-Type (a truly body-less request) never enters
        // ContentNegotiation (no converter matches ContentType.Any), so `call.receive` throws
        // this instead of the BadRequestException the converter path wraps malformed JSON in —
        // and it used to escape to the 500 catch-all (the 22021 central-mapping
        // precedent). Deliberately NOT the abstract ContentTransformationException parent:
        // that would mislabel PayloadTooLarge (413, mapped above) / a future
        // UnsupportedMediaType (415).
        exception<CannotTransformContentToTypeException> { call, _ ->
            call.respondProblem(HttpStatusCode.BadRequest, "Request body is missing or not JSON")
        }
        exception<UnauthorizedException> { call, cause ->
            call.respondProblem(HttpStatusCode.Unauthorized, cause.message ?: "Unauthorized")
        }
        exception<ForbiddenException> { call, cause ->
            // Denials are part of the security audit trail: who tried what they may not do. The PATH
            // only, never the query string: it can carry search text (an email on the Users list),
            // filter values or a search text - the catch-all 500 line's rule.
            audit(
                "authz.denied",
                "method" to call.request.local.method.value,
                "path" to call.request.path(),
                "byUserId" to call.principal<JWTPrincipal>()?.payload?.getClaim("userId")?.asLong(),
                "detail" to cause.message,
            )
            call.respondProblem(HttpStatusCode.Forbidden, cause.message ?: "Forbidden")
        }
        exception<NotFoundException> { call, cause ->
            call.respondProblem(HttpStatusCode.NotFound, cause.message ?: "Resource not found")
        }
        exception<ConflictException> { call, cause ->
            call.respondProblem(HttpStatusCode.Conflict, cause.message ?: "Conflict", instance = cause.instance)
        }
        exception<TypedConflictException> { call, cause ->
            call.respondProblem(HttpStatusCode.Conflict, cause.message, instance = cause.instance, type = cause.problemType)
        }
        exception<DatabaseBusyException> { call, cause ->
            call.respondProblem(HttpStatusCode.Conflict, cause.message, type = cause.problemType, databases = cause.databases)
        }
        exception<PasswordNotSetException> { call, cause ->
            call.respondProblem(
                HttpStatusCode.Conflict,
                cause.message,
                type = "urn:hypatia:password-not-set",
            )
        }
        // Non-unique DB failures fall through to a 500 problem (logged) instead of rethrowing,
        // which would escape StatusPages and yield a bodiless default 500.
        exception<ExposedSQLException> { call, cause ->
            call.respondDbFailure(cause)
        }
        exception<R2dbcException> { call, cause ->
            call.respondDbFailure(cause)
        }
        exception<Throwable> { call, cause ->
            // First: a connection that is gone cannot be answered, whatever else the exception says (clientHasLeft).
            if (call.clientHasLeft(cause)) {
                call.logClientLeft(cause)
                return@exception
            }
            // The decoded-size cap (Compression's maxDecodedContentLength) closes the body channel with the PayloadTooLargeException; a
            // reader that was awaiting content (infra/validation/JsonShapeLimit.kt) sees it as the channel's own
            // ClosedByteChannelException, not wrapped by ContentNegotiation: still the 413.
            if (cause.anyInChain { it is PayloadTooLargeException }) {
                call.respondProblem(HttpStatusCode.PayloadTooLarge, "Request body exceeds the size limit")
            } else if (cause.anyInChain { it is ClosedByteChannelException } && !cause.anyInChain { it is ClosedWriteChannelException }) {
                // A REQUEST body channel that closed under its reader (an aborted upload, a broken Content-Encoding stream): the
                // client's doing, never a 500 with an ERROR stack. A response-side ClosedWriteChannelException stays on the
                // catch-all's logged path below, unless the browser is gone (clientHasLeft, above).
                call.respondProblem(HttpStatusCode.BadRequest, BODY_UNREADABLE)
            } else {
                call.respondInternalError(cause)
            }
        }
    }
    // The negative-id rejection (MT-005) runs before routing, so no handler ever sees the
    // silently wrapped value; StatusPages above turns the throw into the problem body.
    intercept(ApplicationCallPipeline.Plugins) {
        if (call.hasNegativeIdSegment()) {
            throw BadRequestException("Path id must be a non-negative integer")
        }
    }
}
