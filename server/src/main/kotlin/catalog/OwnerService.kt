package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update

val OwnerServiceKey = AttributeKey<OwnerService>("OwnerService")

class OwnerService(private val database: R2dbcDatabase) {
    suspend fun list(): List<OwnerResponse> = suspendTransaction(database) {
        SqlText("$SELECT ORDER BY LOWER(o.name), o.id").rows { it.toOwner() }
    }

    suspend fun read(id: UInt): OwnerResponse? = suspendTransaction(database) {
        SqlText("$SELECT AND o.id = ").bind(id).rows { it.toOwner() }.singleOrNull()
    }

    /** The ids of [keys] among the owners that are not deleted; an unknown key maps to nothing. */
    suspend fun idsByKey(keys: Collection<String>): Map<String, UInt> = suspendTransaction(database) {
        SqlText("SELECT id, key FROM owners WHERE NOT marked_as_deleted AND key = ").bindAnyText(keys)
            .rows { it.text("key") to it.id("id") }.toMap()
    }

    // Two creates at once could both read 499 rows: the lock makes the limit hold.
    suspend fun create(request: OwnerRequest): UInt =
        lockingTransaction(database, "LOCK TABLE owners IN SHARE ROW EXCLUSIVE MODE") {
            val count = Owners.selectAll().where { Owners.markedAsDeleted eq false }.count()
            if (count >= MAX_OWNERS) throw ConflictException("The list already has $MAX_OWNERS owners")
            Owners.insert { it.fill(request) }[Owners.id].value
        }

    suspend fun update(id: UInt, request: OwnerRequest): Int = suspendTransaction(database) {
        Owners.update({ (Owners.id eq id) and (Owners.markedAsDeleted eq false) }) { it.fill(request) }
    }

    /** Deletes an unused owner. `409` while an asset has it: deleting it would silently strip what people recorded. */
    suspend fun delete(id: UInt): Int = suspendTransaction(database) {
        SqlText("SELECT id FROM owners WHERE id = ").bind(id).sql(" AND NOT marked_as_deleted FOR UPDATE")
            .rows { it.id("id") }.singleOrNull() ?: return@suspendTransaction 0
        val used = SqlText(HOLDERS).sql(" AND a.owner_id = ").bind(id).long()
        if (used > 0) throw ConflictException("The owner is in use by $used assets")
        Owners.update({ Owners.id eq id }) { it[markedAsDeleted] = true }
    }

    private fun UpdateBuilder<*>.fill(request: OwnerRequest) {
        this[Owners.key] = request.key
        this[Owners.name] = request.name
        this[Owners.contact] = request.contact
        this[Owners.description] = request.description
    }

    private companion object {
        /** Every asset that has one, also in a database that is left out: deleting it would strip what people recorded there. */
        const val HOLDERS = "SELECT count(*) FROM assets a WHERE a.state <> 'DELETED'"

        /** The count shown is the one of the assets a list shows, so a database that is left out (`DamagedRows`) is not counted. */
        val SELECT = "SELECT o.*, ($HOLDERS AND ${inSoundDatabase("a")} AND a.owner_id = o.id) AS asset_count " +
            "FROM owners o WHERE NOT o.marked_as_deleted"
    }
}

private fun Row.toOwner() = OwnerResponse(
    id = id("id"),
    key = text("key"),
    name = text("name"),
    contact = textOrNull("contact"),
    description = textOrNull("description"),
    assetCount = long("asset_count"),
)
