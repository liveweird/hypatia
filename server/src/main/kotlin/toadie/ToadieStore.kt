package ch.nokillswit.toadie

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.textOrNull
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.Row
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/*
 * The statements of the Toadie copy but those of a publish (`ToadiePublish.kt`) and of the references' ids
 * (`ToadieReferenceIds.kt`): the claim on the one status row, the staging tables, and how an attempt that published nothing ends.
 * Every end of a claim names its number, so an attempt that was overtaken changes nothing.
 */

/** Relation rows of one statement: a page of Toadie may hold every relation there is. */
private const val RELATION_CHUNK = 2_000

/** Where the stored copy came from, its revision there (both null before the first publish), and what waits for a person. */
internal class ToadieStored(val revision: Long?, val source: String?, val heldBack: ToadieProblem?) {
    fun isOfAnotherSource(address: String): Boolean = source != null && source != address
}

/**
 * A reading that this instance holds: [number] is written on its staging rows and named by whatever ends it. [takenAt] is before
 * Toadie was asked anything, so what the reading brings is current as of then at least.
 */
internal class ToadieClaim(val number: Long, val stored: ToadieStored, val takenAt: Long)

/** The columns of the status row that [toadieStored] reads. */
internal const val TOADIE_STORED_COLUMNS = "revision, source_address_sha256, held_back"

private val STATUS_ROW = StoredRow("Toadie status", 1u)

internal fun Row.toadieStored() = ToadieStored(
    longOrNull("revision"),
    textOrNull("source_address_sha256"),
    optionalEnum<ToadieProblem>("held_back", STATUS_ROW),
)

/** READ COMMITTED, so that whoever waited for the status row judges what the one before it committed. */
internal suspend fun <T> toadieTransaction(database: R2dbcDatabase, block: suspend R2dbcTransaction.() -> T): T =
    suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) { block() }

internal class ToadieStore(private val database: R2dbcDatabase) {
    /**
     * Takes the next reading until [until], or null: somebody holds one, the connection is no longer the [connection] it was built
     * from, or (unless [asked]) it is not time. Of two instances the second waits for the row and then matches nothing. What earlier
     * readings left in staging goes. A hold for another source goes when [address] is the copy's own again, and leaves what it
     * covered.
     *
     * The connection is compared in the WHERE of this UPDATE on `toadie_status` itself: after a wait for the row PostgreSQL judges
     * the row that was updated again, and not what a subquery read of another table (`persistence.md` "Toadie copy").
     */
    suspend fun claim(now: Long, until: Long, asked: Boolean, address: String, connection: Long): ToadieClaim? = toadieTransaction(
        database,
    ) {
        // Every expression of SET reads the row as it was.
        fun SqlText.sourceIsBack() = sql("COALESCE(held_back = 'SOURCE_IS_ANOTHER' AND source_address_sha256 = ").bind(address)
            .sql(", FALSE)")
        val update = SqlText("UPDATE toadie_status SET reading = reading + 1, claimed_until = ").bind(until)
            .sql(", last_attempt_at = ").bind(now)
            .sql(", held_back = CASE WHEN ").sourceIsBack()
            .sql(" THEN CASE WHEN revision_hold_covered THEN 'REVISION_WENT_BACK' END ELSE held_back END")
            .sql(", revision_hold_covered = revision_hold_covered AND NOT ").sourceIsBack()
            .sql(" WHERE id = 1 AND connection_revision = ").bind(connection)
            .sql(" AND (claimed_until IS NULL OR claimed_until <= ").bind(now).sql(")")
        if (!asked) update.sql(" AND next_reading_at <= ").bind(now)
        val claim = update.sql(" RETURNING reading, $TOADIE_STORED_COLUMNS")
            .rows { ToadieClaim(it.long("reading"), it.toadieStored(), now) }
            .singleOrNull()
        if (claim != null) deleteStaged("<", claim.number)
        claim
    }

    /**
     * An attempt at a copy whose recorded hold still stands for [address]: no claim, only the note that it was tried and held.
     * Null, and nothing written, when no such hold stands, somebody is reading, the connection is no longer [connection], or
     * (unless [asked]) it is not time. A hold that [claim] would change (another source met for the first time, or gone by itself)
     * is not one that stands.
     */
    suspend fun heldStill(now: Long, next: Long, asked: Boolean, address: String, connection: Long): ToadieProblem? = toadieTransaction(
        database,
    ) {
        val update = SqlText("UPDATE toadie_status SET problem = held_back, last_attempt_at = ").bind(now)
            .sql(", next_reading_at = ").bind(next)
            .sql(" WHERE id = 1 AND connection_revision = ").bind(connection)
            .sql(" AND (claimed_until IS NULL OR claimed_until <= ").bind(now)
            .sql(") AND ((held_back = 'REVISION_WENT_BACK' AND COALESCE(source_address_sha256 = ").bind(address)
            .sql(", TRUE)) OR (held_back = 'SOURCE_IS_ANOTHER' AND source_address_sha256 <> ").bind(address).sql("))")
        if (!asked) update.sql(" AND next_reading_at <= ").bind(now)
        update.sql(" RETURNING held_back").rows { it.optionalEnum<ToadieProblem>("held_back", STATUS_ROW) }.singleOrNull()
    }

    suspend fun status(now: Long): ToadieStatus = toadieTransaction(database) {
        SqlText(
            "SELECT last_success_at, last_attempt_at, problem, held_back, entity_count, revision, claimed_until, next_reading_at, " +
                "connection_revision FROM toadie_status WHERE id = 1",
        ).rows {
            ToadieStatus(
                lastSuccessAt = it.longOrNull("last_success_at"),
                lastAttemptAt = it.longOrNull("last_attempt_at"),
                problem = it.optionalEnum<ToadieProblem>("problem", STATUS_ROW),
                heldBack = it.optionalEnum<ToadieProblem>("held_back", STATUS_ROW),
                entityCount = it.int("entity_count"),
                revision = it.longOrNull("revision"),
                running = (it.longOrNull("claimed_until") ?: 0) > now,
                nextReadingAt = it.long("next_reading_at"),
                connectionRevision = it.long("connection_revision"),
            )
        }.single()
    }

    /**
     * One page into staging, in a transaction of its own; nothing of it is kept here. False, and nothing written, when
     * [reading] is no longer the last claim: a later claim or a save of the connection took over, and what this one reads
     * could never be published.
     */
    suspend fun stage(reading: Long, page: List<ToadieEntity>): Boolean = toadieTransaction(database) {
        val latest = SqlText("SELECT id FROM toadie_status WHERE id = 1 AND reading = ").bind(reading)
            .rows { true }.isNotEmpty()
        if (latest) insertStaged(reading, page)
        latest
    }

    /** In the caller's transaction. */
    private suspend fun insertStaged(reading: Long, page: List<ToadieEntity>) {
        val entities = buildJsonArray {
            for (entity in page) {
                add(
                    buildJsonObject {
                        put("id", entity.id.toLong())
                        put("blueprint", entity.blueprint)
                        put("identifier", entity.identifier)
                        put("title", entity.title)
                        putJsonArray("teams") { entity.teams.forEach { add(it) } }
                    },
                )
            }
        }
        SqlText("INSERT INTO toadie_staged_entities (reading, id, blueprint, identifier, title, teams) SELECT ").bind(reading)
            .sql(", e.id, e.blueprint, e.identifier, e.title, ARRAY(SELECT jsonb_array_elements_text(e.teams)) ")
            .sql("FROM jsonb_to_recordset(CAST(").bind(entities.toString())
            .sql(" AS jsonb)) AS e(id bigint, blueprint text, identifier text, title text, teams jsonb)")
            .execute()
        val ends = page.asSequence().flatMap { entity -> entity.relations.asSequence().map { entity.id to it } }
        for (chunk in ends.chunked(RELATION_CHUNK)) {
            val relations = buildJsonArray {
                for ((from, end) in chunk) {
                    add(
                        buildJsonObject {
                            put("source", from.toLong())
                            put("relation", end.relation)
                            put("blueprint", end.targetBlueprint)
                            put("identifier", end.targetIdentifier)
                        },
                    )
                }
            }
            SqlText(
                "INSERT INTO toadie_staged_relations (reading, from_id, relation, target_blueprint, target_identifier) SELECT ",
            ).bind(reading)
                .sql(", r.source, r.relation, r.blueprint, r.identifier FROM jsonb_to_recordset(CAST(").bind(relations.toString())
                .sql(" AS jsonb)) AS r(source bigint, relation text, blueprint text, identifier text)")
                .execute()
        }
    }

    /** What a reading staged so far, when it starts over. */
    suspend fun forget(reading: Long) = toadieTransaction(database) { deleteStaged("=", reading) }

    /** Toadie has nothing new: the copy is current as of the claim. False when the claim is no longer this one. */
    suspend fun unchanged(claim: ToadieClaim, next: Long): Boolean = end(
        claim,
        SqlText("UPDATE toadie_status SET last_success_at = ").bind(claim.takenAt).sql(", problem = NULL, next_reading_at = ").bind(next)
            .sql(", claimed_until = NULL"),
    )

    /**
     * Records why nothing was published, and, where [problem] is a hold, what now waits for a person: a failure of any other kind
     * leaves a hold as it was. False when the claim is no longer this one.
     */
    suspend fun failed(claim: ToadieClaim, problem: ToadieProblem, next: Long): Boolean {
        val update = SqlText("UPDATE toadie_status SET problem = ").bind(problem.name).sql(", next_reading_at = ").bind(next)
            .sql(", claimed_until = NULL")
        if (problem == ToadieProblem.REVISION_WENT_BACK || problem == ToadieProblem.SOURCE_IS_ANOTHER) {
            update.sql(", held_back = ").bind(problem.name)
        }
        // A revision that went back is not forgotten under a hold for another source, which can go by itself.
        if (problem == ToadieProblem.SOURCE_IS_ANOTHER) {
            update.sql(", revision_hold_covered = revision_hold_covered OR COALESCE(held_back = 'REVISION_WENT_BACK', FALSE)")
        }
        return end(claim, update)
    }

    /** Gives the claim back without a word, when the attempt was stopped. */
    suspend fun release(claim: ToadieClaim): Boolean = end(claim, SqlText("UPDATE toadie_status SET claimed_until = NULL"))

    private suspend fun end(claim: ToadieClaim, update: SqlText): Boolean = toadieTransaction(database) {
        val ours = update.sql(" WHERE id = 1 AND reading = ").bind(claim.number).sql(" RETURNING id").rows { true }.isNotEmpty()
        deleteStaged("=", claim.number)
        ours
    }

    /**
     * Gives the references that were never found the entity their names find (`ToadieReferenceIds.kt`), leaving one somebody has
     * locked. The status row is shared first, so that no publish prunes or renames meanwhile. No history, no revision, no lock on
     * a database: it is bookkeeping.
     */
    suspend fun resolveReferences() = toadieTransaction(database) {
        SqlText("SELECT id FROM toadie_status WHERE id = 1 FOR SHARE").rows { true }
        findNeverFoundReferences()
    }

    /** Gives tied owners the names of their teams (`ToadieOwnerTies.kt`), each in a transaction of its own. */
    suspend fun followTeamNames() = followToadieTeamNames(database)
}

/** Removes the staging rows whose reading is [comparison] [reading], in the caller's transaction. */
internal suspend fun deleteStaged(comparison: String, reading: Long) {
    for (table in listOf("toadie_staged_entities", "toadie_staged_relations")) {
        SqlText("DELETE FROM $table WHERE reading $comparison ").bind(reading).execute()
    }
}

/** Ends a reading from within its source: a later claim, or a save of the connection, took over. */
internal class ToadieReadingOvertaken : RuntimeException("The reading of Toadie was overtaken")

/** Takes the pages of one claimed reading into the staging tables. */
internal class ToadieStaging(private val store: ToadieStore, private val reading: Long) : ToadieSink {
    override suspend fun accept(entities: List<ToadieEntity>) {
        if (!store.stage(reading, entities)) throw ToadieReadingOvertaken()
    }

    override suspend fun forget() = store.forget(reading)
}
