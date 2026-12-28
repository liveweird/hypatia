package ch.nokillswit.integration

import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.catalog.DatabaseStillHeldException
import ch.nokillswit.catalog.Databases
import ch.nokillswit.catalog.Reach
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.applyPaging
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.users.MAX_NAME_LENGTH
import ch.nokillswit.users.SERVICE_ACCOUNT_EMAIL_DOMAIN
import ch.nokillswit.users.UserService
import ch.nokillswit.users.discardedServiceAccountPasswordHash
import ch.nokillswit.users.insertServiceAccountInTransaction
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.flow.singleOrNull
import kotlinx.coroutines.flow.toList
import org.jetbrains.exposed.v1.core.*
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable
import org.jetbrains.exposed.v1.r2dbc.*
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

const val INTEGRATION_API_KEY_PREFIX = "hypatia_int_"
private val keyRandom = SecureRandom()

/** 256 bits of random entropy, URL-safe and returned once. */
internal fun generateApiKey(): String = INTEGRATION_API_KEY_PREFIX +
    Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(keyRandom::nextBytes))

val IntegrationClientServiceKey = AttributeKey<IntegrationClientService>("IntegrationClientService")

/** The authenticated machine identity behind an integration API key (see integration/Integration.kt). */
data class IntegrationClientPrincipal(
    val clientId: UInt,
    val name: String,
    val scope: IntegrationScope,
    val serviceUserId: UInt?,
    /** The databases the key sees and changes, as they were when it authenticated. */
    val reach: Reach,
    /** Which state of the key's access that was, so that the audit trail can say under which one a call ran. */
    val accessRevision: Long,
)

/**
 * The service account behind the client, whatever its scope (see [IntegrationClientService.create]): its changes are attributed
 * to it and its queries are counted by it.
 */
fun IntegrationClientPrincipal.accountId(): UInt =
    checkNotNull(serviceUserId) { "integration client $clientId has no paired service account" }

enum class RevokeOutcome { REVOKED, NOT_FOUND, ALREADY_REVOKED }

/** [IntegrationClientService.revoke]'s result: the outcome plus the client's paired service
 *  account id, so the route can audit it without a
 *  second read. */
data class RevokeResult(val outcome: RevokeOutcome, val serviceUserId: UInt?)

enum class AccessOutcome { CHANGED, UNCHANGED, NOT_FOUND, REVOKED, STALE_REVISION, UNKNOWN_DATABASE }

/**
 * [IntegrationClientService.setAccess]'s result. [before] and [after] are there when it is [AccessOutcome.CHANGED] or
 * [AccessOutcome.UNCHANGED], so the route can audit the change without a second read; [unknownDatabaseIds] names the databases of
 * [AccessOutcome.UNKNOWN_DATABASE].
 */
data class AccessChange(
    val outcome: AccessOutcome,
    val before: KeyAccess? = null,
    val after: KeyAccess? = null,
    val unknownDatabaseIds: List<UInt> = emptyList(),
)

/** What only a change of access adds to a refusal for a held database: the other way to stop a key waits for none. */
private const val REVOKE_ADVICE = ". To stop the key, revoke it: that does not wait and works at once"

/** SHA-256 hex digest — the at-rest form of every API key. No bcrypt work factor needed:
 *  keys contain 256 bits of server-generated randomness, not human-chosen secrets. */
internal fun apiKeyHash(rawKey: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(rawKey.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Admin-managed technical identities for the MCP endpoint.
 * A client holds exactly one immutable key: create → shown once, revoke → terminal
 * (`revoked_at` is the removal — no delete). What the key may do, its scope and lists, can be changed ([setAccess]); its name and
 * secret cannot. The paginated registry retains revoked rows for administrators to inspect.
 */
class IntegrationClientService(val database: R2dbcDatabase) {
    object IntegrationClients : UIntIdTable("integration_clients") {
        val name = varchar("name", length = 100)
        val keyHash = varchar("key_hash", length = 64)
        val createdBy = reference("created_by", UserService.Users)
        val createdAt = long("created_at")
        val lastUsedAt = long("last_used_at").nullable()
        val revokedAt = long("revoked_at").nullable()
        val scope = varchar("scope", length = 10)
        val serviceUserId = reference("service_user_id", UserService.Users).nullable()
        val seesAll = bool("sees_all").default(true)
        val changesAll = bool("changes_all").default(true)
        val accessRevision = long("access_revision").default(0L)
    }

    /** The list of a key that does not reach everything; what a row means is told by the two modes of its client (V25). */
    object IntegrationClientDatabases : Table("integration_client_databases") {
        val clientId = reference("client_id", IntegrationClients)
        val databaseId = reference("database_id", Databases)
        val mayChange = bool("may_change")
        override val primaryKey = PrimaryKey(clientId, databaseId)
    }

    /** The result of [create]: the new client's id, its one-time plaintext key, and the
     *  paired service account every client owns regardless of scope. */
    data class IntegrationClientCreated(val id: UInt, val apiKey: String, val serviceUserId: UInt)

    /**
     * Inserts the client AND its paired service account in one transaction — three statements, since the service account's
     * email embeds the client's own id: the client row (inserted as `read` with `service_user_id` NULL, the one state the
     * CHECK permits without a service user), the service account, then ONE update setting the requested scope and
     * `service_user_id` together, so neither `write` nor `trusted` ever exists without its service user (every client has one).
     * The discarded password is hashed BEFORE the transaction opens ([discardedServiceAccountPasswordHash]'s own contract),
     * so the CPU-bound hash never runs while this create holds a pooled connection.
     *
     * The databases [access] names are shared before the client's row is made, so none leaves the catalog between the check that
     * it is there (a `400` otherwise) and its row in the list. A database that stays held makes no client: a `409`
     * ([refusingWhenHeld]).
     */
    suspend fun create(name: String, createdBy: UInt, access: KeyAccess): IntegrationClientCreated {
        validateIntegrationClientName(name)
        val wanted = access.normalized()
        wanted.requireValid()
        val serviceAccountPasswordHash = discardedServiceAccountPasswordHash()
        return refusingWhenHeld {
            suspendTransaction(database) {
                val unknown = wanted.databaseIds() - shareCatalogedDatabases(wanted.databaseIds())
                if (unknown.isNotEmpty()) throw BadRequestException("Unknown database: ${unknown.sorted().joinToString()}")
                val rawKey = generateApiKey()
                val record = IntegrationClients.insert {
                    it[IntegrationClients.name] = name
                    it[keyHash] = apiKeyHash(rawKey)
                    it[IntegrationClients.createdBy] = createdBy
                    it[createdAt] = System.currentTimeMillis()
                    it[IntegrationClients.scope] = IntegrationScope.READ.name.lowercase()
                }
                val clientId = record[IntegrationClients.id].value
                val serviceUserId = insertServiceAccountInTransaction(
                    name = name.take(MAX_NAME_LENGTH),
                    email = "integration-client-$clientId@$SERVICE_ACCOUNT_EMAIL_DOMAIN",
                    passwordHash = serviceAccountPasswordHash,
                )
                IntegrationClients.update({ IntegrationClients.id eq clientId }) {
                    it[IntegrationClients.scope] = wanted.scope.name.lowercase()
                    it[IntegrationClients.serviceUserId] = serviceUserId
                    it[seesAll] = wanted.seesAll
                    it[changesAll] = wanted.changesAll
                }
                insertKeyReachRows(clientId, wanted)
                IntegrationClientCreated(id = clientId, apiKey = rawKey, serviceUserId = serviceUserId)
            }
        }
    }

    suspend fun read(id: UInt): IntegrationClientResponse? = suspendTransaction(database) {
        val row = joined().where { IntegrationClients.id eq id }.singleOrNull() ?: return@suspendTransaction null
        listOf(row).toResponses().single()
    }

    suspend fun list(paging: PageRequest): IntegrationClientListResponse = suspendTransaction(database) {
        val total = IntegrationClients.selectAll().count()
        val items = joined().applyPaging(paging, mapOf("id" to IntegrationClients.id))
            .toList().toResponses()
        paging.toPage(items, total)
    }

    suspend fun revoke(id: UInt): RevokeResult = suspendTransaction(database) {
        // Keep the whole row: a `map { it[revokedAt] }.singleOrNull()` would fold the
        // legitimate "exists with NULL revoked_at" case into "missing".
        val row = IntegrationClients.selectAll()
            .where { IntegrationClients.id eq id }
            .singleOrNull()
            ?: return@suspendTransaction RevokeResult(RevokeOutcome.NOT_FOUND, serviceUserId = null)
        val serviceUserId = row[IntegrationClients.serviceUserId]?.value
        if (row[IntegrationClients.revokedAt] != null) {
            return@suspendTransaction RevokeResult(RevokeOutcome.ALREADY_REVOKED, serviceUserId)
        }
        // Conditional on the flag so a concurrent revoke loses cleanly: the second caller's
        // update matches zero rows and answers 409 instead of double-stamping.
        val updated = IntegrationClients.update({
            (IntegrationClients.id eq id) and IntegrationClients.revokedAt.isNull()
        }) {
            it[IntegrationClients.revokedAt] = System.currentTimeMillis()
        }
        if (updated == 0) return@suspendTransaction RevokeResult(RevokeOutcome.ALREADY_REVOKED, serviceUserId)
        // Soft-delete the paired service account in the SAME transaction.
        serviceUserId?.let { accountId ->
            UserService.Users.update({ UserService.Users.id eq accountId }) {
                it[UserService.Users.markedAsDeleted] = true
            }
        }
        RevokeResult(RevokeOutcome.REVOKED, serviceUserId)
    }

    /**
     * Replaces what a live key may do, its scope and both lists, if nobody changed them since [revision] was read. The key stays
     * the same, and the change reaches it at its next request. An unchanged access writes nothing ([AccessOutcome.UNCHANGED]).
     *
     * The databases of the lists as they are AND as they will be are shared first, in id order, and only then is the client's row
     * taken: so the row, and with it the key's sign-in, is never held while this waits for the delete of a database. The list is
     * read for that without a lock. It can only have grown by the time the row is held if the revision moved too, and can only
     * have shrunk by a database that left the catalog.
     *
     * A database that stays held changes nothing: a `409` ([refusingWhenHeld]), before anything of the client is told.
     *
     * The lists are judged (a `400`) after the client: a missing, revoked or stale one is told first. Their length alone is judged
     * before everything, since it bounds what is shared.
     */
    suspend fun setAccess(id: UInt, access: KeyAccess, revision: Long): AccessChange {
        val after = access.normalized()
        after.requireListLengths()
        return refusingWhenHeld(advice = REVOKE_ADVICE) {
            lockingTransaction(database) {
                val cataloged = shareCatalogedDatabases(keyReachRows(id).keys + after.databaseIds())
                val row = lockKeyClient(id)
                    ?: return@lockingTransaction AccessChange(AccessOutcome.NOT_FOUND)
                if (row[IntegrationClients.revokedAt] != null) return@lockingTransaction AccessChange(AccessOutcome.REVOKED)
                if (row[IntegrationClients.accessRevision] != revision) {
                    return@lockingTransaction AccessChange(AccessOutcome.STALE_REVISION)
                }
                after.requireValid()
                val unknown = after.databaseIds() - cataloged
                if (unknown.isNotEmpty()) {
                    return@lockingTransaction AccessChange(AccessOutcome.UNKNOWN_DATABASE, unknownDatabaseIds = unknown.sorted())
                }
                val before = storedAccess(row, keyReachRows(id))
                if (before == after) return@lockingTransaction AccessChange(AccessOutcome.UNCHANGED, before, after)
                deleteKeyReachRows(id)
                insertKeyReachRows(id, after)
                IntegrationClients.update({ IntegrationClients.id eq id }) {
                    it[scope] = after.scope.name.lowercase()
                    it[seesAll] = after.seesAll
                    it[changesAll] = after.changesAll
                    it[accessRevision] = revision + 1
                }
                AccessChange(AccessOutcome.CHANGED, before, after)
            }
        }
    }

    /**
     * Runs [change], which shares databases before it writes anything. One that stayed held is the `409`
     * `urn:hypatia:database-busy`, which names those that are held once the failed transaction is over.
     */
    private suspend fun <T> refusingWhenHeld(advice: String = "", change: suspend () -> T): T = try {
        change()
    } catch (held: DatabaseStillHeldException) {
        val names = suspendTransaction(database) { heldCatalogedDatabaseNames(held.databaseIds) }
        throw DatabaseBusyException("${busyDetail(names)}. Nothing was changed; try again when that is done$advice", names)
    }

    private fun busyDetail(names: List<String>): String {
        val quoted = names.joinToString { "\"$it\"" }
        return when (names.size) {
            0 -> "A database on the list was being imported or deleted"
            1 -> "The database $quoted is being imported or deleted"
            else -> "The databases $quoted are being imported or deleted"
        }
    }

    /** A client's row and its list rows as the access they give, [normalized]. */
    private fun storedAccess(row: ResultRow, listed: Map<UInt, Boolean>): KeyAccess {
        val seesAll = row[IntegrationClients.seesAll]
        val changesAll = row[IntegrationClients.changesAll]
        return KeyAccess(
            scope = IntegrationScope.valueOf(row[IntegrationClients.scope].uppercase()),
            seesAll = seesAll,
            seesDatabaseIds = if (seesAll) emptyList() else listed.keys.toList(),
            changesAll = changesAll,
            changesDatabaseIds = if (changesAll) emptyList() else listed.filterValues { it }.keys.toList(),
        ).normalized()
    }

    /**
     * The bearer-provider lookup: non-revoked hash match → principal (stamping `last_used_at`), else null. The update comes FIRST:
     * it locks the row, so no revoke or change of the client can fall between it and the reads of the scope, the two modes and the
     * list, and a revoke that committed before it leaves nothing to stamp or to answer.
     */
    suspend fun authenticate(rawKey: String): IntegrationClientPrincipal? = suspendTransaction(database) {
        val hash = apiKeyHash(rawKey)
        val updated = IntegrationClients.update({
            (IntegrationClients.keyHash eq hash) and IntegrationClients.revokedAt.isNull()
        }) {
            it[lastUsedAt] = System.currentTimeMillis()
        }
        if (updated == 0) return@suspendTransaction null
        val row = IntegrationClients.selectAll().where { IntegrationClients.keyHash eq hash }.single()
        val clientId = row[IntegrationClients.id].value
        val seesAll = row[IntegrationClients.seesAll]
        val changesAll = row[IntegrationClients.changesAll]
        IntegrationClientPrincipal(
            clientId = clientId,
            name = row[IntegrationClients.name],
            scope = IntegrationScope.valueOf(row[IntegrationClients.scope].uppercase()),
            serviceUserId = row[IntegrationClients.serviceUserId]?.value,
            // Most keys reach everything, and then the list says nothing: no statement for it.
            reach = Reach.of(seesAll, changesAll, if (seesAll && changesAll) emptyMap() else keyReachRows(clientId)),
            accessRevision = row[IntegrationClients.accessRevision],
        )
    }

    // Two FKs into Users (createdBy, serviceUserId) — the join must name the
    // creator's column explicitly, or Exposed's FK auto-detection is ambiguous.
    private fun joined() = IntegrationClients.innerJoin(
        UserService.Users,
        onColumn = { IntegrationClients.createdBy },
        otherColumn = { UserService.Users.id },
    ).select(
        IntegrationClients.id,
        IntegrationClients.name,
        IntegrationClients.createdAt,
        IntegrationClients.lastUsedAt,
        IntegrationClients.revokedAt,
        IntegrationClients.scope,
        IntegrationClients.seesAll,
        IntegrationClients.changesAll,
        IntegrationClients.accessRevision,
        UserService.Users.name,
    )

    /**
     * The clients' rows with their lists, which are read in one statement for all of them. The clients are read FIRST: a change or
     * a grant moves `access_revision` in the transaction that writes the lists, so one that falls between the two reads leaves the
     * answer with the older revision, and a form made from it is told to read again instead of writing over it. A deleted database
     * leaves the lists without moving the revision: a form that still names it is told that it is unknown.
     */
    private suspend fun List<ResultRow>.toResponses(): List<IntegrationClientResponse> {
        val listed = keyReachRowsByClient(map { it[IntegrationClients.id].value })
        return map { row -> row.toResponse(storedAccess(row, listed[row[IntegrationClients.id].value].orEmpty())) }
    }

    private fun ResultRow.toResponse(access: KeyAccess) = IntegrationClientResponse(
        id = this[IntegrationClients.id].value,
        name = this[IntegrationClients.name],
        createdAt = this[IntegrationClients.createdAt],
        createdByName = this[UserService.Users.name],
        lastUsedAt = this[IntegrationClients.lastUsedAt],
        revoked = this[IntegrationClients.revokedAt] != null,
        revokedAt = this[IntegrationClients.revokedAt],
        scope = access.scope,
        seesAll = access.seesAll,
        seesDatabaseIds = access.seesDatabaseIds,
        changesAll = access.changesAll,
        changesDatabaseIds = access.changesDatabaseIds,
        accessRevision = this[IntegrationClients.accessRevision],
    )
}
