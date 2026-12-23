package ch.nokillswit

import ch.nokillswit.catalog.FoundPaths
import ch.nokillswit.catalog.LineagePathLimits
import ch.nokillswit.catalog.MAX_LINEAGE_PATHS
import ch.nokillswit.catalog.MAX_LINEAGE_PATH_PAIRS
import ch.nokillswit.catalog.PairFacts
import ch.nokillswit.catalog.PairRow
import ch.nokillswit.catalog.PathGraph
import ch.nokillswit.catalog.PathPairs
import ch.nokillswit.catalog.PathQuestion
import ch.nokillswit.catalog.findPaths
import ch.nokillswit.catalog.packPairs
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What one path search holds of the heap at the most pairs it may read, in a JVM that has the flags of the server and very little
 * heap: two searches run at once beside the imports (`.claude/docs/security.md` "Heap layout").
 */
class LineagePathMemoryTest {
    private fun run(shape: String): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val flags = System.getProperty("server.jvm.args").split(" ").filterNot { it.startsWith("-Xmx") } + "-Xmx${HEAP_MB}m"
        val command = listOf(java) + flags +
            listOf("-cp", System.getProperty("java.class.path"), PathMemoryHarness::class.java.name, shape)
        val log = File.createTempFile("path-memory", ".log")
        val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log).start()
        try {
            if (!process.waitFor(MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                throw AssertionError("too slow ($shape): ${log.readText()}")
            }
            val output = log.readText()
            assertTrue("Could not find or load main class" !in output, "the harness is not on the classpath of the child JVM: $output")
            println("heap ${HEAP_MB}m, $shape: $output")
            assertEquals(0, process.exitValue(), output)
            return output
        } finally {
            process.destroyForcibly()
            log.delete()
        }
    }

    @Test
    fun `the most pairs, none of which shares a node with another, are searched in eight mebibytes`() {
        val output = run("apart")
        assertTrue("pairs=$MAX_LINEAGE_PATH_PAIRS nodes=${2 * MAX_LINEAGE_PATH_PAIRS} " in output, output)
        assertTrue("paths=$MAX_LINEAGE_PATHS truncated=true" in output, output)
    }

    @Test
    fun `so are as many dense ones, which run into the limits of work`() {
        val output = run("dense")
        assertTrue("pairs=$MAX_LINEAGE_PATH_PAIRS " in output, output)
        // Too much work, not too many rows, and the count of their ways stopped too.
        val paths = checkNotNull(Regex("""paths=(\d+) truncated=true cut=(\d+)""").find(output)) { output }
        val (rows, cut) = paths.destructured
        assertTrue(rows.toInt() in 1 until MAX_LINEAGE_PATHS, output)
        assertTrue(cut.toInt() in 1 until rows.toInt(), output)
    }

    private companion object {
        /** The smallest heap the JVM grants: every `-Xmx` up to 8m gives the same. */
        const val HEAP_MB = 8
        const val MINUTES = 3L
    }
}

/** Run in a JVM of its own: from the list of rows the loader gets to the paths found. Prints what it did. */
object PathMemoryHarness {
    private const val WIDTH = 150

    @JvmStatic
    fun main(args: Array<String>) {
        val pairs = load(args[0])
        val started = System.nanoTime()
        val graph = PathGraph(pairs.from, pairs.to)
        val found: FoundPaths = findPaths(graph, PathQuestion.Everything, LineagePathLimits())
        // The pairs, the graph and the paths are all still held, and the answer asks the graph about the ends of each path.
        val beside = found.paths.sumOf { graph.linksIn(it.nodes.first()) + graph.linksOut(it.nodes.last()) }
        println(
            "pairs=${pairs.from.size} nodes=${graph.size} paths=${found.paths.size} truncated=${found.truncated} " +
                "cut=${found.paths.count { it.waysCut }} beside=$beside millis=${(System.nanoTime() - started) / 1_000_000}",
        )
    }

    /** The rows are let go of on return, as the loader lets go of them. */
    private fun load(shape: String): PathPairs {
        val rows = ArrayList<PairRow>()
        val facts = PairFacts.of(tableLinks = 1, columnLinks = 1, transformations = 1, provenances = 1)
        fun pair(from: Int, to: Int) {
            if (rows.size < MAX_LINEAGE_PATH_PAIRS) rows += PairRow(from, to, facts)
        }
        if (shape == "apart") {
            for (place in 0 until MAX_LINEAGE_PATH_PAIRS) pair(2 * place + 1, 2 * place + 2)
        } else {
            // Three layers, each node of one feeding each of the next, one end after them, and many starts before them.
            val end = 1 + 3 * WIDTH
            for (layer in 0 until 2) {
                for (near in 0 until WIDTH) {
                    for (far in 0 until WIDTH) pair(1 + layer * WIDTH + near, 1 + (layer + 1) * WIDTH + far)
                }
            }
            for (node in 0 until WIDTH) pair(1 + 2 * WIDTH + node, end)
            var start = end + 1
            while (rows.size < MAX_LINEAGE_PATH_PAIRS) pair(start++, 1 + start % WIDTH)
        }
        return packPairs(rows)
    }
}
