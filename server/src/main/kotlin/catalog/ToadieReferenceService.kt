package ch.nokillswit.catalog

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.toadie.lockToadieReferencesToAdd
import ch.nokillswit.toadie.toadieEntityToMean
import ch.nokillswit.toadie.toadieIsRead
import ch.nokillswit.toadie.toadieUsageRelations
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.Row
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val ToadieReferenceServiceKey = AttributeKey<ToadieReferenceService>("ToadieReferenceService")

internal const val DUPLICATE_TOADIE_REFERENCE = "This reference already exists"
internal const val TOO_MANY_TOADIE_REFERENCES = "An asset can have at most $MAX_TOADIE_REFERENCES_PER_ASSET references of its own"
private const val NO_COLUMN_REFERENCES = "A column has no references of its own: it shows those of its table and what is above it"

/**
 * What people say about an asset and an entity of Toadie. A reference is two strings as a person gave them; where the server
 * reads Toadie ([toadieIsRead], asked by every call in its own transaction) it also comes to mean an entity of Hypatia's copy of
 * it, which it follows by id (`toadie/ToadieReferenceIds.kt`, `ToadieReferenceCopy.kt`).
 * It is written under the shared lock on its database like every other write to an asset (`.claude/docs/persistence.md` "Locks and
 * cooperating writers"), in one transaction with its history line. An import never touches it, and it does not change the asset's
 * revision.
 */
class ToadieReferenceService(private val database: R2dbcDatabase) {
    private val events = EventLog(database, AssetEvents)

    /**
     * A read whose statements must agree with each other: they see one snapshot, so that a publish that commits between them is
     * seen by none of them (`.claude/docs/catalog-model.md` "References to Toadie", "Who uses it").
     */
    private suspend fun <T> inOneSnapshot(block: suspend () -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.REPEATABLE_READ, readOnly = true) { block() }

    /** What the asset says itself and what is said above it (its table, schema, database), own first; null when there is no such asset. */
    suspend fun listFor(assetId: UInt): ToadieReferenceList? = inOneSnapshot {
        if (assetRefs(listOf(assetId))[assetId] == null) return@inOneSnapshot null
        val usageRelations = toadieUsageRelations()
        val readsToadie = usageRelations != null
        val rows = SqlText(
            """WITH p AS (SELECT id, database_id, schema_id, table_id FROM assets WHERE id = """,
        ).bind(assetId).sql(
            """)
               SELECT ${selectReference(readsToadie)}, a.id, a.kind, a.name, a.state, a.database_id, a.schema_id, a.table_id,
                      d.name AS database_name, s.name AS schema_name, t.name AS table_name
                 FROM p JOIN assets r ON r.database_id = p.database_id AND r.kind = 'DATABASE'
                 JOIN asset_toadie_references x ON x.asset_id IN (p.id, p.table_id, p.schema_id, r.id)
                 ${referenceEntityJoins(readsToadie)}
                 JOIN assets a ON a.id = x.asset_id
                 JOIN databases d ON d.id = a.database_id
                 LEFT JOIN assets s ON s.id = a.schema_id LEFT JOIN assets t ON t.id = a.table_id
                 LEFT JOIN users u ON u.id = x.created_by""",
        ).rows { it.toReference(assetId) }
        ToadieReferenceList(
            rows.withUsers(usageRelations).withTeams(readsToadie)
                .sortedWith(compareBy({ it.inherited }, { -it.asset.kind.ordinal }, { it.createdAt }, { it.id })),
        )
    }

    /**
     * The references to one entity of Toadie, where they are said: SAME before USED_BY, then by the path of the asset. Both keys compare
     * through `lower` on both sides, which is what the indexes on the names hold, and they are the names each reference goes by
     * ([referencesNamed]). The assets are read for the whole page at once ([assets]), so they carry what the asset list shows; an
     * asset that left the catalog meanwhile is skipped.
     */
    suspend fun matching(blueprint: String, identifier: String, paging: PageRequest): ToadieMatchPage = inOneSnapshot {
        val entity = entityState(blueprint, identifier, toadieIsRead())
        fun linked(query: SqlText) = query.sql(" WHERE x.id = ANY(ARRAY(").add(referencesNamed(blueprint, identifier)).sql("))")
        val counted = SqlText(
            "SELECT count(*) FROM asset_toadie_references x JOIN assets a ON a.id = x.asset_id AND a.state <> 'DELETED' " +
                "AND ${inSoundDatabase("a")}",
        )
        val total = linked(counted).long()
        if (total == 0L) return@inOneSnapshot matchPage(paging.toPage(emptyList(), 0), entity)
        val rows = linked(
            SqlText(
                """SELECT x.id, x.kind, x.note, x.created_at, u.name AS created_by_name, a.id AS asset_id
                     FROM asset_toadie_references x JOIN assets a ON a.id = x.asset_id AND a.state <> 'DELETED'
                     JOIN databases d ON d.id = a.database_id AND ${soundDatabase("d")}
                     LEFT JOIN assets s ON s.id = a.schema_id LEFT JOIN assets t ON t.id = a.table_id
                     LEFT JOIN users u ON u.id = x.created_by""",
            ),
        ).sql(" ORDER BY x.kind, $BY_PATH, x.id").page(paging).rows { row ->
            Match(
                row.id("id"), row.text("kind"), row.textOrNull("note"), row.long("created_at"), row.textOrNull("created_by_name"),
                row.id("asset_id"),
            )
        }
        val readAssets = assets(rows.map { it.assetId }).associateBy { it.id }
        val found = rows.mapNotNull { row ->
            readAssets[row.assetId]?.let {
                ToadieMatch(row.id, ToadieReferenceKind.valueOf(row.kind), row.note, row.createdAt, row.createdByName, it)
            }
        }
        matchPage(paging.toPage(found, total), entity)
    }

    /** One reference as the asset it is said on sees it; null when there is none. */
    suspend fun read(id: UInt): ToadieReferenceResponse? = inOneSnapshot {
        val usageRelations = toadieUsageRelations()
        val readsToadie = usageRelations != null
        SqlText(
            """SELECT ${selectReference(readsToadie)}, a.id, a.kind, a.name, a.state, a.database_id, a.schema_id, a.table_id,
                      d.name AS database_name, s.name AS schema_name, t.name AS table_name
                 FROM asset_toadie_references x ${referenceEntityJoins(readsToadie)}
                 JOIN assets a ON a.id = x.asset_id AND a.state <> 'DELETED'
                 JOIN databases d ON d.id = a.database_id AND ${soundDatabase("d")}
                 LEFT JOIN assets s ON s.id = a.schema_id LEFT JOIN assets t ON t.id = a.table_id
                 LEFT JOIN users u ON u.id = x.created_by WHERE x.id = """,
        ).bind(id).rows { it.toReference(null) }.withUsers(usageRelations).withTeams(readsToadie).singleOrNull()
    }

    /**
     * Adds a reference and returns its id. `404` when there is no such asset, `400` for a column or an asset that an import found gone
     * from its database (as for a link), `409` for the same reference again or one too many. The asset's row is locked `FOR NO KEY
     * UPDATE` after the database's, so that two writers cannot both count 49 and both add one.
     *
     * Where Toadie is read, the reference takes the id of the entity its names find in the copy ([toadieEntityToMean]); without one
     * it is never found yet, and a reading gives it one. An entity the copy does not have is no refusal: Toadie may be ahead of it.
     * While a publish writes references this waits for it, and is a `409` when that takes too long.
     */
    suspend fun create(assetId: UInt, request: ToadieReferenceRequest, actingUserId: UInt): UInt {
        val wanted = request.normalized()
        // READ COMMITTED, so that what is read after waiting for a publish is what it committed.
        return suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) {
            shareDatabasesOf(listOf(assetId))
            val locked = SqlText("SELECT id FROM assets WHERE state <> 'DELETED' AND ${inSoundDatabase("assets")} AND id = ")
                .bind(assetId).sql(" FOR NO KEY UPDATE").rows { it.id("id") }.singleOrNull()
            if (locked == null) throw NotFoundException("Asset not found")
            val asset = assetRefs(listOf(assetId)).getValue(assetId)
            if (asset.kind == AssetKind.COLUMN) throw BadRequestException(NO_COLUMN_REFERENCES)
            if (asset.state != AssetState.ACTIVE) throw BadRequestException("${asset.path} is no longer in its database")
            val entity = if (toadieIsRead()) toadieEntityToMean(wanted.blueprint, wanted.identifier) else null
            lockToadieReferencesToAdd()
            if (exists(assetId, wanted, entity)) throw ConflictException(DUPLICATE_TOADIE_REFERENCE)
            val own = SqlText("SELECT count(*) FROM asset_toadie_references WHERE asset_id = ").bind(assetId).long()
            if (own >= MAX_TOADIE_REFERENCES_PER_ASSET) throw ConflictException(TOO_MANY_TOADIE_REFERENCES)
            val insert = SqlText(
                "INSERT INTO asset_toadie_references (asset_id, kind, blueprint, identifier, toadie_id, note, created_by, created_at) " +
                    "VALUES (",
            ).bind(assetId).sql(", ").bind(wanted.kind.name).sql(", ").bind(wanted.blueprint).sql(", ").bind(wanted.identifier).sql(", ")
            entity?.let { insert.bind(it) } ?: insert.sql("NULL")
            insert.sql(", ")
            wanted.note?.let { insert.bind(it) } ?: insert.sql("NULL")
            val id = insert.sql(", ").bind(actingUserId).sql(", ").bind(System.currentTimeMillis()).sql(") RETURNING id")
                .rows { it.id("id") }.single()
            events.createInTransaction(
                assetId, actingUserId, AssetEventType.REFERENCE_ADDED.name, eventParams(wanted.kind, wanted.blueprint, wanted.identifier),
            )
            id
        }
    }

    /** Removes a reference (also one on an asset that an import found gone) and leaves its history line; `404` when there is none. */
    suspend fun delete(id: UInt, actingUserId: UInt) = suspendTransaction(database) {
        val assetId = SqlText("SELECT asset_id FROM asset_toadie_references WHERE id = ").bind(id).rows { it.id("asset_id") }.singleOrNull()
            ?: throw NotFoundException(REFERENCE_NOT_FOUND)
        shareDatabasesOf(listOf(assetId))
        // Read again under the lock: a database that was being deleted has taken its references with it.
        val gone = SqlText("DELETE FROM asset_toadie_references WHERE id = ").bind(id).sql(" RETURNING kind, blueprint, identifier")
            .rows { Triple(ToadieReferenceKind.valueOf(it.text("kind")), it.text("blueprint"), it.text("identifier")) }
            .singleOrNull() ?: throw NotFoundException(REFERENCE_NOT_FOUND)
        events.createInTransaction(
            assetId, actingUserId, AssetEventType.REFERENCE_REMOVED.name, eventParams(gone.first, gone.second, gone.third),
        )
    }

    /**
     * Whether the asset already says this of [entity], where the names find one, else of these names. A reference goes by an id or by
     * names: one never found by those it was typed with, one found by those its entity has now (only asked when [entity] is null),
     * and one whose entity is gone, or that is set aside, by none, so that an entity that took its name can be added. Blueprint and
     * identifier compare without case, as the unique index does: PostgreSQL's `lower`, never Kotlin's (one fold).
     */
    private suspend fun exists(assetId: UInt, reference: ToadieReferenceRequest, entity: Long?): Boolean {
        val found = SqlText(
            "SELECT x.id FROM asset_toadie_references x LEFT JOIN toadie_entities e ON e.id = x.toadie_id AND e.gone_since IS NULL " +
                "WHERE x.asset_id = ",
        ).bind(assetId).sql(" AND x.kind = ").bind(reference.kind.name)
            .sql(" AND (x.toadie_id IS NULL AND x.toadie_last_id IS NULL AND LOWER(x.blueprint) = LOWER(").bind(reference.blueprint)
            .sql(") AND LOWER(x.identifier) = LOWER(").bind(reference.identifier).sql(")")
        if (entity != null) {
            found.sql(" OR x.toadie_id = ").bind(entity)
        } else {
            found.sql(" OR LOWER(e.blueprint) = LOWER(").bind(reference.blueprint)
                .sql(") AND LOWER(e.identifier) = LOWER(").bind(reference.identifier).sql(")")
        }
        return found.sql(")").rows { it.id("id") }.isNotEmpty()
    }
}

private fun matchPage(page: PageResponse<ToadieMatch>, entity: ToadieEntityState) =
    ToadieMatchPage(page.items, page.page, page.pageSize, page.total, entity)

/** Removes every reference on an asset of a database that leaves the catalog, in the caller's transaction (it holds the row). */
internal suspend fun removeToadieReferencesOfDatabase(databaseId: UInt) {
    SqlText("DELETE FROM asset_toadie_references x USING assets a WHERE a.id = x.asset_id AND a.database_id = ").bind(databaseId).execute()
}

private class Match(
    val id: UInt,
    val kind: String,
    val note: String?,
    val createdAt: Long,
    val createdByName: String?,
    val assetId: UInt,
)

private const val REFERENCE_NOT_FOUND = "Reference not found"

private fun selectReference(readsToadie: Boolean) =
    "x.id AS reference_id, x.kind AS reference_kind, ${referenceEntityColumns(readsToadie)}, x.note, x.created_at, " +
        "u.name AS created_by_name"

/** What the history of the asset says about a reference: which entity of Toadie, and how it relates. */
private fun eventParams(kind: ToadieReferenceKind, blueprint: String, identifier: String) =
    mapOf("kind" to kind.name, "blueprint" to blueprint, "identifier" to identifier)

/** A reference as its row has it, without its users yet, and Toadie's id of the entity it means where there is one. */
private class ReadReference(val reference: ToadieReferenceResponse, val entity: UInt?) {
    /** The entity whose users the reference says: a `SAME` one's, which is in Toadie. A `USED_BY` one says who uses the asset itself. */
    val used: UInt?
        get() = entity?.takeIf { reference.kind == ToadieReferenceKind.SAME && reference.toadieState == ToadieState.CURRENT }
}

/**
 * The references with who uses their entities, in one statement for all of them. Nothing is known, so no total is said, where
 * [usageRelations] names none (also where Toadie is not read) and where the reference has no users to say.
 */
private suspend fun List<ReadReference>.withUsers(usageRelations: List<String>?): List<ToadieReferenceResponse> {
    if (usageRelations.isNullOrEmpty()) return map { it.reference }
    val users = toadieUsersOf(mapNotNull { it.used }.toSet(), usageRelations)
    return map { read ->
        val used = read.used ?: return@map read.reference
        val found = users[used]
        read.reference.copy(usedBy = found?.first.orEmpty(), usedByTotal = found?.total ?: 0)
    }
}

/** The references with the teams their entities name, in one statement for all of them; only where Toadie is read. */
private suspend fun List<ToadieReferenceResponse>.withTeams(readsToadie: Boolean): List<ToadieReferenceResponse> {
    if (!readsToadie) return this
    val teams = toadieTeamsOf(filter { it.kind == ToadieReferenceKind.SAME }.map { it.id })
    return map { reference -> teams[reference.id]?.let { reference.copy(teams = it) } ?: reference }
}

/** The reference of a row of [selectReference] with the holder's columns; [askedId] is the asset it was read for, null for none. */
private fun Row.toReference(askedId: UInt?): ReadReference {
    val holder = toAssetRef()
    val reference = ToadieReferenceResponse(
        id = id("reference_id"),
        kind = ToadieReferenceKind.valueOf(text("reference_kind")),
        blueprint = text("blueprint"),
        identifier = text("identifier"),
        note = textOrNull("note"),
        createdAt = long("created_at"),
        createdByName = textOrNull("created_by_name"),
        asset = holder,
        inherited = askedId != null && holder.id != askedId,
        title = textOrNull("title"),
        toadieState = ToadieState.valueOf(text("toadie_state")),
        goneSince = longOrNull("gone_since"),
        usedBy = emptyList(),
        usedByTotal = null,
        teams = emptyList(),
    )
    return ReadReference(reference, longOrNull("entity_id")?.toUInt())
}
