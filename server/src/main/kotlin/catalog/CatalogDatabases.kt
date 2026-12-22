package ch.nokillswit.catalog

import ch.nokillswit.connectors.CertificatesRefused
import ch.nokillswit.connectors.RedisScan
import ch.nokillswit.connectors.isAuthority
import ch.nokillswit.connectors.isHostSyntax
import ch.nokillswit.connectors.isSelfSigned
import ch.nokillswit.connectors.names
import ch.nokillswit.connectors.readCertificates
import ch.nokillswit.connectors.sha256
import ch.nokillswit.connectors.writeCertificates
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.validation.requireNoDuplicates
import ch.nokillswit.infra.validation.sanitizeSingleLine
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.forReader
import io.ktor.server.plugins.BadRequestException
import java.security.cert.X509Certificate
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("ch.nokillswit.catalog.CatalogDatabases")

private const val MAX_NAME_LENGTH = 100
private const val MAX_CONNECTION_FIELD_LENGTH = 255
private const val MAX_PASSWORD_LENGTH = 1_000
private const val MAX_SCHEMAS = 500
private const val MAX_SCHEMA_NAME_LENGTH = 500
private const val MAX_PORT = 65_535
private const val MAX_HOURS_BETWEEN_IMPORTS = 168
private const val MAX_DISTINGUISHED_NAME = 500

/** The engines with a connector (`connectors/`); the others are imported from a document. */
val CONNECTABLE_ENGINES: Set<DatabaseEngine> =
    setOf(DatabaseEngine.POSTGRESQL, DatabaseEngine.CLICKHOUSE, DatabaseEngine.MYSQL, DatabaseEngine.MARIADB, DatabaseEngine.REDIS)

/** The engines that are given the password as it is with every connection (HTTP Basic, AUTH), whatever they are asked for. */
private val PASSWORD_AS_IT_IS = setOf(DatabaseEngine.CLICKHOUSE, DatabaseEngine.REDIS)

/**
 * An import every [everyHours] from [nextAt] (epoch milliseconds; absent: one interval from now for a new schedule or a new
 * interval, else the schedule keeps its times), counted on the wall clock of [timeZone] (an IANA name; absent: the schedule's own,
 * UTC for a new one). With [mail], whoever set it hears of changes and of failures. See [plannedImportTimes] for what counts as a change.
 */
@Serializable
data class ImportScheduleRequest(
    val everyHours: Int,
    val mail: Boolean = false,
    val nextAt: Long? = null,
    val timeZone: String? = null,
)

/** [setByName] is null when that account is gone or no longer an administrator's: nobody gets mail then. */
@Serializable
data class ImportScheduleResponse(
    val everyHours: Int,
    val mail: Boolean,
    val setByName: String?,
    val nextAt: Long,
    val timeZone: String,
)

@Serializable
data class DatabaseConnectionRequest(
    val host: String,
    val port: Int,
    val databaseName: String,
    val username: String,
    val password: String? = null,
    val tls: TlsMode,
    val schemas: List<String> = emptyList(),
    val schedule: ImportScheduleRequest? = null,
    /**
     * An administrator's word that the password may go to a server whose certificate is not checked. Stored as false where it means
     * nothing: with `VERIFIED`, and without TLS for MySQL and MariaDB (their driver hands nothing over there).
     */
    val passwordToUnverifiedServer: Boolean = false,
    /**
     * Certificates, as PEM, that vouch for the server of this connection and no other do: the server's own or its authority's. Made
     * canonical by [sanitized] and stored as none unless `tls` is `VERIFIED`. Public data, but never echoed back in a refusal.
     */
    val trustedCertificates: String? = null,
    /** Redis only: the most keys one import scans (absent: 100,000), and the most seconds it scans for (absent: 60). */
    val scanMaxKeys: Int? = null,
    val scanMaxSeconds: Int? = null,
    /**
     * Redis only: the server has no password to give (no `requirepass`, no password for the ACL user), which is said, and never taken
     * from a password that was left out. Nothing secret is sent then, so `passwordToUnverifiedServer` means nothing and is stored as
     * off. On an update it also removes a password that was stored.
     */
    val noPassword: Boolean = false,
) {
    // The generated toString would print the password into whatever logs the request.
    override fun toString(): String = "DatabaseConnectionRequest(***)"
}

@Serializable
data class DatabaseRequest(val name: String, val engine: DatabaseEngine, val connection: DatabaseConnectionRequest? = null)

@Serializable
data class DatabaseConnection(
    val host: String,
    val port: Int,
    val databaseName: String,
    val username: String,
    val hasPassword: Boolean,
    val tls: TlsMode,
    val schemas: List<String>,
    val schedule: ImportScheduleResponse?,
    val passwordToUnverifiedServer: Boolean,
    val trustedCertificates: List<TrustedCertificate>,
    /** A password is stored, but it can no longer be opened: it has to be entered again. Only an administrator is shown the connection. */
    val passwordUnreadable: Boolean,
    /**
     * With `VERIFIED`, the stored certificates are text that no longer parses (they show as none, and a connection that is meant to
     * have trust of its own must not be taken for one that has not). They have to be entered again.
     */
    val trustedCertificatesUnreadable: Boolean,
    /** Redis only: what was set, null where none was (the default then holds: 100,000 keys, 60 seconds); null for every other engine. */
    val scanMaxKeys: Int?,
    val scanMaxSeconds: Int?,
)

/**
 * A trusted certificate that runs out within this is marked on the list of databases and written about, once, to whoever scheduled the
 * imports. The page of a database marks the same (`EXPIRES_SOON_MILLIS` in `web/src/utils/certificateExpiry.ts`).
 */
const val CERTIFICATE_WARNING_MILLIS = 30L * 24 * 60 * 60 * 1000

/** A certificate stored with a connection, as shown to an administrator. [pem] is what is sent back to keep it. */
@Serializable
data class TrustedCertificate(
    val pem: String,
    val subject: String,
    val issuer: String,
    val notBefore: Long,
    val notAfter: Long,
    val sha256: String,
    val authority: Boolean,
    val selfSigned: Boolean,
    val names: List<String>,
)

@Serializable
data class AssetCounts(val schemas: Int = 0, val tables: Int = 0, val columns: Int = 0) {
    operator fun plus(other: AssetCounts) =
        AssetCounts(schemas + other.schemas, tables + other.tables, columns + other.columns)
}

@Serializable
data class DatabaseResponse(
    val id: UInt,
    val assetId: UInt,
    val name: String,
    val engine: DatabaseEngine,
    val createdAt: Long,
    val counts: AssetCounts,
    val hasConnection: Boolean,
    val connection: DatabaseConnection?,
    val lastSync: SyncRunResponse?,
) {
    /** The response for a caller who may not see where the database lives. */
    fun withoutConnection(): DatabaseResponse = copy(connection = null, lastSync = lastSync?.forReader(administrator = false))
}

typealias DatabasePage = PageResponse<DatabaseResponse>

fun DatabaseRequest.sanitized(): DatabaseRequest = copy(
    name = sanitizeSingleLine(name, "name"),
    connection = connection?.run {
        copy(
            host = host.trim().removeSurrounding("[", "]"),
            databaseName = sanitizeSingleLine(databaseName, "databaseName"),
            username = sanitizeSingleLine(username, "username"),
            password = password?.takeIf { it.isNotEmpty() },
            schemas = schemas.map { sanitizeSingleLine(it, "schemas") },
            // A word that means nothing is not kept: where the certificate is checked, and where there is no password to hand over.
            passwordToUnverifiedServer = passwordToUnverifiedServer && !noPassword && permissionMeansSomething(engine, tls),
            trustedCertificates = trustedCertificatesToKeep(trustedCertificates, tls),
        )
    },
)

/**
 * The certificates pasted as the one text Hypatia keeps. Anything but certificates is a `400` whatever the TLS mode, and says only
 * that (what was pasted is never echoed, a private key above all). Kept only where the certificate is checked; elsewhere there is
 * nothing for them to vouch for. What is kept is read back before it is accepted, whatever [readCertificates] let through: text that
 * would not come back as the same certificates, in the same order, is a `400` as well, not a connection that is saved and then never
 * used. (The order is kept: the same certificates in another order are another text, and the same trust.)
 */
@Suppress("SwallowedException") // on purpose: see below
internal fun trustedCertificatesToKeep(text: String?, tls: TlsMode): String? {
    val certificates = try {
        readCertificates(text.orEmpty())
    } catch (refused: CertificatesRefused) {
        // Not the cause: a refusal carries a fixed text of ours, and nothing of what was pasted may travel with it.
        throw BadRequestException(refused.problem.text)
    }
    if (tls != TlsMode.VERIFIED) return null
    val canonical = writeCertificates(certificates)
    if (canonical != null && trustedFingerprints(canonical) != certificates.map { it.sha256() }) {
        throw BadRequestException(CERTIFICATES_NOT_STORABLE)
    }
    return canonical
}

/** Fixed, like the texts of [CertificatesProblem]: it is the stored form that is too long, and nothing of what was pasted is in it. */
internal const val CERTIFICATES_NOT_STORABLE =
    "trustedCertificates cannot be kept as they are: use fewer or smaller certificates"

/**
 * The SHA-256 fingerprints of the certificates in [stored], in order, none for no text; null where it is text that no longer parses.
 * What is stored is written by [writeCertificates], so only somebody who is not this program can make it not parse.
 */
internal fun trustedFingerprints(stored: String?): List<String>? =
    if (stored.isNullOrBlank()) emptyList() else parseStoredCertificates(stored)?.map { it.sha256() }

/** The certificates in [stored], which has to be text of ours: null where it no longer parses. */
internal fun parseStoredCertificates(stored: String): List<X509Certificate>? = try {
    readCertificates(stored)
} catch (_: CertificatesRefused) {
    null
}

/**
 * The certificates in [stored] as an administrator is shown them: none for no text, for text that no longer parses, and when one of
 * them cannot be shown. Whatever goes wrong with a stored certificate is never a failed read, nor a failed answer to a write that
 * has been committed: using the connection says what is wrong with it.
 */
// The boundary of a display: a certificate that somebody else wrote into the column must not turn a read into a 500.
@Suppress("TooGenericExceptionCaught", "SwallowedException")
internal fun shownCertificates(
    stored: String?,
    show: (X509Certificate) -> TrustedCertificate = X509Certificate::toTrustedCertificate,
): List<TrustedCertificate> {
    if (stored.isNullOrBlank()) return emptyList()
    return try {
        parseStoredCertificates(stored)?.map(show).orEmpty()
    } catch (e: Exception) {
        logger.warn("A stored trusted certificate cannot be shown: {}", e.javaClass.name)
        emptyList()
    }
}

/** [this] as an administrator is shown it. */
internal fun X509Certificate.toTrustedCertificate() = TrustedCertificate(
    pem = checkNotNull(writeCertificates(listOf(this))),
    subject = subjectX500Principal.name.take(MAX_DISTINGUISHED_NAME),
    issuer = issuerX500Principal.name.take(MAX_DISTINGUISHED_NAME),
    notBefore = notBefore.time,
    notAfter = notAfter.time,
    sha256 = sha256(),
    authority = isAuthority(),
    selfSigned = isSelfSigned(),
    names = names(),
)

/** Where the certificate is checked there is nothing to allow, and MySQL's driver hands the password over nowhere without TLS. */
private fun permissionMeansSomething(engine: DatabaseEngine, tls: TlsMode) =
    tls != TlsMode.VERIFIED && !(tls == TlsMode.DISABLED && engine in setOf(DatabaseEngine.MYSQL, DatabaseEngine.MARIADB))

/**
 * Whether [engine] is given the password as it is, which ClickHouse is with every request and Redis with `AUTH`, and [this] connection
 * would send it to a server nobody vouched for without the administrator's word.
 */
internal fun DatabaseConnectionRequest.leavesPasswordUnguarded(engine: DatabaseEngine) =
    engine in PASSWORD_AS_IT_IS && !noPassword && tls != TlsMode.VERIFIED && !passwordToUnverifiedServer

internal fun passwordNeedsGuard(engine: DatabaseEngine): Nothing = throw PasswordNeedsGuard(engine)

/**
 * A password that would be sent as it is to a server nobody vouched for. Its own class so that an update, which has a stored
 * password the request would send there, can be audited (`database.password_not_kept`, reason `unguarded`).
 */
class PasswordNeedsGuard(engine: DatabaseEngine) : BadRequestException(
    if (engine == DatabaseEngine.REDIS) {
        "Redis is given the password as it is, by AUTH: choose tls VERIFIED, or allow sending it to an unverified server"
    } else {
        "ClickHouse is given the password with every request: choose tls VERIFIED, or allow sending it to an unverified server"
    },
)

/** [checkGuard] is false where the caller has the stored connection to compare with (an update, which may leave one as it is). */
fun validateDatabase(request: DatabaseRequest, checkGuard: Boolean = true) {
    requireLength(request.name, "name", MAX_NAME_LENGTH)
    val connection = request.connection ?: return
    if (request.engine !in CONNECTABLE_ENGINES) {
        throw BadRequestException("A ${request.engine} database has no connection: import its schema from a document")
    }
    requireLength(connection.host, "host", MAX_CONNECTION_FIELD_LENGTH)
    if (!isHostSyntax(connection.host)) throw BadRequestException("host must be a host name or an IP address")
    if (connection.port !in 1..MAX_PORT) throw BadRequestException("port must be between 1 and $MAX_PORT")
    requireLength(connection.databaseName, "databaseName", MAX_CONNECTION_FIELD_LENGTH)
    requireLength(connection.username, "username", MAX_CONNECTION_FIELD_LENGTH)
    if (request.engine == DatabaseEngine.REDIS) validateRedisNames(connection)
    validateNoPassword(request.engine, connection)
    if (request.engine == DatabaseEngine.CLICKHOUSE && ':' in connection.username) {
        throw BadRequestException("username must not contain a colon: HTTP Basic, which ClickHouse is read over, ends the name there")
    }
    if (checkGuard && connection.leavesPasswordUnguarded(request.engine)) passwordNeedsGuard(request.engine)
    validateScanLimits(request.engine, connection)
    validatePassword(connection.password)
    if (connection.schemas.size > MAX_SCHEMAS) throw BadRequestException("schemas must contain at most $MAX_SCHEMAS names")
    connection.schemas.forEach { requireLength(it, "schemas", MAX_SCHEMA_NAME_LENGTH) }
    requireNoDuplicates(connection.schemas, "schemas must not repeat a name")
    connection.schedule?.let(::validateSchedule)
}

private val REDIS_SCHEMA = Regex("db(0|[1-9][0-9]{0,4})")

/** A Redis has no database name to give (its logical databases are chosen in `schemas`) and its schemas are `db` and an index. */
private fun validateRedisNames(connection: DatabaseConnectionRequest) {
    if (connection.databaseName != "0") {
        throw BadRequestException("databaseName must be 0 for Redis: choose its logical databases in schemas, as db0, db1, ...")
    }
    if (!connection.schemas.all { REDIS_SCHEMA.matches(it) }) {
        throw BadRequestException("schemas of a Redis must be db and a number, such as db0")
    }
}

/** Said, not guessed: `noPassword` is for a Redis, and a password sent with it is a contradiction and not one to pick from. */
private fun validateNoPassword(engine: DatabaseEngine, connection: DatabaseConnectionRequest) {
    if (!connection.noPassword) return
    if (engine != DatabaseEngine.REDIS) throw BadRequestException("noPassword is for a Redis connection only")
    if (connection.password != null) throw BadRequestException("noPassword cannot be sent with a password")
}

private fun validateScanLimits(engine: DatabaseEngine, connection: DatabaseConnectionRequest) {
    if (engine != DatabaseEngine.REDIS) {
        if (connection.scanMaxKeys != null || connection.scanMaxSeconds != null) {
            throw BadRequestException("scanMaxKeys and scanMaxSeconds are for a Redis connection only")
        }
        return
    }
    connection.scanMaxKeys?.let {
        if (it !in 1..RedisScan.MAX_KEYS) throw BadRequestException("scanMaxKeys must be between 1 and ${RedisScan.MAX_KEYS}")
    }
    connection.scanMaxSeconds?.let {
        if (it !in 1..RedisScan.MAX_SECONDS) throw BadRequestException("scanMaxSeconds must be between 1 and ${RedisScan.MAX_SECONDS}")
    }
}

private fun validateSchedule(schedule: ImportScheduleRequest) {
    if (schedule.everyHours !in 1..MAX_HOURS_BETWEEN_IMPORTS) {
        throw BadRequestException("schedule.everyHours must be between 1 and $MAX_HOURS_BETWEEN_IMPORTS")
    }
    schedule.timeZone?.let(::requireImportZoneLength)
    schedule.nextAt?.let { requireImportStart(it, System.currentTimeMillis()) }
}

private fun validatePassword(password: String?) {
    if (password == null) return
    if (password.length > MAX_PASSWORD_LENGTH) throw BadRequestException("password must be at most $MAX_PASSWORD_LENGTH characters")
    // No client could type one, so it is a slip of the clipboard, and better refused here than by the server later.
    if (password.any { it.isISOControl() }) throw BadRequestException("password must not contain control characters")
}

private fun requireLength(value: String, field: String, limit: Int) {
    if (value.isBlank() || value.length > limit) throw BadRequestException("$field must be between 1 and $limit characters")
}
