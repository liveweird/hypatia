package ch.nokillswit.catalog

import ch.nokillswit.infra.validation.sanitizeSingleLine
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.Serializable

const val MAX_CLASSIFICATIONS = 100
private const val MAX_KEY_LENGTH = 63
private const val MAX_NAME_LENGTH = 100
private const val MAX_POSITION = 10_000
private val KEY_PATTERN = Regex("[a-z0-9]+(-[a-z0-9]+)*")

/** The palette names the UI knows. */
private val COLORS = setOf(
    "gray", "red", "pink", "grape", "violet", "indigo", "blue", "cyan", "teal", "green", "lime", "yellow", "orange", "dark",
)

@Serializable
data class ClassificationRequest(
    val key: String,
    val name: String,
    val category: ClassificationCategory,
    val description: String? = null,
    val color: String,
    val position: Int = 0,
)

@Serializable
data class ClassificationResponse(
    val id: UInt,
    val key: String,
    val name: String,
    val category: ClassificationCategory,
    val description: String?,
    val color: String,
    val position: Int,
    val assetCount: Long,
)

@Serializable
data class ClassificationList(val items: List<ClassificationResponse>)

fun ClassificationRequest.sanitized(): ClassificationRequest = copy(
    key = key.trim(),
    name = sanitizeSingleLine(name, "name"),
    description = optionalText(description, "description", MAX_NOTE_LENGTH),
)

/** Whether [name] has a length that a classification or an owner may be called by. */
internal fun isName(name: String): Boolean = name.isNotBlank() && name.length <= MAX_NAME_LENGTH

/** The key and name of a registry entry (classifications, owners). */
internal fun requireKeyAndName(key: String, name: String) {
    if (key.length > MAX_KEY_LENGTH || !KEY_PATTERN.matches(key)) {
        throw BadRequestException("key must be lower-case letters, digits and single hyphens, at most $MAX_KEY_LENGTH characters")
    }
    if (!isName(name)) {
        throw BadRequestException("name must be between 1 and $MAX_NAME_LENGTH characters")
    }
}

fun validateClassification(request: ClassificationRequest) {
    requireKeyAndName(request.key, request.name)
    if (request.color !in COLORS) throw BadRequestException("Unknown color (allowed: ${COLORS.joinToString()})")
    if (request.position !in 0..MAX_POSITION) throw BadRequestException("position must be between 0 and $MAX_POSITION")
}
