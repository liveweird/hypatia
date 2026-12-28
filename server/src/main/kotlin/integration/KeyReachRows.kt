package ch.nokillswit.integration

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.quantizedForInList
import ch.nokillswit.infra.db.text
import ch.nokillswit.integration.IntegrationClientService.IntegrationClientDatabases
import ch.nokillswit.integration.IntegrationClientService.IntegrationClients
import ch.nokillswit.plugins.isLockNotAvailable
import io.r2dbc.spi.R2dbcException
import kotlin.time.TimeSource
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.vendors.ForUpdateOption.PostgreSQL
import org.jetbrains.exposed.v1.r2dbc.deleteWhere
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.update

/*
 * The rows of `integration_client_databases` (V25), which only mean something beside the two modes of their client. Every function
 * here runs in the CALLER's transaction. The lock order is databases, then the client's row, then its list rows
 * (`.claude/docs/persistence.md` "Locks and cooperating writers").
 */

/**
 * A client's row, locked against every other change of the client and against the sign-in of its key. `FOR NO KEY UPDATE`, since no
 * key column ever changes: a suggestion of the key, whose foreign key holds the row `FOR KEY SHARE`, neither waits nor is waited for.
 */
internal suspend fun lockKeyClient(clientId: UInt): ResultRow? = IntegrationClients.selectAll()
    .where { IntegrationClients.id eq clientId }
    .forUpdate(PostgreSQL.ForNoKeyUpdate())
    .singleOrNull()

/** The databases listed for a client, each with whether it may be changed. */
internal suspend fun keyReachRows(clientId: UInt): Map<UInt, Boolean> = keyReachRowsByClient(listOf(clientId))[clientId].orEmpty()

/** [keyReachRows] of several clients in one statement; a client with no row is left out. */
internal suspend fun keyReachRowsByClient(clientIds: List<UInt>): Map<UInt, Map<UInt, Boolean>> = IntegrationClientDatabases.selectAll()
    .where { IntegrationClientDatabases.clientId inList clientIds.quantizedForInList() }
    .map {
        Triple(
            it[IntegrationClientDatabases.clientId].value,
            it[IntegrationClientDatabases.databaseId].value,
            it[IntegrationClientDatabases.mayChange],
        )
    }
    .toList()
    .groupBy { it.first }
    .mapValues { (_, rows) -> rows.associate { it.second to it.third } }

/**
 * Stores the lists of [access] for a client that has no rows; the modes are the caller's to store. "May change" is stored only
 * under a chosen list of changes, and under "sees all" only what may be changed has a row at all.
 */
internal suspend fun insertKeyReachRows(clientId: UInt, access: KeyAccess) {
    val changeable = access.changesDatabaseIds.toSet()
    val listed = if (access.seesAll) access.changesDatabaseIds else access.seesDatabaseIds
    IntegrationClientDatabases.insertRows(listed) { databaseId ->
        this[IntegrationClientDatabases.clientId] = clientId
        this[IntegrationClientDatabases.databaseId] = databaseId
        this[IntegrationClientDatabases.mayChange] = !access.changesAll && databaseId in changeable
    }
}

/** Takes every row of a client's lists away. */
internal suspend fun deleteKeyReachRows(clientId: UInt) {
    IntegrationClientDatabases.deleteWhere { IntegrationClientDatabases.clientId eq clientId }
}

/** How long a new key, or a change of a key's access, waits for the databases of its lists: for all of them together. */
private const val DATABASE_WAIT_MILLIS = 5_000L

/** PostgreSQL is told the wait that is left again only once it has shrunk by this much: a list that waits for nothing tells it once. */
private const val DATABASE_WAIT_STEP_MILLIS = 250L

/** One of [databaseIds] stayed held for as long as [shareCatalogedDatabases] may wait. Its transaction can do nothing more. */
internal class DatabaseStillHeldException(val databaseIds: Collection<UInt>, cause: Throwable) : RuntimeException(cause)

/**
 * Those of [databaseIds] that are in the catalog, their rows shared FOR SHARE in id order: none of them can leave it before the
 * transaction ends. The wait for them ends after [DATABASE_WAIT_MILLIS] with a [DatabaseStillHeldException].
 *
 * `lock_timeout` counts for each lock waited for, so the rows are shared one statement each, and each is given what is left of the
 * time. What the transaction had is set back before anything else is locked.
 */
internal suspend fun shareCatalogedDatabases(databaseIds: Collection<UInt>): Set<UInt> {
    if (databaseIds.isEmpty()) return emptySet()
    val started = TimeSource.Monotonic.markNow()
    var told = DATABASE_WAIT_MILLIS
    limitLockWait(told)
    val shared = mutableSetOf<UInt>()
    try {
        for (databaseId in databaseIds.toSortedSet()) {
            // Never 0, which would be no limit at all.
            val left = (DATABASE_WAIT_MILLIS - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(1)
            if (left <= told - DATABASE_WAIT_STEP_MILLIS) {
                told = left
                limitLockWait(told)
            }
            shared += SqlText("SELECT id FROM databases WHERE NOT marked_as_deleted AND id = ").bind(databaseId).sql(" FOR SHARE")
                .rows { it.id("id") }
        }
    } catch (failure: R2dbcException) {
        if (!failure.isLockNotAvailable()) throw failure
        throw DatabaseStillHeldException(databaseIds, failure)
    }
    SqlText("SET LOCAL lock_timeout TO DEFAULT").execute()
    return shared
}

private suspend fun limitLockWait(millis: Long) = SqlText("SET LOCAL lock_timeout = $millis").execute()

/**
 * The names of those of [databaseIds] that are in the catalog and cannot be shared at this moment. It waits for none, and shares
 * the others until the caller's transaction ends.
 */
internal suspend fun heldCatalogedDatabaseNames(databaseIds: Collection<UInt>): List<String> =
    SqlText("WITH free AS (SELECT id FROM databases WHERE NOT marked_as_deleted AND id = ").bindAnyId(databaseIds)
        .sql(" FOR SHARE SKIP LOCKED) SELECT name FROM databases WHERE NOT marked_as_deleted AND id = ").bindAnyId(databaseIds)
        .sql(" AND id NOT IN (SELECT id FROM free) ORDER BY name, id")
        .rows { it.text("name") }

/**
 * Takes a database that leaves the catalog off every key's list, under the lock of the database. No client row is taken and no
 * mode changes: a chosen list that loses its last database stays chosen and reaches nothing.
 */
internal suspend fun removeKeyReachOfDatabase(databaseId: UInt) {
    IntegrationClientDatabases.deleteWhere { IntegrationClientDatabases.databaseId eq databaseId }
}

/** Which of a key's chosen lists a database was added to. */
data class JoinedLists(val sees: Boolean, val changes: Boolean)

/**
 * Adds a database that a key has just made to the lists of the key that are chosen ones, in the transaction that made the
 * database, so that a key never makes one it cannot see. The modes are read under the client's row lock, never taken from what
 * the request authenticated with: an administrator may have changed them since. A list that is already full is a `409`, which
 * takes the whole transaction, the database included, back.
 */
internal suspend fun joinNewDatabaseToKey(clientId: UInt, databaseId: UInt): JoinedLists {
    val client = checkNotNull(lockKeyClient(clientId)) { "integration client $clientId must exist" }
    val joined = JoinedLists(sees = !client[IntegrationClients.seesAll], changes = !client[IntegrationClients.changesAll])
    if (!joined.sees && !joined.changes) return joined
    val listed = keyReachRows(clientId)
    val seenFull = joined.sees && listed.size >= MAX_KEY_DATABASES
    val changedFull = joined.changes && listed.values.count { it } >= MAX_KEY_DATABASES
    if (seenFull || changedFull) {
        throw ConflictException("The key's list of databases is full: it names at most $MAX_KEY_DATABASES")
    }
    IntegrationClientDatabases.insert {
        it[IntegrationClientDatabases.clientId] = clientId
        it[IntegrationClientDatabases.databaseId] = databaseId
        it[mayChange] = joined.changes
    }
    // An administrator's form that was read before this would take the database off again: it is told to read anew.
    IntegrationClients.update({ IntegrationClients.id eq clientId }) {
        it[accessRevision] = client[accessRevision] + 1
    }
    return joined
}
