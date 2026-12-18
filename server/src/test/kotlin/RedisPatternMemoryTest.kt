package ch.nokillswit

import ch.nokillswit.connectors.MAX_KEY_BYTES
import ch.nokillswit.connectors.RedisScan
import ch.nokillswit.connectors.derivePatterns
import java.io.File
import java.util.Random
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What deriving the patterns of the most keys an import may scan takes of the heap, in a JVM that has little of it (`-Xmx`). */
class RedisPatternMemoryTest {
    private fun runIn(heapMb: Int, mode: String, padding: Int = 0): String {
        val java = File(System.getProperty("java.home"), "bin/java").path
        val log = File.createTempFile("pattern-memory", ".log")
        val process = ProcessBuilder(
            java, "-Xmx${heapMb}m", "-cp", System.getProperty("java.class.path"), PatternMemoryHarness::class.java.name,
            RedisScan.MAX_KEYS.toString(), mode, padding.toString(),
        ).redirectErrorStream(true).redirectOutput(log).start()
        try {
            if (!process.waitFor(MINUTES, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                throw AssertionError("too slow ($mode, $heapMb MiB): ${log.readText()}")
            }
            val output = log.readText()
            assertTrue("Could not find or load main class" !in output, "the harness is not on the classpath of the child JVM: $output")
            println("heap ${heapMb}m, $mode, padding $padding: $output")
            assertEquals(0, process.exitValue(), output)
            return output
        } finally {
            process.destroyForcibly()
            log.delete()
        }
    }

    @Test
    fun `the most keys that may be scanned fit in a heap that two imports share, six parts each`() {
        runIn(HEAP_MB, "plain")
    }

    @Test
    fun `so do as many keys of a hundred characters`() {
        runIn(HEAP_MB_LONG, "plain", 45)
    }

    @Test
    fun `so do as many keys that each have a shape of their own, as a visitor who picks the names of the keys can make`() {
        val output = runIn(HEAP_MB, "shapes")
        assertTrue("overflowed=true" in output, "the tree of patterns is held to its size: $output")
    }

    private companion object {
        /** The server has 256 MiB and two imports share it: this is well under half, for the rest of an import and of the server. */
        const val HEAP_MB = 80
        const val HEAP_MB_LONG = 96
        const val MINUTES = 3L
    }
}

/** Run in a JVM of its own: the keys that a scan holds, and their patterns. Prints the figures it saw. */
object PatternMemoryHarness {
    @JvmStatic
    fun main(args: Array<String>) {
        val count = args[0].toInt()
        val shapes = args[1] == "shapes"
        val padding = ":" + "w".repeat(args[2].toInt())
        val started = System.nanoTime()
        val random = Random(1)
        val keys = ArrayList<String>(count)
        var bytes = 0L
        for (i in 0 until count) {
            val key = if (shapes) shaped(random) else "tenant${i % 7}:order:$i:line:2024-01-%02d:user$i@example.com".format(1 + i % 28) +
                if (padding.length > 1) padding else ""
            // The scan stops at the weight of the names it may hold, so this is the most it can hand over.
            if (bytes > MAX_KEY_BYTES) break
            bytes += key.length
            keys += key
        }
        val derived = derivePatterns(keys)
        val distinct = derived.patterns.toSet()
        println(
            "keys=${keys.size} patterns=${distinct.size} overflowed=${derived.overflowed} " +
                "millis=${(System.nanoTime() - started) / 1_000_000} sample=${distinct.first()}",
        )
    }

    private const val SEPARATORS = ":/|.-_"
    private const val LETTERS = "abcdefghijklmnopqrstuvwxyz"

    /** A key of 5 to 10 parts, of kinds and with separators that the random generator picks: nearly every one has a shape of its own. */
    private fun shaped(random: Random): String {
        val key = StringBuilder()
        repeat(5 + random.nextInt(6)) { part ->
            if (part > 0) repeat(1 + random.nextInt(2)) { key.append(SEPARATORS[random.nextInt(SEPARATORS.length)]) }
            when (random.nextInt(5)) {
                0 -> key.append(random.nextInt(1_000_000))
                1 -> key.append(java.lang.Long.toHexString(random.nextLong() or (1L shl 62)))
                2 -> key.append("2024-0${1 + random.nextInt(9)}-1${random.nextInt(9)}")
                3 -> key.append("u").append(random.nextInt(99_999)).append("@x.io")
                else -> repeat(3 + random.nextInt(8)) { key.append(LETTERS[random.nextInt(LETTERS.length)]) }
            }
        }
        return key.toString()
    }
}
