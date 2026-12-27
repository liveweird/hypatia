package ch.nokillswit.suggestions

import ch.nokillswit.catalog.shareDatabasesOf
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull

/** What a key's withdrawal did: how many rows went, the ids that were left, and what the key has waiting now. */
data class Withdrawal(val withdrawn: Int, val notWaiting: List<UInt>, val pending: Int, val limit: Int)

/**
 * Deletes those of [ids] that are suggestions of the key [clientId] still waiting, and nothing else: another key's, a decided one, a
 * closed, replaced or unknown id is left and told alike in [Withdrawal.notWaiting], so nothing can be probed. A rejected row is never
 * reached, so what a person said no to stays refused. Locks, in the order of `storeSuggestions`: the databases of every asset the
 * key's rows name (both ends of a link) `FOR SHARE`, the key's advisory lock, then the rows `FOR UPDATE` in id order. A row is
 * locked only by a transaction that shares every database it names, so only the ids of the first read are locked, never the caller's.
 * A call that names no waiting row of the key takes no lock.
 */
internal suspend fun withdrawSuggestions(clientId: UInt, ids: List<UInt>, maxPending: Int): Withdrawal {
    val wanted = ids.distinct()
    // What a row names never changes, so the read that says which databases to lock needs no lock of its own.
    val named = SqlText("SELECT id, asset_id, target_id FROM suggestions WHERE status = 'PENDING' AND client_id = ").bind(clientId)
        .sql(" AND id = ").bindAnyId(wanted).rows { Triple(it.id("id"), it.id("asset_id"), it.idOrNull("target_id")) }
    val deleted = if (named.isEmpty()) emptySet() else deleteWaiting(clientId, named)
    return Withdrawal(deleted.size, wanted.filterNot { it in deleted }, pendingCount(clientId), maxPending)
}

/** Locks and deletes the rows of [named] (id, asset, the other end of a link) that are still waiting, and says which went. */
private suspend fun deleteWaiting(clientId: UInt, named: List<Triple<UInt, UInt, UInt?>>): Set<UInt> {
    shareDatabasesOf(named.flatMapTo(HashSet()) { listOfNotNull(it.second, it.third) })
    lockKey(clientId)
    // A later statement than the locks: a row that a person decided, or that the key replaced, meanwhile is not there any more.
    val locked = SqlText("SELECT id FROM suggestions WHERE status = 'PENDING' AND client_id = ").bind(clientId)
        .sql(" AND id = ").bindAnyId(named.map { it.first }).sql(" ORDER BY id FOR UPDATE").rows { it.id("id") }.toSet()
    if (locked.isNotEmpty()) SqlText("DELETE FROM suggestions WHERE id = ").bindAnyId(locked).execute()
    return locked
}
