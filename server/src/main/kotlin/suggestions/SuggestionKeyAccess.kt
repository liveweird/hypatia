package ch.nokillswit.suggestions

import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.text
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.keyReachRowsByClient

/*
 * Whether the key that made a waiting suggestion could still make it, after an administrator changed its access. What a key may
 * change is judged by `catalog/Reach.kt` alone, so nothing of that rule is written here or in SQL.
 */

/** What a key may do and reach at this moment. */
private class KeyNow(val scope: IntegrationScope, val reach: Reach)

/**
 * [rows] with `keyNarrowed` set on each pending one of a key that is not revoked and could not suggest it today. In the caller's
 * transaction: no statement when no row is of that sort, one for their keys, and one more for the lists of those of them that do
 * not reach everything.
 */
internal suspend fun markNarrowedKeys(rows: List<SuggestionResponse>): List<SuggestionResponse> {
    fun SuggestionResponse.isAsked() = status == SuggestionStatus.PENDING && !client.revoked
    val asked = rows.filter { it.isAsked() }.mapTo(HashSet()) { it.client.id }
    if (asked.isEmpty()) return rows
    val keys = keysNow(asked)
    return rows.map { if (it.isAsked()) it.copy(keyNarrowed = !keys.getValue(it.client.id).couldSuggest(it)) else it }
}

private suspend fun keysNow(clientIds: Collection<UInt>): Map<UInt, KeyNow> {
    class Stored(val id: UInt, val scope: IntegrationScope, val seesAll: Boolean, val changesAll: Boolean)

    val stored = SqlText("SELECT id, scope, sees_all, changes_all FROM integration_clients WHERE id = ").bindAnyId(clientIds).rows {
        Stored(it.id("id"), IntegrationScope.valueOf(it.text("scope").uppercase()), it.bool("sees_all"), it.bool("changes_all"))
    }
    val limited = stored.filterNot { it.seesAll && it.changesAll }.map { it.id }
    val listed = if (limited.isEmpty()) emptyMap() else keyReachRowsByClient(limited)
    return stored.associate { it.id to KeyNow(it.scope, Reach.of(it.seesAll, it.changesAll, listed[it.id].orEmpty())) }
}

/** A link whose other end has left the catalog is judged by its start alone, like every other fact by its asset. */
private fun KeyNow.couldSuggest(row: SuggestionResponse): Boolean {
    if (scope < IntegrationScope.WRITE) return false
    val linkKind = row.linkKind
    val target = row.target
    return if (linkKind != null && target != null) {
        reach.changesLink(linkKind, row.asset, target)
    } else {
        reach.changes(row.asset.databaseId)
    }
}
