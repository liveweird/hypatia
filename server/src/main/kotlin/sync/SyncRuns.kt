package ch.nokillswit.sync

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.Databases
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TrustedCertificate
import ch.nokillswit.catalog.soundDatabase
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.StoredRow
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.int
import ch.nokillswit.infra.db.known
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.longOrNull
import ch.nokillswit.infra.db.noticeDamaged
import ch.nokillswit.infra.db.optionalEnum
import ch.nokillswit.infra.db.requiredEnum
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.users.UserService
import io.r2dbc.spi.Row
import kotlin.time.Duration
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.dao.id.UIntIdTable

enum class SyncSource { CONNECTION, DOCUMENT }

enum class SyncStatus { RUNNING, SUCCEEDED, FAILED }

enum class SyncAction { ADDED, REMOVED, RESTORED, RENAMED, CHANGED }

@Serializable
data class SyncRequest(val preview: Boolean = false)

@Serializable
data class SchemaDocumentRequest(
    val preview: Boolean = false,
    val complete: Boolean = false,
    val schemas: List<SchemaSnapshot>,
)

@Serializable
data class SyncSummary(
    val added: AssetCounts = AssetCounts(),
    val removed: AssetCounts = AssetCounts(),
    val restored: AssetCounts = AssetCounts(),
    val renamed: AssetCounts = AssetCounts(),
    val changed: AssetCounts = AssetCounts(),
    val linksAdded: Int = 0,
    val linksRemoved: Int = 0,
    /** The import stopped before it had seen everything (a Redis scan that hit its limit), so what it did not see is not taken for gone. */
    val sampled: Boolean = false,
)

/** One line of what an import found different. [details] speaks the vocabulary of the asset history. */
@Serializable
data class SyncChange(val action: SyncAction, val kind: AssetKind, val path: String, val details: Map<String, String> = emptyMap())

@Serializable
data class SyncRunResponse(
    val id: UInt,
    val databaseId: UInt,
    val source: SyncSource,
    val preview: Boolean,
    val scheduled: Boolean,
    val status: SyncStatus,
    val startedAt: Long,
    val finishedAt: Long?,
    val startedByName: String,
    val startedByAgent: Boolean,
    val problem: ConnectionProblem?,
    val problemDetail: String?,
    val summary: SyncSummary,
)

/**
 * What a run says to somebody who reads it: everybody signed in may, and `PASSWORD_NOT_SET` would tell them that a named Redis takes
 * connections with no password at all, which is for administrators. They are told that the sign-in failed (`AUTHENTICATION_FAILED`).
 */
fun SyncRunResponse.forReader(administrator: Boolean): SyncRunResponse =
    if (administrator || problem != ConnectionProblem.PASSWORD_NOT_SET) this else copy(problem = ConnectionProblem.AUTHENTICATION_FAILED)

@Serializable
data class SyncRunDetail(val run: SyncRunResponse, val changes: List<SyncChange>, val changesTotal: Int) {
    fun forReader(administrator: Boolean): SyncRunDetail = copy(run = run.forReader(administrator))
}

typealias SyncRunPage = PageResponse<SyncRunResponse>

@Serializable
data class ConnectionTestResponse(
    val ok: Boolean,
    val problem: ConnectionProblem?,
    val serverVersion: String?,
    val schemas: List<String>,
    /** The chain the server presented in the handshake, whatever the test came to: empty without TLS, or when it never got that far. */
    val serverCertificates: List<TrustedCertificate>,
    /** Something the server presented is not in [serverCertificates]: too many, or one too large to be trusted (the server's own: none). */
    val serverCertificatesLeftOut: Boolean,
)

object SyncRuns : UIntIdTable("sync_runs") {
    val databaseId = reference("database_id", Databases)
    val importSource = enumerationByName<SyncSource>("source", 12)
    val preview = bool("preview")
    val scheduled = bool("scheduled")
    val status = enumerationByName<SyncStatus>("status", 12)
    val startedBy = reference("started_by", UserService.Users)
    val startedAt = long("started_at")
    val finishedAt = long("finished_at").nullable()
    val problem = enumerationByName<ConnectionProblem>("problem", 30).nullable()
    val problemDetail = text("problem_detail").nullable()
    val summary = text("summary")
    val changes = text("changes")
    val changesTotal = integer("changes_total")
}

private const val SELECT_RUN = """
    SELECT r.id, r.database_id, r.source, r.preview, r.scheduled, r.status, r.started_at, r.finished_at, r.problem, r.problem_detail, r.summary,
           u.name AS started_by_name, u.service_account AS started_by_agent
      FROM sync_runs r JOIN users u ON u.id = r.started_by"""

/**
 * A run whose source or status is none of ours (written past the application) cannot be told, and is left out of every read: the
 * statements that find runs ask [soundRun], so that a total counts what is listed, and [noticeDamagedRuns] names them in the log.
 */
private fun soundRun(r: String) = "(${known<SyncSource>("$r.source")} AND ${known<SyncStatus>("$r.status")})"

/** Names, in the log, the runs that are left out, each once: those of [databaseId], or of every database. */
private suspend fun noticeDamagedRuns(databaseId: UInt? = null) = noticeDamaged(
    "runs/${databaseId ?: "all"}", "Sync run", "sync_runs", "source or status", "NOT ${soundRun("t")}",
    scope = databaseId?.let { SqlText("t.database_id = ").bind(it) },
)

/** The run of a row; a problem that was damaged reads as none. */
private fun Row.toRun(): SyncRunResponse? {
    val id = id("id")
    val of = StoredRow("Sync run", id)
    return SyncRunResponse(
        id = id,
        databaseId = id("database_id"),
        source = requiredEnum<SyncSource>("source", of) ?: return null,
        preview = bool("preview"),
        scheduled = bool("scheduled"),
        status = requiredEnum<SyncStatus>("status", of) ?: return null,
        startedAt = long("started_at"),
        finishedAt = longOrNull("finished_at"),
        startedByName = text("started_by_name"),
        startedByAgent = bool("started_by_agent"),
        problem = optionalEnum<ConnectionProblem>("problem", of),
        problemDetail = textOrNull("problem_detail"),
        summary = Json.decodeFromString<SyncSummary>(text("summary")),
    )
}

/** The latest applied import of each database, whatever its outcome. */
internal suspend fun latestRuns(databaseIds: List<UInt>): Map<UInt, SyncRunResponse> {
    noticeDamagedRuns()
    return SqlText("$SELECT_RUN WHERE r.id IN (SELECT max(m.id) FROM sync_runs m WHERE NOT m.preview ")
        .sql("AND ${soundRun("m")} AND m.database_id = ").bindAnyId(databaseIds).sql(" GROUP BY m.database_id)")
        .rows { it.toRun() }.associateBy { it.databaseId }
}

/** An import has succeeded: the next one that fails is news again (`ImportNotices.kt`). */
internal suspend fun noteRecovery(databaseId: UInt) {
    SqlText("UPDATE databases SET import_failure_mailed = FALSE WHERE import_failure_mailed AND id = ").bind(databaseId).execute()
}

/** Of scheduled imports that found nothing new only the latest says anything: without this they would bury those that did. */
internal suspend fun forgetQuietRuns(databaseId: UInt, before: UInt) {
    SqlText("DELETE FROM sync_runs WHERE scheduled AND status = 'SUCCEEDED' AND changes_total = 0 AND database_id = ").bind(databaseId)
        .sql(" AND id < ").bind(before).execute()
}

/**
 * The latest applied imports in the whole catalog, with the name of their database. Scheduled ones that found nothing new are left out,
 * and of those that failed only a database's latest is shown: one that stays away would fill the list alone.
 */
internal suspend fun recentRuns(limit: Int): List<Pair<String, SyncRunResponse>> {
    noticeDamagedRuns()
    val runs = SqlText("$SELECT_RUN JOIN databases d ON d.id = r.database_id WHERE NOT r.preview AND NOT d.marked_as_deleted")
        .sql(" AND ${soundRun("r")} AND ${soundDatabase("d")}")
        .sql(" AND (NOT r.scheduled OR r.changes_total > 0 OR r.status <> 'SUCCEEDED' AND NOT EXISTS")
        .sql(" (SELECT 1 FROM sync_runs later WHERE later.database_id = r.database_id AND NOT later.preview AND later.id > r.id))")
        .sql(" ORDER BY r.id DESC LIMIT $limit").rows { it.toRun() }
    val names = SqlText("SELECT id, name FROM databases WHERE id = ").bindAnyId(runs.map { it.databaseId })
        .rows { it.id("id") to it.text("name") }.toMap()
    return runs.map { names.getValue(it.databaseId) to it }
}

internal suspend fun runPage(databaseId: UInt, paging: PageRequest): Pair<List<SyncRunResponse>, Long> {
    noticeDamagedRuns(databaseId)
    val total = SqlText("SELECT count(*) FROM sync_runs r WHERE ${soundRun("r")} AND r.database_id = ").bind(databaseId).long()
    val direction = if (paging.sort.first().descending) "DESC" else "ASC"
    val runs = SqlText("$SELECT_RUN WHERE ${soundRun("r")} AND r.database_id = ").bind(databaseId).sql(" ORDER BY r.id $direction LIMIT ")
        .bind(paging.pageSize.toLong()).sql(" OFFSET ").bind((paging.page - 1L) * paging.pageSize).rows { it.toRun() }
    return runs to total
}

internal suspend fun runDetail(databaseId: UInt, runId: UInt): SyncRunDetail? {
    val run = SqlText("$SELECT_RUN WHERE ${soundRun("r")} AND r.id = ").bind(runId).sql(" AND r.database_id = ").bind(databaseId)
        .rows { it.toRun() }.singleOrNull()
        ?: return null
    return SqlText("SELECT changes, changes_total FROM sync_runs WHERE id = ").bind(runId)
        .rows { SyncRunDetail(run, Json.decodeFromString<List<SyncChange>>(it.text("changes")), it.int("changes_total")) }.single()
}

/**
 * A run older than this is nobody's any more: it outlived its own time, the time of the import it waited for, and half a time more.
 * One stays RUNNING when our own database was away at the moment it ended, and must not block its database until the next start.
 */
internal val RUN_LIFETIME: Duration = IMPORT_TIMEOUT * 5 / 2

/** `409` while the database is being imported. The caller holds the database's row. */
internal suspend fun requireNoRunningSync(databaseId: UInt) {
    val running = SqlText("SELECT count(*) FROM sync_runs WHERE status = 'RUNNING' AND database_id = ").bind(databaseId)
        .sql(" AND started_at >= ").bind(System.currentTimeMillis() - RUN_LIFETIME.inWholeMilliseconds).long()
    if (running > 0) throw ConflictException(SYNC_RUNNING)
}

/**
 * Takes the database's row `FOR NO KEY UPDATE` and says `409` when it has a connection: what an agent's document may not be applied
 * to; `404` when the database left the catalog while the claim waited for the row. Called in the transaction that claims the database
 * with a run. An administrator's save that adds a connection holds the row `FOR UPDATE` (`DatabaseService.lock`), so it is either seen
 * here or, coming after, refused by [requireNoRunningSync]; a read before the claim would see neither. Never `FOR UPDATE`: every other
 * import inserts its run without this lock, and its foreign key check shares the row (`FOR KEY SHARE`), so it would wait for the claim
 * while holding the unique entry of its run that the claim's insert waits for (a deadlock, `40P01`). `FOR NO KEY UPDATE` conflicts with
 * the save and with another claim but not with that check. The wait for the row is bounded by the statement timeout, as any lock is.
 */
internal suspend fun requireNoConnection(databaseId: UInt) {
    val (name, connected) = SqlText("SELECT name, host FROM databases WHERE NOT marked_as_deleted AND id = ").bind(databaseId)
        .sql(" FOR NO KEY UPDATE").rows { it.text("name") to (it.textOrNull("host") != null) }.singleOrNull()
        ?: throw NotFoundException("Database not found")
    if (connected) throw importedOverConnection(name)
}

/**
 * Takes the database's row as [requireNoConnection] does, for the reason it gives, and judges under it that [reach] may change the
 * database an agent's document is for: `403` naming it, `404` as for one that left the catalog when it is not seen.
 */
internal suspend fun requireReachOfImport(databaseId: UInt, reach: Reach) {
    val name = SqlText("SELECT name FROM databases WHERE NOT marked_as_deleted AND id = ").bind(databaseId)
        .sql(" FOR NO KEY UPDATE").rows { it.text("name") }.singleOrNull()
        ?: throw NotFoundException("Database not found")
    reach.requireChangeOf(databaseId, name)
}

/** What a key is told of a database that is imported over its connection, whether it is found before or at the claim. */
internal fun importedOverConnection(name: String) =
    ConflictException("$name is imported over its connection: ask an administrator to import it")

internal const val SYNC_RUNNING = "An import of this database is already running"
