package ch.nokillswit.catalog

import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.validation.requireNoInvisibleCharacters
import ch.nokillswit.infra.validation.sanitizeMultiLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

const val MAX_DESCRIPTION_LENGTH = 10_000
const val MAX_NOTE_LENGTH = 2_000
const val MAX_CLASSIFICATIONS_PER_ASSET = 50
const val MAX_BULK_ASSETS = 500

@Serializable
data class ClassificationRef(
    val id: UInt,
    val key: String,
    val name: String,
    val category: ClassificationCategory,
    val color: String,
)

@Serializable
data class OwnerRef(val id: UInt, val key: String, val name: String, val contact: String?)

/** The asset that holds an inherited owner. */
@Serializable
data class OwnerHolder(val id: UInt, val kind: AssetKind, val name: String)

/** Where an owner comes from: set on the asset by hand, or given by a team of Toadie (`ToadieOwners.kt`). */
@Serializable
enum class OwnerSource { HAND, TOADIE }

/** The nearest owner above an asset, where it is and where it comes from. */
@Serializable
data class InheritedOwner(val owner: OwnerRef, val from: OwnerHolder, val source: OwnerSource)

/** The `_team` entity of Toadie that an owner is tied to; [title] is empty where Toadie gives it none. */
@Serializable
data class ToadieOwnerTeam(val identifier: String, val title: String)

/** The owner that Toadie gives an asset itself, and the team it gives it through. */
@Serializable
data class ToadieOwner(val owner: OwnerRef, val team: ToadieOwnerTeam)

/**
 * Which of an asset's owners is in effect: its own, else the one Toadie gives it, else the nearest above it. The filters judge the
 * same in SQL (`ownerInEffect`, `AssetFilter.kt`).
 */
internal fun effectiveOwner(own: OwnerRef?, toadie: ToadieOwner?, inherited: InheritedOwner?): OwnerRef? =
    own ?: toadie?.owner ?: inherited?.owner

/** The least that names and locates an asset. */
@Serializable
data class AssetRef(
    val id: UInt,
    val kind: AssetKind,
    val name: String,
    val path: String,
    val state: AssetState,
    val databaseId: UInt,
    val schemaId: UInt?,
    val tableId: UInt?,
)

@Serializable
data class AssetResponse(
    val id: UInt,
    val kind: AssetKind,
    val name: String,
    val path: String,
    val state: AssetState,
    val databaseId: UInt,
    val databaseName: String,
    val engine: DatabaseEngine,
    val schemaId: UInt?,
    val schemaName: String?,
    val tableId: UInt?,
    val tableName: String?,
    val parentId: UInt?,
    val position: Int,
    val childCount: Int,
    val comment: String?,
    val tableType: TableType?,
    val rowEstimate: Long?,
    val dataType: String?,
    val typeName: String?,
    val byteLength: Long?,
    val charLength: Int?,
    val numericPrecision: Int?,
    val numericScale: Int?,
    val nullable: Boolean?,
    val defaultExpression: String?,
    val generated: Boolean,
    val inPrimaryKey: Boolean,
    val inUnique: Boolean,
    val inForeignKey: Boolean,
    val inIndex: Boolean,
    val allowedValues: List<String>?,
    val description: String?,
    val origin: DataOrigin?,
    val originNote: String?,
    val annotatedAt: Long?,
    val annotatedByName: String?,
    val revision: Long,
    val classifications: List<ClassificationRef>,
    val inheritedClassifications: List<ClassificationRef>,
    val columnClassifications: List<ClassificationRef>,
    val owner: OwnerRef?,
    val toadieOwner: ToadieOwner?,
    val inheritedOwner: InheritedOwner?,
    val ownerQuestion: OwnerQuestion?,
)

typealias AssetPage = PageResponse<AssetResponse>

@Serializable
data class AssetList(val items: List<AssetResponse>)

@Serializable
data class TableKey(val kind: KeyKind, val name: String, val columns: List<String>, val definition: String?)

@Serializable
data class LinkCounts(val references: Int, val referencedBy: Int, val derivedFrom: Int, val feeds: Int, val duplicates: Int)

@Serializable
data class AssetDetailResponse(val asset: AssetResponse, val keys: List<TableKey>, val linkCounts: LinkCounts)

@Serializable
data class AssetMetadataRequest(
    val description: String? = null,
    val origin: DataOrigin? = null,
    val originNote: String? = null,
    val classificationIds: List<UInt>,
    val revision: Long,
    val ownerId: UInt?,
)

@Serializable
data class AssetBulkMetadataRequest(
    val assetIds: List<UInt>,
    val addClassificationIds: List<UInt> = emptyList(),
    val removeClassificationIds: List<UInt> = emptyList(),
    val origin: DataOrigin? = null,
    val ownerId: UInt? = null,
    val clearOwner: Boolean = false,
)

@Serializable
data class AssetBulkMetadataResponse(val changed: Int, val unchanged: Int)

@Serializable
data class AssetEventResponse(
    val id: UInt,
    val timestamp: Long,
    val userId: UInt,
    val userName: String,
    val userDeleted: Boolean,
    val byAgent: Boolean,
    val type: AssetEventType,
    val params: Map<String, String>,
)

/** What people and agents say about an asset, as opposed to what its database says. */
data class AssetMetadata(
    val description: String?,
    val origin: DataOrigin?,
    val originNote: String?,
    val classificationIds: Set<UInt>,
    val ownerId: UInt?,
)

/** A half of a character outside the basic plane (an emoji cut in the middle); the database would store it as "?". */
internal fun String.hasUnpairedSurrogate(): Boolean {
    var index = 0
    while (index < length) {
        val char = this[index]
        when {
            char.isHighSurrogate() && getOrNull(index + 1)?.isLowSurrogate() == true -> index++
            char.isSurrogate() -> return true
        }
        index++
    }
    return false
}

/** Trimmed free text of at most [limit] characters; blank is null. */
fun optionalText(value: String?, field: String, limit: Int): String? {
    val text = value?.let { sanitizeMultiLine(it, field) }?.takeIf { it.isNotBlank() } ?: return null
    if (text.hasUnpairedSurrogate()) throw BadRequestException("$field must not contain a character that is cut in two")
    if (text.length > limit) throw BadRequestException("$field must be at most $limit characters")
    return text
}

/**
 * [optionalText] for what an agent wrote: the same limits, and no invisible or direction-changing character
 * (`requireNoInvisibleCharacters`).
 * The text a person types, or a reviewer edits, goes through [optionalText] alone.
 */
fun optionalAgentText(value: String?, field: String, limit: Int): String? {
    requireNoInvisibleCharacters(value, field)
    return optionalText(value, field, limit)
}

fun AssetMetadataRequest.toMetadata(): AssetMetadata {
    requireClassificationCount(classificationIds.size)
    return AssetMetadata(
        description = optionalText(description, "description", MAX_DESCRIPTION_LENGTH),
        origin = origin,
        originNote = optionalText(originNote, "originNote", MAX_NOTE_LENGTH),
        classificationIds = classificationIds.toSet(),
        ownerId = ownerId,
    )
}

fun validateBulkMetadata(request: AssetBulkMetadataRequest) {
    if (request.assetIds.isEmpty() || request.assetIds.size > MAX_BULK_ASSETS) {
        throw BadRequestException("assetIds must contain between 1 and $MAX_BULK_ASSETS ids")
    }
    requireClassificationCount(request.addClassificationIds.size)
    requireClassificationCount(request.removeClassificationIds.size)
    if (request.addClassificationIds.any { it in request.removeClassificationIds }) {
        throw BadRequestException("A classification cannot be both added and removed")
    }
    if (request.ownerId != null && request.clearOwner) throw BadRequestException("ownerId and clearOwner cannot both be given")
}

internal fun requireClassificationCount(count: Int) {
    if (count > MAX_CLASSIFICATIONS_PER_ASSET) {
        throw BadRequestException("An asset can have at most $MAX_CLASSIFICATIONS_PER_ASSET classifications")
    }
}
