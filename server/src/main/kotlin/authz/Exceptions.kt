package ch.nokillswit.authz

class UnauthorizedException(message: String = "Authentication required") : RuntimeException(message)

/** `open` for `OutOfReachException`, which an agent is told and the audit trail records apart from a refused scope. */
open class ForbiddenException(message: String = "Forbidden") : RuntimeException(message)

/**
 * Addressed resource does not exist (or is soft-deleted / lives under a different parent path)
 * → 404 with the given detail. Routes throw it from read preambles and zero-row mutation
 * results instead of hand-rolling a respondProblem + return. `open` for `OutOfSightException`, which a client must not tell
 * from it.
 */
open class NotFoundException(message: String = "Resource not found") : RuntimeException(message)

/** The route 404 convention as a helper: a null read → `"<resource> not found"`. */
fun <T : Any> T?.orNotFound(resource: String): T = this ?: throw NotFoundException("$resource not found")

/** The zero-row-mutation half of the same convention. */
fun Int.orNotFound(resource: String): Int =
    if (this == 0) throw NotFoundException("$resource not found") else this

/**
 * Requested action conflicts with the resource's current state (e.g. an invalid status
 * transition, or the last-admin protections) → 409 with the given detail. `open` so a caller
 * needing STRUCTURED fields on top of the message
 * can subclass it: `plugins/ErrorHandling.kt`'s `exception<ConflictException>` handler matches by
 * supertype, so a subclass renders through the SAME 409 handler without a new registration.
 */
open class ConflictException(
    message: String = "Conflict",
    /** The URI of the record that is in the way, where the service knows it (API-ERR-007). */
    val instance: String? = null,
) : RuntimeException(message)

/**
 * A conflict a client must tell from the other `409`s of its route without reading prose: the problem `type` is [problemType], a
 * `urn:hypatia:...` the route's contract lists (`plugins/ErrorHandling.kt` renders it). A [ConflictException] subclass, so an
 * unregistered handler would still render a plain 409.
 */
open class TypedConflictException(message: String, val problemType: String, instance: String? = null) :
    ConflictException(message, instance)

/**
 * A change that gave up waiting for a database that an import, a deletion or another change holds, having changed nothing → typed
 * 409 (`urn:hypatia:database-busy`) whose body also names, in `databases`, the one it waited for, or for a change of a key's access
 * those still held, none when they were free again.
 */
class DatabaseBusyException(message: String, val databases: List<String>) : TypedConflictException(message, "urn:hypatia:database-busy")

/**
 * A passwordless account (SSO-only) asked to change its own password, which presupposes a
 * current one → typed 409 (`urn:hypatia:password-not-set`, `plugins/ErrorHandling.kt`). A
 * [ConflictException] subclass, so an unregistered handler would still render a plain 409.
 */
class PasswordNotSetException : ConflictException("This account has no password set")

/**
 * Caller-specific throttling (e.g. the per-account login lockout) → 429 with the given detail.
 * Distinct from the per-IP RateLimit plugin's bodiless 429, which the StatusPages
 * `status(TooManyRequests)` handler completes with a generic problem body.
 */
class TooManyRequestsException(
    message: String = "Too many requests",
    /** When set, the `429` carries `Retry-After` with these whole seconds. */
    val retryAfterSeconds: Int? = null,
) : RuntimeException(message)
