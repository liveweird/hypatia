package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.encodeParams
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * A person's decision that one result of a flow does not need a classification that its source carries. It takes the pair of columns
 * off the results to check for that classification and changes nothing else (`.claude/docs/catalog-model.md` "Results to check").
 */

val LineageExemptionServiceKey = AttributeKey<LineageExemptionService>("LineageExemptionService")

/** The problem `type` of clearing only a silent decision when the one named says something again. */
const val DECISION_APPLIES_PROBLEM_TYPE = "urn:hypatia:lineage-decision-applies"

private const val DECISION_APPLIES = "This decision applies again"
internal const val DUPLICATE_LINEAGE_EXEMPTION = "This result is already said not to need this classification"
internal const val NOTHING_TO_CHECK = "There is nothing to check here: this result is not to check for this classification"
private const val NOT_TWO_COLUMNS = "The source and the result must be two different columns"
private const val EXEMPTION_NOT_FOUND = "Exemption not found"

/** The flow from the column [fromId] to the column [toId], as the data flows, one classification and, if the person says so, why. */
@Serializable
data class LineageExemptionRequest(val fromId: UInt, val toId: UInt, val classificationId: UInt, val note: String? = null)

@Serializable
data class LineageExemptionResponse(
    val id: UInt,
    val from: AssetRef,
    val to: AssetRef,
    val classification: ClassificationRef,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
)

/**
 * The decisions that a result does not need a classification. A decision is metadata of the result, about a flow that has two ends:
 * it is made under the shared lock on the databases of both, as a link is (`.claude/docs/persistence.md` "Locks and cooperating
 * writers"), and goes with either of them, in one transaction with the result's history line. It does not change the asset's
 * revision, and an import never touches it. The note stays on the row: no history line, audit event or log holds it.
 */
class LineageExemptionService(private val database: R2dbcDatabase) {
    private val events = EventLog(database, AssetEvents)

    /** One decision; null when there is none, or when one of its two columns cannot be told (its database is damaged). */
    suspend fun read(id: UInt): LineageExemptionResponse? = suspendTransaction(database) {
        val row = SqlText(
            "SELECT e.from_id, e.to_id, e.note, e.created_at, u.name AS created_by_name, c.id, c.key, c.name, c.category, c.color " +
                "FROM lineage_exemptions e JOIN classifications c ON c.id = e.classification_id AND NOT c.marked_as_deleted " +
                "LEFT JOIN users u ON u.id = e.created_by WHERE e.id = ",
        ).bind(id).rows { row ->
            row.toClassificationRef()?.let {
                StoredExemption(
                    row.id("from_id"), row.id("to_id"), it, row.textOrNull("note"), row.long("created_at"),
                    row.textOrNull("created_by_name"),
                )
            }
        }.singleOrNull() ?: return@suspendTransaction null
        val ends = assetRefs(listOf(row.fromId, row.toId))
        val from = ends[row.fromId] ?: return@suspendTransaction null
        val to = ends[row.toId] ?: return@suspendTransaction null
        LineageExemptionResponse(id, from, to, row.classification, row.note, row.createdAt, row.createdByName)
    }

    /**
     * Records the decision and returns it as saved, built in the same transaction. Both databases are shared, so neither leaves the
     * catalog while the decision is made, which would leave one behind that can never apply. `404` when there is no such asset,
     * `400` when the two are not two columns or the classification is unknown, `409` when the result is not to check for it now or
     * the decision is there already. The result's row is locked `FOR NO KEY UPDATE` and the classification `FOR SHARE` after the
     * databases, and only then is the flow judged, by the one rule: a mark that is being put on the result is seen, and the
     * classification is not deleted meanwhile.
     */
    suspend fun create(request: LineageExemptionRequest, actingUserId: UInt): LineageExemptionResponse {
        val note = optionalText(request.note, "note", MAX_NOTE_LENGTH)
        val (fromId, toId, classificationId) = request
        if (fromId == toId) throw BadRequestException(NOT_TWO_COLUMNS)
        return suspendTransaction(database) {
            shareDatabasesOf(listOf(fromId, toId))
            lockAssetsAndClassifications(listOf(toId), listOf(classificationId))
            val ends = assetRefs(listOf(fromId, toId))
            val source = ends[fromId] ?: throw NotFoundException("Asset $fromId not found")
            val result = ends[toId] ?: throw NotFoundException("Asset $toId not found")
            if (source.kind != AssetKind.COLUMN || result.kind != AssetKind.COLUMN) throw BadRequestException(NOT_TWO_COLUMNS)
            // As every read tells it: one with a damaged category is none, and nothing may be written that no read would answer.
            val classification = SqlText("SELECT id, key, name, category, color FROM classifications WHERE NOT marked_as_deleted AND id = ")
                .bind(classificationId).rows { it.toClassificationRef() }.singleOrNull()
                ?: throw BadRequestException("Unknown classification: $classificationId")
            val judged = checkOfFlow(fromId, toId, classificationId) ?: throw ConflictException(NOTHING_TO_CHECK)
            if (judged.exemptionId != null) throw ConflictException(DUPLICATE_LINEAGE_EXEMPTION)
            val insert = SqlText(
                "INSERT INTO lineage_exemptions (to_id, from_id, classification_id, note, created_by, created_at) VALUES (",
            ).bind(toId).sql(", ").bind(fromId).sql(", ").bind(classificationId).sql(", ")
            note?.let { insert.bind(it) } ?: insert.sql("NULL")
            val createdAt = System.currentTimeMillis()
            val (id, createdByName) = insert.sql(", ").bind(actingUserId).sql(", ").bind(createdAt)
                .sql(") RETURNING id, (SELECT u.name FROM users u WHERE u.id = created_by) AS created_by_name")
                .rows { it.id("id") to it.textOrNull("created_by_name") }.single()
            val params = eventParams(classification.key, source.path, fromId)
            events.createInTransaction(toId, actingUserId, AssetEventType.EXEMPTION_ADDED.name, params)
            LineageExemptionResponse(id, source, result, classification, note, createdAt, createdByName)
        }
    }

    /**
     * Takes a decision back (also one whose flow is gone) and leaves its history line on the result; `404` when there is none.
     * With [onlySilent] it is taken back only while it says nothing now (a person clearing one they saw listed as such), and is
     * `409` when the rule finds its pair as decided about again. It is judged by the one rule under the locks of [create], so a
     * mark that is being taken off the result column itself is waited for and seen. It does not lock the source's database: the
     * deletion of that one takes the same row, and whichever comes second finds it gone. Nor does it lock what the result inherits
     * its marks from: a change there that is saved later comes after the clearing.
     */
    suspend fun delete(id: UInt, actingUserId: UInt, onlySilent: Boolean = false) = suspendTransaction(database) {
        // What a row names never changes, so the read that says what to lock needs no lock of its own.
        val (namedFromId, toId, namedClassificationId) =
            SqlText("SELECT from_id, to_id, classification_id FROM lineage_exemptions WHERE id = ").bind(id)
                .rows { Triple(it.id("from_id"), it.id("to_id"), it.id("classification_id")) }
                .singleOrNull() ?: throw NotFoundException(EXEMPTION_NOT_FOUND)
        shareDatabasesOf(listOf(toId))
        if (onlySilent) {
            // The classification before the decision's row, which is also the order in which deleting a classification locks.
            lockAssetsAndClassifications(listOf(toId), listOf(namedClassificationId))
            // A decision that is gone by now is in no row of the rule, so it goes on to the `404` below.
            if (checkOfFlow(namedFromId, toId, namedClassificationId)?.exemptionId == id) {
                throw TypedConflictException(DECISION_APPLIES, DECISION_APPLIES_PROBLEM_TYPE)
            }
        }
        // Read again under the lock: a database or a classification that was being deleted has taken its decisions with it.
        val (fromId, classificationId) = SqlText("DELETE FROM lineage_exemptions WHERE id = ").bind(id)
            .sql(" RETURNING from_id, classification_id")
            .rows { it.id("from_id") to it.id("classification_id") }
            .singleOrNull() ?: throw NotFoundException(EXEMPTION_NOT_FOUND)
        // Whatever became of the source (its database may be damaged), the history says which column it was.
        val params = eventParams(classificationKey(classificationId), pathOfAnyAsset(fromId), fromId)
        events.createInTransaction(toId, actingUserId, AssetEventType.EXEMPTION_REMOVED.name, params)
    }

    /** The key alone, whatever else of the classification can be told, and deleted or not: what a history line names it by. */
    private suspend fun classificationKey(id: UInt): String =
        SqlText("SELECT key FROM classifications WHERE id = ").bind(id).rows { it.text("key") }.single()
}

/** A decision that goes with the database of its source, while the database of its result stays. */
private class LostDecision(val fromId: UInt, val toId: UInt, val classification: String)

/**
 * Removes the decisions about the flows into and out of a database that leaves the catalog, in the caller's transaction (it holds the
 * row, and by [lockCrossDatabaseLinks] no other database leaves meanwhile). Where the result is in another database, which stays, it
 * gets the line in its history that taking the decision back leaves.
 */
internal suspend fun removeLineageExemptionsOfDatabase(databaseId: UInt, actingUserId: UInt) {
    // Joined to both ends. Two `IN (the assets of the database)` under an `OR` would be compared one by one for a large database.
    val ends = "JOIN assets f ON f.id = x.from_id JOIN assets t ON t.id = x.to_id"
    val which = SqlText("$ends WHERE ").bind(databaseId).sql(" IN (f.database_id, t.database_id)")
    val lost = SqlText("WITH gone AS (").add(deletionOf(which)).sql(
        " RETURNING id, from_id, to_id, classification_id) SELECT g.from_id, g.to_id, c.key FROM gone g JOIN assets r ON r.id = g.to_id " +
            "JOIN classifications c ON c.id = g.classification_id WHERE r.database_id <> ",
    ).bind(databaseId).sql(" ORDER BY g.id").rows { LostDecision(it.id("from_id"), it.id("to_id"), it.text("key")) }
    // The source is in the database that is removed, whether or not that database can be told any more.
    val sources = assetRefs(lost.mapTo(HashSet()) { it.fromId }, ofDamagedDatabases = true)
    val now = System.currentTimeMillis()
    AssetEvents.insertRows(lost) {
        this[AssetEvents.ownerId] = it.toId
        this[AssetEvents.userId] = actingUserId
        this[AssetEvents.timestamp] = now
        this[AssetEvents.eventType] = AssetEventType.EXEMPTION_REMOVED.name
        this[AssetEvents.params] = encodeParams(eventParams(it.classification, sources.getValue(it.fromId).path, it.fromId))
    }
}

/** Removes the decisions about a classification that is deleted, in the caller's transaction (it holds the classification's row). */
internal suspend fun removeLineageExemptionsOfClassification(classificationId: UInt) {
    deletionOf(SqlText("WHERE x.classification_id = ").bind(classificationId)).execute()
}

/** In id order, so that the removals of a database and of a classification never wait for each other in a circle. */
private fun deletionOf(which: SqlText): SqlText =
    SqlText("DELETE FROM lineage_exemptions WHERE id IN (SELECT x.id FROM lineage_exemptions x ").add(which)
        .sql(" ORDER BY x.id FOR UPDATE OF x)")

private class StoredExemption(
    val fromId: UInt,
    val toId: UInt,
    val classification: ClassificationRef,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
)

/** What the history of the result says: the classification by key and the source column, as the line of a link says its other end. */
private fun eventParams(classification: String, source: String, sourceId: UInt) =
    mapOf("classification" to classification, "other" to source, "otherId" to sourceId.toString())
