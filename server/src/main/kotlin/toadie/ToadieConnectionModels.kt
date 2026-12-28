package ch.nokillswit.toadie

import ch.nokillswit.authz.TypedConflictException
import kotlinx.serialization.Serializable

/** The connection as `GET /api/v1/toadie/connection` answers it: everything but the key. */
@Serializable
data class ToadieConnectionState(
    val baseUrl: String?,
    val browserUrl: String?,
    val hasApiKey: Boolean,
    /** A key is stored and does not open: the encryption key or the stored address changed. Nothing is read. */
    val apiKeyUnreadable: Boolean,
    val enabled: Boolean,
    val refreshSeconds: Int,
    val minRefreshSeconds: Int,
    val httpAllowed: Boolean,
    val revision: Long,
    val updatedAt: Long?,
    val updatedByName: String?,
    val usageRelations: List<String>,
)

/** A save. [apiKey] is a secret and the address is not to be logged: [toString] shows neither. */
@Serializable
class ToadieConnectionRequest(
    val baseUrl: String?,
    val browserUrl: String?,
    val apiKey: String? = null,
    val enabled: Boolean,
    val refreshSeconds: Int,
    /** `revision` as the form was loaded with it. */
    val revision: Long,
    /** The relations of Toadie that mean use. */
    val usageRelations: List<String>,
) {
    override fun toString(): String = "ToadieConnectionRequest(apiKey=${apiKey?.let { "***" }}, enabled=$enabled, " +
        "refreshSeconds=$refreshSeconds, revision=$revision)"
}

/** A test of a connection that is not saved. Masked as [ToadieConnectionRequest]. */
@Serializable
class ToadieConnectionTestRequest(val baseUrl: String, val apiKey: String? = null) {
    override fun toString(): String = "ToadieConnectionTestRequest(apiKey=${apiKey?.let { "***" }})"
}

@Serializable
data class ToadieConnectionTestResponse(val ok: Boolean, val problem: ToadieProblem?)

/** The connection was saved by somebody else since the form was loaded. */
class ToadieConnectionChanged : TypedConflictException(
    "The Toadie connection was saved meanwhile. Nothing was changed; load it again",
    "urn:hypatia:toadie-connection-changed",
)

/** "Read now" while reading Toadie is switched off. */
class ToadieNotEnabled : TypedConflictException("Reading Toadie is not switched on", "urn:hypatia:toadie-not-enabled")

/** "Read now" while reading is on and nothing can be read. */
class ToadieConnectionUnusable : TypedConflictException(
    "The Toadie connection cannot be used: the stored key cannot be read or the address may not be called. Enter it again",
    "urn:hypatia:toadie-connection-unusable",
)
