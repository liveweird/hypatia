package ch.nokillswit.suggestions

import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.ClassificationRef
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.infra.paging.PageResponse
import kotlinx.serialization.Serializable

/*
 * What an agent proposes about an asset (migration V11), one row per fact. A suggestion is not metadata: nothing that reads the
 * confirmed metadata reads this package's table (`SuggestionSeparationTest`), and only a person's approval turns one into metadata.
 * Every enum's constants are the stored text.
 */

/** How many suggestions one key may have waiting; beyond it a call is a `409`, so one runaway agent cannot bury the reviewers. */
const val MAX_PENDING_PER_KEY = 2_000

/** [LINK] is stored from the step that suggests links on; the list already speaks it. */
enum class SuggestionKind { DESCRIPTION, ORIGIN, ORIGIN_NOTE, CLASSIFICATION, LINK }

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
 * catalog now says the same, [refused] were not stored because a person rejected the same content before. [pending] is what the key
 * has waiting afterwards, out of [limit].
 */
data class SuggestOutcome(
    val suggested: Int,
    val unchanged: Int,
    val withdrawn: Int,
    val pending: Int,
    val limit: Int,
    val refused: List<SuggestionRefusal> = emptyList(),
)

/**
 * A fact an agent suggested that a person had rejected already, with the newest such rejection: the same asset, the same fact
 * ([subject], as stored) and the same content, by any key. [reason] is what the person said, or null when they said nothing, and
 * [rejectedAt] is when (epoch milliseconds). The key's own pending row for the fact, if it has one, is left as it is.
 */
data class SuggestionRefusal(
    val assetId: UInt,
    val kind: SuggestionKind,
    val subject: String,
    val reason: String?,
    val rejectedAt: Long,
)

/**
 * Whether a PENDING suggestion could be approved now, computed from the catalog every time and never stored (the one definition is
 * `SUGGESTION_CONDITION` in `SuggestionReads.kt`; the first that holds wins, in this order of seriousness):
 * - [ASSET_REMOVED] the asset (for a link, either end) is no longer active;
 * - [CLASSIFICATION_GONE] the classification was deleted;
 * - [ALREADY_SO] the catalog already says it;
 * - [CHANGED_SINCE] a text or an origin changed after the suggestion was made, so it would replace something else; or the asset's
 *   history says somebody gave or took this very classification since, even if it is as it was now;
 * - [RIVAL] another pending suggestion is about the same fact of the same asset; only another key's row can be, because a key has
 *   one pending row per fact. A revoked key's row still is one;
 * - [OK] none of those.
 */
enum class SuggestionCondition { OK, ASSET_REMOVED, CLASSIFICATION_GONE, ALREADY_SO, CHANGED_SINCE, RIVAL }

/** The confirmed value of the field a text or origin suggestion would replace, as it is now; both null for the other kinds. */
@Serializable
data class SuggestionCurrent(val text: String?, val origin: DataOrigin?)

/** The key that made a suggestion; [revoked] keys keep their pending suggestions. */
@Serializable
data class SuggestionClient(val id: UInt, val name: String, val revoked: Boolean)

/**
 * One suggestion as a reviewer sees it. [asset] and [target] are where things are NOW (a rename is followed); [suggestedPath] and
 * [suggestedTargetPath] are where they were when it was suggested. A suggestion whose asset left the catalog with its database is
 * in no list at all; a link's [target] is null when the other end is gone, and the remembered path says where it was. [table] is a
 * column's table, for grouping, null for a table or a schema. The link fields are null for every other kind.
 */
@Serializable
data class SuggestionResponse(
    val id: UInt,
    val status: SuggestionStatus,
    val kind: SuggestionKind,
    val action: SuggestionAction,
    val asset: AssetRef,
    val table: AssetRef?,
    val suggestedPath: String,
    val suggestedTargetPath: String?,
    val text: String?,
    val origin: DataOrigin?,
    val classification: ClassificationRef?,
    val linkKind: LinkKind?,
    val target: AssetRef?,
    val transformation: LinkTransformation?,
    val linkId: UInt?,
    val current: SuggestionCurrent,
    val condition: SuggestionCondition?,
    val assetRevision: Long,
    val client: SuggestionClient,
    val createdAt: Long,
    val decidedByName: String?,
    val decidedAt: Long?,
    val reason: String?,
    val edited: Boolean,
)

typealias SuggestionPage = PageResponse<SuggestionResponse>

/** What a person says to reject suggestions: which, and optionally why in one line (`requireReason` judges it). */
@Serializable
data class SuggestionRejectRequest(val ids: List<UInt>, val reason: String? = null)

/** What a person says to approve suggestions: which. */
@Serializable
data class SuggestionApproveRequest(val ids: List<UInt>)

/**
 * Why a suggestion of a decision was left as it was; a person never learns which of the ways it stopped waiting ([NOT_PENDING]).
 * The next four are the [SuggestionCondition] that kept an approval from applying it; [LIMIT] is the asset's 50 classifications;
 * [LINK_REFUSED] is every suggested link, which no step can approve yet (the step that suggests links replaces it with the reasons a
 * link is refused for).
 */
enum class SuggestionSkipReason { NOT_PENDING, CHANGED_SINCE, RIVAL, ASSET_REMOVED, CLASSIFICATION_GONE, LIMIT, LINK_REFUSED }

@Serializable
data class SuggestionSkip(val id: UInt, val why: SuggestionSkipReason)

/**
 * What a decision did: how many suggestions it [decided], how many assets it [changed] (always 0 for a rejection) and the ids it
 * [skipped], each once, in the order they were sent. A partial outcome is a `200`.
 */
@Serializable
data class SuggestionDecisionResponse(val decided: Int, val changed: Int, val skipped: List<SuggestionSkip>)
