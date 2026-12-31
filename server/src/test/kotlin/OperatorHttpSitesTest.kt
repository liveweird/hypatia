package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The construction-site pin of the operator-endpoint client. Rules: `.claude/docs/security.md` "Operator-configured outbound HTTP". */
class OperatorHttpSitesTest {

    @Test
    fun `OperatorHttp is built only by its factories, single sign-on's under auth sso and Toadie's under toadie`() {
        val root = Path.of("src/main/kotlin")
        fun sitesOf(use: Regex): List<String> = Files.walk(root).use { stream ->
            stream.filter { it.name.endsWith(".kt") }
                .filter { path -> path.readText().lineSequence().filterNot(::isComment).any { use.containsMatchIn(it) } }
                .map { root.relativize(it).invariantSeparatorsPathString }
                .toList()
        }

        // The constructor has no address rule.
        val factories = listOf("infra/fetch/OperatorHttp.kt")
        assertEquals(factories, sitesOf(Regex("""\bOperatorHttp\s*\(""")), "OperatorHttp is built by its factories only (security.md)")

        for ((factory, taker) in listOf("forSso" to "auth/sso/", "forSsoTest" to "auth/sso/", "forToadie" to "toadie/")) {
            val sites = sitesOf(Regex("""\b$factory\b"""))
            val stray = sites.filterNot { it in factories || it.startsWith(taker) }
            assertEquals(emptyList(), stray, "OperatorHttp.$factory may be taken only under $taker (security.md)")
            assertTrue(factories.all { it in sites }, "the pin looks for the name the factory has")
            assertTrue(sites.any { it.startsWith(taker) }, "the wiring under $taker takes $factory")
        }
    }

    /** A KDoc or line comment line: prose that names the class is not a construction. */
    private fun isComment(line: String): Boolean = line.trimStart().let { it.startsWith("*") || it.startsWith("//") || it.startsWith("/*") }
}
