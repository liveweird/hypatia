package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.lockingTransaction
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.requiredEnum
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

val ClassificationServiceKey = AttributeKey<ClassificationService>("ClassificationService")

private const val CARRIED = "FROM asset_classifications ac JOIN assets a ON a.id = ac.asset_id WHERE a.state <> 'DELETED'"

/** Every asset that carries one, also in a database that is left out: deleting it would strip what people recorded there. */
private const val CARRIERS = "SELECT count(*) $CARRIED"

/**
 * The classifications that are not deleted, all of them whatever [reach]: the registry is shared vocabulary. The count shown is the
 * one of the assets a list shows, so a database that is left out (`DamagedRows`) is not counted, nor one that [reach] does not see.
 */
private fun countedClassifications(reach: Reach): SqlText {
    val seen = reach.seen("a.database_id") ?: return SqlText(
        "SELECT c.*, ($CARRIERS AND ${inSoundDatabase("a")} AND ac.classification_id = c.id) AS asset_count " +
            "FROM classifications c WHERE NOT c.marked_as_deleted",
    )
    // Counted once for all of them. Counted per entry, a database imported since the last ANALYZE is expected to hold one row
    // and is read whole for every entry.
    return SqlText("WITH carried AS MATERIALIZED (SELECT ac.classification_id AS id, count(*) AS assets $CARRIED")
        .sql(" AND ${inSoundDatabase("a")} AND ").add(seen).sql(" GROUP BY ac.classification_id) ")
        .sql("SELECT c.*, COALESCE(n.assets, 0) AS asset_count FROM classifications c LEFT JOIN carried n ON n.id = c.id ")
        .sql("WHERE NOT c.marked_as_deleted")
}

/** The statement of [ClassificationService.list]. */
internal fun listedClassifications(reach: Reach): SqlText = countedClassifications(reach).sql(" ORDER BY c.position, LOWER(c.name)")

class ClassificationService(private val database: R2dbcDatabase) {
    suspend fun list(reach: Reach): List<ClassificationResponse> = suspendTransaction(database) {
        listedClassifications(reach).rows { it.toClassification() }
    }

    suspend fun read(id: UInt): ClassificationResponse? = suspendTransaction(database) {
        countedClassifications(Reach.EVERYTHING).sql(" AND c.id = ").bind(id).rows { it.toClassification() }.singleOrNull()
    }

    /** The ids of [keys]; an unknown key maps to nothing. */
    suspend fun idsByKey(keys: Collection<String>): Map<String, UInt> = suspendTransaction(database) {
        SqlText("SELECT id, key FROM classifications WHERE NOT marked_as_deleted AND key = ").bindAnyText(keys)
            .rows { it.text("key") to it.id("id") }.toMap()
    }

    // Two creates at once could both read 99 rows: the lock makes the limit hold.
    suspend fun create(request: ClassificationRequest): UInt =
        lockingTransaction(database, "LOCK TABLE classifications IN SHARE ROW EXCLUSIVE MODE") {
            val count = Classifications.selectAll().where { Classifications.markedAsDeleted eq false }.count()
            if (count >= MAX_CLASSIFICATIONS) throw ConflictException("The registry already has $MAX_CLASSIFICATIONS classifications")
            Classifications.insert { it.fill(request) }[Classifications.id].value
        }

    suspend fun update(id: UInt, request: ClassificationRequest): Int = suspendTransaction(database) {
        Classifications.update({ (Classifications.id eq id) and (Classifications.markedAsDeleted eq false) }) { it.fill(request) }
    }

    /**
     * Deletes an unused classification. `409` while an asset carries it: deleting it would silently strip what people recorded. The
     * decisions that a result does not need it go with it, without a history line: no source carries it, so none of them says anything.
     */
    suspend fun delete(id: UInt): Int = suspendTransaction(database) {
        SqlText("SELECT id FROM classifications WHERE id = ").bind(id).sql(" AND NOT marked_as_deleted FOR UPDATE")
            .rows { it.id("id") }.singleOrNull() ?: return@suspendTransaction 0
        val used = SqlText(CARRIERS).sql(" AND ac.classification_id = ").bind(id).long()
        if (used > 0) throw ConflictException("The classification is in use by $used assets")
        removeLineageExemptionsOfClassification(id)
        Classifications.update({ Classifications.id eq id }) { it[markedAsDeleted] = true }
    }

    private fun UpdateBuilder<*>.fill(request: ClassificationRequest) {
        this[Classifications.key] = request.key
        this[Classifications.name] = request.name
        this[Classifications.category] = request.category
        this[Classifications.description] = request.description
        this[Classifications.color] = request.color
        this[Classifications.position] = request.position
    }
}

/** Null for a classification whose category was damaged outside the app: it cannot be told, so it is left out (`DamagedRows`). */
private fun Row.toClassification(): ClassificationResponse? {
    val id = id("id")
    return ClassificationResponse(
        id = id,
        key = text("key"),
        name = text("name"),
        category = requiredEnum<ClassificationCategory>("category", StoredRow("Classification", id)) ?: return null,
        description = textOrNull("description"),
        color = text("color"),
        position = int("position"),
        assetCount = long("asset_count"),
    )
}
