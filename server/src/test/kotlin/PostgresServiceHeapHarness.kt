package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.fields
import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.authz.TooManyRequestsException
import ch.nokillswit.catalog.CONNECTABLE_ENGINES
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseService
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorRead
import ch.nokillswit.connectors.MAX_FETCH_BYTES
import ch.nokillswit.connectors.MAX_VALUE_BYTES
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.SchemaConnector
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.ServerFacts
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.fetch.OperatorHttp
import ch.nokillswit.sync.SyncService
import ch.nokillswit.sync.SyncStatus
import ch.nokillswit.toadie.ToadieAttempt
import ch.nokillswit.toadie.ToadieConnection
import ch.nokillswit.toadie.ToadieGraphqlSource
import ch.nokillswit.toadie.ToadieRefresh
import ch.nokillswit.toadie.judgedDns
import io.ktor.server.testing.runTestApplication
import java.io.File
import java.lang.management.ManagementFactory
import java.lang.management.MemoryType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.management.ObjectName
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.R2dbcDatabase

/**
 * The real service in a JVM of its own that has the flags of the server (`PostgresServiceHeapTest` starts it): `SyncService` over a
 * real PostgreSQL, the whole application started (what it holds is part of what is live), imports of a large database ([LargeSchema])
 * that a stub reads, and connection tests of hostile PostgreSQL servers (`FakePostgresServer`), which hold whoever connects with two
 * fetches of the most a fetch may be. A test takes its turn: beside an import none of them connects and each is refused, with no import
 * one of them connects and is held so, and the others are refused.
 *
 * Arguments: the shape (`LargeSchema.Shape`), then scenarios `imports/tests/change`: how many imports run (the first of them imports
 * the database that was stored first, the others new databases), how many connection tests of flooding servers are asked for while they
 * do, and what the first import changes of what is stored: `same` (nothing) or `all` (every comment). The tests are asked for once an
 * import is inside its read, with the turn, and it reads on when each test is connected or refused; another import waits for its turn.
 * Each scenario prints one line: `live` is the most the heap holds, after a full collection, over all of it: the application at rest,
 * the imports and the floods. `reads at once` is the most imports that were inside their read at one time: more than one fails the run,
 * as do a flood that is open beside an import or not open without one, and a test that fails instead of being refused.
 *
 * With `toadie=<address>` ([TOADIE]; a [ToadieAtCaps] of the test's JVM) Toadie is read and published as well, by the real reader and
 * [ToadieRefresh], again and again for as long as a scenario's imports run, so that every phase of an import meets every part of a
 * reading. The reader's pause between two requests is left out: it holds the same, sooner. Each scenario then says how many readings
 * it published, and one that published none, or anything but the whole of that Toadie, fails the run.
 */
object PostgresServiceHeapHarness {
    private const val ROW_OVERHEAD = 21
    private const val VALUES_PER_ROW = 3
    private const val MEBI_SHIFT = 20
    private const val SAMPLE_MILLIS = 20L
    private const val SETTLE_MILLIS = 100L
    private const val WAIT_SECONDS = 360L
    private const val ARRIVAL_SECONDS = 20L
    private const val FLOODED_MILLIS = 2_000L
    private const val STORED = "stored"
    private const val HISTOGRAM_LINES = 45
    private const val TOADIE_REFRESH_SECONDS = 300
    const val TOADIE = "toadie="

    /**
     * The heap that is live: what the pools of the heap hold right after the last full collection (`MemoryPoolMXBean.collectionUsage`),
     * which the threads that go on allocating do not move, as the difference of the heap's total and free memory does (by up to
     * 8 MiB, and by the buffers of the threads' allocation that are not used yet).
     */
    private fun live(collections: Int = 1, pauseMillis: Long = 0): Long {
        repeat(collections) {
            System.gc()
            Thread.sleep(pauseMillis)
        }
        return ManagementFactory.getMemoryPoolMXBeans().filter { it.type == MemoryType.HEAP }.sumOf { it.collectionUsage?.used ?: 0L }
    }

    /**
     * The classes holding the live heap, as `jcmd GC.class_histogram` says it: for finding what a peak is made of, asked for with
     * `-Dheap.histogram=<file>`, which then gets the histogram taken at the highest peak seen.
     */
    private fun histogram(): String = ManagementFactory.getPlatformMBeanServer().invoke(
        ObjectName("com.sun.management:type=DiagnosticCommand"),
        "gcClassHistogram",
        arrayOf<Any>(emptyArray<String>()),
        arrayOf("[Ljava.lang.String;"),
    ).toString().lines().take(HISTOGRAM_LINES).joinToString("\n")

    private fun intBytes(value: Int) = byteArrayOf((value shr 24).toByte(), (value shr 16).toByte(), (value shr 8).toByte(), value.toByte())

    /** A row of the schemas' select (an identity, a name, a comment), the comment [bytes] long and text that is not Latin-1. */
    private fun schemaRow(bytes: Int): ByteArray {
        val comment = ByteArray(bytes) { 'a'.code.toByte() }
        "€".toByteArray().copyInto(comment, bytes - 3)
        val short = byteArrayOf(0, VALUES_PER_ROW.toByte(), 0, 0, 0, 1, '1'.code.toByte(), 0, 0, 0, 1, 'a'.code.toByte())
        return frame('D', short + intBytes(bytes) + comment)
    }

    /** Rows of the most a value may be, and one more that makes the fetch exactly what a fetch may be. */
    private fun fullFetch(): List<ByteArray> {
        val value = MAX_VALUE_BYTES.toInt()
        val whole = (MAX_FETCH_BYTES / (value + ROW_OVERHEAD)).toInt()
        val rest = MAX_FETCH_BYTES - whole * (value + ROW_OVERHEAD) - ROW_OVERHEAD
        return List(whole) { schemaRow(value) } + schemaRow(rest.toInt())
    }

    /** How many imports are inside their read now, and the most that were since [most] was last reset. */
    private class Readers {
        private val inside = AtomicInteger()
        val most = AtomicInteger()

        fun <T> counted(read: () -> T): T {
            most.accumulateAndGet(inside.incrementAndGet(), ::maxOf)
            try {
                return read()
            } finally {
                inside.decrementAndGet()
            }
        }

        /** Until an import is inside its read, and so has the turn. */
        suspend fun awaitOne() = withTimeout(ARRIVAL_SECONDS * 1000) { while (most.get() == 0) delay(SAMPLE_MILLIS) }
    }

    /** What an import of a large database reads, once [gate] is open: new every time, or the same as was stored first. */
    private class Large(
        override val engine: DatabaseEngine,
        val shape: LargeSchema.Shape,
        val variants: AtomicInteger,
        val gate: () -> CountDownLatch,
        val unchanged: () -> Boolean,
        val readers: Readers,
    ) : SchemaConnector {
        override fun test(target: ConnectionTarget) = ServerFacts("1", emptyList())

        override fun read(target: ConnectionTarget): List<SchemaSnapshot> = readers.counted {
            check(gate().await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the connection tests were never answered" }
            val same = unchanged() && target.databaseName == STORED
            LargeSchema.snapshot(shape, if (same) 1 else variants.incrementAndGet())
        }

        override fun import(target: ConnectionTarget) = ConnectorRead(read(target))
    }

    private class Scenario(val imports: Int, val tests: Int, val changesAll: Boolean) {
        override fun toString() = "$imports/$tests/${if (changesAll) "all" else "same"}"

        /**
         * Every import succeeded; beside an import no test connected, with none one did; each of the others was refused, none failed;
         * and every reading of Toadie brought all of it.
         */
        fun cameOut(imported: List<SyncStatus>, open: Int, answers: List<String>, readings: List<ToadieAttempt>): Boolean {
            if (!readings.all { it.isWhole() }) return false
            val connects = if (imports > 0) 0 else minOf(tests, 1)
            return imported.all { it == SyncStatus.SUCCEEDED } && open == connects &&
                answers.count { it == "refused" } == tests - connects && "failed" !in answers
        }

        companion object {
            fun parse(text: String) = text.split('/').let { Scenario(it[0].toInt(), it[1].toInt(), it[2] == "all") }
        }
    }

    /**
     * The copy of the Toadie that [argument] names, if there is one, with the reader as production wires it (`toadieSource`) but for
     * the pause between two requests, which holds nothing.
     */
    private fun toadieAt(database: R2dbcDatabase, argument: String?): ToadieRefresh? {
        val address = argument?.removePrefix(TOADIE) ?: return null
        val connection = ToadieConnection(address, "a-key-of-a-test")
        val source = ToadieGraphqlSource(connection, OperatorHttp.forToadie(allowHttp = true, judgedDns()), pause = {})
        return ToadieRefresh(database, source, address, TOADIE_REFRESH_SECONDS, connectionRevision = 0)
    }

    /** Readings one after the other while [importing] says so, at least one. */
    private suspend fun readWhile(toadie: ToadieRefresh, importing: AtomicBoolean): List<ToadieAttempt> = buildList {
        do {
            add(toadie.refresh(asked = true))
        } while (importing.get() && last() is ToadieAttempt.Published)
    }

    private fun ToadieAttempt.isWhole() = this is ToadieAttempt.Published && reading.entities == ToadieAtCaps.ENTITIES &&
        reading.relationEnds == ToadieAtCaps.RELATION_ENDS && reading.skippedValues == 0

    /** What a scenario's line says of its readings, where Toadie is read. */
    private fun said(readings: List<ToadieAttempt>) =
        if (readings.isEmpty()) "" else ", readings of Toadie=${readings.count { it.isWhole() }} of ${readings.size}"

    @JvmStatic
    fun main(args: Array<String>) {
        val shape = LargeSchema.Shape.valueOf(args[0])
        val (addresses, specs) = args.drop(1).partition { it.startsWith(TOADIE) }
        val scenarios = specs.map(Scenario::parse)
        var succeeded = true
        runBlocking {
            runTestApplication {
                usePostgresTestcontainer()
                val database = sharedDatabaseForTests()
                val databases = DatabaseService(database, FieldCipher(strongEncryptionKey()))
                var gate = CountDownLatch(0)
                var unchanged = false
                val variants = AtomicInteger()
                val readers = Readers()
                val connectors = CONNECTABLE_ENGINES.associateWith<DatabaseEngine, SchemaConnector> {
                    if (it == DatabaseEngine.POSTGRESQL) return@associateWith PostgresConnector()
                    Large(it, shape, variants, { gate }, { unchanged }, readers)
                }
                val service = SyncService(database, databases, connectors)
                val toadie = toadieAt(database, addresses.singleOrNull())
                val admin = TestUsers.seed(uniqueEmail("heap"), "pw")
                val engines = listOf(DatabaseEngine.CLICKHOUSE, DatabaseEngine.MYSQL, DatabaseEngine.MARIADB)

                suspend fun create(engine: DatabaseEngine, name: String, port: Int = 1) = databases.create(
                    DatabaseRequest(
                        freshName(name), engine,
                        DatabaseConnectionRequest("127.0.0.1", port, name, "u", "pw", TlsMode.DISABLED, passwordToUnverifiedServer = true),
                    ),
                    admin,
                    forKey = null,
                ).id

                suspend fun finished(databaseId: UInt, runId: UInt): SyncStatus = withTimeout(WAIT_SECONDS * 1000) {
                    var run = checkNotNull(service.detail(databaseId, runId)).run
                    while (run.status == SyncStatus.RUNNING) {
                        delay(SAMPLE_MILLIS)
                        run = checkNotNull(service.detail(databaseId, runId)).run
                    }
                    run.status
                }

                // What is stored: one database, imported once, so that a later import of it compares with all of it.
                val stored = create(engines[0], STORED)
                check(finished(stored, checkNotNull(service.start(stored, false, admin)).id) == SyncStatus.SUCCEEDED) { "no first import" }
                val rows = fullFetch()

                for (scenario in scenarios) {
                    unchanged = !scenario.changesAll
                    val release = CountDownLatch(1)
                    val arrived = CountDownLatch(scenario.tests)
                    val hostile = List(scenario.tests) {
                        FakePostgresServer(at = Moment.NEVER).also { server ->
                            server.answering = FakePostgresServer.Answer(
                                "pg_namespace", fields("oid", "name", "comment"), rows.asSequence(), suspensions = 1,
                            ) { fetch ->
                                if (fetch == 2) {
                                    arrived.countDown()
                                    release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                                }
                            }
                        }
                    }
                    val others = (1 until scenario.imports).map { create(engines[it], "new") }
                    val resting = live(collections = 3, pauseMillis = SETTLE_MILLIS)

                    // The import that has the turn waits at the gate, so that the tests find the turn taken and it reads and plans after.
                    readers.most.set(0)
                    gate = CountDownLatch(1)
                    val running = (if (scenario.imports > 0) listOf(stored) else emptyList()) + others
                    val runs = running.map { it to checkNotNull(service.start(it, false, admin)).id }
                    if (running.isNotEmpty()) readers.awaitOne()
                    val refused = AtomicInteger()
                    val floods = hostile.map { server ->
                        val id = create(DatabaseEngine.POSTGRESQL, "hostile", server.target(TlsMode.DISABLED).port)
                        async(Dispatchers.Default) {
                            runCatching { service.testConnection(id) }.fold(
                                { "answered" },
                                { if (it is TooManyRequestsException) "refused".also { refused.incrementAndGet() } else "failed" },
                            )
                        }
                    }
                    val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(ARRIVAL_SECONDS)
                    while (System.nanoTime() < until && arrived.count > refused.get()) delay(SAMPLE_MILLIS)
                    val open = hostile.size - arrived.count.toInt()
                    var peak = 0L
                    var peakHistogram = ""
                    val sampling = thread {
                        try {
                            while (true) {
                                val now = live()
                                if (now > peak && System.getProperty("heap.histogram") != null) peakHistogram = histogram()
                                peak = maxOf(peak, now)
                                Thread.sleep(SAMPLE_MILLIS)
                            }
                        } catch (_: InterruptedException) {
                            // Done.
                        }
                    }
                    val importing = AtomicBoolean(true)
                    val reading = toadie?.let { async(Dispatchers.Default) { readWhile(it, importing) } }
                    gate.countDown()
                    val statuses = runs.map { (databaseId, runId) -> async(Dispatchers.Default) { finished(databaseId, runId) } }.awaitAll()
                    importing.set(false)
                    val readings = reading?.await().orEmpty()
                    delay(FLOODED_MILLIS)
                    sampling.interrupt()
                    sampling.join()
                    System.getProperty("heap.histogram")?.let { File(it).writeText(peakHistogram) }
                    release.countDown()
                    val answers = withContext(Dispatchers.Default) { floods.awaitAll() }
                    hostile.forEach(FakePostgresServer::close)
                    println(
                        "scenario $scenario: resting=${resting shr MEBI_SHIFT} MiB, live=${peak shr MEBI_SHIFT} MiB, " +
                            "floods open=$open of ${hostile.size}, imports=$statuses, tests=$answers, reads at once=${readers.most}" +
                            said(readings),
                    )
                    succeeded = succeeded && scenario.cameOut(statuses, open, answers, readings) && readers.most.get() <= 1
                }
                service.close()
            }
        }
        exitProcess(if (succeeded) 0 else 1)
    }
}
