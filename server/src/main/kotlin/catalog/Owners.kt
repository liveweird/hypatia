package ch.nokillswit.catalog

import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.infra.validation.sanitizeSingleLine
import kotlinx.serialization.Serializable

const val MAX_OWNERS = 500
private const val MAX_CONTACT_LENGTH = 200

@Serializable
data class OwnerRequest(
    val key: String,
    val name: String,
    val contact: String? = null,
    val description: String? = null,
)

@Serializable
data class OwnerResponse(
    val id: UInt,
    val key: String,
    val name: String,
    val contact: String?,
    val description: String?,
    val assetCount: Long,
    /** The team of Toadie the owner is tied to; null where it is tied to none. */
    val toadieTeam: OwnerToadieTeam?,
)

/** What Hypatia's copy of Toadie says of the team an owner is tied to. */
enum class ToadieTeamState {
    /** The team is in Toadie. */
    CURRENT,

    /** The team is no longer in Toadie, or it cannot be told which it is. */
    GONE,
}

/**
 * The `_team` entity an owner is tied to, by the last [identifier] and [title] Hypatia knew for it; both empty where it has none.
 * [goneSince] is since when the entity is gone, where the copy still knows. [nameFollows] is false where the team is there and
 * the owner does not have its title as the name ([ownerNameFrom], or another owner has it).
 */
@Serializable
data class OwnerToadieTeam(
    val identifier: String,
    val title: String,
    val state: ToadieTeamState,
    val goneSince: Long?,
    val nameFollows: Boolean,
)

/** Ties an owner to the `_team` entity of this identifier. */
@Serializable
data class OwnerTeamRequest(val identifier: String)

@Serializable
data class OwnerList(val items: List<OwnerResponse>)

/** The delete of an owner that is tied to a team of Toadie, set aside or not. */
class OwnerTied : TypedConflictException("The owner is tied to a team in Toadie; untie it first", "urn:hypatia:owner-tied")

/** The tie of a team that another owner has; [instance] is that owner's URI, where it is still known. */
class ToadieTeamTaken(instance: String? = null) :
    TypedConflictException(TOADIE_TEAM_TAKEN, "urn:hypatia:toadie-team-taken", instance)

/** A tie while the copy is not what a person sees in Toadie: not read yet, or a reading is held back. */
class ToadieNotReady(message: String) : TypedConflictException(message, "urn:hypatia:toadie-not-ready")

fun OwnerRequest.sanitized(): OwnerRequest = copy(
    key = key.trim(),
    name = sanitizeSingleLine(name, "name"),
    contact = optionalText(contact?.let { sanitizeSingleLine(it, "contact") }, "contact", MAX_CONTACT_LENGTH),
    description = optionalText(description, "description", MAX_NOTE_LENGTH),
)

fun validateOwner(request: OwnerRequest) = requireKeyAndName(request.key, request.name)

/** The name that an owner takes from the [title] of its team of Toadie; null where that title cannot be a name. */
internal fun ownerNameFrom(title: String): String? = title.trim().takeIf { isName(it) && it.none(Char::isISOControl) }
