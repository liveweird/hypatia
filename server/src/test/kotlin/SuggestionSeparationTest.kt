package ch.nokillswit

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A suggestion is not metadata: nothing that reads the confirmed metadata (lists, filters, the query language, the graph, the
 * overview, duplicate candidates) reads the `suggestions` table, so an unconfirmed fact never looks confirmed. Until the steps that
 * add behaviour tests exist, this pins SOURCE PATTERNS, not behaviour: no SQL outside `suggestions/` names the table, nothing
 * outside it reaches its Exposed object by any spelling of an import or a qualified name, and the package and its directory agree.
 */
class SuggestionSeparationTest {
    /** The table in SQL: after a keyword that takes one, or after a comma (`FROM assets a, suggestions s`). */
    private val mentionsTable = Regex("""(\b(FROM|JOIN|INTO|UPDATE|USING|TABLE)\s+|,\s*)suggestions\b""", RegexOption.IGNORE_CASE)

    /** The Exposed object, however it is imported or spelled: by name, aliased, through a wildcard or the package, or qualified. */
    private val reachesObject = Regex(
        """^import ch\.nokillswit\.suggestions(\.\*|\.Suggestions\b.*| as .*)?$|\bsuggestions\.Suggestions\b""",
        RegexOption.MULTILINE,
    )

    private val declaresPackage = Regex("""^package ch\.nokillswit\.suggestions\s*$""", RegexOption.MULTILINE)

    private fun leaks(text: String) = mentionsTable.containsMatchIn(text) || reachesObject.containsMatchIn(text)

    @Test
    fun `no code outside the suggestions package reads or writes the table`() {
        val root = Path.of("src/main/kotlin")
        val sources = Files.walk(root).use { paths -> paths.filter { it.extension == "kt" }.toList() }
        assertTrue(sources.size > 100, "the sweep must see the whole server, saw ${sources.size} files")
        fun inPackageDirectory(path: Path) = "/suggestions/" in "/" + root.relativize(path).invariantSeparatorsPathString

        val (inside, outside) = sources.partition(::inPackageDirectory)
        assertTrue(inside.isNotEmpty() && outside.any { it.fileName.toString() == "MetadataWrites.kt" }, "the sweep must reach both sides")
        // A file elsewhere that declares the package would see the object without importing it.
        assertEquals(emptyList(), outside.filter { declaresPackage.containsMatchIn(Files.readString(it)) }.map(Path::toString))
        assertTrue(inside.all { declaresPackage.containsMatchIn(Files.readString(it)) }, "every file of suggestions/ declares its package")

        val offenders = outside.filter { leaks(Files.readString(it)) }
        assertEquals(emptyList(), offenders.map { root.relativize(it).invariantSeparatorsPathString })
    }

    @Test
    fun `the patterns see the table however the statement is laid out and not a name that only starts like it`() {
        listOf(
            "SELECT id FROM suggestions s WHERE",
            "... JOIN\n    suggestions x ON",
            "insert into  suggestions (client_id)",
            "UPDATE suggestions SET",
            "DELETE FROM assets a USING suggestions s WHERE",
            "LOCK TABLE suggestions IN",
            "SELECT 1 FROM assets a, suggestions s WHERE a.id = s.asset_id",
            "SELECT 1 FROM assets a,\n suggestions s",
        ).forEach { assertTrue(leaks(it), it) }
        listOf("FROM suggestions_archive", "saved suggestions are not in the catalog", "the suggestions it made").forEach {
            assertFalse(leaks(it), it)
        }
    }

    @Test
    fun `the patterns see the object by every spelling of its import and by its qualified name`() {
        listOf(
            "import ch.nokillswit.suggestions.Suggestions",
            "import ch.nokillswit.suggestions.Suggestions as Queue",
            "import ch.nokillswit.suggestions.*",
            "import ch.nokillswit.suggestions as agents",
            "val rows = ch.nokillswit.suggestions.Suggestions.selectAll()",
            "val rows = suggestions.Suggestions.selectAll()",
        ).forEach { assertTrue(leaks(it), it) }
        listOf(
            "import ch.nokillswit.suggestions.SuggestionService",
            "import ch.nokillswit.suggestions.SuggestionServiceKey",
            "import ch.nokillswit.suggestions.SuggestedFact",
        ).forEach { assertFalse(leaks(it), it) }
    }
}
