package ch.nokillswit.toadie

import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.catalog.MAX_TOADIE_RELATION_LENGTH
import ch.nokillswit.catalog.MAX_TOADIE_USAGE_RELATIONS
import ch.nokillswit.catalog.ToadieAddressException
import ch.nokillswit.catalog.toadieAddress
import ch.nokillswit.catalog.toadieName
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.textList
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.isLockNotAvailable
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.R2dbcException
import io.r2dbc.spi.Row
import java.security.GeneralSecurityException
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

val ToadieConnectionServiceKey = AttributeKey<ToadieConnectionService>("ToadieConnectionService")

/** How long a save waits for the row of the connection, and for the status row that a publish holds: for each lock waited for. */
private const val SAVE_WAIT_MILLIS = 5_000L

private const val STORED_COLUMNS = "base_url, browser_url, api_key_enc, enabled, refresh_seconds, revision, usage_relations"

private const val KEY_FOR_ADDRESS = "apiKey is required for a new server address: the stored key is never sent to another one"

/** SQL: Toadie is read, as the row of the connection says. It binds no value and depends on no row of its statement. */
internal const val TOADIE_IS_READ = "EXISTS (SELECT 1 FROM toadie_connection WHERE id = 1 AND enabled)"

/**
 * SQL: an entity that the copy does not have can be said not to be in Toadie, as far as its last reading knows: Toadie is read, it
 * has been read, and no reading is held back. After a change of the server address that is still the last reading of the old one.
 */
internal const val TOADIE_COPY_CAN_BE_ASKED = "($TOADIE_IS_READ AND " +
    "EXISTS (SELECT 1 FROM toadie_status WHERE id = 1 AND last_success_at IS NOT NULL AND held_back IS NULL))"

/**
 * [TOADIE_IS_READ] in the caller's transaction. Asked anew by every request: nothing of the connection is kept between them.
 */
internal suspend fun toadieIsRead(): Boolean = SqlText("SELECT $TOADIE_IS_READ AS answer").rows { it.bool("answer") }.single()

/** [TOADIE_COPY_CAN_BE_ASKED] in the caller's transaction. */
internal suspend fun toadieCopyCanBeAsked(): Boolean =
    SqlText("SELECT $TOADIE_COPY_CAN_BE_ASKED AS answer").rows { it.bool("answer") }.single()

/** SQL: when Toadie was last read, in epoch milliseconds; NULL for never. */
internal const val TOADIE_LAST_READ_AT = "(SELECT last_success_at FROM toadie_status WHERE id = 1)"

/** [TOADIE_LAST_READ_AT] in the caller's transaction. */
internal suspend fun toadieLastReadAt(): Long? =
    SqlText("SELECT $TOADIE_LAST_READ_AT AS answer").rows { it.longOrNull("answer") }.singleOrNull()

/** As [toadieIsRead], with the relations that mean use: null where Toadie is not read. */
internal suspend fun toadieUsageRelations(): List<String>? =
    SqlText("SELECT usage_relations FROM toadie_connection WHERE id = 1 AND enabled").rows { it.textList("usage_relations") }
        .singleOrNull()

/** What the row of the connection asks of a round of the clock, or of somebody's "read now". */
sealed interface ToadieNow {
    data object Off : ToadieNow

    /** On, and nothing can be read: the key does not open, or the address is not one that may be called. */
    class Unusable(val revision: Long) : ToadieNow

    class On(val connection: ToadieConnection, val refreshSeconds: Int, val revision: Long) : ToadieNow
}

/** What a test is to try, and whether that is the server address the connection has. */
class ToadieTestTarget(val connection: ToadieConnection, val storedAddress: Boolean)

/** What a save changed, for the audit trail and for the reading that runs. */
class ToadieSaved(
    /** The revision the save wrote. */
    val revision: Long,
    val enabled: Boolean,
    val refreshSeconds: Int,
    val addressChanged: Boolean,
    val keyChanged: Boolean,
    val browserUrlChanged: Boolean,
    /** False where only the address of links or the relations that mean use changed, or nothing: the reading goes on as it was. */
    val readingChanged: Boolean,
    /** Whether other names mean use now, in whatever order. */
    val usageRelationsChanged: Boolean,
)

/** What became of the stored key at a start. */
enum class SettledToadieKey { ABSENT, KEPT, REWRITTEN, UNREADABLE }

private class Stored(
    val baseUrl: String?,
    val browserUrl: String?,
    val apiKeyEnc: String?,
    val enabled: Boolean,
    val refreshSeconds: Int,
    val revision: Long,
    val usageRelations: List<String>,
)

private fun Row.stored() = Stored(
    textOrNull("base_url"),
    textOrNull("browser_url"),
    textOrNull("api_key_enc"),
    bool("enabled"),
    int("refresh_seconds"),
    long("revision"),
    textList("usage_relations"),
)

/** A save as it was judged without looking at what is stored. */
private class Wanted(
    val baseUrl: String?,
    val browserUrl: String?,
    val apiKey: String?,
    val enabled: Boolean,
    val refreshSeconds: Int,
    val revision: Long,
    val usageRelations: List<String>,
)

/** The relations that mean use as they may be stored; a refusal names the member and never a name. */
private fun judgedRelations(names: List<String>): List<String> {
    if (names.size > MAX_TOADIE_USAGE_RELATIONS) {
        throw BadRequestException("usageRelations must name at most $MAX_TOADIE_USAGE_RELATIONS relations")
    }
    // The form finds the field by the member's name, which every refusal of the list starts with.
    names.forEach { toadieName(it, "usageRelations: each name", MAX_TOADIE_RELATION_LENGTH) }
    if (names.toSet().size != names.size) throw BadRequestException("usageRelations must not name a relation twice")
    return names
}

/** [value] as a parameter, or `NULL`. */
private fun SqlText.bindOrNull(value: String?): SqlText = if (value == null) sql("NULL") else bind(value)

/** A stored address as it may be used, or null where the column holds none or something that is no address. */
private fun storedAddress(value: String?): String? = try {
    toadieAddress(value, "baseUrl")
} catch (_: ToadieAddressException) {
    null
}

/** A stored address of links, or null where it was damaged outside the application: it is drawn as a link for everybody. */
private fun shownBrowserUrl(value: String?): String? = try {
    toadieAddress(value, "browserUrl")
} catch (_: ToadieAddressException) {
    null
}

// No cause on purpose: the answer says the message of a bad request only when it has none.
@Suppress("SwallowedException")
private fun <T> refusedAsBadRequest(block: () -> T): T = try {
    block()
} catch (refused: ToadieAddressException) {
    throw BadRequestException(refused.message ?: "The address is not usable")
}

/**
 * The one row of `toadie_connection` (`.claude/docs/security.md` "Reading Toadie"). The key is encrypted by [cipher] here, sealed to
 * the server address, and decrypted only into a [ToadieConnection]. A save locks `toadie_connection` and then `toadie_status`, never
 * the other way round (`.claude/docs/persistence.md` "Locks and cooperating writers").
 */
class ToadieConnectionService(
    private val database: R2dbcDatabase,
    private val cipher: FieldCipher,
    private val developmentMode: Boolean,
) {
    private val minRefreshSeconds = minToadieRefreshSeconds(developmentMode)

    private suspend fun stored(forUpdate: Boolean = false): Stored =
        SqlText("SELECT $STORED_COLUMNS FROM toadie_connection WHERE id = 1" + if (forUpdate) " FOR UPDATE" else "")
            .rows { it.stored() }.single()

    /** The connection as an administrator is told of it: never the key. */
    suspend fun state(): ToadieConnectionState = toadieTransaction(database) {
        SqlText(
            "SELECT c.base_url, c.browser_url, c.api_key_enc, c.enabled, c.refresh_seconds, c.revision, c.usage_relations, " +
                "c.updated_at, u.name AS updated_by_name FROM toadie_connection c LEFT JOIN users u ON u.id = c.updated_by WHERE c.id = 1",
        ).rows { row ->
            val stored = row.stored()
            ToadieConnectionState(
                baseUrl = stored.baseUrl,
                browserUrl = shownBrowserUrl(stored.browserUrl),
                hasApiKey = stored.apiKeyEnc != null,
                apiKeyUnreadable = stored.apiKeyEnc != null && !opens(stored.apiKeyEnc, storedAddress(stored.baseUrl)),
                enabled = stored.enabled,
                refreshSeconds = stored.refreshSeconds,
                minRefreshSeconds = minRefreshSeconds,
                httpAllowed = developmentMode,
                revision = stored.revision,
                updatedAt = row.longOrNull("updated_at"),
                updatedByName = row.textOrNull("updated_by_name"),
                usageRelations = stored.usageRelations,
            )
        }.single()
    }

    /** Where links into Toadie start. */
    suspend fun browserUrl(): String? = toadieTransaction(database) { shownBrowserUrl(stored().browserUrl) }

    suspend fun isEnabled(): Boolean = toadieTransaction(database) { toadieIsRead() }

    /** What to read now, from the row as it is. */
    suspend fun current(): ToadieNow {
        val stored = toadieTransaction(database) { stored() }
        if (!stored.enabled) return ToadieNow.Off
        // Judged again at every use: the row may have been written outside the application, or in another mode.
        val address = try {
            toadieServerAddress(stored.baseUrl, developmentMode)
        } catch (_: ToadieAddressException) {
            null
        }
        val key = address?.let { openOrNull(stored.apiKeyEnc, it) }
        return if (address == null || key == null) {
            ToadieNow.Unusable(stored.revision)
        } else {
            val seconds = stored.refreshSeconds.coerceIn(minRefreshSeconds, MAX_TOADIE_REFRESH_SECONDS)
            ToadieNow.On(ToadieConnection(address, key), seconds, stored.revision)
        }
    }

    /**
     * Writes the connection, for `409` when [ToadieConnectionRequest.revision] is not the stored one. In the same transaction the
     * status row learns which revision may claim a reading, and, where the reading changed, the reading that runs is overtaken,
     * the next one is due at once and the problem of the old connection is cleared. What is held back stays, and so does where
     * the copy came from. A lock that is not had in time is a `409` and nothing is written.
     */
    suspend fun save(request: ToadieConnectionRequest, actingUserId: UInt?): ToadieSaved {
        val wanted = judged(request)
        return toadieTransaction(database) {
            SqlText("SET LOCAL lock_timeout = $SAVE_WAIT_MILLIS").execute()
            try {
                write(wanted, actingUserId)
            } catch (failure: R2dbcException) {
                if (!failure.isLockNotAvailable()) throw failure
                throw DatabaseBusyException(
                    "Toadie's copy or connection is being written. Nothing was changed; try again shortly",
                    emptyList(),
                )
            }
        }
    }

    /** What can be judged without what is stored. */
    private fun judged(request: ToadieConnectionRequest): Wanted {
        val baseUrl = refusedAsBadRequest { toadieServerAddress(request.baseUrl, developmentMode) }
        val browserUrl = refusedAsBadRequest { toadieAddress(request.browserUrl, "browserUrl") }
        val apiKey = toadieApiKey(request.apiKey)
        if (request.refreshSeconds !in minRefreshSeconds..MAX_TOADIE_REFRESH_SECONDS) {
            throw BadRequestException("refreshSeconds must be between $minRefreshSeconds and $MAX_TOADIE_REFRESH_SECONDS")
        }
        if (baseUrl == null && request.enabled) throw BadRequestException("baseUrl is required to read Toadie: enabled must be false")
        if (baseUrl == null && apiKey != null) throw BadRequestException("apiKey needs a server address in baseUrl")
        val usageRelations = judgedRelations(request.usageRelations)
        return Wanted(baseUrl, browserUrl, apiKey, request.enabled, request.refreshSeconds, request.revision, usageRelations)
    }

    private suspend fun write(wanted: Wanted, actingUserId: UInt?): ToadieSaved {
        val stored = stored(forUpdate = true)
        if (stored.revision != wanted.revision) throw ToadieConnectionChanged()
        val sameAddress = sameServer(stored.baseUrl, wanted.baseUrl)
        val keyEnc = keyToStore(stored, wanted, sameAddress)
        val revision = stored.revision + 1
        val readingChanged = wanted.baseUrl != stored.baseUrl || keyEnc != stored.apiKeyEnc || wanted.enabled != stored.enabled ||
            wanted.refreshSeconds != stored.refreshSeconds
        SqlText("UPDATE toadie_connection SET base_url = ").bindOrNull(wanted.baseUrl)
            .sql(", browser_url = ").bindOrNull(wanted.browserUrl)
            .sql(", api_key_enc = ").bindOrNull(keyEnc)
            .sql(", enabled = ").bind(wanted.enabled)
            .sql(", refresh_seconds = ").bind(wanted.refreshSeconds.toLong())
            .sql(", revision = ").bind(revision)
            .sql(", usage_relations = ").bindTextArray(wanted.usageRelations)
            .sql(", updated_at = ").bind(System.currentTimeMillis())
            .sql(", updated_by = ").sql(actingUserId?.toString() ?: "NULL")
            .sql(" WHERE id = 1")
            .execute()
        val status = SqlText("UPDATE toadie_status SET connection_revision = ").bind(revision)
        if (readingChanged) status.sql(", reading = reading + 1, claimed_until = NULL, next_reading_at = 0, problem = NULL")
        status.sql(" WHERE id = 1").execute()
        return ToadieSaved(
            revision = revision,
            enabled = wanted.enabled,
            refreshSeconds = wanted.refreshSeconds,
            addressChanged = !sameAddress && (stored.baseUrl != null || wanted.baseUrl != null),
            keyChanged = wanted.apiKey != null || (stored.apiKeyEnc != null && keyEnc == null),
            browserUrlChanged = wanted.browserUrl != stored.browserUrl,
            readingChanged = readingChanged,
            usageRelationsChanged = wanted.usageRelations.toSet() != stored.usageRelations.toSet(),
        )
    }

    /** The ciphertext the row is to hold. A new server address needs the key with it, and reading needs one that opens. */
    private fun keyToStore(stored: Stored, wanted: Wanted, sameAddress: Boolean): String? {
        val address = wanted.baseUrl ?: return null
        if (wanted.apiKey != null) return cipher.encrypt(wanted.apiKey, toadieKeySeal(address))
        if (!sameAddress) throw BadRequestException(KEY_FOR_ADDRESS)
        val kept = stored.apiKeyEnc
        if (wanted.enabled && !(kept != null && opens(kept, address))) {
            throw BadRequestException("apiKey is required to read Toadie: there is no stored one that can be read")
        }
        return kept
    }

    private fun sameServer(stored: String?, wanted: String?): Boolean {
        val before = storedAddress(stored) ?: return false
        return wanted != null && toadieNormalisedAddress(before) == toadieNormalisedAddress(wanted)
    }

    private fun opens(enc: String, address: String?): Boolean = address != null && cipher.opens(enc, toadieKeySeal(address))

    private fun openOrNull(enc: String?, address: String): String? = try {
        enc?.let { cipher.decrypt(it, toadieKeySeal(address)) }
    } catch (_: GeneralSecurityException) {
        null
    } catch (_: IllegalArgumentException) { // not an envelope at all
        null
    }

    /**
     * The connection a test tries, which is not saved. Without a key it takes the stored one, only for the stored server address,
     * so that a test never sends it anywhere else.
     */
    suspend fun target(request: ToadieConnectionTestRequest): ToadieTestTarget {
        val address = refusedAsBadRequest { toadieServerAddress(request.baseUrl, developmentMode) }
            ?: throw BadRequestException("baseUrl is required")
        val typed = toadieApiKey(request.apiKey)
        val stored = toadieTransaction(database) { stored() }
        val storedAddress = sameServer(stored.baseUrl, address)
        val key = typed ?: storedKeyFor(stored, address, storedAddress)
        return ToadieTestTarget(ToadieConnection(address, key), storedAddress)
    }

    private fun storedKeyFor(stored: Stored, address: String, storedAddress: Boolean): String {
        if (!storedAddress) throw BadRequestException(KEY_FOR_ADDRESS)
        return openOrNull(stored.apiKeyEnc, address)
            ?: throw BadRequestException("apiKey is required: there is no stored one that can be read")
    }

    /**
     * Run at every start, as `DatabaseService.settlePasswords` is and with the same care. Says whether the stored key opens, and
     * with [rewrite] (a previous encryption key is configured) writes one that does under the current key, the row locked so
     * that a save of another instance is read as it is after it. A key that does not open is left as it is.
     */
    suspend fun settleKey(rewrite: Boolean): SettledToadieKey = toadieTransaction(database) {
        val stored = stored(forUpdate = rewrite)
        val enc = stored.apiKeyEnc ?: return@toadieTransaction SettledToadieKey.ABSENT
        val address = storedAddress(stored.baseUrl)
        val key = address?.let { openOrNull(enc, it) }
        if (address == null || key == null) return@toadieTransaction SettledToadieKey.UNREADABLE
        if (!rewrite) return@toadieTransaction SettledToadieKey.KEPT
        val written = SqlText("UPDATE toadie_connection SET api_key_enc = ").bind(cipher.encrypt(key, toadieKeySeal(address)))
            .sql(" WHERE id = 1 AND api_key_enc = ").bind(enc).sql(" RETURNING id")
            .rows { true }.isNotEmpty()
        if (written) SettledToadieKey.REWRITTEN else SettledToadieKey.KEPT
    }
}
