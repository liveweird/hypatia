package ch.nokillswit.sync

import ch.nokillswit.authz.ConflictException
import ch.nokillswit.authz.NotFoundException
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.CONNECTABLE_ENGINES
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.CertificatesUnreadable
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.PasswordUnreadable
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.TrustedCertificate
import ch.nokillswit.catalog.toTrustedCertificate
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.PresentedChain
import ch.nokillswit.connectors.SchemaConnector
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.ServerFacts
import ch.nokillswit.connectors.Unseen
import ch.nokillswit.infra.concurrency.awaitBounded
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.infra.paging.toPage
import ch.nokillswit.infra.translatingFailures
import ch.nokillswit.plugins.isUniqueViolation
import ch.nokillswit.plugins.safeForLog
import io.ktor.server.plugins.BadRequestException
import io.ktor.util.AttributeKey
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase
import org.jetbrains.exposed.v1.r2dbc.insert
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import org.jetbrains.exposed.v1.r2dbc.update
import org.slf4j.LoggerFactory

val SyncServiceKey = AttributeKey<SyncService>("SyncService")

val SYNC_RUN_SORT_FIELDS: Set<String> = setOf("id")

/**
 * Imports and connection tests admitted at once in the whole process. An import holds a permit from its start to its end, a connection
 * test while it reads. Only who has the turn (`turn`) connects, imports and tests alike, so at most one connection to a catalogued
 * server is open at a time: of two imports one runs and the other waits holding nothing that was read, and what a server floods a test
 * with is never added to what an import holds (`.claude/docs/security.md` "Heap layout", `PostgresServiceHeapTest`).
 */
private const val MAX_CONCURRENT_IMPORTS = 2

/** A reader that was cancelled may still be on its thread for a moment; a few more calls than permits may wait for it, no more. */
private const val MAX_WAITING_READS = 4
internal val IMPORT_TIMEOUT = 10.minutes
private val TEST_TIMEOUT = 1.minutes

/**
 * How long a caller with a request open waits before it answers that the server is busy: a connection test for the turn and a permit,
 * a document import for the turn.
 */
internal val TEST_PATIENCE = 5.seconds

/** Test seam for how long a connection test or a document import waits; production never sets it ([TEST_PATIENCE]). */
val SyncTestPatienceKey = AttributeKey<Duration>("SyncTestPatience")
private val PERMIT_POLL = 50.milliseconds
private val WAIT_WORTH_LOGGING = 1.seconds
private const val INVALID_SCHEMA_DOCUMENT = "The document is not a valid schema"

/**
 * What the import machinery holds at this moment, for the telemetry panel (`telemetry/PressureCollector.kt`): counts and capacities
 * only. [refusals] only grows (the imports and connection tests turned away since the process started).
 */
class ImportPressure(
    val running: Int,
    val permits: Int,
    val connectorActive: Int,
    val connectorWorkers: Int,
    val connectorQueued: Int,
    val connectorQueueCapacity: Int,
    val refusals: Long,
)

/** A finished document import: its run, and what a structure-only import did not bring. */
class ImportedDocument(val detail: SyncRunDetail, val leftOut: LeftOut)

/** What a scheduled import came to. */
internal class ScheduledImport(val run: SyncRunResponse, val changed: Boolean)

/**
 * Imports schemas: reads them over a connection (`connectors/`) or takes them from a document, plans the difference with the
 * stored catalog (`SyncPlan.kt`) and writes it (`SyncWrites.kt`). Every import leaves a `sync_runs` row, one that failed included.
 */
class SyncService(
    private val database: R2dbcDatabase,
    private val databases: DatabaseService,
    private val connectors: Map<DatabaseEngine, SchemaConnector>,
    private val importTimeout: Duration = IMPORT_TIMEOUT,
    private val testPatience: Duration = TEST_PATIENCE,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val permits = Semaphore(MAX_CONCURRENT_IMPORTS)
    private val refused = AtomicLong()

    // One at a time connects to a catalogued server. An import holds it while it reads, plans and writes: the heap has room for one large
    // set of what was read, the stored catalog and the plan, and held from before the read, nothing that was read waits for another
    // import to plan. A connection test holds it while it is connected, so tests do not run beside each other either.
    private val turn = Mutex()

    // A connector blocks its thread. It gets its own few, so a database that does not answer can never starve the rest. They are
    // virtual because interrupting one closes the socket it reads from: a server that answers a byte at a time never runs into a
    // read timeout, and would keep a platform thread for ever.
    private val readers = ThreadPoolExecutor(
        MAX_CONCURRENT_IMPORTS, MAX_CONCURRENT_IMPORTS, 1, TimeUnit.MINUTES, ArrayBlockingQueue(MAX_WAITING_READS),
        Thread.ofVirtual().name("schema-reader-", 1).factory(),
    ).apply { allowCoreThreadTimeOut(true) }

    init {
        check(connectors.keys == CONNECTABLE_ENGINES) { "Every connectable engine needs a connector" }
    }

    override fun close() {
        scope.cancel()
        readers.shutdownNow()
    }

    /** The permits taken, the connector workers busy and waiting, and the refusals so far: what the telemetry sampler reads. */
    fun pressure(): ImportPressure = ImportPressure(
        running = MAX_CONCURRENT_IMPORTS - permits.availablePermits,
        permits = MAX_CONCURRENT_IMPORTS,
        connectorActive = readers.activeCount,
        connectorWorkers = MAX_CONCURRENT_IMPORTS,
        connectorQueued = readers.queue.size,
        connectorQueueCapacity = MAX_WAITING_READS,
        refusals = refused.get(),
    )

    private fun busy(): TooManyRequestsException {
        refused.incrementAndGet()
        return TooManyRequestsException(BUSY)
    }

    /**
     * Tries the stored connection; null when there is no such database, `409` when it has no connection, both before any waiting. A test
     * is a connection to a server that may be hostile, as an import's read is, so it takes the turn and a permit, both or neither: `429`
     * when it cannot have them within [testPatience]. While it waits it holds nothing, so no import is turned away for it, and one that
     * queues for the turn goes first. While it is connected, an import over a connection that starts queues for it ([TEST_TIMEOUT] at
     * most) and a document import is `429` after [testPatience].
     */
    suspend fun testConnection(databaseId: UInt): ConnectionTestResponse? {
        val (engine, target) = databases.connectionTarget(databaseId) ?: return null
        awaitWithin(testPatience) { tryTurnAndPermit() }
        try {
            return tested(databaseId, engine, target)
        } finally {
            permits.release()
            turn.unlock()
        }
    }

    private fun tryTurnAndPermit(): Boolean {
        if (!turn.tryLock()) return false
        val admitted = permits.tryAcquire()
        if (!admitted) turn.unlock()
        return admitted
    }

    private suspend fun tested(databaseId: UInt, engine: DatabaseEngine, target: ConnectionTarget): ConnectionTestResponse {
        // Whatever the server presented, a refused chain included: it is what an administrator has to compare.
        val presented = PresentedChain()
        fun answer(ok: Boolean, problem: ConnectionProblem?, facts: ServerFacts? = null): ConnectionTestResponse {
            val shown = presented.shown()
            return ConnectionTestResponse(
                ok = ok,
                problem = problem,
                serverVersion = facts?.version,
                schemas = facts?.schemas.orEmpty(),
                serverCertificates = shown,
                serverCertificatesLeftOut = presented.leftOut() || shown.size < presented.certificates().size,
            )
        }
        return try {
            val facts = withTimeout(TEST_TIMEOUT) {
                read { PresentedChain.listeningTo(presented) { connectors.getValue(engine).test(target) } }
            }
            answer(ok = true, problem = null, facts)
        } catch (e: ConnectorException) {
            logger.info("Connection test of database {} failed: {} ({})", databaseId, e.problem, e.cause?.origin())
            answer(ok = false, problem = e.problem)
        } catch (_: TimeoutCancellationException) {
            answer(ok = false, problem = ConnectionProblem.TIMED_OUT)
        }
    }

    /**
     * The chain as an administrator is shown it. A certificate that cannot be shown is left out, never a failed answer, and where it is
     * the server's own the rest is left out too: what stood behind it would look like the server's own.
     */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // The JDK throws plain runtime exceptions for what it cannot read.
    private fun PresentedChain.shown(): List<TrustedCertificate> {
        val shown = certificates().map { certificate ->
            try {
                certificate.toTrustedCertificate()
            } catch (e: RuntimeException) {
                logger.warn("A presented certificate cannot be shown: {}", e.javaClass.name)
                null
            }
        }
        return if (shown.firstOrNull() == null) emptyList() else shown.filterNotNull()
    }

    private suspend fun <T> read(block: () -> T): T = try {
        readers.awaitBounded { reading(block) }
    } catch (_: RejectedExecutionException) {
        throw busy()
    }

    /**
     * Whatever a connector throws is made of what the server sent or of what was sent to it, the password included. Only its class and
     * place leave this function; a nested answer deep enough to overflow the stack counts too.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun <T> reading(block: () -> T): T = try {
        block()
    } catch (e: ConnectorException) {
        throw e
    } catch (e: Exception) {
        throw ConnectorException(ConnectionProblem.FAILED, cause = e)
    } catch (e: StackOverflowError) {
        throw ConnectorException(ConnectionProblem.FAILED, cause = e)
    }

    /** The class of a failure and the line of ours it came through, never its message. */
    private fun Throwable.origin(): String {
        val place = stackTrace.firstOrNull { it.className.startsWith(OUR_CODE) } ?: return javaClass.name
        return "${javaClass.name} at ${place.fileName}:${place.lineNumber}"
    }

    /** Starts an import over the stored connection and returns its run while it still works in the background. */
    suspend fun start(databaseId: UInt, preview: Boolean, startedBy: UInt): SyncRunResponse? {
        databases.connectionTarget(databaseId) ?: return null
        acquirePermit()
        var launched = false
        var run: Run? = null
        try {
            val id = insertRun(databaseId, SyncSource.CONNECTION, preview, startedBy, Reach.EVERYTHING)
            val recorded = Run(id, databaseId, preview, startedBy)
            run = recorded
            val started = checkNotNull(detail(databaseId, recorded.id)) { "run ${recorded.id} must exist" }.run
            scope.launch {
                try {
                    importOver(recorded)
                } finally {
                    permits.release()
                }
            }
            launched = true
            return started
        } finally {
            if (!launched) {
                permits.release()
                run?.let { fail(it, ConnectionProblem.INTERRUPTED, null) }
            }
        }
    }

    /**
     * Imports over the stored connection to the end, in the name of [startedBy], who scheduled it. Whatever goes wrong ends up in the
     * run, for there is nobody to tell; only a lack of room (`429`) and an import already running (`409`) are thrown.
     */
    internal suspend fun importOnSchedule(databaseId: UInt, startedBy: UInt): ScheduledImport {
        acquirePermit()
        try {
            val id = insertRun(databaseId, SyncSource.CONNECTION, preview = false, startedBy, Reach.EVERYTHING, scheduled = true)
            auditImportStarted(startedBy, databaseId, id, SyncSource.CONNECTION, preview = false, scheduled = true)
            importOver(Run(id, databaseId, preview = false, startedBy, scheduled = true))
            return suspendTransaction(database) {
                val (run, _, changes) = checkNotNull(runDetail(databaseId, id)) { "run $id must exist" }
                ScheduledImport(run, changed = changes > 0)
            }
        } finally {
            permits.release()
        }
    }

    /** Queues for the turn for as long as the import in front takes; its own time starts when it has it. */
    private suspend fun importOver(run: Run) = finishing(run) {
        val queued = TimeSource.Monotonic.markNow()
        turn.withLock {
            val waited = queued.elapsedNow()
            if (waited >= WAIT_WORTH_LOGGING) {
                logger.info("Import {} of database {} waited {} ms for its turn", run.id, run.databaseId, waited.inWholeMilliseconds)
            }
            // Asked for again now that the run is on record: from here on nobody leads the database elsewhere.
            val (engine, target) = databases.connectionTarget(run.databaseId) ?: throw NotFoundException("Database not found")
            withTimeout(importTimeout) {
                val read = read { connectors.getValue(engine).import(target) }
                requireSeen(read.schemas, target)
                // What the database says is complete and current, and nobody has to approve it. Unless the connector stopped early.
                apply(run, read.schemas, complete = true, engine, ImportContent.EVERYTHING, read.unseen, read.sampled)
            }
        }
    }

    /** A schema the account cannot see looks like one that is gone; saying so beats marking everything in it as removed. */
    private fun requireSeen(schemas: List<SchemaSnapshot>, target: ConnectionTarget) {
        if (schemas.isEmpty()) throw ConnectorException(ConnectionProblem.PERMISSION_DENIED, "The account sees no schema in this database")
        val missing = target.schemas - schemas.mapTo(HashSet()) { it.name }
        if (missing.isNotEmpty()) {
            val detail = "The connection selects a schema that is not there or that the account cannot see: ${missing.first()}"
            throw ConnectorException(ConnectionProblem.PERMISSION_DENIED, detail)
        }
    }

    /** `400` when [request] could not become the new [engine] database [name], for a caller that has to create it first. */
    fun requireImportable(request: SchemaDocumentRequest, name: String, engine: DatabaseEngine, brings: ImportContent) = try {
        validateSchemaDocument(request.schemas)
        val nothing = StoredAsset(0u, AssetKind.DATABASE, null, name, AssetState.ACTIVE, 0, Structure())
        planSync(StoredCatalog(nothing, emptyList(), emptyMap(), emptyList()), request.schemas, request.complete, engine, brings)
        Unit
    } catch (e: ConnectorException) {
        throw BadRequestException(e.detail ?: INVALID_SCHEMA_DOCUMENT, e)
    }

    /** Imports a document into the database [databaseId]; null when there is no such database. */
    suspend fun importDocument(
        databaseId: UInt,
        request: SchemaDocumentRequest,
        startedBy: UInt,
        brings: ImportContent,
        reach: Reach,
        refuseConnection: Boolean,
    ): ImportedDocument? {
        databases.read(databaseId) ?: return null
        return importDocument(request, startedBy, brings, { reach }, refuseConnection) { databaseId }
    }

    /**
     * Imports a document to the end and returns the finished run; `400` when the document contradicts itself, whatever [brings]. The
     * caller says what the import may bring: the one that brings everything is for those who may enter it unreviewed. With
     * [refuseConnection] the run is claimed under the database's row and a database that has a connection is `409` (`requireNoConnection`).
     * [target] names the database, or creates it. It runs with the turn, so a caller that is turned away has created nothing; `404` when
     * the database it names is gone. [reach] is whom it is imported for, asked once [target] has answered, since a key that makes a
     * database reaches it from then on: under the database's row, one that may not be changed is refused and no run is left.
     */
    suspend fun importDocument(
        request: SchemaDocumentRequest,
        startedBy: UInt,
        brings: ImportContent,
        reach: () -> Reach,
        refuseConnection: Boolean,
        target: suspend () -> UInt,
    ): ImportedDocument {
        acquirePermit()
        try {
            // The turn comes before the run is on record, so that a call that is turned away leaves none.
            return inTurnWithin(testPatience) {
                val databaseId = target()
                // Read with the turn: while it was waited for, the database may have left the catalog.
                val engine = databases.read(databaseId)?.engine ?: throw NotFoundException("Database not found")
                val id = insertRun(
                    databaseId, SyncSource.DOCUMENT, request.preview, startedBy, reach(), refuseConnection = refuseConnection,
                )
                val run = Run(id, databaseId, request.preview, startedBy)
                var leftOut = LeftOut()
                val problem = finishing(run) {
                    withTimeout(importTimeout) {
                        validateSchemaDocument(request.schemas)
                        leftOut = apply(run, request.schemas, request.complete, engine, brings)
                    }
                }
                val detail = checkNotNull(detail(databaseId, run.id)) { "run ${run.id} must exist" }
                if (problem == ConnectionProblem.INVALID_DOCUMENT || problem == ConnectionProblem.TOO_LARGE) {
                    throw BadRequestException(detail.run.problemDetail ?: INVALID_SCHEMA_DOCUMENT)
                }
                ImportedDocument(detail, leftOut)
            }
        } finally {
            permits.release()
        }
    }

    private class Run(val id: UInt, val databaseId: UInt, val preview: Boolean, val startedBy: UInt, val scheduled: Boolean = false)

    private fun acquirePermit() {
        if (!permits.tryAcquire()) throw busy()
    }

    /** Runs [block] with the turn, which a caller with a request open polls for and never queues for ([awaitWithin]). */
    private suspend fun <T> inTurnWithin(patience: Duration, block: suspend () -> T): T {
        awaitWithin(patience) { turn.tryLock() }
        try {
            return block()
        } finally {
            turn.unlock()
        }
    }

    /**
     * Waits for [patience] at most for what [take] hands out, polling, so that a caller that gives up never holds or loses it.
     * A poller is never ahead of who queues for the turn: what is unlocked goes to the queue first.
     */
    private suspend fun awaitWithin(patience: Duration, take: () -> Boolean) {
        val until = TimeSource.Monotonic.markNow() + patience
        while (!take()) {
            if (until.hasPassedNow()) throw busy()
            delay(PERMIT_POLL)
        }
    }

    /** Not cancellable: a caller that left between the commit and the answer would leave a run nobody works on. */
    private suspend fun insertRun(
        databaseId: UInt,
        source: SyncSource,
        preview: Boolean,
        startedBy: UInt,
        reach: Reach,
        scheduled: Boolean = false,
        refuseConnection: Boolean = false,
    ) = withContext(NonCancellable) {
        val now = System.currentTimeMillis()
        suspendTransaction(database) {
            // Judged before anything is written, and again below, where the lock is held until the run is stored.
            if (!reach.changesEverything) requireReachOfImport(databaseId, reach)
            SyncRuns.update({
                (SyncRuns.databaseId eq databaseId) and (SyncRuns.status eq SyncStatus.RUNNING) and
                    (SyncRuns.startedAt less now - RUN_LIFETIME.inWholeMilliseconds)
            }) {
                it[status] = SyncStatus.FAILED
                it[problem] = ConnectionProblem.INTERRUPTED
                it[finishedAt] = now
            }
        }
        translatingFailures({ if (it.isUniqueViolation()) ConflictException(SYNC_RUNNING) else null }) {
            suspendTransaction(database) {
                // Before the connection is judged: what may not be changed is told nothing more.
                if (!reach.changesEverything) requireReachOfImport(databaseId, reach)
                if (refuseConnection) requireNoConnection(databaseId)
                SyncRuns.insert {
                    it[SyncRuns.databaseId] = databaseId
                    it[importSource] = source
                    it[SyncRuns.preview] = preview
                    it[SyncRuns.scheduled] = scheduled
                    it[status] = SyncStatus.RUNNING
                    it[SyncRuns.startedBy] = startedBy
                    it[startedAt] = now
                    it[summary] = Json.encodeToString(SyncSummary())
                    it[changes] = "[]"
                    it[changesTotal] = 0
                }[SyncRuns.id].value
            }
        }
    }

    /** Plans and writes in one transaction that also closes the run, so a run that says SUCCEEDED is exactly what is stored. */
    private suspend fun apply(
        run: Run,
        schemas: List<SchemaSnapshot>,
        complete: Boolean,
        engine: DatabaseEngine,
        brings: ImportContent,
        unseen: Unseen = Unseen.REMOVE,
        sampled: Boolean = false,
    ): LeftOut {
        check(turn.isLocked) { "an import plans and writes in its turn" }
        return suspendTransaction(database) {
            if (!lockDatabase(run.databaseId)) throw NotFoundException("Database not found")
            val plan = planSync(loadStoredCatalog(run.databaseId, brings), schemas, complete, engine, brings, unseen)
            plan.summary = plan.summary.copy(sampled = sampled)
            if (!run.preview) SyncWriter(run.databaseId, run.startedBy).write(plan)
            SyncRuns.update({ SyncRuns.id eq run.id }) {
                it[status] = SyncStatus.SUCCEEDED
                it[finishedAt] = System.currentTimeMillis()
                it[summary] = Json.encodeToString(plan.summary)
                it[changes] = Json.encodeToString(plan.changes.toList())
                it[changesTotal] = plan.changesTotal
            }
            if (!run.preview) noteRecovery(run.databaseId)
            if (run.scheduled && plan.changesTotal == 0) forgetQuietRuns(run.databaseId, before = run.id)
            plan.leftOut
        }
    }

    /**
     * Runs [block] and records why it failed, if it did: the problem, or null. Only when our own database is away at that moment does
     * the run stay RUNNING, for [RUN_LIFETIME] at most.
     */
    // The boundary of a background job: whatever goes wrong has to end up in the run, there is nobody else to tell.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun finishing(run: Run, block: suspend () -> Unit): ConnectionProblem? {
        val (problem, detail) = try {
            block()
            return null
        } catch (e: ConnectorException) {
            logger.info("Import {} of database {} failed: {} ({})", run.id, run.databaseId, e.problem, e.cause?.origin())
            e.problem to e.detail
        } catch (_: TimeoutCancellationException) {
            ConnectionProblem.TIMED_OUT to null
        } catch (e: CertificatesUnreadable) {
            // No server was contacted, and not for a want of anything it said: the certificates it was to be checked against are gone.
            ConnectionProblem.TLS_FAILED to e.message
        } catch (_: PasswordUnreadable) {
            // Nobody enters a password while a schedule runs: one that can no longer be read is found out here, and said as it is.
            ConnectionProblem.PASSWORD_UNREADABLE to null
        } catch (e: ConflictException) {
            ConnectionProblem.AUTHENTICATION_FAILED to e.message
        } catch (e: CancellationException) {
            fail(run, ConnectionProblem.INTERRUPTED, null)
            throw e
        } catch (e: Exception) {
            logger.error("Import {} of database {} failed", run.id, run.databaseId, e.safeForLog())
            ConnectionProblem.FAILED to null
        }
        fail(run, problem, detail)
        return problem
    }

    private suspend fun fail(run: Run, problem: ConnectionProblem, detail: String?) = withContext(NonCancellable) {
        suspendTransaction(database) {
            SyncRuns.update({ (SyncRuns.id eq run.id) and (SyncRuns.status eq SyncStatus.RUNNING) }) {
                it[status] = SyncStatus.FAILED
                it[finishedAt] = System.currentTimeMillis()
                it[SyncRuns.problem] = problem
                it[problemDetail] = detail
            }
        }
    }

    /** At boot nothing runs yet: whatever claims to was cut off by the last shutdown. */
    suspend fun failInterruptedRuns(): Int = suspendTransaction(database) {
        SyncRuns.update({ SyncRuns.status eq SyncStatus.RUNNING }) {
            it[status] = SyncStatus.FAILED
            it[finishedAt] = System.currentTimeMillis()
            it[problem] = ConnectionProblem.INTERRUPTED
        }
    }

    suspend fun list(databaseId: UInt, paging: PageRequest): SyncRunPage? {
        databases.read(databaseId) ?: return null
        return suspendTransaction(database) {
            val (runs, total) = runPage(databaseId, paging)
            paging.toPage(runs, total)
        }
    }

    suspend fun detail(databaseId: UInt, runId: UInt): SyncRunDetail? = suspendTransaction(database) { runDetail(databaseId, runId) }

    private companion object {
        const val OUR_CODE = "ch.nokillswit."
        const val BUSY = "Other schema imports or connection tests are running: try again when they finish"
    }
}
