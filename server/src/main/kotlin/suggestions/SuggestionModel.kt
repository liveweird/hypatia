package ch.nokillswit.suggestions

import ch.nokillswit.catalog.AssetRef
import ch.nokillswit.catalog.ClassificationRef
import ch.nokillswit.catalog.DataOrigin
import ch.nokillswit.catalog.LinkChange
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.OwnerRef
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.ToadieState
import ch.nokillswit.infra.paging.PageResponse
import kotlinx.serialization.Serializable

/*
 * What an agent proposes about an asset (migration V11), one row per fact. A suggestion is not metadata: nothing that reads the
 * confirmed metadata reads this package's table (`SuggestionSeparationTest`), and only a person's approval turns one into metadata.
 * Every enum's constants are the stored text.
 */

/** How many suggestions one key may have waiting; beyond it a call is a `409`, so one runaway agent cannot bury the reviewers. */
const val MAX_PENDING_PER_KEY = 2_000

/**
 * [LINK] adds a link between two assets, removes one that people or agents entered, or changes its note and transformation. [OWNER]
 * sets (SET) or takes away (CLEAR) the owner of its own that a database, schema or table has (migration V23). [REFERENCE] adds a
 * reference to Toadie to a database, schema or table (ADD) or removes one of its own (REMOVE; migration V32).
 */
enum class SuggestionKind { DESCRIPTION, ORIGIN, ORIGIN_NOTE, CLASSIFICATION, LINK, OWNER, REFERENCE }

/**
 * [CHANGE] is of a LINK only, a correction: the row carries what the link would say afterwards, its note (`text_value`) and its
 * transformation, with the subject, `link_id` and other end of a removal (`unlink:<link id>`: the subject names the link, the action
 * says what happens to it) and no base hash.
 */
enum class SuggestionAction { SET, CLEAR, ADD, REMOVE, CHANGE }

/** [OBSOLETE] is closed without a decision. */
enum class SuggestionStatus { PENDING, APPROVED, REJECTED, OBSOLETE }

/**
 * One proposed fact. A text arrives as the agent wrote it and is judged like the same text typed by hand (limits, control
 * characters); a blank one proposes to clear the field.
 */
sealed interface SuggestedFact

/** A fact about the metadata of one asset. */
sealed interface SuggestedMetadata : SuggestedFact {
    val assetId: UInt
}

data class SuggestedDescription(override val assetId: UInt, val text: String?) : SuggestedMetadata

data class SuggestedOrigin(override val assetId: UInt, val origin: DataOrigin?) : SuggestedMetadata

data class SuggestedOriginNote(override val assetId: UInt, val text: String?) : SuggestedMetadata

/** [add] proposes to give the asset the classification, otherwise to take it off. */
data class SuggestedClassification(override val assetId: UInt, val classificationId: UInt, val add: Boolean) : SuggestedMetadata

/**
 * [ownerId] proposes to give the asset's OWN owner (not an inherited one) to that owner, null to take it away. Only a database, a
 * schema or a table has one; an agent never creates or changes an owner.
 */
data class SuggestedOwner(override val assetId: UInt, val ownerId: UInt?) : SuggestedMetadata

/**
 * A link to add, judged like the same link entered by hand (`LinkRequest.normalized`, what a link may join, a link that is there
 * already). A DUPLICATES link is one fact whichever end is named first; its note is text like any other.
 */
data class SuggestedLink(val link: LinkRequest) : SuggestedFact

/** A link people or agents entered, to be removed; one a database declares cannot be (`409`), one that is not there is a `404`. */
data class SuggestedLinkRemoval(val linkId: UInt) : SuggestedFact

/**
 * A correction of a link people or agents entered, of its note and transformation; the row holds what the link would say afterwards.
 * One a database declares cannot be corrected (`409`), one that is not there is a `404`.
 */
data class SuggestedLinkChange(val change: LinkChange) : SuggestedFact

/**
 * A reference to Toadie to add to a database, schema or table, judged like one an agent adds at once (`ToadieReferenceEntry.AGENT`):
 * its names and note, and an entity the copy does not have while the copy can be asked (`400`). It keeps the names as they are given
 * and is not bound to an entity: what they mean is asked again whenever it is judged.
 */
data class SuggestedReferenceAddition(val assetId: UInt, val reference: ToadieReferenceRequest) : SuggestedFact

/** A reference to Toadie to remove from the asset it is said on; one that is not there is a `404`. */
data class SuggestedReferenceRemoval(val referenceId: UInt) : SuggestedFact

/** What a suggested reference is called by: how the asset relates to the entity, and the entity's two names. */
data class ReferenceNames(val kind: ToadieReferenceKind, val blueprint: String, val identifier: String)

/**
 * What one call did, in facts: [suggested] stored (a correction counts, and replaces the key's row), [unchanged] needed nothing
 * because the catalog already says it, [alreadyWaiting] were the same as the key's own pending row (which stays, with its old base),
 * [withdrawn] took back a pending row because the catalog now says the same, [refused] were not stored because a person rejected
 * the same content before. [pending] is what the key has waiting afterwards, out of [limit]. Only [suggested] and [alreadyWaiting]
 * are waiting for a person because of this call.
 */
data class SuggestOutcome(
    val suggested: Int,
    val unchanged: Int,
    val withdrawn: Int,
    val pending: Int,
    val limit: Int,
    val refused: List<SuggestionRefusal> = emptyList(),
    val alreadyWaiting: Int = 0,
)

/**
 * A fact an agent suggested that a person had rejected already, with the newest such rejection: the same asset, the same fact
 * ([subject], as stored, and what is done to it, [action]) and the same content, by any key. [reason] is what the person said, or
 * null when they said nothing, and [rejectedAt] is when (epoch milliseconds). The key's own pending row for the fact, if it has
 * one, is left as it is. [reference] is what the call named, for a reference to Toadie and null for every other kind.
 */
data class SuggestionRefusal(
    val assetId: UInt,
    val kind: SuggestionKind,
    val action: SuggestionAction,
    val subject: String,
    val reason: String?,
    val rejectedAt: Long,
    val reference: ReferenceNames?,
)

/**
 * Whether a PENDING suggestion could be approved now, computed from the catalog every time and never stored (the one definition is
 * `SUGGESTION_CONDITION` in `SuggestionReads.kt`; the first that holds wins, in this order of seriousness):
 * - [ASSET_REMOVED] the asset (for a link, either end, also of a removal) is no longer active;
 * - [CLASSIFICATION_GONE] the classification was deleted;
 * - [OWNER_GONE] the owner was deleted;
 * - [LINK_GONE] the link a correction names was deleted: there is nothing to change (a removal of it is [ALREADY_SO]). So is a
 *   correction row the app does not write: of a database's link, of a link of another kind or ends than the row says, or with a
 *   transformation on a kind that takes none;
 * - [ALREADY_SO] the catalog already says it (an owner is judged by the asset's OWN owner, never an inherited one; for a link: an edge to
 * add is there, whoever entered it and whatever its note or
 *   transformation say; a link to remove is gone; a link to change has this note and transformation; for a reference to Toadie: the
 *   asset has the same one of its own, whatever its note, or the one to remove is gone);
 * - [CHANGED_SINCE] a text or an origin changed after the suggestion was made, so it would replace something else; or the asset's
 *   history says somebody gave or took this very classification since, even if it is as it was now; or the asset's own owner is
 *   no longer the one it had (by identity: a renamed key is the same owner; fails closed without a recorded base); or the link to
 *   correct or to remove says another note or transformation than when it was read for it; or, for a link to add or to remove,
 *   somebody added, changed or removed this very edge since, or (for a removal) the database has declared it since; or the names of a
 *   reference to add meant an entity of Toadie then and mean another or none now, which is also so while Toadie is not read or a
 *   reading of it is held back;
 * - [REJECTED_BEFORE] a person rejected the same content, whichever key suggested it, and no person approved that content (unedited;
 *   for a reference to Toadie with whatever note) after that: what was said no to stays refused until a person says yes to it or
 *   reopens the rejected suggestion. Two texts are the same content when they look the same (`lookAlike` in `SuggestionMemory.kt`);
 *   the note of a link or a reference to add is no part of it, the note of a correction is;
 * - [RIVAL] another pending suggestion is about the same fact of the same asset (for a link: to add the edge that a pending removal
 *   would take away, or the reverse; for a reference to remove: to add the same one); only another key's row can be one of the
 *   same fact, because a key has one pending row per fact. A revoked key's row still is one;
 * - [OK] none of those.
 */
enum class SuggestionCondition {
    OK,
    ASSET_REMOVED,
    CLASSIFICATION_GONE,
    OWNER_GONE,
    LINK_GONE,
    ALREADY_SO,
    CHANGED_SINCE,
    REJECTED_BEFORE,
    RIVAL,
}

/**
 * The confirmed value of the field a suggestion would replace, as it is now: [text] and [origin] for the text and origin kinds,
 * [owner] (the asset's own, never an inherited one) for a suggestion about an owner or a reference to Toadie, for a correction or a
 * removal of a link its note ([text]) and [transformation] (both null once the link is gone), and for a removal of a reference to
 * Toadie that reference's note ([text], null once it is gone); null for the others. [toadieOwner] is for people only
 * (`markToadieOwners`): for a pending suggestion about an owner, the one that a team of Toadie gives the asset itself.
 */
@Serializable
data class SuggestionCurrent(
    val text: String?,
    val origin: DataOrigin?,
    val owner: OwnerRef? = null,
    val transformation: LinkTransformation? = null,
    val toadieOwner: OwnerRef? = null,
)

/**
 * The newest rejection of the same content as a pending suggestion that still stands (`standingRejection`): what the person said
 * ([reason], null when they said nothing), when ([rejectedAt], epoch milliseconds) and who ([rejectedByName]).
 */
@Serializable
data class EarlierRejection(val reason: String?, val rejectedAt: Long, val rejectedByName: String)

/**
 * The reference to Toadie a suggestion adds or removes ([referenceId] is the one to remove, null for an addition), for people. While
 * the reference to remove is there, [blueprint], [identifier], [title], [toadieState] and [goneSince] are what its asset's own list
 * says of it now. Otherwise, for an addition, [blueprint] and [identifier] are the names that the entity the suggestion means has
 * now (`SuggestionReferenceReads.kt`: the one it kept the id of, through renames, else the one its names mean), or, where it means
 * none, the names the agent gave; for a removal, the names the reference had when it was suggested. The other three are of that
 * entity, still in Toadie, so never GONE: `CURRENT`, `UNKNOWN` where the copy can be asked and has none, `NOT_READ` where it cannot
 * (Toadie is not read, or a reading is held back). [suggestedAs] are the names the agent gave a PENDING addition, only where
 * [blueprint] or [identifier] is not byte for byte what it gave. A key is never told any of these: its own suggestion is worded by
 * the names it gave, a removal by the reference's id (`factName`). [ownerEffect] is for people only too (`markOwnerEffects`): what
 * approving a pending `SAME` one would do to the owner that Toadie gives the asset, null when nothing.
 */
@Serializable
data class SuggestedReference(
    val kind: ToadieReferenceKind,
    val blueprint: String,
    val identifier: String,
    val referenceId: UInt?,
    val title: String?,
    val toadieState: ToadieState,
    val goneSince: Long?,
    val ownerEffect: ToadieOwnerEffect? = null,
    val suggestedAs: SuggestedAs? = null,
)

/** The blueprint and identifier a suggested reference was made with, where the entity it means goes by others now. */
@Serializable
data class SuggestedAs(val blueprint: String, val identifier: String)

/**
 * The owner that Toadie gives an asset by its own references ([toadieOwnerNow]) and the one it would give after a suggested change
 * ([toadieOwnerThen]), null for none. Neither is the asset's hand-set owner, which wins over both (`SuggestionCurrent.owner`).
 */
@Serializable
data class ToadieOwnerEffect(val toadieOwnerNow: OwnerRef?, val toadieOwnerThen: OwnerRef?)

/** The key that made a suggestion; [revoked] keys keep their pending suggestions. */
@Serializable
data class SuggestionClient(val id: UInt, val name: String, val revoked: Boolean)

/**
 * One suggestion as a reviewer sees it. [asset] and [target] are where things are NOW (a rename is followed); [suggestedPath] and
 * [suggestedTargetPath] are where they were when it was suggested. A suggestion whose asset left the catalog with its database is
 * in no list at all; a link's [target] is null when the other end is gone, and the remembered path says where it was. [table] is a
 * column's table, for grouping, null for a table or a schema. The link fields and [reference] are null for every other kind.
 * [createdAt] is when the fact was FIRST suggested: a correction of the key's own pending row keeps it (and its base), only a
 * withdrawal and a new suggestion start again. [earlierRejection] is, for a pending suggestion, the newest rejection of its content
 * that still stands, whatever the condition says; null for a decided one and for one nobody rejected. [keyNarrowed] is true for a
 * pending suggestion whose key, not revoked, could not make it today (`markNarrowedKeys`); it is for people, and `OwnSuggestion`
 * has no such field. [conditionStamp] is what a forced approval of this one sends back (`CONDITION_STAMP` in `SuggestionReads.kt`),
 * null for a decided one; it is for people too, and `OwnSuggestion` has no such field.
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
    val owner: OwnerRef?,
    val linkKind: LinkKind?,
    val target: AssetRef?,
    val transformation: LinkTransformation?,
    val linkId: UInt?,
    val reference: SuggestedReference?,
    val current: SuggestionCurrent,
    val condition: SuggestionCondition?,
    val conditionStamp: String?,
    val assetRevision: Long,
    val client: SuggestionClient,
    val keyNarrowed: Boolean,
    val createdAt: Long,
    val earlierRejection: EarlierRejection?,
    val decidedByName: String?,
    val decidedAt: Long?,
    val reason: String?,
    val edited: Boolean,
)

typealias SuggestionPage = PageResponse<SuggestionResponse>

/**
 * The fact a suggestion is about, in the words an agent wrote it: `description`, `origin`, `originNote`, `classification:<key>`,
 * `link:<KIND>:<path of the other end>`, `unlink:<link id>`, `change:<link id>`, `reference:<KIND>:<blueprint>/<identifier>` or
 * `unreference:<reference id>`. It is the stored [subject] with the ids turned
 * into what the agent knows (a correction is stored under the subject of the removal of its link, so its [action] tells them apart):
 * [classificationKey] gives a classification's key, [pathOf] an asset's path (an id it cannot name stays an id), and [reference] is
 * what a suggested reference is called by, whose subject holds only a hash of it. This is the ONE
 * mapping: the `refused` of the write tools and `OwnSuggestion.fact` of the read tools both say it.
 */
fun factName(
    kind: SuggestionKind,
    action: SuggestionAction,
    subject: String,
    classificationKey: (UInt) -> String?,
    pathOf: (UInt) -> String?,
    reference: ReferenceNames?,
): String {
    val parts = subject.split(':')
    val id = parts.last().toUIntOrNull()
    return when {
        kind == SuggestionKind.LINK && action == SuggestionAction.CHANGE && id != null -> "change:$id"
        kind == SuggestionKind.CLASSIFICATION && id != null -> "classification:${classificationKey(id) ?: id}"
        kind == SuggestionKind.LINK && parts.first() == "link" && id != null -> "link:${parts[1]}:${pathOf(id) ?: id}"
        kind == SuggestionKind.REFERENCE && action == SuggestionAction.ADD && reference != null ->
            "reference:${reference.kind}:${reference.blueprint}/${reference.identifier}"
        kind == SuggestionKind.REFERENCE && action == SuggestionAction.REMOVE && id != null -> "unreference:$id"
        else -> subject
    }
}

/**
 * One of a key's OWN suggestions as that key reads it. It has no field for another key, a person, an earlier rejection or the
 * condition's stamp: the type is what an agent may be told, so that no query ever has to be trusted to leave something out. [path]
 * is where the asset is now.
 * [fact] is `factName`. The value is what was suggested: [text] (a description, an origin note, a link's or a reference's note), [origin],
 * [transformation] or [owner] (the key of the owner suggested, as list_owners has it), null where the fact has none (a
 * classification, a clearing, a removal; a correction says the note and transformation the link would have, null for none). A
 * pending one has a [condition] (never RIVAL: an agent reads it as OK, see `toOwn`) and none of the rest; a decided one has
 * [decidedAt] (epoch milliseconds), the [reason] a person gave when they rejected it (null when they gave none) and whether they
 * approved a value other than this one ([edited]).
 */
data class OwnSuggestion(
    val id: UInt,
    val status: SuggestionStatus,
    val path: String,
    val fact: String,
    val action: SuggestionAction,
    val text: String?,
    val origin: DataOrigin?,
    val transformation: LinkTransformation?,
    val owner: String?,
    val condition: SuggestionCondition?,
    val decidedAt: Long?,
    val reason: String?,
    val edited: Boolean,
)

/**
 * What a key may know of the PENDING suggestions about one asset (or a link from or to it): its own newest ones, how many it has in
 * all (the newest [own], [truncated] when the limit cut some off) and only the NUMBER of other keys' ([ofOthers]).
 */
class SuggestionsAbout(val own: List<OwnSuggestion>, val truncated: Boolean, val ofOthers: Long)

/** What a person says to reject suggestions: which, and optionally why in one line (`requireReason` judges it). */
@Serializable
data class SuggestionRejectRequest(val ids: List<UInt>, val reason: String? = null)

/** What a person says to approve suggestions: which. */
@Serializable
data class SuggestionApproveRequest(val ids: List<UInt>)

/**
 * Why a suggestion of a decision was left as it was; a person never learns which of the ways it stopped waiting ([NOT_PENDING]).
 * The next six are the [SuggestionCondition] that kept an approval from applying it (`SuggestionCondition.skipReason()` is the ONE
 * mapping, `skipReason()` in `SuggestionApproval.kt`); [LIMIT] is the asset's 50 classifications, or its 50 references to Toadie.
 *
 * The same words are what approving ONE suggestion refuses with, as a `409` whose problem `type` is [problemType]
 * (`urn:hypatia:suggestion-<name in lower case, with dashes>`) and whose text is [message]: a new reason is therefore added here and
 * nowhere else. For a reference to Toadie [ASSET_REMOVED] and [LIMIT] have words of its own (`approveOneReference`). The three more
 * `409`s of that route are a stale revision (`REVISION_CHANGED_PROBLEM_TYPE`), a forced approval of one whose conditions are not
 * what the person saw (`CONDITION_CHANGED_PROBLEM_TYPE`) and a changed link or reference that is there already
 * (`ALREADY_SO_PROBLEM_TYPE`).
 */
enum class SuggestionSkipReason(val message: String) {
    NOT_PENDING("This suggestion is not pending any more"),
    CHANGED_SINCE("What this suggestion would replace changed since it was made; approve it over the new value with force"),
    REJECTED_BEFORE("A person rejected the same before; approve it over the rejection with force"),
    RIVAL("Another suggestion is pending about the same fact; approve this one over it with force"),
    ASSET_REMOVED("The asset is no longer in its database; approve over it with force"),
    CLASSIFICATION_GONE("The classification was deleted"),
    OWNER_GONE("The owner was deleted"),
    LINK_GONE("The link was removed"),
    LIMIT("The asset would have more classifications than it may"),
    ;

    val problemType: String get() = "urn:hypatia:suggestion-" + name.lowercase().replace('_', '-')
}

/** The problem `type` of approving one suggestion with a `revision` that is not the asset's any more. */
const val REVISION_CHANGED_PROBLEM_TYPE = "urn:hypatia:suggestion-revision-changed"

/**
 * The problem `type` of a forced approval of one suggestion whose `conditionStamp` is not the one it has now: something that could
 * keep it from being approved plainly changed since the person looked.
 */
const val CONDITION_CHANGED_PROBLEM_TYPE = "urn:hypatia:suggestion-condition-changed"

/**
 * The problem `type` of approving one link to add with a change of its transformation, or one reference to add with a change of its
 * note, when the link or the reference is there already: a suggestion to add never changes what exists, so approving would drop
 * what the person asked for.
 */
const val ALREADY_SO_PROBLEM_TYPE = "urn:hypatia:suggestion-already-so"

/**
 * What a person says to reopen a rejected suggestion: the `decidedAt` of the rejection as they saw it in the list, so that a
 * rejection made since, by somebody else, is not taken back unseen.
 */
@Serializable
data class SuggestionReopenRequest(val decidedAt: Long)

/**
 * The problem `type`s of reopening: not a rejected one, rejected again since the person saw it, the other end of its link (or the
 * reference to Toadie it would remove) gone, the same fact waiting for the key.
 */
const val NOT_REJECTED_PROBLEM_TYPE = "urn:hypatia:suggestion-not-rejected"
const val DECIDED_AGAIN_PROBLEM_TYPE = "urn:hypatia:suggestion-decided-again"
const val END_GONE_PROBLEM_TYPE = "urn:hypatia:suggestion-end-gone"
const val FACT_WAITING_PROBLEM_TYPE = "urn:hypatia:suggestion-fact-waiting"

/** What reopening found: for the audit event. */
data class Reopened(val clientId: UInt, val rejectedBy: UInt)

@Serializable
data class SuggestionSkip(val id: UInt, val why: SuggestionSkipReason)

/**
 * What a decision did: how many suggestions it [decided], how many assets it [changed] (always 0 for a rejection) and the ids it
 * [skipped], each once, in the order they were sent. An asset counts once as changed when it got a history line from the decision:
 * its metadata changed (one line, one revision), it is an end of a link that was added, removed or changed (one line per link, both
 * ends, no revision), or a reference to Toadie of its own was added or removed (one line each, no revision). A partial outcome is a
 * `200`.
 */
@Serializable
data class SuggestionDecisionResponse(val decided: Int, val changed: Int, val skipped: List<SuggestionSkip>)

/**
 * What a person says to approve ONE suggestion, perhaps changing it first. A field left out (or null) keeps what the agent suggested;
 * [text] is for a description, an origin note or the note of a reference to Toadie to add, [origin] for an origin, [ownerId] for an
 * owner to set (another owner than the agent's, one that exists and is not deleted), [transformation] for a link to add or to change
 * that is DERIVED_FROM, and one that does not fit the suggestion's kind is a `400`. A [text] that is blank means "no note" for a
 * reference and is a `400` for the rest: clearing a field is the agent's to suggest, a person rejects that. A value equal to the
 * agent's is no edit. [force] approves over `CHANGED_SINCE`, `REJECTED_BEFORE`, `RIVAL` and, for what is neither a link nor a
 * reference to Toadie, `ASSET_REMOVED`, and needs the asset's [revision] as the person saw it; a [revision] that is sent is checked
 * with or without it, also for a link or a reference, which do not change it. An edit does not lift `REJECTED_BEFORE`: what was
 * rejected is the agent's content, and approving over that is what [force] says. [force] also needs [conditionStamp], the
 * suggestion's as the person saw it, and only [force] takes it: where [force] carries the suggestion over a condition, a stamp that
 * is not its stamp now means the person has not seen what they would pass. [linkSeen] belongs to a forced correction or removal of a
 * link, which needs it, and to nothing else.
 */
@Serializable
data class SuggestionApproveOneRequest(
    val text: String? = null,
    val origin: DataOrigin? = null,
    val transformation: LinkTransformation? = null,
    val ownerId: UInt? = null,
    val force: Boolean = false,
    val revision: Long? = null,
    val linkSeen: SuggestionLinkSeen? = null,
    val conditionStamp: String? = null,
)

/**
 * The note ([text]) and the [transformation] of a link as the person who forces a correction or a removal of it saw them
 * (`current` of the suggestion), null for none. No default: both are said, so a field left out is never read as "none".
 */
@Serializable
data class SuggestionLinkSeen(val text: String?, val transformation: LinkTransformation?)

/**
 * What approving one suggestion did, for its audit events: whether anything [changed] (metadata, a link, a reference), whether the
 * value was [edited] by the person, and whether [forced] carried it over a condition that would have refused it. A link that was
 * added, removed or changed is named ([linkCreated], [linkRemoved], [linkUpdated]) for the audit event `LinkRoutes` emits for it
 * too, and so is a reference to Toadie ([referenceCreated], [referenceRemoved]) for that of `ToadieReferenceRoutes`; [metadataChanged]
 * is the other sort of change. [clientId] is the key that made the suggestion.
 */
data class SingleApproval(
    val assetId: UInt,
    val changed: Boolean,
    val edited: Boolean,
    val forced: Boolean,
    val clientId: UInt,
    val metadataChanged: Boolean = changed,
    val linkCreated: UInt? = null,
    val linkRemoved: UInt? = null,
    val linkUpdated: UInt? = null,
    val referenceCreated: UInt? = null,
    val referenceRemoved: UInt? = null,
)

/**
 * What an approval did besides its answer, for the audit events of its caller: how many assets had their metadata changed, and the
 * links it added, removed and changed (each by its id; the answer's `changed` counts the ends of those links too), the references
 * to Toadie it added and removed (likewise), and the keys
 * whose suggestions it decided ([clientIds], each once, in order).
 */
data class Approval(
    val response: SuggestionDecisionResponse,
    val metadataChanged: Int,
    val linksCreated: List<UInt>,
    val linksRemoved: List<UInt>,
    val linksUpdated: List<UInt>,
    val referencesCreated: List<UInt>,
    val referencesRemoved: List<UInt>,
    val clientIds: List<UInt>,
)

/** What a rejection did besides its answer, for the audit event of its caller: the keys whose suggestions it rejected, each once. */
data class Rejected(val response: SuggestionDecisionResponse, val clientIds: List<UInt>)
