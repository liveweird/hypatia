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
)

@Serializable
data class OwnerList(val items: List<OwnerResponse>)

fun OwnerRequest.sanitized(): OwnerRequest = copy(
    key = key.trim(),
    name = sanitizeSingleLine(name, "name"),
    contact = optionalText(contact?.let { sanitizeSingleLine(it, "contact") }, "contact", MAX_CONTACT_LENGTH),
    description = optionalText(description, "description", MAX_NOTE_LENGTH),
)

fun validateOwner(request: OwnerRequest) = requireKeyAndName(request.key, request.name)
