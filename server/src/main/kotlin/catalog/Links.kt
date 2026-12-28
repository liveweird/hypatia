package ch.nokillswit.catalog

import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class LinkRequest(
    val kind: LinkKind,
    val sourceId: UInt,
    val targetId: UInt,
    val transformation: LinkTransformation? = null,
    val note: String? = null,
)

@Serializable
data class LinkUpdateRequest(val transformation: LinkTransformation? = null, val note: String? = null)

/**
 * A correction of the link [linkId] as an agent says it: a field that is null stays as the link has it. A blank [note] clears the
 * note, and a [transformation] that names none clears the transformation.
 */
data class LinkChange(val linkId: UInt, val transformation: NewTransformation? = null, val note: String? = null)

/** The transformation a [LinkChange] gives a link; [value] null is none. */
data class NewTransformation(val value: LinkTransformation?)

@Serializable
data class LinkResponse(
    val id: UInt,
    val kind: LinkKind,
    val source: AssetRef,
    val target: AssetRef,
    val provenance: LinkProvenance,
    val constraintName: String?,
    val transformation: LinkTransformation?,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
)

/**
 * The links of one asset. [outside] is how many more lead to a database the reach of who asked does not see; it is 0 for a person,
 * who sees them all, and no part of the REST answer (`get_asset` says it as `linksOutside`).
 */
@Serializable
data class LinkList(val items: List<LinkResponse>, val truncated: Boolean, @Transient val outside: Int = 0)

/** The request with its note cleaned up and a symmetric link in its one stored direction; `400` when it cannot be a link. */
fun LinkRequest.normalized(): LinkRequest {
    if (sourceId == targetId) throw BadRequestException("A link needs two different ends")
    requireTransformationFits(kind, transformation)
    val ordered = if (kind == LinkKind.DUPLICATES && sourceId > targetId) copy(sourceId = targetId, targetId = sourceId) else this
    return ordered.copy(note = optionalText(note, "note", MAX_NOTE_LENGTH))
}

internal fun requireTransformationFits(kind: LinkKind, transformation: LinkTransformation?) {
    if (transformation != null && kind != LinkKind.DERIVED_FROM) {
        throw BadRequestException("transformation is only for DERIVED_FROM links")
    }
}
