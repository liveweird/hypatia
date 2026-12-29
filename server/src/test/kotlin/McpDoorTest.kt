package ch.nokillswit

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `integration/KeyCatalog.kt` is the one way a tool of a key has to the catalog, so that what a key reaches is judged in one place:
 * outside a short list of files nothing of `integration/` names a service or asks the database itself, and only the sign-in of a key
 * makes a reach. These pin SOURCE PATTERNS; a file joins the list only when no tool can go through it.
 */
class McpDoorTest {
    private val sources: List<File> =
        File("src/main/kotlin/integration").walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** A service, its attribute key or a holder of several, by its class name. */
    private val namesService = Regex("""\b[A-Z]\w*Service(s?Key|s)?\b""")

    /** Those that may: the door, the wiring of the endpoint, and the administration of keys, which no tool reaches. */
    private val besideTheTools = setOf(
        "KeyCatalog.kt", "Integration.kt", "IntegrationClient.kt", "IntegrationClientRoutes.kt", "IntegrationClientService.kt",
        "KeyReachRows.kt",
    )

    /** A statement of its own. */
    private val asksDatabase = Regex("""\b(SqlText|\w+Transaction)\b""")

    /** A reach made here instead of the one the request came with. */
    private val makesReach = Regex("""\bReach\s*\.\s*(Companion\s*\.\s*)?of\b""")

    /** The reach over everything, however it is spelled or imported. `ImportContent.EVERYTHING` is another thing. */
    private val takesEverything =
        Regex("""\bReach\s*\.\s*(Companion\s*\.\s*)?EVERYTHING\b|import ch\.nokillswit\.catalog\.Reach(\.\S+| as \w+)""")

    @Test
    fun `no file a tool can go through names a service class or asks the database itself`() {
        assertEquals(emptySet(), besideTheTools - sources.map { it.name }.toSet(), "a file that is gone leaves the list")
        val tools = sources.filter { it.name !in besideTheTools }
        val expected = listOf("McpReadTools.kt", "McpWriteTools.kt", "McpToadieTools.kt")
        assertTrue(tools.map { it.name }.containsAll(expected), "the sweep must see the tools")
        val found = tools.flatMap { file ->
            listOf(namesService, asksDatabase).flatMap { it.findAll(file.readText()) }.map { "${file.name}: ${it.value}" }
        }
        assertEquals(emptyList(), found, "a tool asks KeyCatalog")
    }

    @Test
    fun `nothing of the integration code takes the reach over everything`() {
        assertTrue(sources.any { it.name == "KeyCatalog.kt" }, "the sweep must see the door")
        assertEquals(emptyList(), sources.filter { takesEverything.containsMatchIn(it.readText()) }.map { it.name })
        // The sign-in reads it from the key's rows; every other file uses that one.
        assertEquals(listOf("IntegrationClientService.kt"), sources.filter { makesReach.containsMatchIn(it.readText()) }.map { it.name })
    }

    @Test
    fun `the patterns see a service and the reach over everything, and not what only resembles them`() {
        listOf("services: IntegrationServices", "val a: AssetService", "attributes[SyncServiceKey]").forEach {
            assertTrue(namesService.containsMatchIn(it), it)
        }
        listOf("catalog.suggest(facts)", "SERVICE_ACCOUNT_EMAIL_DOMAIN", "the service account").forEach {
            assertFalse(namesService.containsMatchIn(it), it)
        }
        listOf("SqlText(\"SELECT 1\")", "suspendTransaction(database) {", "lockingTransaction(database) {").forEach {
            assertTrue(asksDatabase.containsMatchIn(it), it)
        }
        listOf("Reach.of(true, true, emptyMap())", "Reach.Companion.of(").forEach { assertTrue(makesReach.containsMatchIn(it), it) }
        listOf("reach = Reach.EVERYTHING", "Reach.Companion.EVERYTHING", "import ch.nokillswit.catalog.Reach.Companion.EVERYTHING")
            .forEach { assertTrue(takesEverything.containsMatchIn(it), it) }
        listOf("ImportContent.EVERYTHING", "import ch.nokillswit.catalog.Reach", "Reach.of(seesAll, changesAll, listed)").forEach {
            assertFalse(takesEverything.containsMatchIn(it), it)
        }
    }
}
