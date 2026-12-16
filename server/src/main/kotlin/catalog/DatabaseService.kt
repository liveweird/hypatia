package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.FieldChange
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.encodeChanges
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.quantizedForInList
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.suggestions.closeSuggestionsOfDatabase
import ch.nokillswit.sync.latestRuns
import ch.nokillswit.sync.requireNoRunningSync
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import java.security.GeneralSecurityException
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val DatabaseServiceKey = AttributeKey<DatabaseService>("DatabaseService")

val DATABASE_SORT_FIELDS: Set<String> = setOf("id", "name", "engine")
private val SORT_EXPRESSIONS = mapOf("id" to "d.id", "name" to "LOWER(d.name)", "engine" to "d.engine")

/**
 * The catalogued databases and how to reach them. Each has a root asset of the same name, kept equal here and nowhere else. The
 * connection password is encrypted by [cipher] in this class and decrypted only into a [ConnectionTarget].
 */
class DatabaseService(private val database: R2dbcDatabase, private val cipher: FieldCipher) {
    private val events = EventLog(database, AssetEvents)

    suspend fun list(search: String?, engine: DatabaseEngine?, paging: PageRequest): DatabasePage = suspendTransaction(database) {
        fun where() = listOfNotNull(
            SqlText("NOT d.marked_as_deleted"),
            search?.let { SqlText().containsNormalized("d.name", it) },
            engine?.let { SqlText("d.engine = ").bind(it.name) },
        ).joined(" AND ")
        val total = SqlText("SELECT count(*) FROM databases d WHERE ").add(where()).long()
        val order = paging.sort.joinToString(", ") { SORT_EXPRESSIONS.getValue(it.name) + if (it.descending) " DESC" else " ASC" }
        val ids = SqlText("SELECT d.id FROM databases d WHERE ").add(where()).sql(" ORDER BY $order").page(paging).rows { it.id("id") }
        paging.toPage(load(ids), total)
    }

    suspend fun read(id: UInt): DatabaseResponse? = suspendTransaction(database) { load(listOf(id)).singleOrNull() }

    /** The active database named [name], ignoring case. */
    suspend fun findByName(name: String): DatabaseResponse? = suspendTransaction(database) {
        val ids = SqlText("SELECT id FROM databases WHERE NOT marked_as_deleted AND LOWER(name) = LOWER(").bind(name).sql(")")
        load(ids.rows { it.id("id") })
            .singleOrNull()
    }

    private suspend fun load(ids: List<UInt>): List<DatabaseResponse> {
        if (ids.isEmpty()) return emptyList()
        val rows = Databases.selectAll()
            .where { (Databases.id inList ids.quantizedForInList()) and (Databases.markedAsDeleted eq false) }
            .toList()
            .associateBy { it[Databases.id].value }
        val assets = SqlText("SELECT id, database_id FROM assets WHERE kind = 'DATABASE' AND database_id = ").bindAnyId(ids)
            .rows { it.id("database_id") to it.id("id") }.toMap()
        val counts = assetCounts(ids)
        val runs = latestRuns(ids)
        val people = administrators(rows.values.mapNotNull { it[Databases.importSetBy]?.value })
        return ids.mapNotNull(rows::get).map { row ->
            val id = row[Databases.id].value
            DatabaseResponse(
                id = id,
                assetId = assets.getValue(id),
                name = row[Databases.name],
                engine = row[Databases.engine],
                createdAt = row[Databases.createdAt],
                counts = counts[id] ?: AssetCounts(),
                hasConnection = row[Databases.host] != null,
                connection = row.connection(people),
                lastSync = runs[id],
            )
        }
    }

    /** The names of those of [users] who are administrators still. */
    private suspend fun administrators(users: List<UInt>): Map<UInt, String> =
        if (users.isEmpty()) emptyMap()
        else SqlText("SELECT id, name FROM users WHERE role = 'ADMIN' AND NOT marked_as_deleted AND id = ").bindAnyId(users)
            .rows { it.id("id") to it.text("name") }.toMap()

    suspend fun create(request: DatabaseRequest, createdBy: UInt): UInt {
        validateDatabase(request)
        if (request.connection != null && request.connection.password == null) throw BadRequestException("password is required")
        val now = System.currentTimeMillis()
        return suspendTransaction(database) {
            val id = Databases.insert {
                it[name] = request.name
                it[engine] = request.engine
                it[Databases.createdBy] = createdBy
                it[createdAt] = now
                it.connection(request.connection, request.connection?.run { encrypted(checkNotNull(password)) })
                it.schedule(request.connection?.schedule, createdBy, now)
            }[Databases.id].value
            Assets.insert {
                it[kind] = AssetKind.DATABASE
                it[databaseId] = id
                it[name] = request.name
                it[state] = AssetState.ACTIVE
                it[stateChangedAt] = now
                it[createdAt] = now
            }
            id
        }
    }

    /** Replaces name and connection; `0` when there is no such database, `409` when it is led elsewhere while an import runs. */
    suspend fun update(id: UInt, request: DatabaseRequest, actingUserId: UInt): Int {
        validateDatabase(request)
        return suspendTransaction(database) {
            val stored = lock(id) ?: return@suspendTransaction 0
            if (stored[Databases.engine] != request.engine) throw BadRequestException("The engine of a database cannot change")
            val passwordEnc = request.connection?.let { passwordFor(it, stored) }
            val scheduledBy = administrators(listOfNotNull(stored[Databases.importSetBy]?.value)).keys.singleOrNull()
            Databases.update({ Databases.id eq id }) {
                it[name] = request.name
                it.connection(request.connection, passwordEnc)
                val schedule = request.connection?.schedule
                // Whoever saves the form for another reason takes the schedule over only from somebody who is gone.
                if (schedule != stored.schedule() || scheduledBy == null) {
                    it.schedule(schedule, actingUserId, System.currentTimeMillis(), stored)
                }
            }
            if (request.connection?.leadsElsewhere(stored) == true) {
                // What an import is reading from the old place right now would come back with the old numbers.
                requireNoRunningSync(id)
                forgetIdentities(id)
            }
            if (stored[Databases.name] != request.name) rename(id, stored[Databases.name], request.name, actingUserId)
            1
        }
    }

    /**
     * A stored password is only ever sent to the server and account it was entered for, and never with less protection: whoever
     * can edit a connection could otherwise point it at a server of their own, or listen on the way, and read the password there.
     */
    private fun passwordFor(wanted: DatabaseConnectionRequest, stored: ResultRow): String {
        wanted.password?.let { return wanted.encrypted(it) }
        val same = stored[Databases.host] == wanted.host && stored[Databases.port] == wanted.port &&
            stored[Databases.username] == wanted.username && stored[Databases.tls].let { it == null || wanted.tls >= it }
        return stored[Databases.passwordEnc]?.takeIf { same }
            ?: throw BadRequestException("password is required when the host, the port or the username changes, or TLS is weakened")
    }

    private fun DatabaseConnectionRequest.encrypted(password: String) = cipher.encrypt(password, account(host, port, username))

    private fun DatabaseConnectionRequest.leadsElsewhere(stored: ResultRow) =
        stored[Databases.host] != host || stored[Databases.port] != port || stored[Databases.databaseName] != databaseName

    /** The engine's numbers mean nothing on another server, where they would match the wrong tables and columns: names decide there. */
    private suspend fun forgetIdentities(id: UInt) {
        SqlText("UPDATE assets SET external_id = NULL WHERE external_id IS NOT NULL AND database_id = ").bind(id).execute()
    }

    private suspend fun rename(id: UInt, from: String, to: String, actingUserId: UInt) {
        Assets.update({ (Assets.databaseId eq id) and (Assets.kind eq AssetKind.DATABASE) }) { it[name] = to }
        val assetId = SqlText("SELECT id FROM assets WHERE kind = 'DATABASE' AND database_id = ").bind(id).rows { it.id("id") }.single()
        val params = encodeChanges(listOf(FieldChange("name", from, to))) - "changed"
        events.createInTransaction(assetId, actingUserId, AssetEventType.RENAMED.name, params)
    }

    /** Takes the database and everything under it out of the catalog, forgetting the connection and its password; `0` = not found. */
    suspend fun delete(id: UInt, actingUserId: UInt): Int = suspendTransaction(database) {
        lock(id) ?: return@suspendTransaction 0
        requireNoRunningSync(id)
        removeLinksOfDatabase(id, actingUserId)
        // After removeLinksOfDatabase: its advisory lock is what serialises two deletes that name one cross-database suggestion row.
        closeSuggestionsOfDatabase(id, actingUserId)
        SqlText("UPDATE assets SET state = 'DELETED', state_changed_at = ").bind(System.currentTimeMillis())
            .sql(" WHERE database_id = ").bind(id).execute()
        Databases.update({ Databases.id eq id }) {
            it[markedAsDeleted] = true
            it.connection(null, null)
            it.schedule(null, actingUserId, now = 0)
        }
    }

    private suspend fun lock(id: UInt): ResultRow? {
        SqlText("SELECT id FROM databases WHERE NOT marked_as_deleted AND id = ").bind(id).sql(" FOR UPDATE")
            .rows { it.id("id") }.singleOrNull() ?: return null
        return Databases.selectAll().where { Databases.id eq id }.singleOrNull()
    }

    /** How to connect to the database, null when there is none; `409` without a connection or a password that can still be read. */
    suspend fun connectionTarget(id: UInt): Pair<DatabaseEngine, ConnectionTarget>? = suspendTransaction(database) {
        val row = Databases.selectAll().where { (Databases.id eq id) and (Databases.markedAsDeleted eq false) }.singleOrNull()
            ?: return@suspendTransaction null
        val connection = row.connection(emptyMap()) ?: throw ConflictException("The database has no connection")
        row[Databases.engine] to ConnectionTarget(
            host = connection.host,
            port = connection.port,
            databaseName = connection.databaseName,
            username = connection.username,
            password = row.password() ?: throw ConflictException("The stored password can no longer be read: enter it again"),
            tls = connection.tls,
            schemas = connection.schemas,
        )
    }

    /**
     * Takes the import that has been due the longest at [now]. Until it is settled it stays due again at [retryAt], so one that is
     * cut off, by a crash for instance, is not lost. Missed times are not made up for, and the hour stays the one it was set at. Two
     * instances never get the same import.
     */
    internal suspend fun takeDueImport(now: Long, retryAt: Long): DueImport? = suspendTransaction(database) {
        SqlText("UPDATE databases SET import_retry_at = ").bind(retryAt).sql(", next_import_at = CASE WHEN next_import_at > ").bind(now)
            .sql(" THEN next_import_at ELSE next_import_at + import_every_hours * $HOUR * ((").bind(now)
            .sql(" - next_import_at) / (import_every_hours * $HOUR) + 1) END WHERE id = (SELECT id FROM databases")
            .sql(" WHERE NOT marked_as_deleted AND least(next_import_at, import_retry_at) <= ").bind(now)
            .sql(" ORDER BY least(next_import_at, import_retry_at) LIMIT 1 FOR UPDATE SKIP LOCKED)")
            .sql(" RETURNING id, name, import_set_by, import_mail AND NOT import_failure_mailed AS tell_failure, import_mail")
            .rows {
                DueImport(it.id("id"), it.text("name"), it.id("import_set_by"), it.bool("import_mail"), it.bool("tell_failure"))
            }.singleOrNull()
    }

    /** The import taken last has run, or has to be tried again at [retryAt]. */
    internal suspend fun settleImport(id: UInt, retryAt: Long? = null, failureMailed: Boolean = false) = suspendTransaction(database) {
        Databases.update({ (Databases.id eq id) and Databases.nextImportAt.isNotNull() }) {
            it[importRetryAt] = retryAt
            if (failureMailed) it[importFailureMailed] = true
        }
    }

    /** Null when neither key opens it, or when the server or account beside it was changed past this service. */
    private fun ResultRow.password(): String? = try {
        cipher.decrypt(checkNotNull(this[Databases.passwordEnc]), account())
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) { // not an envelope at all
        null
    }

    /**
     * Re-encrypts every stored password under the current key; run at boot while a previous key is configured. One that cannot be
     * read is left as it is and returned among the unreadable: somebody has to enter it again, which needs an app that starts.
     */
    suspend fun reencryptPasswords(): ReencryptedPasswords = suspendTransaction(database) {
        val stored = Databases.selectAll().where { Databases.passwordEnc.isNotNull() }.toList()
        val unreadable = ArrayList<UInt>()
        for (row in stored) {
            val id = row[Databases.id].value
            val password = row.password()
            if (password == null) {
                unreadable += id
                continue
            }
            Databases.update({ (Databases.id eq id) and (Databases.passwordEnc eq row[Databases.passwordEnc]) }) {
                it[passwordEnc] = cipher.encrypt(password, row.account())
            }
        }
        ReencryptedPasswords(stored.size - unreadable.size, unreadable)
    }
}

/** [unreadable] are the ids of the databases whose password has to be entered again. */
class ReencryptedPasswords(val count: Int, val unreadable: List<UInt>)

/** An import a schedule asks for, in the name of [setBy]. [tellFailure]: they want mail and do not know yet that it fails. */
internal class DueImport(val databaseId: UInt, val databaseName: String, val setBy: UInt, val mail: Boolean, val tellFailure: Boolean)

private const val HOUR = 3_600_000L

private fun ResultRow.schedule(): ImportScheduleRequest? =
    this[Databases.importEveryHours]?.let { ImportScheduleRequest(it, this[Databases.importMail]) }

/** The next import keeps its time unless the interval is another one than [before]. */
private fun UpdateBuilder<*>.schedule(schedule: ImportScheduleRequest?, setBy: UInt, now: Long, before: ResultRow? = null) {
    this[Databases.importEveryHours] = schedule?.everyHours
    this[Databases.importMail] = schedule?.mail ?: false
    this[Databases.importSetBy] = schedule?.let { setBy }
    this[Databases.importFailureMailed] = false
    if (schedule == null || schedule.everyHours != before?.get(Databases.importEveryHours)) {
        this[Databases.nextImportAt] = schedule?.let { now + it.everyHours * HOUR }
        this[Databases.importRetryAt] = null
    }
}

private fun ResultRow.account() = account(this[Databases.host], this[Databases.port], this[Databases.username])

/** What a stored password belongs to, and the only place its ciphertext opens ([FieldCipher]). */
private fun account(host: String?, port: Int?, username: String?) = "$host\n$port\n$username"

private fun UpdateBuilder<*>.connection(connection: DatabaseConnectionRequest?, passwordEnc: String?) {
    this[Databases.host] = connection?.host
    this[Databases.port] = connection?.port
    this[Databases.databaseName] = connection?.databaseName
    this[Databases.username] = connection?.username
    this[Databases.passwordEnc] = passwordEnc
    this[Databases.tls] = connection?.tls
    this[Databases.schemas] = Json.encodeToString(connection?.schemas.orEmpty())
}

private fun ResultRow.connection(people: Map<UInt, String>): DatabaseConnection? {
    val host = this[Databases.host] ?: return null
    return DatabaseConnection(
        host = host,
        port = checkNotNull(this[Databases.port]),
        databaseName = checkNotNull(this[Databases.databaseName]),
        username = checkNotNull(this[Databases.username]),
        hasPassword = this[Databases.passwordEnc] != null,
        tls = checkNotNull(this[Databases.tls]),
        schemas = Json.decodeFromString<List<String>>(this[Databases.schemas]),
        schedule = schedule()?.run {
            ImportScheduleResponse(
                everyHours, mail,
                setByName = people[this@connection[Databases.importSetBy]?.value],
                nextAt = checkNotNull(this@connection[Databases.nextImportAt]),
            )
        },
    )
}

/** The active schemas, tables and columns of each database. */
internal suspend fun assetCounts(databaseIds: List<UInt>): Map<UInt, AssetCounts> =
    SqlText("SELECT database_id, kind, count(*) AS number FROM assets WHERE state = 'ACTIVE' AND database_id = ").bindAnyId(databaseIds)
        .sql(" GROUP BY database_id, kind").rows { Triple(it.id("database_id"), AssetKind.valueOf(it.text("kind")), it.int("number")) }
        .groupBy { it.first }
        .mapValues { (_, rows) -> rows.map { countOf(it.second, it.third) }.fold(AssetCounts(), AssetCounts::plus) }

internal fun countOf(kind: AssetKind, number: Int = 1): AssetCounts = when (kind) {
    AssetKind.DATABASE -> AssetCounts()
    AssetKind.SCHEMA -> AssetCounts(schemas = number)
    AssetKind.TABLE -> AssetCounts(tables = number)
    AssetKind.COLUMN -> AssetCounts(columns = number)
}
