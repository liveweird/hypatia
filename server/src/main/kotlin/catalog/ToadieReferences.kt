package ch.nokillswit.catalog

import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.validation.isInvisibleCodePoint
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

/** What one asset itself may say about Toadie: its own references, not those it shows from above. */
const val MAX_TOADIE_REFERENCES_PER_ASSET = 50

/** The longest blueprint identifier Toadie stores (`blueprints.identifier`), and the longest entity identifier (`entities.identifier`). */
const val MAX_TOADIE_BLUEPRINT_LENGTH = 100
const val MAX_TOADIE_IDENTIFIER_LENGTH = 200

@Serializable
data class ToadieReferenceRequest(
    val kind: ToadieReferenceKind,
    val blueprint: String,
    val identifier: String,
    val note: String? = null,
)

/** A reference, with the asset it is said on: [asset] is the one asked about when it is not [inherited]. */
@Serializable
data class ToadieReferenceResponse(
    val id: UInt,
    val kind: ToadieReferenceKind,
    val blueprint: String,
    val identifier: String,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
    val asset: AssetRef,
    val inherited: Boolean,
)

/** One reference to an entity of Toadie, with the asset it is said on as the asset list shows it. */
@Serializable
data class ToadieMatch(
    val id: UInt,
    val kind: ToadieReferenceKind,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
    val asset: AssetResponse,
)

typealias ToadieMatchPage = PageResponse<ToadieMatch>

@Serializable
data class ToadieReferenceList(val items: List<ToadieReferenceResponse>)

/** What the SPA needs to draw a link into Toadie: its address, null where this deployment does not say. */
@Serializable
data class ToadieSettings(val browserUrl: String?)

/**
 * The request with its note cleaned up, and `400` when it cannot be a reference. The blueprint and the identifier are two separate
 * values wherever they are judged; neither is trimmed, and what was typed is kept as it was (both compare without case, as Toadie's do).
 */
fun ToadieReferenceRequest.normalized(): ToadieReferenceRequest = copy(
    blueprint = toadieName(blueprint, "blueprint", MAX_TOADIE_BLUEPRINT_LENGTH),
    identifier = toadieName(identifier, "identifier", MAX_TOADIE_IDENTIFIER_LENGTH),
    note = optionalText(note, "note", MAX_NOTE_LENGTH),
)

/**
 * Hypatia does not know Toadie's blueprints and does not read it, so it holds a name to what Toadie cannot hold itself: a length, no
 * space, control or invisible character (none of Toadie's identifiers has one), and no half of a character.
 */
private fun toadieName(value: String, field: String, limit: Int): String {
    if (value.isEmpty()) throw BadRequestException("$field must not be empty")
    if (value.length > limit) throw BadRequestException("$field must be at most $limit characters")
    if (value.any { it.isWhitespace() || it.isISOControl() } || value.codePoints().anyMatch(::isInvisibleCodePoint)) {
        throw BadRequestException("$field must not contain a space, a control character or an invisible character")
    }
    if (value.hasUnpairedSurrogate()) throw BadRequestException("$field must not contain a character that is cut in two")
    return value
}

/**
 * The entity a lookup asks for: only what could not be compared (blank, too long, a NUL or half a character, which PostgreSQL cannot
 * hold) is `400`. A space or a control character cannot be in any reference, so it finds nothing, which is an answer too.
 */
fun lookupName(value: String?, field: String, limit: Int): String {
    if (value.isNullOrBlank()) throw BadRequestException("$field is required")
    if (value.length > limit) throw BadRequestException("$field must be at most $limit characters")
    if (value.contains('\u0000') || value.hasUnpairedSurrogate()) {
        throw BadRequestException("$field must not contain a character that cannot be stored")
    }
    return value
}
