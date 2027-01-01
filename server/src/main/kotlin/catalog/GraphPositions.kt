package ch.nokillswit.catalog

import ch.nokillswit.authz.DatabaseBusyException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TypedConflictException
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.plugins.isLockNotAvailable
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.R2dbcException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val GraphPositionServiceKey = AttributeKey<GraphPositionService>("GraphPositionService")

/** One save holds at most a whole picture. */
const val MAX_GRAPH_POSITIONS_PER_SAVE = MAX_GRAPH_NODES

/** How many one person keeps at one level: it does not grow with the catalog, only with what they arranged by hand. */
const val MAX_KEPT_GRAPH_POSITIONS = 5_000

/** As far from the middle as a box can be kept, either way; the CHECK of the table says the same. */
const val MAX_GRAPH_COORDINATE = 1_000_000

/** How long a save or a reset waits for each lock it finds held. */
private const val WRITE_WAIT_MILLIS = 5_000
private const val BUSY = "Your positions are held by another change. Nothing was changed; try again shortly"

@Serializable
data class GraphPosition(val assetId: UInt, val x: Int, val y: Int)

@Serializable
data class GraphPositionsRequest(val level: GraphLevel, val positions: List<GraphPosition>)

/** A position as it is kept: with the database of its asset, which is what it is a place in. */
@Serializable
data class KeptGraphPosition(val assetId: UInt, val databaseId: UInt, val x: Int, val y: Int)

@Serializable
data class GraphPositionsResponse(val level: GraphLevel, val positions: List<KeptGraphPosition>)

class GraphPositionLimit : TypedConflictException(
    "You cannot keep more than $MAX_KEPT_GRAPH_POSITIONS positions at one level",
    "urn:hypatia:graph-position-limit",
)

private fun GraphPositionsRequest.validate() {
    if (positions.isEmpty() || positions.size > MAX_GRAPH_POSITIONS_PER_SAVE) {
        throw BadRequestException("positions must hold between 1 and $MAX_GRAPH_POSITIONS_PER_SAVE items")
    }
    if (positions.distinctBy { it.assetId }.size != positions.size) throw BadRequestException("positions must name each asset once")
    val range = -MAX_GRAPH_COORDINATE..MAX_GRAPH_COORDINATE
    if (positions.any { it.x !in range || it.y !in range }) {
        throw BadRequestException("x and y must be between -$MAX_GRAPH_COORDINATE and $MAX_GRAPH_COORDINATE")
    }
}

/**
 * Where each person put the boxes of the graph. Everything here is the caller's own: no method takes another person's rows. A write
 * takes no lock on a database, waits for any other lock a bounded time, and leaves no history.
 */
class GraphPositionService(private val database: R2dbcDatabase) {

    /** Those of databases that are in the catalog: a save that crossed the deletion of one may have left rows of it. */
    suspend fun list(userId: UInt, level: GraphLevel): GraphPositionsResponse = suspendTransaction(database, readOnly = true) {
        val kept = SqlText("SELECT p.asset_id, p.database_id, p.x, p.y FROM graph_positions p JOIN databases d ON d.id = p.database_id ")
            .sql("WHERE NOT d.marked_as_deleted AND ${soundDatabase("d")} AND p.user_id = ").bind(userId)
            .sql(" AND p.level = ").bind(level.name).sql(" ORDER BY p.asset_id")
            .rows { KeptGraphPosition(it.id("asset_id"), it.id("database_id"), it.int("x"), it.int("y")) }
        GraphPositionsResponse(level, kept)
    }

    /**
     * Keeps the places sent, over what was kept for those assets. An id that is no asset of the level's kind in a database of the
     * catalog is left out: the screen may be older than the catalog. The order of the locks is the person's writes (advisory), their
     * account and then their rows (`persistence.md`).
     */
    suspend fun keep(userId: UInt, request: GraphPositionsRequest) {
        request.validate()
        write {
            lockPositionsOf(userId)
            // The account was deleted while this waited: there is nobody to keep anything for.
            if (!shareAccount(userId)) return@write
            // A save that crossed the deletion of a database left rows behind; they go here, and do not count.
            removeGraphPositions(
                SqlText("user_id = ").bind(userId)
                    .sql(" AND database_id IN (SELECT x.id FROM databases x WHERE x.marked_as_deleted)"),
            )
            upsert(userId, request)
            // Counted with the rows written: past the cap the whole transaction goes back.
            val kept = SqlText("SELECT count(*) FROM graph_positions WHERE user_id = ").bind(userId)
                .sql(" AND level = ").bind(request.level.name).long()
            if (kept > MAX_KEPT_GRAPH_POSITIONS) throw GraphPositionLimit()
        }
    }

    /** Forgets what the caller keeps at [level] for these databases, boxes that are not shown included; `404` when they keep nothing. */
    suspend fun forget(userId: UInt, level: GraphLevel, databaseIds: List<UInt>) = write {
        lockPositionsOf(userId)
        val which = SqlText("user_id = ").bind(userId).sql(" AND level = ").bind(level.name)
            .sql(" AND database_id = ").bindAnyId(databaseIds)
        val kept = SqlText("SELECT count(*) FROM graph_positions WHERE ").add(which).long()
        if (kept == 0L) throw NotFoundException("No positions are kept there")
        removeGraphPositions(which)
    }

    /**
     * The transaction of a save or a reset. READ COMMITTED, so that one that waited counts what the one before it wrote. A lock that
     * is not had in time is the `409` `urn:hypatia:database-busy`, which names no database, and nothing is written.
     */
    private suspend fun <T> write(block: suspend () -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) {
            SqlText("SET LOCAL lock_timeout = $WRITE_WAIT_MILLIS").execute()
            try {
                block()
            } catch (failure: R2dbcException) {
                if (!failure.isLockNotAvailable()) throw failure
                throw DatabaseBusyException(BUSY, emptyList())
            }
        }

    /**
     * One writer at a time for what a person keeps, to the end of the transaction: the cap is exact however many saves they make at
     * once, and their save and their reset never wait for each other in a circle.
     */
    private suspend fun lockPositionsOf(userId: UInt) {
        SqlText("SELECT 1 AS locked FROM pg_advisory_xact_lock(hashtext('hypatia.graph_positions'), CAST(")
            .bind(userId.toInt().toLong()).sql(" AS integer))").rows { it.int("locked") }
    }

    /**
     * The caller's account, its key shared to the commit and BEFORE any of their rows: a deletion of the account holds it `FOR UPDATE`
     * and takes the rows after it. False when the account has left.
     */
    private suspend fun shareAccount(userId: UInt): Boolean =
        SqlText("SELECT id FROM users WHERE NOT marked_as_deleted AND id = ").bind(userId).sql(" FOR KEY SHARE")
            .rows { it.id("id") }.isNotEmpty()

    /** In asset order, the order in which a deletion takes the same rows. The database of each comes from the asset, never the caller. */
    private suspend fun upsert(userId: UInt, request: GraphPositionsRequest) {
        val places = buildJsonArray {
            request.positions.forEach {
                addJsonObject {
                    put("asset_id", it.assetId.toLong())
                    put("x", it.x)
                    put("y", it.y)
                }
            }
        }.toString()
        SqlText("INSERT INTO graph_positions (user_id, level, asset_id, database_id, x, y) SELECT ").bind(userId)
            .sql(", ").bind(request.level.name).sql(", a.id, a.database_id, p.x, p.y")
            .sql(" FROM jsonb_to_recordset(CAST(").bind(places).sql(" AS jsonb)) AS p(asset_id bigint, x integer, y integer) ")
            .sql("JOIN assets a ON a.id = p.asset_id JOIN databases d ON d.id = a.database_id ")
            .sql("WHERE NOT d.marked_as_deleted AND ${soundDatabase("d")} AND a.kind = ").bind(request.level.kind.name)
            .sql(" ORDER BY a.id ON CONFLICT (user_id, level, asset_id) ")
            .sql("DO UPDATE SET x = EXCLUDED.x, y = EXCLUDED.y")
            .execute()
    }
}

/**
 * Takes everybody's positions of a database that leaves the catalog, in the caller's transaction. Person by person, still in the order
 * of the primary key: one statement over millions of rows would need more temporary space than PostgreSQL is allowed.
 */
internal suspend fun removeGraphPositionsOfDatabase(databaseId: UInt) {
    SqlText("SELECT DISTINCT user_id FROM graph_positions WHERE database_id = ").bind(databaseId).sql(" ORDER BY user_id")
        .rows { it.id("user_id") }
        .forEach { removeGraphPositions(SqlText("user_id = ").bind(it).sql(" AND database_id = ").bind(databaseId)) }
}

/** Takes the positions of an account that is deleted, in the caller's transaction: nobody else could read them. */
internal suspend fun removeGraphPositionsOfAccount(userId: UInt) {
    removeGraphPositions(SqlText("user_id = ").bind(userId))
}

/**
 * Deletes the rows that [which] holds, locked in the order of the primary key, so that two removals, or a removal and a save, never
 * wait for each other in a circle.
 */
private suspend fun removeGraphPositions(which: SqlText) {
    SqlText("DELETE FROM graph_positions WHERE (user_id, level, asset_id) IN ")
        .sql("(SELECT user_id, level, asset_id FROM graph_positions WHERE ").add(which)
        .sql(" ORDER BY user_id, level, asset_id FOR UPDATE)").execute()
}
