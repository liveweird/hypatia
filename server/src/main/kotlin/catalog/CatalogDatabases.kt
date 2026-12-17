package ch.nokillswit.catalog

import ch.nokillswit.connectors.isHostSyntax
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.validation.requireNoDuplicates
import ch.nokillswit.infra.validation.sanitizeSingleLine
import ch.nokillswit.sync.SyncRunResponse
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

private const val MAX_NAME_LENGTH = 100
private const val MAX_CONNECTION_FIELD_LENGTH = 255
private const val MAX_PASSWORD_LENGTH = 1_000
private const val MAX_SCHEMAS = 500
private const val MAX_SCHEMA_NAME_LENGTH = 500
private const val MAX_PORT = 65_535
private const val MAX_HOURS_BETWEEN_IMPORTS = 168

/** The engines with a connector (`connectors/`); the others are imported from a document. */
val CONNECTABLE_ENGINES: Set<DatabaseEngine> =
    setOf(DatabaseEngine.POSTGRESQL, DatabaseEngine.CLICKHOUSE, DatabaseEngine.MYSQL, DatabaseEngine.MARIADB)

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
    fun withoutConnection(): DatabaseResponse = copy(connection = null)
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
            // A word that means nothing is not kept.
            passwordToUnverifiedServer = passwordToUnverifiedServer && permissionMeansSomething(engine, tls),
        )
    },
)

/** Where the certificate is checked there is nothing to allow, and MySQL's driver hands the password over nowhere without TLS. */
private fun permissionMeansSomething(engine: DatabaseEngine, tls: TlsMode) =
    tls != TlsMode.VERIFIED && !(tls == TlsMode.DISABLED && engine in setOf(DatabaseEngine.MYSQL, DatabaseEngine.MARIADB))

/**
 * Whether [connection] is one a ClickHouse cannot have: it is given the password with every request, so it needs a checked
 * certificate or the administrator's word.
 */
internal fun DatabaseConnectionRequest.leavesClickHouseUnguarded() = tls != TlsMode.VERIFIED && !passwordToUnverifiedServer

internal fun clickHouseNeedsGuard(): Nothing = throw BadRequestException(
    "ClickHouse is given the password with every request: choose tls VERIFIED, or allow sending it to an unverified server",
)

/** [checkClickHouse] is false where the caller has the stored connection to compare with (an update, which may leave one as it is). */
fun validateDatabase(request: DatabaseRequest, checkClickHouse: Boolean = true) {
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
    if (request.engine == DatabaseEngine.CLICKHOUSE && ':' in connection.username) {
        throw BadRequestException("username must not contain a colon: HTTP Basic, which ClickHouse is read over, ends the name there")
    }
    if (checkClickHouse && request.engine == DatabaseEngine.CLICKHOUSE && connection.leavesClickHouseUnguarded()) clickHouseNeedsGuard()
    validatePassword(connection.password)
    if (connection.schemas.size > MAX_SCHEMAS) throw BadRequestException("schemas must contain at most $MAX_SCHEMAS names")
    connection.schemas.forEach { requireLength(it, "schemas", MAX_SCHEMA_NAME_LENGTH) }
    requireNoDuplicates(connection.schemas, "schemas must not repeat a name")
    connection.schedule?.let(::validateSchedule)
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
