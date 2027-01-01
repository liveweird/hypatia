package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.RedisScan
import ch.nokillswit.connectors.RedisSettings
import ch.nokillswit.connectors.sha256
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.FieldChange
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.encodeChanges
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.isReadable
import ch.nokillswit.infra.db.joined
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.quantizedForInList
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.integration.JoinedLists
import ch.nokillswit.integration.joinNewDatabaseToKey
import ch.nokillswit.integration.removeKeyReachOfDatabase
import ch.nokillswit.suggestions.closeSuggestionsOfDatabase
import ch.nokillswit.sync.SyncRunResponse
import ch.nokillswit.sync.latestRuns
import ch.nokillswit.sync.requireNoRunningSync
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import java.security.GeneralSecurityException
import java.security.cert.X509Certificate
import java.time.ZoneId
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
import org.slf4j.LoggerFactory

val DatabaseServiceKey = AttributeKey<DatabaseService>("DatabaseService")

/** The condition of [DatabaseService.list] over `databases d`. */
internal fun listedDatabases(search: String?, engine: DatabaseEngine?, reach: Reach): SqlText = listOfNotNull(
    SqlText("NOT d.marked_as_deleted AND ${soundDatabase("d")}"),
    search?.let { SqlText().containsNormalized("d.name", it) },
    engine?.let { SqlText("d.engine = ").bind(it.name) },
    reach.seen("d.id"),
).joined(" AND ")

/** The statement of [DatabaseService.findByName]. */
internal fun databaseNamed(name: String, reach: Reach): SqlText {
    val statement = SqlText("SELECT d.id FROM databases d WHERE NOT d.marked_as_deleted AND ${soundDatabase("d")}")
        .sql(" AND LOWER(d.name) = LOWER(").bind(name).sql(")")
    reach.seen("d.id")?.let { statement.sql(" AND ").add(it) }
    return statement
}

val DATABASE_SORT_FIELDS: Set<String> = setOf("id", "name", "engine")
private val SORT_EXPRESSIONS = mapOf("id" to "d.id", "name" to "LOWER(d.name)", "engine" to "d.engine")

/** A database just made: its id and, when it was made for a key, which of the key's chosen lists it joined; null for a person. */
class CreatedDatabase(val id: UInt, val joined: JoinedLists?)

/**
 * The catalogued databases and how to reach them. Each has a root asset of the same name, kept equal here and nowhere else. The
 * connection password is encrypted by [cipher] in this class and decrypted only into a [ConnectionTarget].
 */
class DatabaseService(private val database: R2dbcDatabase, private val cipher: FieldCipher) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val events = EventLog(database, AssetEvents)

    /**
     * The databases [reach] sees. [asAdministrator]: what an administrator is shown of each connection beyond what it is: whom it
     * trusts, and whether what is stored with it can still be used. Everybody else, and everything inside the server, has none of it
     * built.
     */
    suspend fun list(
        search: String?,
        engine: DatabaseEngine?,
        paging: PageRequest,
        reach: Reach,
        asAdministrator: Boolean = false,
    ): DatabasePage {
        val (loaded, total) = suspendTransaction(database) {
            noticeDamagedDatabases()
            fun where() = listedDatabases(search, engine, reach)
            val total = SqlText("SELECT count(*) FROM databases d WHERE ").add(where()).long()
            val order = paging.sort.joinToString(", ") { SORT_EXPRESSIONS.getValue(it.name) + if (it.descending) " DESC" else " ASC" }
            val ids = SqlText("SELECT d.id FROM databases d WHERE ").add(where()).sql(" ORDER BY $order").page(paging).rows { it.id("id") }
            load(ids) to total
        }
        return paging.toPage(loaded.responses(asAdministrator), total)
    }

    /** See [list] for [asAdministrator]. */
    suspend fun read(id: UInt, asAdministrator: Boolean = false): DatabaseResponse? = suspendTransaction(database) {
        noticeDamagedDatabases()
        load(SqlText("SELECT d.id FROM databases d WHERE ${soundDatabase("d")} AND d.id = ").bind(id).rows { it.id("id") })
    }.responses(asAdministrator).singleOrNull()

    /**
     * The active database named [name], ignoring case, if [reach] sees it; null when no database has the name. One that has it and
     * is not seen is an [OutOfSightException], for the audit trail only: whoever asked is answered as for null. As for a path
     * (`AssetService.resolve`), a hidden name and an unused one take the same two lookups.
     */
    suspend fun findByName(name: String, reach: Reach): DatabaseResponse? = suspendTransaction(database) {
        val seen = databaseNamed(name, reach).rows { it.id("id") }
        if (seen.isEmpty() && !reach.seesEverything) {
            databaseNamed(name, Reach.EVERYTHING).rows { it.id("id") }.firstOrNull()
                ?.let { throw OutOfSightException("Database not found", it) }
        }
        load(seen)
    }.responses(asAdministrator = false).singleOrNull()

    /**
     * What [load] read, kept so that what is only worked out from it (the certificates, whether the password opens) is done after
     * the transaction has ended.
     */
    private class Loaded(
        val ids: List<UInt>,
        val rows: Map<UInt, ResultRow>,
        val assets: Map<UInt, UInt>,
        val counts: Map<UInt, AssetCounts>,
        val runs: Map<UInt, SyncRunResponse>,
        val people: Map<UInt, String>,
    )

    /**
     * A row whose engine or TLS mode is none of ours (written past this service) cannot be told as a database at all, and is left out
     * of every list and read (`DamagedDatabases.kt`: the statements that find the rows ask [soundDatabase], so that the total counts
     * what is listed). This is what is left of it for a row damaged between that statement and this read: it is left out too, and the
     * log names it, because only SQL repairs it; using one is a `409`, as for any password that cannot be read.
     */
    private fun Loaded.responses(asAdministrator: Boolean): List<DatabaseResponse> = ids.mapNotNull(rows::get).mapNotNull { row ->
        val of = StoredRow("Database", row[Databases.id].value)
        val readable = row.isReadable(Databases.engine, of, "engine", leftOut = true) &&
            row.isReadable(Databases.tls, of, "tls", leftOut = true)
        if (readable) shown(row, asAdministrator) else null
    }

    private fun Loaded.shown(row: ResultRow, asAdministrator: Boolean): DatabaseResponse {
        val id = row[Databases.id].value
        return DatabaseResponse(
            id = id,
            assetId = assets.getValue(id),
            name = row[Databases.name],
            engine = row[Databases.engine],
            createdAt = row[Databases.createdAt],
            counts = counts[id] ?: AssetCounts(),
            hasConnection = row[Databases.host] != null,
            connection = row.connection(people, row.shownTo(asAdministrator)),
            lastSync = runs[id],
        )
    }

    /** What an administrator is shown beside the connection; for everybody else nothing is worked out, and nothing says. */
    private fun ResultRow.shownTo(asAdministrator: Boolean): Shown {
        if (!asAdministrator) return Shown()
        val certificates = this[Databases.trustedCertificates]
        return Shown(
            certificates = shownCertificates(certificates),
            passwordUnreadable = host() && !passwordOpens(),
            certificatesUnreadable = this[Databases.tls] == TlsMode.VERIFIED && storedCertificates() == null,
            noPassword = sealedNoPassword(),
        )
    }

    private suspend fun load(ids: List<UInt>): Loaded {
        if (ids.isEmpty()) return Loaded(ids, emptyMap(), emptyMap(), emptyMap(), emptyMap(), emptyMap())
        val rows = Databases.selectAll()
            .where { (Databases.id inList ids.quantizedForInList()) and (Databases.markedAsDeleted eq false) }
            .toList()
            .associateBy { it[Databases.id].value }
        val assets = SqlText("SELECT id, database_id FROM assets WHERE kind = 'DATABASE' AND database_id = ").bindAnyId(ids)
            .rows { it.id("database_id") to it.id("id") }.toMap()
        val counts = assetCounts(ids)
        val runs = latestRuns(ids)
        val people = administrators(rows.values.mapNotNull { it[Databases.importSetBy]?.value })
        return Loaded(ids, rows, assets, counts, runs, people)
    }

    /** The names of those of [users] who are administrators still. */
    private suspend fun administrators(users: List<UInt>): Map<UInt, String> =
        if (users.isEmpty()) emptyMap()
        else SqlText("SELECT id, name FROM users WHERE role = 'ADMIN' AND NOT marked_as_deleted AND id = ").bindAnyId(users)
            .rows { it.id("id") to it.text("name") }.toMap()

    /**
     * Creates the database and its root asset. [forKey] is the integration client it is made for, null for a person: a key's chosen
     * lists take the new database in the same transaction ([joinNewDatabaseToKey]), so a key never makes one it cannot see, and a
     * full list makes none.
     */
    suspend fun create(request: DatabaseRequest, createdBy: UInt, forKey: UInt?): CreatedDatabase {
        validateDatabase(request)
        // A Redis without a password says so (`noPassword`); a password that was only left out is a forgotten field, and a `400`.
        if (request.connection != null && request.connection.password == null && !request.connection.noPassword) {
            throw BadRequestException("password is required")
        }
        val now = System.currentTimeMillis()
        return suspendTransaction(database) {
            val id = Databases.insert {
                it[name] = request.name
                it[engine] = request.engine
                it[Databases.createdBy] = createdBy
                it[createdAt] = now
                // No password is said by sealing the empty text like a password: a row with a host and no ciphertext is unreadable.
                it.connection(request.connection, request.connection?.run { encrypted(request.engine, password.orEmpty()) })
                val schedule = request.connection?.schedule
                it.schedule(schedule, createdBy, schedule?.let { wanted -> plannedImportTimes(wanted, null, now) })
            }[Databases.id].value
            Assets.insert {
                it[kind] = AssetKind.DATABASE
                it[databaseId] = id
                it[name] = request.name
                it[state] = AssetState.ACTIVE
                it[stateChangedAt] = now
                it[createdAt] = now
            }
            // The LAST statement: it holds the key's row, and with it the key's sign-in, until the commit.
            CreatedDatabase(id, forKey?.let { joinNewDatabaseToKey(it, id) })
        }
    }

    /** Replaces name and connection; `0` when there is no such database, `409` when it is led elsewhere while an import runs. */
    suspend fun update(id: UInt, request: DatabaseRequest, actingUserId: UInt): Int =
        if (replace(id, request, actingUserId) == null) 0 else 1

    /** As [update], and says what changed about how the password is protected; null when there is no such database. */
    suspend fun replace(id: UInt, request: DatabaseRequest, actingUserId: UInt): ProtectionChange? {
        validateDatabase(request, checkGuard = false)
        return suspendTransaction(database) {
            val stored = lock(id) ?: return@suspendTransaction null
            // Nothing is made of a row whose engine or TLS mode is none of ours; only SQL repairs it (`DamagedDatabases.kt`).
            val of = StoredRow("Database", id)
            val readable = stored.isReadable(Databases.engine, of, "engine", leftOut = true) &&
                stored.isReadable(Databases.tls, of, "tls", leftOut = true)
            if (!readable) throw ConflictException(DAMAGED_DATABASE)
            if (stored[Databases.engine] != request.engine) throw BadRequestException("The engine of a database cannot change")
            // A connection that ends without a password has none to hand over: the word is stored as off, whatever the request says.
            val endsWithout = request.connection?.let { it.noPassword || (it.password == null && stored.sealedNoPassword()) } == true
            val connection = request.connection?.let { if (endsWithout) it.copy(passwordToUnverifiedServer = false) else it }
            connection?.let { requirePasswordGuarded(request.engine, it, stored) }
            val passwordEnc = connection?.let { passwordFor(it, stored) }
            val scheduledBy = administrators(listOfNotNull(stored[Databases.importSetBy]?.value)).keys.singleOrNull()
            val schedule = connection?.schedule
            val times = schedule?.let { plannedImportTimes(it, stored.importTimes(), System.currentTimeMillis()) }
            val unreadable = stored.host() && !stored.passwordOpens()
            // Said by the administrator: a password that was there and the request takes away (never one that was left out).
            val removed = connection?.noPassword == true && stored[Databases.passwordEnc] != null && !stored.sealedNoPassword()
            val change = ProtectionChange.of(stored, connection, endsWithout, removed, storedPasswordUnreadable = unreadable)
            Databases.update({ Databases.id eq id }) {
                it[name] = request.name
                it.connection(connection, passwordEnc)
                // A certificate that is no longer trusted is forgotten here, so that one that comes back is new.
                it[certificateExpiryNoticed] = stillNoticed(stored, connection)
                // Whoever saves the form for another reason takes the schedule over only from somebody who is gone.
                if (schedule.differsFrom(stored) || times != null || scheduledBy == null) it.schedule(schedule, actingUserId, times)
            }
            if (connection?.leadsElsewhere(stored) == true) {
                // What an import is reading from the old place right now would come back with the old numbers.
                requireNoRunningSync(id)
                forgetIdentities(id)
            }
            if (stored[Databases.name] != request.name) rename(id, stored[Databases.name], request.name, actingUserId)
            change
        }
    }

    /**
     * A ClickHouse connection that was made before the word existed may stay as it is (renamed, its schedule changed): it is not
     * connected to until somebody decides, and refusing to save it would leave it in a state nobody can edit. Every change into that
     * state is refused. (Redis has had the rule from the start, and no such connection exists; the same code serves both.)
     */
    private fun requirePasswordGuarded(engine: DatabaseEngine, wanted: DatabaseConnectionRequest, stored: ResultRow) {
        if (!wanted.leavesPasswordUnguarded(engine)) return
        // A Redis stored without a password, and saved as it is: no password is sent to anybody.
        if (wanted.password == null && stored.sealedNoPassword()) return
        val asStored = !stored.sealedNoPassword() && stored[Databases.tls] == wanted.tls && !stored[Databases.passwordToUnverified]
        if (!asStored) passwordNeedsGuard(engine)
    }

    /**
     * A stored password is only ever sent to the server and account it was entered for, never with less protection and never to a
     * server it may now go to without its certificate being checked: whoever can edit a connection could otherwise point it at a
     * server of their own, listen on the way, or ask for the password as it is, and read it there.
     */
    private fun passwordFor(wanted: DatabaseConnectionRequest, stored: ResultRow): String {
        // Said, so that it is not a field that was forgotten: a stored password goes with it. The empty text is sealed like a password.
        if (wanted.noPassword) return wanted.encrypted(stored[Databases.engine], "")
        wanted.password?.let { return wanted.encrypted(stored[Databases.engine], it) }
        // What is saved as it is, is what was chosen: nothing secret was stored, and none can go anywhere new. It is sealed anew
        // for where the connection leads, like a password that stays.
        if (stored.sealedNoPassword()) return sealedAnew(checkNotNull(stored[Databases.passwordEnc]), stored, wanted)
        // A password that does not open by the row as it is, but opens under exactly the settings that are sent, was stored for
        // them: the row was changed past this service and is set back. It goes where it was entered for, so it is kept as it is.
        val enc = stored[Databases.passwordEnc]
        if (enc != null && !stored.passwordOpens() && cipher.opens(enc, wanted.sealed(stored[Databases.engine]))) return enc
        val reasons = buildList {
            val samePlace = stored[Databases.host] == wanted.host && stored[Databases.port] == wanted.port &&
                stored[Databases.username] == wanted.username
            if (!samePlace) add(PasswordNotKept.PLACE)
            if (stored[Databases.tls].let { it != null && wanted.tls < it }) add(PasswordNotKept.TLS_WEAKER)
            if (wanted.passwordToUnverifiedServer && !stored[Databases.passwordToUnverified]) add(PasswordNotKept.PERMISSION_ON)
            if (trustChanged(wanted, stored)) add(PasswordNotKept.TRUST_CHANGED)
        }
        // Nothing was refused where no password was stored: there is nothing that could have been kept.
        val kept = stored[Databases.passwordEnc] ?: throw BadRequestException(PasswordNotKept.MESSAGE)
        if (reasons.isNotEmpty()) throw PasswordNotKept(reasons)
        return sealedAnew(kept, stored, wanted)
    }

    /**
     * The password that stays, under the seal of the connection as it will be stored. Where nothing under the seal changes it is
     * kept as it is, byte for byte, whether it can be read or not (a rename must not need the password). Where something does, and it
     * is a change that sends the password nowhere it could not go (more TLS, the permission off, one of several certificates less),
     * it is opened with the seal it was stored under and sealed with the new one. A password that cannot be opened has nobody to
     * vouch for it, and is asked for again.
     */
    private fun sealedAnew(kept: String, stored: ResultRow, wanted: DatabaseConnectionRequest): String {
        val engine = stored[Databases.engine]
        val now = wanted.sealed(engine)
        val was = stored.seal()
        if (was == now) return kept
        val plain = was?.let { openOrNull(kept, it) } ?: throw PasswordNotKept(listOf(PasswordNotKept.UNREADABLE))
        return cipher.encrypt(plain, now)
    }

    /**
     * Whether the password would reach a server that could not have had it before: a certificate is added or replaced, or the last one
     * is taken away so that the JVM's own authorities vouch instead. Taking one of several away narrows the trust, and the same ones
     * in another order are the same trust. A connection that could reach anybody already (the permission is on) gains nothing from
     * any of it, and where the stored text no longer parses nobody can say what was trusted, so any change of it counts.
     */
    private fun trustChanged(wanted: DatabaseConnectionRequest, stored: ResultRow): Boolean {
        if (wanted.tls != TlsMode.VERIFIED || stored[Databases.passwordToUnverified]) return false
        val storedText = stored[Databases.trustedCertificates]
        val was = trustedFingerprints(storedText) ?: return storedText != wanted.trustedCertificates
        val now = trustedFingerprints(wanted.trustedCertificates) ?: return true
        return now.any { it !in was } || (now.isEmpty() && was.isNotEmpty())
    }

    private fun DatabaseConnectionRequest.encrypted(engine: DatabaseEngine, password: String) = cipher.encrypt(password, sealed(engine))

    /** What the password of this connection is sealed with ([PasswordSeal]); a `400` for settings that cannot be part of a seal. */
    private fun DatabaseConnectionRequest.sealed(engine: DatabaseEngine): String = try {
        PasswordSeal.of(engine, host, port, username, tls, passwordToUnverifiedServer, trustedCertificates)
    } catch (_: SealRefused) {
        throw BadRequestException(NOT_SEALABLE)
    }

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
        removeToadieReferencesOfDatabase(id)
        removeLineageExemptionsOfDatabase(id, actingUserId)
        removeOwnerKeepsOfDatabase(id)
        removeKeyReachOfDatabase(id)
        // After removeLinksOfDatabase: its advisory lock is what serialises two deletes that name one cross-database suggestion row.
        closeSuggestionsOfDatabase(id, actingUserId)
        SqlText("UPDATE assets SET state = 'DELETED', state_changed_at = ").bind(System.currentTimeMillis())
            .sql(" WHERE database_id = ").bind(id).execute()
        val removed = Databases.update({ Databases.id eq id }) {
            it[markedAsDeleted] = true
            it.connection(null, null)
            it.schedule(null, actingUserId, null)
        }
        // LAST: after it no other row is asked for. The deletion of an account takes the account's row and then its positions, and the
        // lines above ask for the row of whoever deletes this database.
        removeGraphPositionsOfDatabase(id)
        removed
    }

    /**
     * The database's row, FOR UPDATE, for its save or removal; null when it is not in the catalog. It waits for an import, another
     * save or removal, and for the edits that share the row, but not long: then `409` ([lockNamedDatabases]).
     */
    private suspend fun lock(id: UInt): ResultRow? {
        val name = SqlText("SELECT name FROM databases WHERE NOT marked_as_deleted AND id = ").bind(id)
            .rows { it.text("name") }.singleOrNull() ?: return null
        val locked = lockNamedDatabases(mapOf(id to name)) {
            SqlText("SELECT id FROM databases WHERE NOT marked_as_deleted AND id = ").bind(it).sql(" FOR UPDATE")
        }
        // Not there once the lock is had: it left the catalog while this waited.
        return if (id in locked) Databases.selectAll().where { Databases.id eq id }.singleOrNull() else null
    }

    /** How to connect to the database, null when there is none; `409` without a connection or a password that can still be read. */
    suspend fun connectionTarget(id: UInt): Pair<DatabaseEngine, ConnectionTarget>? = suspendTransaction(database) {
        val row = Databases.selectAll().where { (Databases.id eq id) and (Databases.markedAsDeleted eq false) }.singleOrNull()
            ?: return@suspendTransaction null
        // Settings that cannot be part of a seal (an engine or a TLS mode nobody knows, a line break) are a password that cannot be read.
        if (row[Databases.host] != null && row.seal() == null) throw PasswordUnreadable()
        val connection = row.connection(emptyMap(), Shown()) ?: throw ConflictException("The database has no connection")
        // Only where the certificate is checked do they mean anything. Text that no longer parses is never read as "the JVM's trust":
        // the connection was meant to have trust of its own.
        val certificates = when (connection.tls) {
            TlsMode.VERIFIED -> row.storedCertificates() ?: throw CertificatesUnreadable()
            else -> emptyList()
        }
        val engine = row[Databases.engine]
        engine to ConnectionTarget(
            host = connection.host,
            port = connection.port,
            databaseName = connection.databaseName,
            username = connection.username,
            // Only a Redis may have been saved without a password: for any other engine the empty text is a row that was tampered with.
            password = row.password()?.takeIf { it.isNotEmpty() || engine == DatabaseEngine.REDIS } ?: throw PasswordUnreadable(),
            tls = connection.tls,
            schemas = connection.schemas,
            passwordToUnverifiedServer = connection.passwordToUnverifiedServer,
            trustedCertificates = certificates,
            redis = RedisSettings(
                scanMaxKeys = row[Databases.scanMaxKeys] ?: RedisScan.DEFAULT_KEYS,
                scanMaxSeconds = row[Databases.scanMaxSeconds] ?: RedisScan.DEFAULT_SECONDS,
                knownKeyPatterns = if (engine == DatabaseEngine.REDIS) knownKeyPatterns(id) else emptyMap(),
            ),
        )
    }

    /**
     * The active key patterns of a Redis database by schema that a CONNECTION import made: what a scan that saw only a part of it is
     * told to keep as it is. A pattern entered from a document (by an administrator or by a key) is a guess, and a scan that kept a
     * word because of a guess would show whether the database has keys of that name. The import that made a pattern is the first one
     * that finished at or after its row was written: a run writes its rows and closes itself in one transaction under the lock of the
     * database, so no other run finishes in between, whatever the order in which the runs began. Only a succeeded one that was not a
     * preview counts. A pattern that a connection merely met again, or restored, does not become one. The runs are looked at once for
     * each moment a pattern was made (an import makes its patterns at one), not for each pattern.
     */
    private suspend fun knownKeyPatterns(databaseId: UInt): Map<String, Set<String>> =
        SqlText("WITH moments AS (SELECT DISTINCT created_at AS moment FROM assets ")
            .sql("WHERE kind = 'TABLE' AND state = 'ACTIVE' AND database_id = ").bind(databaseId)
            .sql("), by_connection AS (SELECT m.moment FROM moments m WHERE EXISTS (SELECT 1 FROM ")
            .sql("(SELECT r.source, r.status, r.preview FROM sync_runs r WHERE r.database_id = ").bind(databaseId)
            .sql(" AND r.finished_at >= m.moment ORDER BY r.finished_at, r.id LIMIT 1) made ")
            .sql("WHERE made.source = 'CONNECTION' AND made.status = 'SUCCEEDED' AND NOT made.preview)) ")
            .sql("SELECT s.name AS schema_name, t.name AS pattern FROM assets t JOIN assets s ON s.id = t.schema_id WHERE t.database_id = ")
            .bind(databaseId).sql(" AND t.kind = 'TABLE' AND t.state = 'ACTIVE' AND t.created_at IN (SELECT moment FROM by_connection)")
            .sql(" ORDER BY t.id LIMIT ").bind(KNOWN_PATTERN_LIMIT)
            .rows { it.text("schema_name") to it.text("pattern") }
            .groupBy({ it.first }, { it.second }).mapValues { it.value.toSet() }

    /**
     * Takes the import that has been due the longest at [now]. Until it is settled it stays due again at [retryAt], so one that is
     * cut off, by a crash for instance, is not lost. Missed times are not made up for, and the next is the first time still ahead,
     * by the clock the schedule keeps: one that was due only for a retry keeps its next time. Two instances never get the same one:
     * the row is locked, and skipped by whoever finds it locked, until the update that moves its time has committed.
     */
    internal suspend fun takeDueImport(now: Long, retryAt: Long): DueImport? = suspendTransaction(database) {
        val due = SqlText("SELECT id, name, import_set_by, import_mail, import_failure_mailed, import_every_hours, import_anchor_at, ")
            .sql("import_time_zone, next_import_at FROM databases WHERE NOT marked_as_deleted AND ")
            .sql("least(next_import_at, import_retry_at) <= ").bind(now)
            // A row damaged in the database is not due: it would be taken first in every round, and no other after it.
            .sql(" AND next_import_at IS NOT NULL AND import_set_by IS NOT NULL AND import_every_hours >= 1")
            .sql(" ORDER BY least(next_import_at, import_retry_at) LIMIT 1 FOR UPDATE SKIP LOCKED")
            .rows { it.takenSchedule() }.singleOrNull() ?: return@suspendTransaction null
        val times = due.stored.times
        val next = if (times.next > now) times.next else nextAfter(due, now)
        SqlText("UPDATE databases SET import_retry_at = ").bind(retryAt).sql(", next_import_at = ").bind(next)
            .sql(" WHERE id = ").bind(due.import.databaseId).execute()
        due.import
    }

    /**
     * The trusted certificates of [id] that come within [CERTIFICATE_WARNING_MILLIS] of their end at [now] and that nobody has been
     * told of: still in their dates (one that has run out is told by the failed import), and only where the certificate is checked.
     * None while another certificate that is in its dates and does not run out soon is trusted as well: that is a rotation, with its
     * replacement already added, and "imports will fail" would be a false alarm.
     */
    internal suspend fun certificatesRunningOut(id: UInt, now: Long): List<TrustedCertificate> = suspendTransaction(database) {
        // A database whose TLS mode or engine is damaged is left out of the catalog (`DamagedDatabases.kt`): there is nothing to
        // tell of it, and its row is not read as an enum.
        val sound = SqlText("SELECT d.id FROM databases d WHERE NOT d.marked_as_deleted AND ${soundDatabase("d")} AND d.id = ")
            .bind(id).rows { it.id("id") }.isNotEmpty()
        if (!sound) return@suspendTransaction emptyList()
        val row = Databases.selectAll().where { Databases.id eq id }.toList().singleOrNull()
        if (row == null || row[Databases.tls] != TlsMode.VERIFIED) return@suspendTransaction emptyList()
        val told = row.noticedCertificates()
        val stored = row.storedCertificates().orEmpty()
        if (stored.any { it.isInDate(now) && !it.runsOutSoon(now) }) return@suspendTransaction emptyList()
        stored.filter { it.runsOutSoon(now) && it.sha256() !in told }.map { it.toTrustedCertificate() }
    }

    /**
     * [told] were written about. What is no longer among the connection's certificates is forgotten here and when the connection is
     * saved, so that a certificate that comes back is new.
     */
    internal suspend fun settleCertificatesTold(id: UInt, told: Collection<String>) = suspendTransaction(database) {
        val row = Databases.selectAll().where { (Databases.id eq id) and (Databases.markedAsDeleted eq false) }.forUpdate().toList()
            .singleOrNull() ?: return@suspendTransaction
        val current = row.storedCertificates().orEmpty().mapTo(HashSet()) { it.sha256() }
        val kept = (row.noticedCertificates() + told).filter { it in current }.distinct()
        Databases.update({ Databases.id eq id }) { it[certificateExpiryNoticed] = kept.joinToString(",").ifEmpty { null } }
    }

    /** A zone this JVM does not know counts as UTC for that schedule, and nobody else is the worse for it. */
    private fun nextAfter(due: TakenSchedule, now: Long): Long {
        val times = due.stored.times
        val zone = knownImportZone(times.zone) ?: ZoneId.of(DEFAULT_IMPORT_ZONE).also {
            logger.warn("The time zone of the schedule of database {} is not known: counting in UTC", due.import.databaseId)
        }
        return importTimeAfter(times.start, due.stored.everyHours, zone, now)
    }

    /** The import taken last has run, or has to be tried again at [retryAt]. */
    internal suspend fun settleImport(id: UInt, retryAt: Long? = null, failureMailed: Boolean = false) = suspendTransaction(database) {
        Databases.update({ (Databases.id eq id) and Databases.nextImportAt.isNotNull() }) {
            it[importRetryAt] = retryAt
            if (failureMailed) it[importFailureMailed] = true
        }
    }

    /**
     * Null when neither key opens it, or when anything it is sealed with was changed past this service. Opened by the seal and by
     * nothing else: a password stored before there was a seal does not open at all.
     */
    private fun ResultRow.password(): String? = seal()?.let { seal -> this[Databases.passwordEnc]?.let { openOrNull(it, seal) } }

    /**
     * A Redis that was saved with `noPassword`: the empty text, sealed like a password, opens for the row as it is. A row with a host and
     * no ciphertext is not that (it is unreadable, as for every engine), and neither is a marker that does not open.
     */
    private fun ResultRow.sealedNoPassword(): Boolean = this[Databases.engine] == DatabaseEngine.REDIS && host() && openedSize() == 0

    /** How many bytes the stored text has when it opens by the row as it is: no `String` is made of it, and the bytes are wiped. */
    private fun ResultRow.openedSize(): Int? = this[Databases.passwordEnc]?.let { enc -> seal()?.let { cipher.openedSize(enc, it) } }

    /**
     * Whether the stored password opens by the row as it is; without making a `String` of it. A connection without any text does not,
     * and neither does the empty text of an engine that has no way to be without a password (somebody wrote that past the service).
     */
    private fun ResultRow.passwordOpens(): Boolean =
        openedSize()?.let { it > 0 || this[Databases.engine] == DatabaseEngine.REDIS } == true

    private fun openOrNull(value: String, context: String): String? = try {
        cipher.decrypt(value, context)
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) { // not an envelope at all
        null
    }

    /**
     * Run at every start. Looks at every stored password and says which do not open: one stored by an older version, for other
     * settings than the row has now (it is sealed with them, `PasswordSeal`) or with another key. They are left as they are, so that
     * the right key or settings may come back, and are the ids in [SettledPasswords.unreadable]; somebody has to enter them again, which
     * needs an app that starts, so none of them ever stops a start. With [rewrite] (a previous key is configured) every one that
     * opens is also written again under the current key; the rows are locked in the order of their ids for that, so that a save by
     * another instance in the middle of it is read as it is after it and not before (a password is only ever sealed with the settings
     * of the row it is written into), and what is counted is what the update really changed.
     */
    suspend fun settlePasswords(rewrite: Boolean): SettledPasswords = suspendTransaction(database) {
        // A deleted database has no password; one put there by hand is not carried to a new key.
        val query = Databases.selectAll().where { Databases.passwordEnc.isNotNull() and (Databases.markedAsDeleted eq false) }
            .orderBy(Databases.id)
        val stored = (if (rewrite) query.forUpdate() else query).toList()
        val unreadable = ArrayList<UInt>()
        var rewritten = 0
        for (row in stored) {
            if (!row.passwordOpens()) unreadable += row[Databases.id].value else if (rewrite) rewritten += row.rewritePassword()
        }
        SettledPasswords(rewritten, unreadable)
    }

    private suspend fun ResultRow.rewritePassword(): Int {
        val enc = this[Databases.passwordEnc]
        val sealed = cipher.encrypt(checkNotNull(password()), checkNotNull(seal()))
        return Databases.update({ (Databases.id eq this@rewritePassword[Databases.id]) and (Databases.passwordEnc eq enc) }) {
            it[passwordEnc] = sealed
        }
    }
}

/**
 * The password stored with a connection can no longer be opened: it was stored for another server, account or protection than the
 * connection has now, or with another key. Nothing is connected to. A `409` of its own type for whoever asks, and
 * `PASSWORD_UNREADABLE` in the run of an import; its own class, so that nothing has to read the text.
 */
class PasswordUnreadable : TypedConflictException(MESSAGE, PROBLEM_TYPE) {
    companion object {
        const val MESSAGE = "The stored password can no longer be read: enter it again"
        const val PROBLEM_TYPE = "urn:hypatia:connection-password-unreadable"
    }
}

/**
 * The trusted certificates stored with a connection no longer parse (only somebody who writes the column by hand can make that so):
 * nothing is connected to, for what the connection was to trust is not known. A `409` of its own type for whoever asks, and
 * TLS_FAILED in the run of an import. Its own class, so that nothing has to read the text.
 */
class CertificatesUnreadable : TypedConflictException(MESSAGE, PROBLEM_TYPE) {
    companion object {
        const val MESSAGE = "The stored trusted certificates can no longer be read: enter them again"
        const val PROBLEM_TYPE = "urn:hypatia:trusted-certificates-unreadable"
    }
}

/**
 * An update that could not keep the stored password: it would have gone to another place, with less protection, or to a server that
 * is not verified, or it cannot be opened and so cannot be sealed anew for what changes. Says why (never where or to whom), for the
 * audit trail.
 */
class PasswordNotKept(val reasons: List<String>) :
    BadRequestException(if (reasons == listOf(UNREADABLE)) UNREADABLE_MESSAGE else MESSAGE) {
    companion object {
        /** Fixed words for a password that cannot be opened, so that the form's rule for asking again is what it says. */
        const val UNREADABLE_MESSAGE = "password is required: the stored one can no longer be read"
        const val MESSAGE = "password is required when the host, the port or the username changes, TLS is weakened, " +
            "sending the password to an unverified server is switched on, or a trusted certificate is added or the last one removed"
        const val PLACE = "place"
        const val TLS_WEAKER = "tls_weaker"
        const val PERMISSION_ON = "permission_on"
        const val TRUST_CHANGED = "trust_changed"
        const val UNREADABLE = "unreadable"

        /** The request would send the password as it is to a server that is not verified, without the administrator's word. */
        const val UNGUARDED = "unguarded"
    }
}

/**
 * What an update did to how the password is protected: `from` and `to`, where they differ, null parts did not change. And whom the
 * connection trusts: the fingerprints (SHA-256) of the certificates that were added and of those that were taken away, never more;
 * and [trustUnreadable] where what was stored no longer parsed, so that nothing could be said of what was taken away.
 */
class ProtectionChange(
    val tls: Pair<String, String>?,
    val permission: Pair<Boolean, Boolean>?,
    val trustAdded: List<String> = emptyList(),
    val trustRemoved: List<String> = emptyList(),
    val trustUnreadable: Boolean = false,
    /** The TLS mode the connection ends as, said whether or not it changed: where the next password is going. */
    val tlsNow: String = NO_CONNECTION,
    /** Whether the request carried a password, which is what is then sealed with the settings it brings. */
    val passwordEntered: Boolean = false,
    /** Whether the stored one could not be read before the request: what the password entered over it was entered for. */
    val storedPasswordUnreadable: Boolean = false,
    /** The connection ends without a password (a Redis that has none). */
    val noPassword: Boolean = false,
    /**
     * What was done to a connection that ends without a password, each named only when it happened: `passwordRemoved` (a password was
     * stored and this update took it away, said by the administrator and never by leaving it out) and `placeChanged` (the host, port
     * or user changed: said, never where to, since nothing is sent there but it is read).
     */
    val withoutPassword: Set<String> = emptySet(),
    /** The word as it is stored after the update, which is off wherever the connection ends without a password. */
    val passwordToUnverifiedServerNow: Boolean = false,
) {
    companion object {
        internal fun of(
            stored: ResultRow,
            wanted: DatabaseConnectionRequest?,
            noPassword: Boolean,
            passwordRemoved: Boolean,
            storedPasswordUnreadable: Boolean,
        ): ProtectionChange {
            val from = stored[Databases.tls]?.name ?: NO_CONNECTION
            val to = wanted?.tls?.name ?: NO_CONNECTION
            val before = stored[Databases.passwordToUnverified]
            val after = wanted?.passwordToUnverifiedServer ?: false
            // Text that no longer parses has no fingerprints to name, and that it did not is said instead.
            val wasOrNull = trustedFingerprints(stored[Databases.trustedCertificates])
            val was = wasOrNull.orEmpty()
            val now = trustedFingerprints(wanted?.trustedCertificates).orEmpty()
            return ProtectionChange(
                (from to to).takeIf { from != to },
                (before to after).takeIf { before != after },
                trustAdded = now.filter { it !in was },
                trustRemoved = was.filter { it !in now },
                trustUnreadable = wasOrNull == null,
                tlsNow = to,
                passwordEntered = wanted?.password != null,
                noPassword = wanted != null && noPassword,
                withoutPassword = setOfNotNull(
                    "passwordRemoved".takeIf { wanted != null && passwordRemoved },
                    "placeChanged".takeIf { wanted != null && noPassword && !stored.samePlace(wanted) },
                ),
                passwordToUnverifiedServerNow = after,
                storedPasswordUnreadable = storedPasswordUnreadable,
            )
        }

    }
}

private const val NO_CONNECTION = "NONE"

/** Said of a database whose engine or TLS mode somebody wrote past the application: it is changed with SQL only. */
private const val DAMAGED_DATABASE = "The database was damaged outside the application and cannot be changed here"
private const val KNOWN_PATTERN_LIMIT = 50_000L

private fun ResultRow.host() = this[Databases.host] != null

private fun ResultRow.samePlace(wanted: DatabaseConnectionRequest) =
    this[Databases.host] == wanted.host && this[Databases.port] == wanted.port && this[Databases.username] == wanted.username

/** Said for settings that cannot be part of a seal (a line break, text that is not text), whichever they are. */
private const val NOT_SEALABLE = "host and username must be text without line breaks"

/** What a start did to the stored passwords: how many it wrote again under the current key, and the ids of those that do not open. */
class SettledPasswords(val rewritten: Int, val unreadable: List<UInt>)

/** An import a schedule asks for, in the name of [setBy]. [tellFailure]: they want mail and do not know yet that it fails. */
internal class DueImport(val databaseId: UInt, val databaseName: String, val setBy: UInt, val mail: Boolean, val tellFailure: Boolean)

/** A schedule just taken for an import, with what it needs to find the next one. */
private class TakenSchedule(val import: DueImport, val stored: StoredImportTimes)

private fun Row.takenSchedule(): TakenSchedule {
    val next = long("next_import_at")
    val times = ImportTimes(longOrNull("import_anchor_at") ?: next, textOrNull("import_time_zone") ?: DEFAULT_IMPORT_ZONE, next)
    val mail = bool("import_mail")
    return TakenSchedule(
        DueImport(id("id"), text("name"), id("import_set_by"), mail, tellFailure = mail && !bool("import_failure_mailed")),
        StoredImportTimes(int("import_every_hours"), times),
    )
}

/** The times of the stored schedule, null without one. A row from before times had a start and a zone counts as UTC from its next. */
private fun ResultRow.importTimes(): StoredImportTimes? {
    val everyHours = this[Databases.importEveryHours] ?: return null
    val next = checkNotNull(this[Databases.nextImportAt])
    val times = ImportTimes(this[Databases.importAnchorAt] ?: next, this[Databases.importTimeZone] ?: DEFAULT_IMPORT_ZONE, next)
    return StoredImportTimes(everyHours, times)
}

/** Whether the interval or the mail is another than the stored schedule's, or it is switched off or on. */
private fun ImportScheduleRequest?.differsFrom(stored: ResultRow): Boolean =
    this?.everyHours != stored[Databases.importEveryHours] || (this?.mail ?: false) != stored[Databases.importMail]

/** The times stay as they are when [times] is null. */
private fun UpdateBuilder<*>.schedule(schedule: ImportScheduleRequest?, setBy: UInt, times: ImportTimes?) {
    this[Databases.importEveryHours] = schedule?.everyHours
    this[Databases.importMail] = schedule?.mail ?: false
    this[Databases.importSetBy] = schedule?.let { setBy }
    this[Databases.importFailureMailed] = false
    if (schedule == null || times != null) {
        this[Databases.importAnchorAt] = times?.anchor
        this[Databases.importTimeZone] = times?.zone
        this[Databases.nextImportAt] = times?.next
        this[Databases.importRetryAt] = null
    }
}

/** What of the fingerprints already written about is still among the certificates [wanted] trusts; null for none. */
private fun stillNoticed(stored: ResultRow, wanted: DatabaseConnectionRequest?): String? {
    val trusted = trustedFingerprints(wanted?.trustedCertificates).orEmpty().toSet()
    return stored.noticedCertificates().filter { it in trusted }.joinToString(",").ifEmpty { null }
}

/** The fingerprints of the certificates that their approaching end was written about. */
private fun ResultRow.noticedCertificates(): List<String> =
    this[Databases.certificateExpiryNoticed]?.split(',')?.filter { it.isNotEmpty() }.orEmpty()

private fun X509Certificate.isInDate(now: Long): Boolean = notBefore.time <= now && notAfter.time > now

private fun X509Certificate.runsOutSoon(now: Long): Boolean = isInDate(now) && notAfter.time - now < CERTIFICATE_WARNING_MILLIS

/** The certificates stored with the connection: none for no text, null for text that no longer parses. */
private fun ResultRow.storedCertificates(): List<X509Certificate>? {
    val text = this[Databases.trustedCertificates]
    return if (text.isNullOrBlank()) emptyList() else parseStoredCertificates(text)
}


/**
 * What the stored password is sealed with ([PasswordSeal]), as the row says now; null for a row that has no connection to seal it
 * with, or settings that cannot be part of a seal (somebody wrote them past this service).
 */
private fun ResultRow.seal(): String? {
    val of = StoredRow("Database", this[Databases.id].value)
    if (!isReadable(Databases.engine, of, "engine", leftOut = true) || !isReadable(Databases.tls, of, "tls", leftOut = true)) return null
    return try {
        PasswordSeal.of(
            this[Databases.engine],
            this[Databases.host] ?: return null,
            this[Databases.port] ?: return null,
            this[Databases.username] ?: return null,
            this[Databases.tls] ?: return null,
            this[Databases.passwordToUnverified],
            this[Databases.trustedCertificates],
        )
    } catch (_: SealRefused) {
        null
    }
}

private fun UpdateBuilder<*>.connection(connection: DatabaseConnectionRequest?, passwordEnc: String?) {
    this[Databases.host] = connection?.host
    this[Databases.port] = connection?.port
    this[Databases.databaseName] = connection?.databaseName
    this[Databases.username] = connection?.username
    this[Databases.passwordEnc] = passwordEnc
    this[Databases.tls] = connection?.tls
    this[Databases.passwordToUnverified] = connection?.passwordToUnverifiedServer ?: false
    this[Databases.trustedCertificates] = connection?.trustedCertificates
    this[Databases.scanMaxKeys] = connection?.scanMaxKeys
    this[Databases.scanMaxSeconds] = connection?.scanMaxSeconds
    this[Databases.schemas] = Json.encodeToString(connection?.schemas.orEmpty())
}

/**
 * What an administrator is shown of a connection beside the connection itself: [certificates] are [shownCertificates] of the stored
 * ones, and the two flags say what no longer opens. Nothing for anybody else.
 */
private class Shown(
    val certificates: List<TrustedCertificate> = emptyList(),
    val passwordUnreadable: Boolean = false,
    val certificatesUnreadable: Boolean = false,
    /** The connection is a Redis that was saved without a password, which is told by what opens, not by what is missing. */
    val noPassword: Boolean = false,
)

private fun ResultRow.connection(people: Map<UInt, String>, shown: Shown): DatabaseConnection? {
    val host = this[Databases.host] ?: return null
    return DatabaseConnection(
        host = host,
        port = checkNotNull(this[Databases.port]),
        databaseName = checkNotNull(this[Databases.databaseName]),
        username = checkNotNull(this[Databases.username]),
        hasPassword = this[Databases.passwordEnc] != null && !shown.noPassword,
        tls = checkNotNull(this[Databases.tls]),
        schemas = Json.decodeFromString<List<String>>(this[Databases.schemas]),
        passwordToUnverifiedServer = this[Databases.passwordToUnverified],
        trustedCertificates = shown.certificates,
        passwordUnreadable = shown.passwordUnreadable,
        trustedCertificatesUnreadable = shown.certificatesUnreadable,
        scanMaxKeys = this[Databases.scanMaxKeys],
        scanMaxSeconds = this[Databases.scanMaxSeconds],
        schedule = importTimes()?.run {
            ImportScheduleResponse(
                everyHours, this@connection[Databases.importMail],
                setByName = people[this@connection[Databases.importSetBy]?.value],
                nextAt = times.next,
                timeZone = times.zone,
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
