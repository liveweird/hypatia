package ch.nokillswit.catalog

import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.plugins.isLockNotAvailable
import io.r2dbc.spi.R2dbcException
import kotlin.time.TimeSource

/*
 * How long a request waits for the row of a database that somebody else holds, such as an import does while it writes. The one
 * implementation of that wait; which row lock is taken is the caller's (`.claude/docs/persistence.md` "Locks and cooperating
 * writers"). An import itself (`sync/SyncWrites.lockDatabase`) does not come through here: it waits.
 */

/**
 * How long a write waits for the databases it needs: for all of them together. One row can take up to twice this, behind somebody
 * who waits for it already (`.claude/docs/persistence.md` "The wait for a database is bounded").
 */
private const val DATABASE_WAIT_MILLIS = 5_000L

/** PostgreSQL is told the wait that is left again only once it has shrunk by this much: a list that waits for nothing tells it once. */
private const val DATABASE_WAIT_STEP_MILLIS = 250L

/** [waitedFor], one of [databaseIds], stayed held for as long as [lockDatabaseRows] may wait. Its transaction can do nothing more. */
internal class DatabaseStillHeldException(val databaseIds: Collection<UInt>, val waitedFor: UInt, cause: Throwable) :
    RuntimeException(cause)

/**
 * Runs [lock], a statement that locks the row of one database and selects its `id`, for each of [databaseIds] in id order, and
 * returns the ids the statements answered with. The wait for the rows ends after [DATABASE_WAIT_MILLIS] with a
 * [DatabaseStillHeldException].
 *
 * `lock_timeout` counts for each lock waited for, so the rows are locked one statement each, and each is given what is left of the
 * time. What the transaction had is set back before anything else is locked: nothing else in the application sets it, so the
 * session's default is what it had.
 */
internal suspend fun lockDatabaseRows(databaseIds: Collection<UInt>, lock: (UInt) -> SqlText): Set<UInt> {
    if (databaseIds.isEmpty()) return emptySet()
    val started = TimeSource.Monotonic.markNow()
    var told = DATABASE_WAIT_MILLIS
    limitLockWait(told)
    val locked = mutableSetOf<UInt>()
    for (databaseId in databaseIds.toSortedSet()) {
        // Never 0, which would be no limit at all.
        val left = (DATABASE_WAIT_MILLIS - started.elapsedNow().inWholeMilliseconds).coerceAtLeast(1)
        if (left <= told - DATABASE_WAIT_STEP_MILLIS) {
            told = left
            limitLockWait(told)
        }
        try {
            locked += lock(databaseId).rows { it.id("id") }
        } catch (failure: R2dbcException) {
            if (!failure.isLockNotAvailable()) throw failure
            throw DatabaseStillHeldException(databaseIds, databaseId, failure)
        }
    }
    SqlText("SET LOCAL lock_timeout TO DEFAULT").execute()
    return locked
}

private suspend fun limitLockWait(millis: Long) = SqlText("SET LOCAL lock_timeout = $millis").execute()

/**
 * [lockDatabaseRows] for a write of a database or of what is in it: one that stays held is the `409` `urn:hypatia:database-busy`,
 * which names it. [names] are the databases to lock with their names, read without a lock, so that nothing is left to ask a
 * transaction that can do nothing more. A caller has judged before that whoever asks sees all of them.
 */
internal suspend fun lockNamedDatabases(names: Map<UInt, String>, lock: (UInt) -> SqlText): Set<UInt> = try {
    lockDatabaseRows(names.keys, lock)
} catch (held: DatabaseStillHeldException) {
    val name = names.getValue(held.waitedFor)
    // Who holds it is not known: an import, a deletion, a save of the database, or an edit that shares it.
    throw DatabaseBusyException("The database \"$name\" is being imported or changed. Nothing was changed; try again shortly", listOf(name))
}
