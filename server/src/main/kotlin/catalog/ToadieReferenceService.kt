package ch.nokillswit.catalog

import ch.nokillswit.infra.db.EventLog
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.toadie.isTeamOrUserBlueprint
import ch.nokillswit.toadie.toadieIsRead
import ch.nokillswit.toadie.toadieUsageRelations
import io.ktor.util.AttributeKey
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.Row
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

val ToadieReferenceServiceKey = AttributeKey<ToadieReferenceService>("ToadieReferenceService")

/**
 * What people say about an asset and an entity of Toadie. A reference is two strings as a person gave them; where the server
 * reads Toadie ([toadieIsRead], asked by every call in its own transaction) it also comes to mean an entity of Hypatia's copy of
 * it, which it follows by id (`toadie/ToadieReferenceIds.kt`, `ToadieReferenceCopy.kt`).
 * It is written under the shared lock on its database like every other write to an asset (`ToadieReferenceWrites.kt`), in one
 * transaction with its history line. An import never touches it, and it does not change the asset's revision.
 */
class ToadieReferenceService(private val database: R2dbcDatabase) {
    private val events = EventLog(database, AssetEvents)

    /**
     * A read whose statements must agree with each other: they see one snapshot, so that a publish that commits between them is
     * seen by none of them (`.claude/docs/catalog-model.md` "References to Toadie", "Who uses it").
     */
    private suspend fun <T> inOneSnapshot(block: suspend () -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.REPEATABLE_READ, readOnly = true) { block() }

    /**
     * What the asset says itself and what is said above it (its table, schema, database), own first; null when there is no such asset
     * that [reach] sees. All of it is said in one database, so whoever sees the asset sees the whole list ([Reach]).
     */
    suspend fun listFor(assetId: UInt, reach: Reach): ToadieReferenceList? = inOneSnapshot {
        val asset = assetRefs(listOf(assetId))[assetId]
        if (asset == null || !reach.sees(asset.databaseId)) return@inOneSnapshot null
        val usageRelations = toadieUsageRelations()
        val readsToadie = usageRelations != null
        ToadieReferenceList(
            inEffect(assetId, readsToadie).withUsers(usageRelations, ToadieUsersAsked.ALL).withTeams(readsToadie).sortedWith(NEAREST_FIRST),
        )
    }

    /**
     * As [listFor], with what an integration key may be told and no more read than that: at most [users] who use an entity, and only
     * their number unless the key sees every database, since one of them may stand for a database it does not see. Nothing says a
     * team or a person: neither the teams of an entity, nor who made the reference, nor one that means a team or a person itself.
     */
    suspend fun listForKey(assetId: UInt, reach: Reach, users: Int): List<ToadieReferenceResponse> = inOneSnapshot {
        val asset = assetRefs(listOf(assetId))[assetId]
        if (asset == null || !reach.sees(asset.databaseId)) return@inOneSnapshot emptyList()
        val usageRelations = toadieUsageRelations()
        inEffect(assetId, readsToadie = usageRelations != null)
            .filterNot { isTeamOrUserBlueprint(it.reference.blueprint) }
            .withUsers(usageRelations, ToadieUsersAsked(if (reach.seesEverything) users else 0, teams = false))
            .map { it.copy(createdByName = null) }
            .sortedWith(NEAREST_FIRST)
    }

    /** The references that count for the asset: its own and those said above it. */
    private suspend fun inEffect(assetId: UInt, readsToadie: Boolean): List<ReadReference> =
        SqlText(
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
        ).bind(id).rows { it.toReference(null) }.withUsers(usageRelations, ToadieUsersAsked.ALL).withTeams(readsToadie).singleOrNull()
    }

    /**
     * Adds a reference as a person does and returns its id: [addToadieReferences], which says what is refused. A person is never refused
     * for an entity the copy does not have.
     */
    suspend fun create(assetId: UInt, request: ToadieReferenceRequest, actingUserId: UInt, reach: Reach): UInt =
        writing {
            val item = ToadieReferenceToAdd(assetId, request)
            checkNotNull(addToadieReferences(events, listOf(item), actingUserId, reach, ToadieReferenceEntry.PERSON).single())
        }

    /** Removes a reference as a person does and leaves its history line: [removeToadieReference], which says what is refused. */
    suspend fun delete(id: UInt, actingUserId: UInt, reach: Reach) {
        writing { removeToadieReference(events, id, actingUserId, reach, ToadieReferenceEntry.PERSON) }
    }

    /**
     * Adds [items] at once as an agent does, all or none ([addToadieReferences] says what is refused), and returns each as it is then,
     * in their order: null for one that its asset has already.
     */
    internal suspend fun createForKey(
        items: List<ToadieReferenceToAdd>,
        actingUserId: UInt,
        reach: Reach,
    ): List<AddedToadieReference?> = writing {
        val ids = addToadieReferences(events, items, actingUserId, reach, ToadieReferenceEntry.AGENT)
        val added = addedReferences(ids.filterNotNull())
        ids.map { id -> id?.let(added::getValue) }
    }

    /** As [delete], for an agent, who is told of none that means a team or a person. Returns the asset's id. */
    suspend fun deleteForKey(id: UInt, actingUserId: UInt, reach: Reach): UInt = writing {
        removeToadieReference(events, id, actingUserId, reach, ToadieReferenceEntry.AGENT)
    }

    /** The asset of the reference [id], for an agent that suggests to remove it: [referenceToRemove], which says what is refused. */
    suspend fun assetToRemoveFrom(id: UInt, reach: Reach): AssetRef =
        suspendTransaction(database, readOnly = true) { referenceToRemove(id, reach, ToadieReferenceEntry.AGENT) }

    /** READ COMMITTED, so that what is read after waiting for a publish is what it committed. */
    private suspend fun <T> writing(block: suspend () -> T): T =
        suspendTransaction(database, transactionIsolation = IsolationLevel.READ_COMMITTED) { block() }
}

/** The references [ids], which the caller's transaction has added, by the names they go by and with what the copy says of them. */
private suspend fun addedReferences(ids: List<UInt>): Map<UInt, AddedToadieReference> {
    if (ids.isEmpty()) return emptyMap()
    val readsToadie = toadieIsRead()
    return SqlText(
        "SELECT x.id, x.kind, ${referenceEntityColumns(readsToadie)} FROM asset_toadie_references x " +
            "${referenceEntityJoins(readsToadie)} WHERE x.id = ",
    ).bindAnyId(ids).rows {
        AddedToadieReference(
            it.id("id"), ToadieReferenceKind.valueOf(it.text("kind")), it.text("blueprint"), it.text("identifier"),
            ToadieState.valueOf(it.text("toadie_state")),
        )
    }.associateBy { it.id }
}

/** An asset's own references, then those of its table, schema and database, each in the order they were made. */
private val NEAREST_FIRST =
    compareBy<ToadieReferenceResponse>({ it.inherited }, { -it.asset.kind.ordinal }, { it.createdAt }, { it.id })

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

private fun selectReference(readsToadie: Boolean) =
    "x.id AS reference_id, x.kind AS reference_kind, ${referenceEntityColumns(readsToadie)}, x.note, x.created_at, " +
        "u.name AS created_by_name, COALESCE(u.service_account, FALSE) AS created_by_agent"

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
private suspend fun List<ReadReference>.withUsers(
    usageRelations: List<String>?,
    asked: ToadieUsersAsked,
): List<ToadieReferenceResponse> {
    if (usageRelations.isNullOrEmpty()) return map { it.reference }
    val users = toadieUsersOf(mapNotNull { it.used }.toSet(), usageRelations, asked)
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
        byAgent = bool("created_by_agent"),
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
