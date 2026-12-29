package ch.nokillswit.suggestions

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.inSoundDatabase
import ch.nokillswit.catalog.shareDatabasesOf
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull

/** What a key's withdrawal did: the ids that were deleted (in id order) and that were left, and what the key has waiting now. */
data class Withdrawal(val deleted: List<UInt>, val notWaiting: List<UInt>, val pending: Int, val limit: Int) {
    val withdrawn: Int get() = deleted.size
}

/**
 * Deletes those of [ids] that are suggestions of the key [clientId] still waiting, and nothing else: another key's, a decided one, a
 * closed, replaced or unknown id is left and told alike in [Withdrawal.notWaiting], so nothing can be probed. A rejected row is never
 * reached, so what a person said no to stays refused. A row that names an asset [reach] does not see is, for the key, an unknown
 * id: it is told as one and stays waiting; [Withdrawal.pending] counts it like every row of the key. What may be changed plays no
 * part. Locks, in the order of `storeSuggestions`: the databases of every asset the key's rows name (both ends of a link)
 * `FOR SHARE`, the key's advisory lock, then the rows `FOR UPDATE` in id order. A row is locked only by a transaction that shares
 * every database it names, so only the ids of the first read are locked, never the caller's. A call that names no waiting row of
 * the key takes no lock.
 */
internal suspend fun withdrawSuggestions(clientId: UInt, ids: List<UInt>, reach: Reach, maxPending: Int): Withdrawal {
    val wanted = ids.distinct()
    // What a row names never changes, so the read that says which databases to lock needs no lock of its own.
    val named = waitingNamed(clientId, wanted, reach).rows { Triple(it.id("id"), it.id("asset_id"), it.idOrNull("target_id")) }
    val deleted = if (named.isEmpty()) emptySet() else deleteWaiting(clientId, named)
    return Withdrawal(deleted.toList(), wanted.filterNot { it in deleted }, pendingCount(clientId), maxPending)
}

/**
 * The statement of the first read: which of [ids] are waiting rows of the key, with the assets each names, of those only that
 * [reach] sees all the assets of.
 */
internal fun waitingNamed(clientId: UInt, ids: List<UInt>, reach: Reach): SqlText {
    val statement = SqlText("SELECT id, asset_id, target_id FROM suggestions WHERE status = 'PENDING' AND client_id = ").bind(clientId)
        .sql(" AND id = ").bindAnyId(ids)
    reach.seenAsset("suggestions.asset_id")?.let { statement.sql(" AND ").add(it) }
    reach.seenAsset("suggestions.target_id")?.let { statement.sql(" AND (suggestions.kind <> 'LINK' OR ").add(it).sql(")") }
    return statement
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

/**
 * Makes the rejected suggestion [id] wait again, as the person [actingUserId] asks: the same row with the same content, first date
 * and base, so its condition is judged like any waiting one. Who rejected it, when and why are forgotten on the row. [seenDecidedAt]
 * is the `decidedAt` of the rejection the person saw: a rejection made since is another decision, which they have not read. The
 * answers, each before the next: `403` for a service account, `404` (no such suggestion, or one about an asset that is DELETED),
 * then `409` for one that is not rejected, one rejected again since, a link whose other end left the catalog or a removal of a
 * reference to Toadie that is gone, and a fact the key has another suggestion waiting about.
 * Locks in the order of `storeSuggestions`: the databases of both ends `FOR SHARE`, the key's advisory lock, the row `FOR UPDATE`.
 * The key's lock makes the last answer exact: the key's own suggestions are stored under it, and so is another reopen.
 */
internal suspend fun reopenSuggestion(id: UInt, seenDecidedAt: Long, actingUserId: UInt): Reopened {
    requireHumanDecider(actingUserId)
    // What a row names never changes, so the read that says which databases and which key to lock needs no lock of its own.
    val named = SqlText(
        "SELECT sg.client_id, sg.asset_id, sg.target_id FROM suggestions sg JOIN assets a ON a.id = sg.asset_id " +
            "WHERE a.state <> 'DELETED' AND ${inSoundDatabase("a")} AND ${soundSuggestion("sg")} AND sg.id = ",
    ).bind(id).rows { Triple(it.id("client_id"), it.id("asset_id"), it.idOrNull("target_id")) }.singleOrNull() ?: notFound(id)
    val (clientId, assetId, targetId) = named
    shareDatabasesOf(listOfNotNull(assetId, targetId))
    lockKey(clientId)
    // A later statement than the locks: a delete of the database or another reopen that went first is seen here.
    val row = SqlText(
        "SELECT sg.status, sg.subject, sg.decided_by, sg.decided_at, a.state AS asset_state, ta.state AS target_state, " +
            "$REFERENCE_TO_REMOVE_GONE AS reference_gone " +
            "FROM suggestions sg JOIN assets a ON a.id = sg.asset_id LEFT JOIN assets ta ON ta.id = sg.target_id WHERE sg.id = ",
    ).bind(id).sql(" FOR UPDATE OF sg").rows {
        LockedToReopen(
            status = it.text("status"),
            subject = it.text("subject"),
            rejectedBy = it.idOrNull("decided_by"),
            rejectedAt = it.longOrNull("decided_at"),
            assetState = it.text("asset_state"),
            targetState = it.textOrNull("target_state"),
            referenceGone = it.bool("reference_gone"),
        )
    }.singleOrNull()
    if (row == null || row.assetState == "DELETED") notFound(id)
    if (row.status != "REJECTED") {
        throw TypedConflictException("This suggestion is not a rejected one any more", NOT_REJECTED_PROBLEM_TYPE)
    }
    if (row.rejectedAt != seenDecidedAt) {
        throw TypedConflictException("This suggestion was reopened and rejected again since", DECIDED_AGAIN_PROBLEM_TYPE)
    }
    if (row.targetState == "DELETED") {
        throw TypedConflictException("The other end of this link has left the catalog", END_GONE_PROBLEM_TYPE)
    }
    if (row.referenceGone) throw TypedConflictException("The reference to remove is gone", END_GONE_PROBLEM_TYPE)
    requireFactFree(clientId, assetId, row.subject)
    SqlText(
        "UPDATE suggestions SET status = 'PENDING', decided_by = NULL, decided_at = NULL, reason = NULL, edited = FALSE WHERE id = ",
    ).bind(id).execute()
    return Reopened(clientId, checkNotNull(row.rejectedBy) { "rejected suggestion $id without a decider" })
}

private class LockedToReopen(
    val status: String,
    val subject: String,
    val rejectedBy: UInt?,
    val rejectedAt: Long?,
    val assetState: String,
    val targetState: String?,
    val referenceGone: Boolean,
)

/** The message approving one suggestion answers with. */
private fun notFound(id: UInt): Nothing = throw NotFoundException("Suggestion $id not found")

/** One fact waits once for a key (`uq_suggestions_pending_fact`). */
private suspend fun requireFactFree(clientId: UInt, assetId: UInt, subject: String) {
    val waiting = SqlText("SELECT id FROM suggestions WHERE status = 'PENDING' AND client_id = ").bind(clientId)
        .sql(" AND asset_id = ").bind(assetId).sql(" AND subject = ").bind(subject).sql(" LIMIT 1").rows { it.id("id") }
    if (waiting.isNotEmpty()) {
        throw TypedConflictException(
            "The key has another suggestion waiting about the same; decide that one first",
            FACT_WAITING_PROBLEM_TYPE,
        )
    }
}
