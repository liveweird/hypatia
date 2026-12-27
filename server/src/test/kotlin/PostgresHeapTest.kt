package ch.nokillswit

import ch.nokillswit.FakePostgresServer.Companion.fields
import ch.nokillswit.FakePostgresServer.Companion.frame
import ch.nokillswit.FakePostgresServer.Companion.notice
import ch.nokillswit.FakePostgresServer.Moment
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.MAX_FETCH_BYTES
import ch.nokillswit.connectors.MAX_VALUE_BYTES
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.postgresColumnOrigins
import java.io.File
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The most a hostile PostgreSQL server may make two connections hold (one more than the service opens at a time), in a JVM that has what
 * the server has (`-Xmx256m`, and `security.md` "Heap layout" asks for a size limit measured there) and dies of the first
 * `OutOfMemoryError`, as the server does. The child reads from two fake servers at once, each of which sends what
 * `ServerMessageGuard` lets by at its most:
 *
 * - **fetches**: a fetch of exactly [MAX_FETCH_BYTES] (rows of the most a value may be, which is text that is not Latin-1, the form that
 *   takes the driver's decoder the most), twice in a row on each connection. The driver holds the first until the second is whole, so a
 *   connection holds two of them, and that is the moment the child measures.
 * - **notices**: as many as the guard lets by, in the size that makes the driver keep the most of them.
 *
 * What the guard prevents, and what this shows by the numbers it prints (it is no test that fails without the guard, which it does not
 * switch off): one value of 32 MiB of `a` and a `€` is decoded into some six times its bytes at once, 190 MiB of a heap of 256, and
 * a connection has no other limit on the rows it is sent than the heap; the driver's own (`maxResultBuffer`) is not used, see
 * `MAX_FETCH_BYTES`. Two connections that are held to the caps of the guard are 2 * (2 * 16 + 6 * 4) = 112 MiB at the most
 * (`PostgresLimitsTest`), and the child measured 84 MiB of them. The numbers of every run are in `security.md`.
 */
class PostgresHeapTest {
    private fun runIn(mode: String): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val log = File.createTempFile("postgres-heap", ".log")
        // The flags the server runs with (`applicationDefaultJvmArgs` of server/build.gradle.kts), so that the heap is the one it has.
        val flags = System.getProperty("server.jvm.args").orEmpty().split(' ').filter(String::isNotBlank)
        assertTrue("-Xmx256m" in flags && "-XX:+ExitOnOutOfMemoryError" in flags, "not the flags of the server: $flags")
        val process = ProcessBuilder(
            listOf(java) + flags + listOf("-cp", System.getProperty("java.class.path"), PostgresHeapHarness::class.java.name, mode),
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            if (!process.waitFor(MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                throw AssertionError("too slow ($mode): ${log.readText()}")
            }
            val output = log.readText()
            assertTrue("Could not find or load main class" !in output, "the harness is not on the classpath of the child JVM: $output")
            println("heap of the server, $mode: $output")
            assertEquals(0, process.exitValue(), output)
            return output
        } finally {
            process.destroyForcibly()
            log.delete()
        }
    }

    private fun heldMebibytes(output: String) = Regex("held=(\\d+) MiB").find(output)?.groupValues?.get(1)?.toLong()
        ?: throw AssertionError("the child said nothing of what it held: $output")

    @Test
    fun `two connections that each have two fetches of the most a fetch may be, with values of the most a value may be, fit in 256 MiB`() {
        val output = runIn("fetches")

        // Fixed, and not derived from the limits: a limit that is raised is a bound that must be raised here too, knowingly.
        assertTrue(heldMebibytes(output) < MAX_HELD_MIB, output)
    }

    @Test
    fun `two connections that are sent the most of unasked messages the guard allows hold a few mebibytes of them`() {
        val output = runIn("notices")

        assertTrue(heldMebibytes(output) < MAX_HELD_MIB, output)
    }

    /** A rule of the most a value may be, which is more than a rule may be: it is not read, as nothing but its length is looked at. */
    @Test
    fun `two connections that are sent a view rule of four mebibytes of nodes read on without parsing it`() {
        runIn("rule")
    }

    /** What the select leaves out is no promise of the server: the reader of a stored query holds it to what a rule can hold. */
    @Test
    fun `a view rule of four mebibytes of nodes that is parsed, in two threads at once, is refused before it fills the heap`() {
        runIn("parse")
    }

    private companion object {
        const val MINUTES = 3L
        const val MAX_HELD_MIB = 128L
    }
}

/** Run in a JVM of its own: two connections to two fake servers, and what the JVM holds of them when the server has sent it all. */
object PostgresHeapHarness {
    private const val CONNECTIONS = 2
    private const val WAIT_SECONDS = 60L
    private const val SETTLE_MILLIS = 1_000L
    private const val NOTICE_CHARACTERS = 900
    private const val NOTICES = 900
    /** The type, the length, the number of values, and the lengths of the three values with the two short ones. */
    private const val ROW_OVERHEAD = 21
    private const val VALUES_PER_ROW = 3

    private fun live(): Long {
        repeat(3) {
            System.gc()
            Thread.sleep(100)
        }
        return Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    }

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

    /** A rule of the most a value may be: a list of `{A}`, which is a node for every three bytes. */
    private fun nodeRule(): String = "(" + "{A}".repeat(((MAX_VALUE_BYTES - 2) / 3).toInt()) + ")"

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args[0]
        if (mode == "parse") return parsing()
        val fetches = mode == "fetches"
        val rows = if (fetches) fullFetch() else List(NOTICES) { notice("x".repeat(NOTICE_CHARACTERS)) }
        if (fetches) check(rows.sumOf { it.size.toLong() } == MAX_FETCH_BYTES) { "the fetch is not the most a fetch may be" }
        val before = AtomicLong()
        val held = AtomicLong(-1)
        val allSent = CyclicBarrier(CONNECTIONS)
        val measuredAt = if (fetches) 2 else 1
        val rule = mode == "rule"
        val answer = {
            if (fetches) {
                FakePostgresServer.Answer("pg_namespace", fields("oid", "name", "comment"), rows.asSequence(), suspensions = 1)
            } else {
                FakePostgresServer.Answer("SET LOCAL statement_timeout", frame('n', ByteArray(0)), rows.asSequence())
            }
        }
        val servers = (1..CONNECTIONS).map { FakePostgresServer(at = Moment.NEVER) }
        servers.forEach { server ->
            if (rule) {
                server.answers = FakePostgresServer.importAnswers(nodeRule())
                return@forEach
            }
            server.answering = answer().let { given ->
                FakePostgresServer.Answer(given.matches, given.description, given.rows, given.suspensions) { fetch ->
                    if (fetch == measuredAt) {
                        allSent.await(WAIT_SECONDS, TimeUnit.SECONDS)
                        // The client is reading what was sent, and holds it until the command that closes it.
                        Thread.sleep(SETTLE_MILLIS)
                        synchronized(held) { if (held.get() < 0) held.set(live() - before.get()) }
                    }
                }
            }
        }
        before.set(live())
        val connector = PostgresConnector()
        val failures = AtomicLong()
        val readers = servers.map { server ->
            val target = server.target(TlsMode.DISABLED)
            thread { runCatching { if (rule) connector.read(target) else connector.test(target) }.onFailure { failures.incrementAndGet() } }
        }
        readers.forEach { it.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) }
        // What the guard let by was read to the end if the statement after it was asked: every statement the client sent is in the list.
        val statement = when {
            rule -> "r.ev_action::text AS rule"
            fetches -> "SHOW server_version"
            else -> "SET LOCAL client_min_messages"
        }
        val finished = servers.count { server -> server.statements.any { it.trimStart().startsWith(statement) || rule && statement in it } }
        servers.forEach(FakePostgresServer::close)
        println("held=${held.get() shr MEBI_SHIFT} MiB, finished=$finished of $CONNECTIONS")
        // A read that fails is no read: the rule is skipped, which an import goes on from.
        val read = if (rule) failures.get() == 0L else held.get() >= 0
        exitProcess(if (finished == CONNECTIONS && read) 0 else 1)
    }

    /** The reader of a stored query on a rule that was not kept from it: refused, and the heap is as it was, in two threads at once. */
    private fun parsing() {
        val rule = nodeRule()
        val refused = AtomicLong()
        val readers = (1..CONNECTIONS).map { thread { if (postgresColumnOrigins(rule).isEmpty()) refused.incrementAndGet() } }
        readers.forEach { it.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) }
        println("held=0 MiB, finished=$refused of $CONNECTIONS")
        exitProcess(if (refused.get() == CONNECTIONS.toLong()) 0 else 1)
    }

    private const val MEBI_SHIFT = 20
}
