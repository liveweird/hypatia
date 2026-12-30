package ch.nokillswit.suggestions

import ch.nokillswit.authz.ForbiddenException
import ch.nokillswit.catalog.optionalText
import ch.nokillswit.catalog.shareDatabasesOf
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.idOrNull
import ch.nokillswit.infra.validation.requireNoInvisibleCharacters
import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException

/*
 * Deciding suggestions, in the caller's transaction (`SuggestionService` opens it). The steps are separate functions because a
 * rejection and an approval take the same three: refuse a service account, lock what is to be decided, mark what was decided. The
 * text of a reason is never in a message.
 */

/** How many suggestions one decision may name; the same bound as every other bulk write of the catalog. */
const val MAX_DECISION_IDS = 500

/** The longest reason a person gives for rejecting a suggestion; the column holds it. */
const val MAX_REASON_LENGTH = 500

/**
 * No service account decides a suggestion, whoever calls: the check is the service's, not the route's, and comes before anything is
 * read, so it wins over a `400` for the same call. An unknown or deleted user is refused alike. The table only stops a key from
 * deciding its OWN suggestion (`ck_suggestions_decider`); it cannot know that another service account is one.
 */
internal suspend fun requireHumanDecider(userId: UInt) {
    val serviceAccount = SqlText("SELECT service_account FROM users WHERE NOT marked_as_deleted AND id = ").bind(userId)
        .rows { it.bool("service_account") }.singleOrNull()
    if (serviceAccount != false) throw ForbiddenException("Only a person decides a suggestion")
}

/** The ids of a decision: one to [MAX_DECISION_IDS], each once, in the order they were sent. */
internal fun requireDecisionIds(ids: List<UInt>): List<UInt> {
    if (ids.isEmpty() || ids.size > MAX_DECISION_IDS) throw BadRequestException("ids must contain between 1 and $MAX_DECISION_IDS ids")
    return ids.distinct()
}

/**
 * The reason of a rejection: one trimmed line of at most [MAX_REASON_LENGTH] characters; blank is none. An agent reads it (it says
 * why something was refused), so, unlike what a person types into a field, it is refused when it hides characters
 * (`requireNoInvisibleCharacters`, judged before the text is trimmed).
 */
internal fun requireReason(reason: String?): String? {
    requireNoInvisibleCharacters(reason, "reason")
    return optionalText(reason?.let { sanitizeSingleLine(it, "reason") }, "reason", MAX_REASON_LENGTH)
}

/**
 * Of [ids], those that are PENDING now, locked `FOR UPDATE` in id order until the transaction ends; every other id is not decided
 * (see [skippedAsNotPending]). Locks, in this order (`.claude/docs/persistence.md`): the databases of every asset the rows name
 * (the asset AND the other end of a link) `FOR SHARE`, then the rows. The databases come first, and come from a read that locks
 * nothing, because that read is the only way to know which to take: what a row names never changes.
 *
 * A row is locked only by a transaction that shares EVERY database it names, so whoever holds one cannot be waiting for a database
 * another holder of that row has, and rows are always taken in id order. A row whose asset is DELETED is left out although it is
 * pending: it is in no list, so for a decider it is not there.
 */
internal suspend fun lockPendingForDecision(ids: List<UInt>): Set<UInt> {
    val named = SqlText("SELECT id, asset_id, target_id FROM suggestions WHERE id = ").bindAnyId(ids).rows {
        Triple(it.id("id"), it.id("asset_id"), it.idOrNull("target_id"))
    }
    if (named.isEmpty()) return emptySet()
    shareDatabasesOf(named.flatMapTo(HashSet()) { listOfNotNull(it.second, it.third) })
    // Only the rows whose databases were just shared: the ids this statement read, never the caller's, which may name more.
    return SqlText(
        """SELECT sg.id FROM suggestions sg JOIN assets a ON a.id = sg.asset_id
            WHERE sg.status = 'PENDING' AND a.state <> 'DELETED' AND sg.id = """,
    ).bindAnyId(named.map { it.first }).sql(" ORDER BY sg.id FOR UPDATE OF sg").rows { it.id("id") }.toSet()
}

/** What a decision reports for every id it did not decide: nothing says whether it was decided, replaced, closed or never there. */
internal fun skippedAsNotPending(ids: List<UInt>, decided: Set<UInt>): List<SuggestionSkip> =
    ids.filter { it !in decided }.map { SuggestionSkip(it, SuggestionSkipReason.NOT_PENDING) }

/**
 * Marks locked rows [ids] as decided by [decidedBy] now; the reason is null unless a person rejected them with one, and [edited] is
 * true only for one approval whose person changed the value (the row's own content stays the agent's). A reference whose entity left
 * ([KEPT_ENTITY_LEFT]) was decided by its names, perhaps of another entity by then, so the row keeps the id no longer and the
 * decision is remembered by the names (`sameContent`).
 */
internal suspend fun markDecided(ids: Set<UInt>, status: SuggestionStatus, decidedBy: UInt, reason: String?, edited: Boolean = false) {
    if (ids.isEmpty()) return
    val sql = SqlText("UPDATE suggestions sg SET status = ").bind(status.name).sql(", decided_by = ").bind(decidedBy)
        .sql(", edited = ").bind(edited).sql(", decided_at = ").bind(System.currentTimeMillis()).sql(", reason = ")
    (reason?.let { sql.bind(it) } ?: sql.sql("NULL"))
        .sql(", toadie_id = CASE WHEN $KEPT_ENTITY_LEFT THEN NULL ELSE sg.toadie_id END")
        .sql(", toadie_ids_era = CASE WHEN $KEPT_ENTITY_LEFT THEN NULL ELSE sg.toadie_ids_era END WHERE sg.id = ").bindAnyId(ids).execute()
}

/** The keys that made the suggestions [ids], each once, in order: what the audit event of a decision names. */
internal suspend fun clientIdsOf(ids: Set<UInt>): List<UInt> {
    if (ids.isEmpty()) return emptyList()
    return SqlText("SELECT DISTINCT client_id FROM suggestions WHERE id = ").bindAnyId(ids).sql(" ORDER BY client_id")
        .rows { it.id("client_id") }
}

/** Rejects the pending suggestions among [ids]; the others are reported and the rest still go. */
internal suspend fun rejectSuggestions(ids: List<UInt>, reason: String?, actingUserId: UInt): Rejected {
    requireHumanDecider(actingUserId)
    val wanted = requireDecisionIds(ids)
    val why = requireReason(reason)
    val locked = lockPendingForDecision(wanted)
    markDecided(locked, SuggestionStatus.REJECTED, actingUserId, why)
    return Rejected(SuggestionDecisionResponse(locked.size, 0, skippedAsNotPending(wanted, locked)), clientIdsOf(locked))
}

/**
 * Closes, without a decision, every PENDING suggestion about an asset of [databaseId] (or, for a link, ending in it), because the
 * database leaves the catalog and its assets with it. Runs in the transaction of `DatabaseService.delete`, which holds the
 * database's row `FOR UPDATE` and so cannot share it with anybody: no other transaction holds a lock on a row that names this
 * database (the rule of [lockPendingForDecision], which every writer of these rows follows). Two deletes that name the same link
 * row between their databases do not share a database, so what serialises them is the advisory lock `hypatia.asset_links`, which
 * `removeLinksOfDatabase` takes BEFORE this runs: the order of the two calls in `DatabaseService.delete` matters. The rows are
 * locked in id order before the update anyway, because a plain UPDATE takes them in no order. The deleter is recorded as who
 * closed them.
 */
internal suspend fun closeSuggestionsOfDatabase(databaseId: UInt, actingUserId: UInt) {
    val open = SqlText(
        """SELECT sg.id FROM suggestions sg JOIN assets a ON a.id = sg.asset_id LEFT JOIN assets t ON t.id = sg.target_id
            WHERE sg.status = 'PENDING' AND (a.database_id = """,
    ).bind(databaseId).sql(" OR t.database_id = ").bind(databaseId).sql(") ORDER BY sg.id FOR UPDATE OF sg")
        .rows { it.id("id") }.toSet()
    markDecided(open, SuggestionStatus.OBSOLETE, actingUserId, reason = null)
}
