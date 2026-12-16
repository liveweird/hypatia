package ch.nokillswit.suggestions

import ch.nokillswit.catalog.DataOrigin

/*
 * What an agent proposes about an asset (migration V11), one row per fact. A suggestion is not metadata: nothing that reads the
 * confirmed metadata reads this package's table (`SuggestionSeparationTest`), and only a person's approval turns one into metadata.
 * Every enum's constants are the stored text.
 */

/** How many suggestions one key may have waiting; beyond it a call is a `409`, so one runaway agent cannot bury the reviewers. */
const val MAX_PENDING_PER_KEY = 2_000

enum class SuggestionKind { DESCRIPTION, ORIGIN, ORIGIN_NOTE, CLASSIFICATION }

enum class SuggestionAction { SET, CLEAR, ADD, REMOVE }

/** [OBSOLETE] is closed without a decision. */
enum class SuggestionStatus { PENDING, APPROVED, REJECTED, OBSOLETE }

/**
 * One proposed fact about one asset. A text arrives as the agent wrote it and is judged like the same text typed by hand (limits,
 * control characters); a blank one proposes to clear the field.
 */
sealed interface SuggestedFact {
    val assetId: UInt
}

data class SuggestedDescription(override val assetId: UInt, val text: String?) : SuggestedFact

data class SuggestedOrigin(override val assetId: UInt, val origin: DataOrigin?) : SuggestedFact

data class SuggestedOriginNote(override val assetId: UInt, val text: String?) : SuggestedFact

/** [add] proposes to give the asset the classification, otherwise to take it off. */
data class SuggestedClassification(override val assetId: UInt, val classificationId: UInt, val add: Boolean) : SuggestedFact

/**
 * What one call did, in facts: [suggested] stored (a correction counts, and replaces the key's row), [unchanged] needed nothing
 * (the same as the key's own pending row, or as what the catalog already says), [withdrawn] took back a pending row because the
 * catalog now says the same. [pending] is what the key has waiting afterwards, out of [limit].
 */
data class SuggestOutcome(val suggested: Int, val unchanged: Int, val withdrawn: Int, val pending: Int, val limit: Int)
