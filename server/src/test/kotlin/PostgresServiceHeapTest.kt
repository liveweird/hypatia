package ch.nokillswit

import ch.nokillswit.connectors.SchemaLimits
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.experimental.categories.Category

/** The JUnit 4 category of the tests that start a child JVM and measure its heap (`:server:heapTest`; `build.gradle.kts`). */
interface HeapBudget

/**
 * `security.md` "Heap layout": what the heap of the server holds when an import PLANS (it holds the stored catalog of its
 * database, what it read and the plan) while a second import waits or a hostile server floods a connection test. `SyncService` has two
 * permits, taken by an import from its start to its end and by a connection test while it reads, and one turn, which an import holds
 * over its read, plan and write: so beside an import that plans another holds nothing that was read, there is at most one connection,
 * and with no import there are two (`SyncServiceTest` pins the permits and the turn). This runs the real service on a real PostgreSQL in a
 * child JVM with the flags of the server (`applicationDefaultJvmArgs`), which dies of the first `OutOfMemoryError` as the server
 * does, and measures what is live after a full collection at the most, over all of it: the application at rest too (some 50 MiB).
 *
 * The import is the `REFERENCE` shape ([LargeSchema]): 96,000 columns with 7.5 million characters of names and comments, which a re-import
 * compares with everything stored. It is run unchanged, which is what nearly every re-import is, and with every comment changed, which
 * writes the most history there is. The `MAXIMUM` shape, the most `SchemaLimits` allows, is pinned beside a second import; beside a
 * flooded connection test it is above the ceiling, which is written down and measured by hand (`security.md`), and not pinned here.
 *
 * Here the tests take about half a minute, a minute and three quarters and a minute and a half (each a PostgreSQL container, the
 * application, one stored import and its runs of the sampler), more than the rest of the suite's tests do. They are three tests so that
 * each has a JVM and a report of its own. What a peak is made of is found by running the harness by hand with
 * `-Dheap.histogram=<file>`, which writes the class histogram taken at the highest peak.
 *
 * In the category [HeapBudget]: `:server:test` leaves it out and `:server:heapTest` runs it, as a job of its own in CI.
 */
@Category(HeapBudget::class)
class PostgresServiceHeapTest {
    private fun runIn(vararg args: String): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val log = File.createTempFile("postgres-service-heap", ".log")
        val flags = System.getProperty("server.jvm.args").orEmpty().split(' ').filter(String::isNotBlank)
        assertTrue("-Xmx256m" in flags && "-XX:+ExitOnOutOfMemoryError" in flags, "not the flags of the server: $flags")
        val process = ProcessBuilder(
            listOf(java) + flags + listOf("-cp", System.getProperty("java.class.path"), PostgresServiceHeapHarness::class.java.name) + args,
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            if (!process.waitFor(MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                throw AssertionError("too slow (${args.joinToString(" ")}): ${log.readText()}")
            }
            val output = log.readText()
            assertTrue("Could not find or load main class" !in output, "the harness is not on the classpath of the child JVM: $output")
            val lines = output.lines().filter { it.startsWith("scenario ") }
            println("heap of the server, ${args.joinToString(" ")}: $lines")
            assertEquals(0, process.exitValue(), output)
            return output
        } finally {
            process.destroyForcibly()
            log.delete()
        }
    }

    private fun liveMebibytes(output: String, scenario: String) =
        Regex("scenario ${Regex.escape(scenario)}: .*?live=(\\d+) MiB").find(output)?.groupValues?.get(1)?.toLong()
            ?: throw AssertionError("the child said nothing of $scenario: $output")

    @Test
    fun `the largest import that SchemaLimits allows is no more characters than its limit, and the reference is what security md says`() {
        val maximum = LargeSchema.characters(LargeSchema.snapshot(LargeSchema.Shape.MAXIMUM, 1))
        assertTrue(maximum <= SchemaLimits.MAX_TEXT, "$maximum characters of names and comments")
        assertTrue(maximum >= SchemaLimits.MAX_TEXT * 9 / 10, "$maximum characters: it is to be the most, not much")
        assertEquals(100_000, LargeSchema.columns(LargeSchema.Shape.MAXIMUM))

        val reference = LargeSchema.characters(LargeSchema.snapshot(LargeSchema.Shape.REFERENCE, 1))
        assertEquals(96_000, LargeSchema.columns(LargeSchema.Shape.REFERENCE))
        assertTrue(reference in 7_400_000..SchemaLimits.MAX_TEXT, "$reference characters")
    }

    /**
     * The three cases the permits leave, each under a fixed ceiling over everything the heap holds: an import that plans beside one
     * connection that is flooded (the case that was over 350 MiB when a test took no permit and two were flooded), two imports one of
     * which waits for its turn, and two flooded connections. They measured 176 to 184, 144 to 153 and 112 to 120 MiB.
     */
    @Test
    fun `an import that plans beside a flooded connection, two imports, and two flooded connections all stay under the ceiling`() {
        stayUnderTheCeiling("REFERENCE", "1/1/same", "2/0/same", "0/2/same")
    }

    /**
     * The same with every comment of the database changed, which is the most history an import writes: it is planned as events that
     * keep the texts the structures hold, and written a statement at a time (`SyncWrites.kt`). They measured 157 to 160, 160 to 162 and
     * 186 to 196 MiB; planned and written whole they measured 291, 325 and 339, when a second import held what it read.
     */
    @Test
    fun `a re-import that changes every comment stays under the ceiling alone, beside another import and beside a flooded connection`() {
        // The stored database is the first variant of the schema: whatever changes it comes after what must find it as it was.
        stayUnderTheCeiling("REFERENCE", "1/0/all", "2/0/all", "1/1/all")
    }

    /**
     * The most `SchemaLimits` lets one database hold, beside a second import, which waits for its turn and holds nothing. They measured
     * 191 to 206 MiB unchanged and 201 to 208 with every comment changed; when the second import held what it read while it waited, the
     * server ran out of memory.
     */
    @Test
    fun `the largest database that SchemaLimits allows stays under the ceiling beside a second import`() {
        stayUnderTheCeiling("MAXIMUM", "2/0/same", "2/0/all")
    }

    private fun stayUnderTheCeiling(shape: String, vararg scenarios: String) {
        val output = runIn(shape, *scenarios)

        for (scenario in scenarios) {
            val live = liveMebibytes(output, scenario)
            assertTrue(live < CEILING_MIB, "$scenario holds $live MiB live, of a ceiling of $CEILING_MIB MiB")
        }
    }

    private companion object {
        /** Ends a child that hangs, and says nothing of speed: the longest takes about eight on GitHub's machines. */
        const val MINUTES = 15L

        /**
         * Fixed, and not derived from the limits: a limit that is raised is a bound that must be raised here too, knowingly. It is 85% of
         * the 256 MiB, which leaves 40 MiB for what parsing, writing and the collector need on top of what is live: a JVM with the flags of
         * the server was seen to live through 240 MiB of live heap, and the measurements above are under it with 8 MiB to spare at the
         * least.
         */
        const val CEILING_MIB = 216L
    }
}
