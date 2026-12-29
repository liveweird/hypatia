package ch.nokillswit.catalog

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
 * [goneSince] is since when the entity is gone, where the copy still knows.
 */
@Serializable
data class OwnerToadieTeam(val identifier: String, val title: String, val state: ToadieTeamState, val goneSince: Long?)

/** Ties an owner to the `_team` entity of this identifier. */
@Serializable
data class OwnerTeamRequest(val identifier: String)

@Serializable
data class OwnerList(val items: List<OwnerResponse>)

fun OwnerRequest.sanitized(): OwnerRequest = copy(
    key = key.trim(),
    name = sanitizeSingleLine(name, "name"),
    contact = optionalText(contact?.let { sanitizeSingleLine(it, "contact") }, "contact", MAX_CONTACT_LENGTH),
    description = optionalText(description, "description", MAX_NOTE_LENGTH),
)

fun validateOwner(request: OwnerRequest) = requireKeyAndName(request.key, request.name)
