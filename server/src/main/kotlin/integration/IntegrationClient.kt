package ch.nokillswit.integration

import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.validation.requireNoInvisibleCharacters
import io.ktor.server.plugins.BadRequestException
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A key's scope, in the order of what it may do (a scope grants what the ones before it do): `read` grants the MCP read tools;
 * `write` additionally the write tools, where what an agent enters about assets and links is only SUGGESTED and a person approves
 * it (`suggestions/`), while importing a schema and creating a database apply at once; `trusted` is the same tools with everything
 * applying at once. The order of the constants IS the ranking (`guarded` compares them), so a new scope goes where it belongs.
 * Changed only by [IntegrationClientService.setAccess]. Every client, regardless of scope, is paired with its own
 * service account, so a write made through the MCP endpoint carries an ordinary user id.
 */
@Serializable
enum class IntegrationScope {
    @SerialName("read") READ,
    @SerialName("write") WRITE,
    @SerialName("trusted") TRUSTED,
}

/** A new key. The four access fields default to everything, so a request that names none of them is what it always was. */
@Serializable
data class IntegrationClientRequest(
    val name: String,
    val scope: IntegrationScope = IntegrationScope.READ,
    val seesAll: Boolean = true,
    val seesDatabaseIds: List<UInt> = emptyList(),
    val changesAll: Boolean = true,
    val changesDatabaseIds: List<UInt> = emptyList(),
) {
    fun access() = KeyAccess(scope, seesAll, seesDatabaseIds, changesAll, changesDatabaseIds)
}

/** A full replace of what a key may do and reach. Nothing has a default: a field left out is a `400`, never "everything". */
@Serializable
data class IntegrationClientAccessRequest(
    val scope: IntegrationScope,
    val seesAll: Boolean,
    val seesDatabaseIds: List<UInt>,
    val changesAll: Boolean,
    val changesDatabaseIds: List<UInt>,
    val revision: Long,
) {
    fun access() = KeyAccess(scope, seesAll, seesDatabaseIds, changesAll, changesDatabaseIds)
}

@Serializable
data class IntegrationClientResponse(
    val id: UInt,
    val name: String,
    val createdAt: Long,
    val createdByName: String,
    val lastUsedAt: Long? = null,
    val revoked: Boolean,
    val revokedAt: Long? = null,
    val scope: IntegrationScope,
    val seesAll: Boolean,
    val seesDatabaseIds: List<UInt>,
    val changesAll: Boolean,
    val changesDatabaseIds: List<UInt>,
    val accessRevision: Long,
)

/** The one-time create response: only the key's SHA-256 digest is stored. */
@Serializable
data class IntegrationClientCreateResponse(
    val client: IntegrationClientResponse,
    val apiKey: String,
)

typealias IntegrationClientListResponse = PageResponse<IntegrationClientResponse>

// Column limit (integration_clients.name varchar(100)) enforced up-front: 400 instead of a
// DB-level 500. The route checks it for the
// 403-before-400 ordering, and the service re-checks so direct service callers stay guarded.
internal const val MAX_INTEGRATION_CLIENT_NAME_LENGTH = 100

/**
 * A client's name is shown to every reviewer next to what the key suggested, so it may hide nothing: no control character and none
 * of [ch.nokillswit.infra.validation.isInvisibleCodePoint]. Names that exist already are left as they are.
 */
internal fun validateIntegrationClientName(name: String) {
    if (name.isBlank()) throw BadRequestException("Client name must not be blank")
    if (name.length > MAX_INTEGRATION_CLIENT_NAME_LENGTH) {
        throw BadRequestException("Client name must be at most $MAX_INTEGRATION_CLIENT_NAME_LENGTH characters")
    }
    if (name.any { it.isISOControl() }) throw BadRequestException("Client name must not contain control characters")
    requireNoInvisibleCharacters(name, "Client name")
}
