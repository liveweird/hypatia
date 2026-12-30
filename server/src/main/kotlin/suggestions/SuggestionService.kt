package ch.nokillswit.suggestions

import ch.nokillswit.catalog.AssetEvents
import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.toPage
import io.ktor.util.AttributeKey
import io.r2dbc.spi.IsolationLevel
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val SuggestionServiceKey = AttributeKey<SuggestionService>("SuggestionService")

/**
 * What agents propose, waiting for a person. [maxPending] is a parameter so a test can use a small one; the default is the rule.
 */
class SuggestionService(private val database: R2dbcDatabase, private val maxPending: Int = MAX_PENDING_PER_KEY) {
    private val events = EventLog(database, AssetEvents)

    /**
     * Stores [facts] for the key [clientId], whose service account is [suggestedBy], or none of them (`SuggestionWrites.kt` says
     * when; [reach] is the key's). Nothing the catalog says is touched: no metadata, no revision, no history.
     */
    suspend fun suggest(clientId: UInt, suggestedBy: UInt, facts: List<SuggestedFact>, reach: Reach): SuggestOutcome =
        suspendTransaction(database) { storeSuggestions(clientId, suggestedBy, facts, maxPending, reach) }

    /**
     * Deletes the waiting suggestions of the key [clientId] among [ids] that [reach] sees; every other id is left and never an
     * error (`SuggestionTakeBack.kt` says what "its own" is and which locks are taken).
     */
    suspend fun withdraw(clientId: UInt, ids: List<UInt>, reach: Reach): Withdrawal =
        suspendTransaction(database) { withdrawSuggestions(clientId, ids, reach, maxPending) }

    /**
     * Rejects the pending suggestions among [ids] as the person [actingUserId], with one optional [reason] (one line). A service
     * account is refused first, whatever the call says; the others are `NOT_PENDING` in the answer and never an error. A reason
     * that hides characters (`requireNoInvisibleCharacters`) is a `400`: an agent reads it. The answer carries the keys whose
     * suggestions were rejected, for the audit event.
     */
    suspend fun reject(ids: List<UInt>, reason: String?, actingUserId: UInt): Rejected =
        suspendTransaction(database) { rejectSuggestions(ids, reason, actingUserId) }

    /**
     * A rejected suggestion waits again, as the person [actingUserId] asks, who saw it rejected at [seenDecidedAt]
     * (`SuggestionTakeBack.kt`).
     */
    suspend fun reopen(id: UInt, seenDecidedAt: Long, actingUserId: UInt): Reopened =
        suspendTransaction(database) { reopenSuggestion(id, seenDecidedAt, actingUserId) }

    /**
     * Approves the pending suggestions among [ids] as the person [actingUserId], who becomes the author of what is entered
     * (`SuggestionApproval.kt` says what is applied, what is only marked and what is left; `SuggestionLinkApproval.kt` how a link
     * is, `SuggestionReferenceApproval.kt` how a reference to Toadie is). A service account is refused first, whatever the call
     * says; an id that is not pending, or a suggestion that cannot be applied, is in the answer and never an error.
     */
    suspend fun approve(ids: List<UInt>, actingUserId: UInt): Approval =
        deciding { approveSuggestions(ids, actingUserId, events) }

    /**
     * Approves suggestion [id] as the person [actingUserId], perhaps with another value than the agent's, perhaps over a newer one
     * (`SuggestionApproveOne.kt` says when each is allowed). Unlike [approve] an id that cannot be approved is an error: `404`, `409`.
     */
    suspend fun approveOne(id: UInt, request: SuggestionApproveOneRequest, actingUserId: UInt): SingleApproval =
        deciding { approveOneSuggestion(id, request, actingUserId, events) }

    /** READ COMMITTED, so that what is judged after waiting for a lock is what its holder committed. */
    private suspend fun <T> deciding(block: suspend () -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) { block() }

    /** One page of the suggestions matching [filter]; the count and the rows are read together, on one predicate. */
    suspend fun list(filter: SuggestionFilter, paging: PageRequest): SuggestionPage = suspendTransaction(database) {
        val (items, total) = suggestionPage(filter, paging)
        paging.toPage(items, total)
    }

    /**
     * How many suggestions wait about each of the tables and columns [ids] (`SuggestionCounts.kt`: the number is the `total` of the
     * list of suggestions narrowed to that table or column), in one statement.
     */
    suspend fun counts(ids: List<UInt>): SuggestionCounts = suspendTransaction(database, readOnly = true) { waitingCounts(ids) }

    /**
     * The lines that the waiting link suggestions make between [nodeIds] of the graph at [level] (`SuggestedGraphLinks.kt`): where
     * they run and how many, never what was suggested. For a person's graph only.
     */
    suspend fun graphLinks(level: GraphLevel, nodeIds: List<UInt>, limit: Int = MAX_SUGGESTED_GRAPH_LINES): SuggestedGraphLinks =
        suspendTransaction(database, readOnly = true) { suggestedGraphLinks(level, nodeIds, limit) }

    /**
     * One page of the suggestions of the key [clientId] and of NOBODY else's, as that key reads them (`OwnSuggestion`): the key comes
     * from the authenticated principal and replaces any key [filter] carries, so no argument of a caller can widen it. A person
     * who decided is not in the answer, neither is another key, and neither is a suggestion that names an asset [reach] does not see.
     */
    suspend fun listOwn(clientId: UInt, filter: SuggestionFilter, paging: PageRequest, reach: Reach): PageResponse<OwnSuggestion> =
        suspendTransaction(database, readOnly = true) {
            val (rows, total) = listedPage(filter.copy(clientId = clientId), paging, reach)
            paging.toPage(rows.map { it.toOwn() }, total)
        }

    /**
     * What the key [clientId] may know of the pending suggestions about [assetId] and the links from or to it: its own newest
     * [limit] and their number, and the number only of the pending ones of other keys; both of those only that [reach] sees. One
     * statement when it has none of its own.
     */
    suspend fun aboutAsset(clientId: UInt, assetId: UInt, limit: Int, reach: Reach): SuggestionsAbout =
        suspendTransaction(database, readOnly = true) {
            val found = pendingAbout(clientId, assetId, limit, reach)
            // A row an approval or a rejection took from PENDING since the count is no longer one that waits; the cut is the limit's.
            val waiting = found.own.filter { it.response.status == SuggestionStatus.PENDING }
            SuggestionsAbout(waiting.map { it.toOwn() }, found.ownTotal > limit, found.ofOthers)
        }
}

private fun ListedSuggestion.toOwn(): OwnSuggestion {
    val row = response
    return OwnSuggestion(
        id = row.id,
        status = row.status,
        path = row.asset.path,
        fact = factName(
            row.kind,
            row.action,
            subject,
            classificationKey = { id -> row.classification?.takeIf { it.id == id }?.key },
            pathOf = { id -> row.target?.takeIf { it.id == id }?.path ?: row.suggestedTargetPath },
            // As the key wrote it, never the names the entity has now.
            reference = asWritten,
        ),
        action = row.action,
        text = row.text,
        origin = row.origin,
        transformation = row.transformation,
        owner = row.owner?.key,
        // A key never sees RIVAL: it would tell it, by flipping its own value, what another key has waiting. To the agent it is OK.
        condition = row.condition?.let { if (it == SuggestionCondition.RIVAL) SuggestionCondition.OK else it },
        decidedAt = row.decidedAt,
        reason = row.reason,
        edited = row.edited,
    )
}
