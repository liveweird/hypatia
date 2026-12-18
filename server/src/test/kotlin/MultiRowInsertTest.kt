package ch.nokillswit

import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.chunkSizes
import ch.nokillswit.infra.db.insertRows
import ch.nokillswit.infra.db.insertRowsIgnoringConflicts
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.r2dbc.R2dbcTransaction
import org.jetbrains.exposed.v1.r2dbc.batchInsert
import org.jetbrains.exposed.v1.r2dbc.selectAll
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * `infra/db/MultiRowInsert.kt` writes exactly what Exposed's `batchInsert` writes, only as multi-row `VALUES` statements. Every
 * case inserts the SAME rows through both into two private "processes" of a test-owned table and compares what the database holds,
 * so a difference in value conversion, null handling, client-side defaults or chunking shows up as a row difference. The tables
 * are this class's own (created here, never part of the schema): the foundation has no table with this shape.
 */
class MultiRowInsertTest {
    private object Samples : Table("mri_samples") {
        val processId = integer("process_id")
        val resolution = integer("resolution")
        val ts = long("ts")
        val metric = varchar("metric", 100)
        val label = varchar("label", 100)

        // A column with a default, left unset by every writer below: the shape of the original telemetry table this case was written for.
        val n = integer("n").default(1)
        val avg = double("avg")
        val max = double("max")
    }

    private object Processes : Table("mri_runs") {
        val id = integer("id").autoIncrement()
        val instance = varchar("instance", 100)
        val startedAt = long("started_at")
        val lastSeen = long("last_seen")
        val buildVersion = varchar("build_version", 50).nullable()
        val buildCommit = varchar("build_commit", 50).nullable()
        val processors = integer("processors")
        val heapMaxBytes = long("heap_max_bytes")
        val containerLimitBytes = long("container_limit_bytes").nullable()
    }

    private val samples = Samples
    private val processes = Processes
    private val nextProcess = AtomicInteger(1)

    private companion object {
        /** The migrations refuse a database that already holds a table, so they go first, whichever test class does. */
        val migrated by lazy {
            testApplication {
                usePostgresTestcontainer()
                startApplication()
            }
        }
    }

    @BeforeTest
    fun emptyTables() = runBlocking {
        migrated
        suspendTransaction(sharedDatabaseForTests()) {
            exec(
                "CREATE TABLE IF NOT EXISTS mri_samples (process_id INT NOT NULL, resolution INT NOT NULL, ts BIGINT NOT NULL, " +
                    "metric VARCHAR(100) NOT NULL, label VARCHAR(100) NOT NULL, n INT NOT NULL DEFAULT 1, " +
                    "avg DOUBLE PRECISION NOT NULL, max DOUBLE PRECISION NOT NULL, PRIMARY KEY (process_id, resolution, ts, metric))",
            )
            exec(
                "CREATE TABLE IF NOT EXISTS mri_runs (id SERIAL PRIMARY KEY, instance VARCHAR(100) NOT NULL, " +
                    "started_at BIGINT NOT NULL, last_seen BIGINT NOT NULL, build_version VARCHAR(50), build_commit VARCHAR(50), " +
                    "processors INT NOT NULL, heap_max_bytes BIGINT NOT NULL, container_limit_bytes BIGINT)",
            )
            exec("TRUNCATE mri_samples, mri_runs")
        }
    }

    /**
     * The two tables are the test's own and must not outlive it: the database of a fork is shared by the classes that run in it, and
     * `StorageCollectorsTest` says that every table of the public schema belongs to a storage group, whichever class ran before it.
     */
    @AfterTest
    fun dropTables() = runBlocking {
        suspendTransaction(sharedDatabaseForTests()) { exec("DROP TABLE IF EXISTS mri_samples, mri_runs") }
    }

    private suspend fun <T> transaction(block: suspend R2dbcTransaction.() -> T): T =
        suspendTransaction(sharedDatabaseForTests()) { block() }

    /** A fresh process id: the writers of one case never share a key space. */
    private fun process(): Int = nextProcess.getAndIncrement()

    /** Every column but the process id (which differs between the two writers). */
    private data class Sample(
        val resolution: Int,
        val ts: Long,
        val metric: String,
        val label: String,
        val n: Int,
        val avg: Double,
        val max: Double,
    )

    private suspend fun readSamples(processId: Int): List<Sample> = transaction {
        samples.selectAll().where { samples.processId eq processId }.orderBy(samples.metric to SortOrder.ASC).toList()
            .map {
                Sample(
                    it[samples.resolution], it[samples.ts], it[samples.metric], it[samples.label], it[samples.n], it[samples.avg],
                    it[samples.max],
                )
            }
    }

    /** Characters that would break a value spliced into SQL text or a placeholder scan: a quote, a `?` and backslashes. */
    private val hostile = "it's a ? \\ \\' \"x\" \u00e9"

    @Test
    fun `sample rows - several chunks and a client-side default left unset - equal what batchInsert writes`() = runBlocking {
        val viaBatch = process()
        val viaRows = process()
        // 7 columns set + the defaulted `n` = 8 -> 4,000 rows per statement: 9,000 rows are two full chunks and a decomposed rest.
        val metrics = (1..9_000).map { "m.%05d".format(it) }
        transaction {
            metrics.chunked(500).forEach { chunk ->
                samples.batchInsert(chunk, shouldReturnGeneratedValues = false) {
                    this[samples.resolution] = 300
                    this[samples.ts] = 600_000L
                    this[samples.processId] = viaBatch
                    this[samples.metric] = it
                    this[samples.label] = "$hostile ${it.last()}"
                    this[samples.avg] = it.hashCode() / 7.0
                    this[samples.max] = it.hashCode() / 3.0
                }
            }
            samples.insertRowsIgnoringConflicts(metrics) {
                this[samples.resolution] = 300
                this[samples.ts] = 600_000L
                this[samples.processId] = viaRows
                this[samples.metric] = it
                this[samples.label] = "$hostile ${it.last()}"
                this[samples.avg] = it.hashCode() / 7.0
                this[samples.max] = it.hashCode() / 3.0
            }
        }
        val expected = readSamples(viaBatch)
        assertEquals(9_000, expected.size)
        assertTrue(expected.all { it.n == 1 }, "the reference applies the client-side default")
        assertTrue(expected.all { hostile in it.label }, "the hostile characters round-tripped through the reference too")
        assertEquals(expected, readSamples(viaRows), "insertRowsIgnoringConflicts must store the same rows (every column) as batchInsert")
    }

    @Test
    fun `process rows - NULL and non-NULL columns and a database-filled id - equal what batchInsert writes`() = runBlocking {
        data class Run(val version: String?, val limit: Long?)
        val runs = listOf(Run("1.0", 512L), Run(null, null), Run("2.0", null), Run(null, 7L))
        fun tag(prefix: String) = "mri-$prefix-${System.nanoTime()}"
        val batchTag = tag("batch")
        val rowsTag = tag("rows")
        transaction {
            processes.batchInsert(runs.withIndex().toList(), shouldReturnGeneratedValues = false) { (i, run) ->
                this[processes.instance] = "$batchTag-$i-$hostile"
                this[processes.startedAt] = 5L
                this[processes.lastSeen] = 6L
                this[processes.buildVersion] = run.version
                this[processes.processors] = 4
                this[processes.heapMaxBytes] = 256L
                this[processes.containerLimitBytes] = run.limit
            }
            processes.insertRowsIgnoringConflicts(runs.withIndex().toList()) { (i, run) ->
                this[processes.instance] = "$rowsTag-$i-$hostile"
                this[processes.startedAt] = 5L
                this[processes.lastSeen] = 6L
                this[processes.buildVersion] = run.version
                this[processes.processors] = 4
                this[processes.heapMaxBytes] = 256L
                this[processes.containerLimitBytes] = run.limit
            }
        }
        suspend fun read(prefix: String) = transaction {
            processes.selectAll().toList().filter { it[processes.instance].startsWith(prefix) }
                .sortedBy { it[processes.instance] }
                .map {
                    listOf(
                        it[processes.instance].removePrefix(prefix), it[processes.startedAt], it[processes.lastSeen],
                        it[processes.buildVersion], it[processes.buildCommit], it[processes.processors], it[processes.heapMaxBytes],
                        it[processes.containerLimitBytes],
                    )
                }
        }
        val expected = read(batchTag)
        assertEquals(4, expected.size)
        assertEquals(listOf("1.0", null, "2.0", null), expected.map { it[3] }, "NULL and non-NULL both round-trip")
        assertTrue(expected.all { (it[0] as String).endsWith(hostile) }, "the hostile characters round-tripped")
        assertEquals(expected, read(rowsTag))
    }

    @Test
    fun `insertRowsIgnoringConflicts drops a present row and a repeated key, first write wins, across chunks`() = runBlocking {
        val id = process()
        suspend fun write(rows: List<Pair<String, Double>>) = transaction {
            samples.insertRowsIgnoringConflicts(rows) {
                this[samples.resolution] = 300
                this[samples.ts] = 600_000L
                this[samples.processId] = id
                this[samples.metric] = it.first
                this[samples.label] = ""
                this[samples.avg] = it.second
                this[samples.max] = it.second
            }
        }
        write(listOf("m.00001" to 100.0, "m.$hostile" to 7.0)) // already stored
        // 8 columns -> 4,000 rows per statement: 4,003 rows are three statements (4,000 + 2 + 1);
        // m.00002 and m.04000 repeat (the second copy loses).
        val metrics = (1..4_000).map { "m.%05d".format(it) to 1.0 } + listOf("m.00002" to 2.0, "m.04000" to 2.0, "m.$hostile" to 8.0)
        write(metrics)
        write(emptyList())
        val stored = readSamples(id).associateBy { it.metric }
        assertEquals(4_001, stored.size)
        assertEquals(7.0, stored.getValue("m.$hostile").avg, "a hostile-named present row is left untouched too")
        assertEquals(100.0, stored.getValue("m.00001").avg, "an already-present row is left untouched")
        assertEquals(1.0, stored.getValue("m.00002").avg, "the first of a repeated key wins")
        assertEquals(1.0, stored.getValue("m.04000").avg, "also across the chunk boundary")
    }

    @Test
    fun `insertRows stores what the ignoring variant stores, and a repeated key fails the statement loudly instead of dropping the row`() =
        runBlocking {
            val id = process()
            suspend fun write(rows: List<Pair<String, Double>>) = transaction {
                samples.insertRows(rows) {
                    this[samples.resolution] = 300
                    this[samples.ts] = 600_000L
                    this[samples.processId] = id
                    this[samples.metric] = it.first
                    this[samples.label] = ""
                    this[samples.avg] = it.second
                    this[samples.max] = it.second
                }
            }
            write(listOf("m.1" to 1.0, "m.2" to 2.0, "m.3" to 3.0))
            assertEquals(listOf("m.1", "m.2", "m.3"), readSamples(id).map { it.metric }.sorted())
            // A key already stored and a key repeated in one batch both fail (no `ON CONFLICT`); the failed transaction stores nothing.
            assertFailsWith<Exception> { write(listOf("m.9" to 9.0, "m.1" to 5.0)) }
            assertFailsWith<Exception> { write(listOf("m.7" to 7.0, "m.7" to 8.0)) }
            assertEquals(listOf("m.1", "m.2", "m.3"), readSamples(id).map { it.metric }.sorted())
            write(emptyList())
        }

    @Test
    fun `no rows is a no-op and rows that set different columns, or none, are refused`() = runBlocking {
        val id = process()
        transaction { samples.insertRowsIgnoringConflicts(emptyList<String>()) { this[samples.processId] = id } }
        assertEquals(0, readSamples(id).size)
        assertFailsWith<IllegalArgumentException> {
            transaction {
                samples.insertRowsIgnoringConflicts(listOf(1, 2)) {
                    this[samples.processId] = id
                    if (it == 1) this[samples.metric] = "x"
                }
            }
        }
        assertFailsWith<IllegalArgumentException> { transaction { samples.insertRowsIgnoringConflicts(listOf(1)) { } } }
        Unit
    }

    /** The shape of a table whose id comes from a named sequence (`autoIncrement("...")`) - never inserted into. */
    private object SequencedTable : Table("mri_runs") {
        val id = long("id").autoIncrement("mri_runs_id_seq")
        val instance = varchar("instance", 100)
    }

    @Test
    fun `a column of another table and a sequence-backed autoIncrement table are refused`() = runBlocking {
        val foreign = assertFailsWith<IllegalArgumentException> {
            transaction { samples.insertRowsIgnoringConflicts(listOf(1)) { this[processes.processors] = it } }
        }
        assertTrue(foreign.message!!.contains("processors") && foreign.message!!.contains("mri_runs"), foreign.message)
        val sequenced = assertFailsWith<IllegalArgumentException> {
            transaction { SequencedTable.insertRowsIgnoringConflicts(listOf("x")) { this[SequencedTable.instance] = it } }
        }
        assertTrue(sequenced.message!!.contains("sequence-backed"), sequenced.message)
    }

    @Test
    fun `chunk sizes are full chunks then a binary decomposition - a handful of distinct statement texts`() {
        assertEquals(emptyList(), chunkSizes(0, 100))
        assertEquals(listOf(8, 4, 1), chunkSizes(13, 100))
        assertEquals(listOf(100, 100, 32, 8, 2, 1), chunkSizes(243, 100))
        assertEquals(listOf(100), chunkSizes(100, 100))
        assertEquals(listOf(1), chunkSizes(1, 5_333))
        val max = 4_000
        val seen = mutableSetOf<Int>()
        for (total in 0..9_000) {
            val sizes = chunkSizes(total, max)
            assertEquals(total, sizes.sum(), "every row is written exactly once (total $total)")
            assertTrue(sizes.all { it == max || Integer.bitCount(it) == 1 }, "only full or power-of-two chunks (total $total)")
            seen += sizes
        }
        assertTrue(seen.size <= 13, "distinct chunk sizes: ${seen.size}")
    }

    // Exposed keeps its executed-statement list internal; a rename on an upgrade fails here, loudly.
    private fun executedStatements(tx: R2dbcTransaction): Int {
        val field = R2dbcTransaction::class.java.getDeclaredField("executedStatements").also { it.isAccessible = true }
        return (field.get(tx) as List<*>).size
    }

    @Test
    fun `a transaction does not keep the statements SqlText executed, whose parameters hold a whole import`() = runBlocking {
        suspendTransaction(sharedDatabaseForTests()) {
            repeat(3) { SqlText("UPDATE databases SET name = ").bind("x").sql(" WHERE id = ").bind(0u).execute() }
            assertEquals(0, executedStatements(this), "a large import writes about a kilobyte per column")
        }
    }

    @Test
    fun `a transaction does not keep the statements insertRowsIgnoringConflicts executed`() = runBlocking {
        val id = process()
        suspendTransaction(sharedDatabaseForTests()) {
            repeat(3) { round ->
                samples.insertRowsIgnoringConflicts((1..50).map { "m.$round.$it" }) {
                    this[samples.resolution] = 300
                    this[samples.ts] = 600_000L + round
                    this[samples.processId] = id
                    this[samples.metric] = it
                    this[samples.label] = ""
                    this[samples.avg] = 1.0
                    this[samples.max] = 1.0
                }
            }
            assertEquals(0, executedStatements(this), "insertRowsIgnoringConflicts left its executed statements reachable until commit")
        }
    }
}
