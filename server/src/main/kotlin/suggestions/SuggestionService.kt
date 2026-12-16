package ch.nokillswit.suggestions

import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.toPage
import io.ktor.util.AttributeKey
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val SuggestionServiceKey = AttributeKey<SuggestionService>("SuggestionService")

/**
 * What agents propose, waiting for a person. [maxPending] is a parameter so a test can use a small one; the default is the rule.
 */
class SuggestionService(private val database: R2dbcDatabase, private val maxPending: Int = MAX_PENDING_PER_KEY) {
    /**
     * Stores [facts] for the key [clientId], whose service account is [suggestedBy], or none of them (`SuggestionWrites.kt` says
     * when). Nothing the catalog says is touched: no metadata, no revision, no history.
     */
    suspend fun suggest(clientId: UInt, suggestedBy: UInt, facts: List<SuggestedFact>): SuggestOutcome =
        suspendTransaction(database) { storeSuggestions(clientId, suggestedBy, facts, maxPending) }

    /** One page of the suggestions matching [filter]; the count and the rows are read together, on one predicate. */
    suspend fun list(filter: SuggestionFilter, paging: PageRequest): SuggestionPage = suspendTransaction(database) {
        val (items, total) = suggestionPage(filter, paging)
        paging.toPage(items, total)
    }
}
