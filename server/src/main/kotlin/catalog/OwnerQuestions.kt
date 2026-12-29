package ch.nokillswit.catalog

import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.toPage
import io.ktor.util.AttributeKey
import io.r2dbc.spi.Row
import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * Which owner counts where the two differ (`.claude/docs/catalog-model.md` "Owners to decide"): an asset with an owner set by hand
 * that a team of Toadie gives another one is a question for a person, who keeps the hand-set one or follows Toadie. The question
 * never changes the owner in effect, which is the hand-set one until it is taken away.
 */

val OwnerQuestionServiceKey = AttributeKey<OwnerQuestionService>("OwnerQuestionService")

private const val QUESTION_CHANGED = "The question is no longer as shown. Nothing was changed"

/**
 * What a question is, the one definition: the questions among [given], a source (SQL this codebase wrote) with the `asset_id` and
 * `owner_id` of [TOADIE_OWNED]. At most one row for an asset: `asset_id`, `owner_id` (set by hand on the asset), `toadie_owner_id`
 * (another one, that Toadie gives the asset itself), and `kept_at` and `kept_by` of the Keep of exactly that pair, NULL while the
 * question is open. It binds no value.
 */
internal fun ownerQuestionsAmong(given: String): String =
    "SELECT given.asset_id, held.owner_id, given.owner_id AS toadie_owner_id, keep.created_at AS kept_at, keep.created_by AS kept_by " +
        "FROM $given given " +
        "JOIN assets held ON held.id = given.asset_id AND held.state <> 'DELETED' AND held.owner_id <> given.owner_id " +
        "LEFT JOIN asset_owner_keeps keep ON keep.asset_id = held.id AND keep.owner_id = held.owner_id " +
        "AND keep.toadie_owner_id = given.owner_id"

/** All of them. A condition on `asset_id` around it reaches the references that [TOADIE_OWNED] reads. */
private val OWNER_QUESTIONS: String = ownerQuestionsAmong("($TOADIE_OWNED)")

/** Whether a question waits for an answer or a person has kept the hand-set owner. */
enum class OwnerQuestionState { OPEN, KEPT }

/** The question of one asset; [keptAt] and [keptByName] are those of the Keep, null while it is open. */
@Serializable
data class OwnerQuestion(val state: OwnerQuestionState, val keptAt: Long?, val keptByName: String?)

/** A row of a question, with the `kept_at` of [ownerQuestionsAmong] and the keeper's name as `kept_by_name`. */
internal fun Row.toOwnerQuestion(): OwnerQuestion {
    val keptAt = longOrNull("kept_at")
    val state = if (keptAt == null) OwnerQuestionState.OPEN else OwnerQuestionState.KEPT
    return OwnerQuestion(state, keptAt, textOrNull("kept_by_name"))
}

/** The two owners a person was shown when answering: the hand-set one and the one Toadie gave. */
@Serializable
data class OwnerQuestionAnswerRequest(val ownerId: UInt, val toadieOwnerId: UInt)

/** The answer to a question that is not there as the person saw it: other owners, none, or kept already. */
class OwnerQuestionChanged : TypedConflictException(QUESTION_CHANGED, "urn:hypatia:owner-question-changed")

/** A question as the answer judges it, with the keys that its history line names the two owners by. */
private class AskedQuestion(val ownerKey: String, val toadieKey: String, val kept: Boolean)

/**
 * The list of the questions and the two answers. An answer names the pair of owners the person saw and is judged against what is
 * there under the locks of a metadata edit: the database `FOR SHARE`, the asset's row `FOR NO KEY UPDATE`, then both owners `FOR
 * SHARE` in one statement. Toadie's owner is read again after that. A pair that is no longer the question is
 * [OwnerQuestionChanged] and changes nothing. No integration key reaches any of it, so it takes no `Reach`.
 */
class OwnerQuestionService(private val database: R2dbcDatabase) {
    private val events = EventLog(database, AssetEvents)

    /** The assets with a question in [state], in the database [databaseId] or in any, by path. */
    suspend fun list(state: OwnerQuestionState, databaseId: UInt?, paging: PageRequest): AssetPage = suspendTransaction(database) {
        noticeDamagedDatabases()
        val total = SqlText("SELECT count(*) FROM ($OWNER_QUESTIONS) q JOIN assets a ON a.id = q.asset_id WHERE ")
            .add(listed(state, databaseId)).long()
        if (total == 0L) return@suspendTransaction paging.toPage(emptyList(), 0)
        val ids = SqlText("SELECT a.id FROM $ASSET_WITH_PARENTS JOIN ($OWNER_QUESTIONS) q ON q.asset_id = a.id WHERE ")
            .add(listed(state, databaseId)).sql(" ORDER BY $BY_PATH").page(paging).rows { it.id("id") }
        paging.toPage(assets(ids), total)
    }

    private fun listed(state: OwnerQuestionState, databaseId: UInt?): SqlText {
        val kept = if (state == OwnerQuestionState.KEPT) "q.kept_at IS NOT NULL" else "q.kept_at IS NULL"
        val where = SqlText("$kept AND ${inSoundDatabase("a")}")
        databaseId?.let { where.sql(" AND a.database_id = ").bind(it) }
        return where
    }

    /**
     * Keeps the hand-set owner: the question of this pair is not open until either owner changes. The asset's metadata and revision
     * stay; its history says what was chosen. A Keep of another pair is replaced. `409` also where the pair is kept already.
     */
    suspend fun keep(assetId: UInt, seen: OwnerQuestionAnswerRequest, actingUserId: UInt): Unit = suspendTransaction(database) {
        val question = lockQuestion(assetId, seen)
        if (question.kept) throw OwnerQuestionChanged()
        SqlText("INSERT INTO asset_owner_keeps (asset_id, owner_id, toadie_owner_id, created_by, created_at) VALUES (")
            .bind(assetId).sql(", ").bind(seen.ownerId).sql(", ").bind(seen.toadieOwnerId).sql(", ").bind(actingUserId).sql(", ")
            .bind(System.currentTimeMillis())
            .sql(") ON CONFLICT (asset_id) DO UPDATE SET owner_id = EXCLUDED.owner_id, ")
            .sql("toadie_owner_id = EXCLUDED.toadie_owner_id, created_by = EXCLUDED.created_by, created_at = EXCLUDED.created_at")
            .execute()
        val params = mapOf("owner" to question.ownerKey, "toadieOwner" to question.toadieKey)
        events.createInTransaction(assetId, actingUserId, AssetEventType.OWNER_KEPT.name, params)
    }

    /**
     * Takes the hand-set owner away, so that Toadie's counts: an ordinary metadata edit ([changeMetadata], which also forgets the
     * Keep) whose history line says which owner was followed. Also for a kept pair, which is how a Keep is taken back.
     */
    suspend fun follow(assetId: UInt, seen: OwnerQuestionAnswerRequest, actingUserId: UInt): Unit = suspendTransaction(database) {
        val question = lockQuestion(assetId, seen)
        changeMetadata(
            events,
            listOf(assetId),
            actingUserId,
            Reach.EVERYTHING,
            eventParams = { mapOf("followedToadie" to question.toadieKey) },
        ) { _, current -> current.copy(ownerId = null) }
    }

    /** Takes the locks of an answer and returns the question if it is the one [seen]; `404` when there is no such asset. */
    private suspend fun lockQuestion(assetId: UInt, seen: OwnerQuestionAnswerRequest): AskedQuestion {
        shareDatabasesOf(listOf(assetId))
        // Every owner the answer touches in ONE statement, also the one the asset has now, which Follow takes away.
        lockAssetsAndClassifications(
            listOf(assetId),
            classificationIds = emptyList(),
            ownerIds = listOf(seen.ownerId, seen.toadieOwnerId),
            reowned = listOf(assetId),
        )
        if (assetId !in assetRefs(listOf(assetId))) throw NotFoundException("Asset $assetId not found")
        // A statement of its own, after the locks: what a tie, an edit or a reading of Toadie committed meanwhile is seen.
        return SqlText("SELECT h.key AS owner_key, t.key AS toadie_key, q.kept_at FROM ($OWNER_QUESTIONS) q ")
            .sql("JOIN owners h ON h.id = q.owner_id JOIN owners t ON t.id = q.toadie_owner_id WHERE q.asset_id = ").bind(assetId)
            .sql(" AND q.owner_id = ").bind(seen.ownerId).sql(" AND q.toadie_owner_id = ").bind(seen.toadieOwnerId)
            .rows { AskedQuestion(it.text("owner_key"), it.text("toadie_key"), it.longOrNull("kept_at") != null) }
            .singleOrNull() ?: throw OwnerQuestionChanged()
    }
}

/** Forgets the Keeps of assets whose hand-set owner changes, in the caller's transaction (it holds their rows). */
internal suspend fun removeOwnerKeepsOfAssets(assetIds: Collection<UInt>) {
    if (assetIds.isEmpty()) return
    removeOwnerKeeps(SqlText("asset_id = ").bindAnyId(assetIds))
}

/** Forgets the Keeps that name an owner as Toadie's when it is deleted, in the caller's transaction (it holds the owner's row). */
internal suspend fun removeOwnerKeepsOfToadieOwner(ownerId: UInt) {
    removeOwnerKeeps(SqlText("toadie_owner_id = ").bind(ownerId))
}

/** Forgets the Keeps of a database that leaves the catalog, in the caller's transaction (it holds the database's row). */
internal suspend fun removeOwnerKeepsOfDatabase(databaseId: UInt) {
    removeOwnerKeeps(SqlText("asset_id IN (SELECT a.id FROM assets a WHERE a.database_id = ").bind(databaseId).sql(")"))
}

/** In asset order, so that two removals, which may hold nothing in common, never wait for each other in a circle. */
private suspend fun removeOwnerKeeps(which: SqlText) {
    SqlText("DELETE FROM asset_owner_keeps WHERE asset_id IN (SELECT asset_id FROM asset_owner_keeps WHERE ").add(which)
        .sql(" ORDER BY asset_id FOR UPDATE)").execute()
}
