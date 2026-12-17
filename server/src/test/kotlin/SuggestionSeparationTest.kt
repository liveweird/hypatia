package ch.nokillswit

import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.OverviewResponse
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.catalog.DuplicateCandidate
import ch.nokillswit.catalog.GraphResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionPage
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive

/**
 * A suggestion is not metadata: nothing that reads the confirmed metadata (lists, filters, the query language, the graph, the
 * overview, duplicate candidates, the MCP tools that read them) reads the `suggestions` table, so an unconfirmed fact never looks
 * confirmed. Part 1 pins SOURCE PATTERNS: no SQL outside `suggestions/` names the table, nothing outside it reaches its Exposed
 * object by any spelling of an import or a qualified name, and the package and its directory agree. Part 2 pins BEHAVIOUR: each
 * surface that shows what is confirmed is asked before and after a person approves, and shows it only after.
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

    // --- Part 2: behaviour -----------------------------------------------------------------------------------------------------

    /** What each surface that shows the confirmed catalog says about the column [sku] and its pending classification, word and link. */
    private class Seen(
        val classifiedList: Boolean,
        val detailClassifications: List<String>,
        val detailDescription: String?,
        val describedList: Boolean,
        val query: Boolean,
        val duplicateEdgeInGraph: Boolean,
        val usage: Int,
        val stillACandidate: Boolean,
        val searchByClassification: Boolean,
        val searchByWord: Boolean,
        val getAssetKeys: Set<String>,
    )

    private suspend fun HttpClient.seen(db: DatabaseResponse, sku: AssetResponse, key: String, word: String, mcp: McpAgent): Seen {
        val classified = get("/api/v1/assets?kind=COLUMN&databaseId=${db.id}&classification=$key&pageSize=100")
        assertEquals(HttpStatusCode.OK, classified.status, classified.bodyAsText())
        val described = get("/api/v1/assets?kind=COLUMN&databaseId=${db.id}&described=true&pageSize=100")
        assertEquals(HttpStatusCode.OK, described.status, described.bodyAsText())
        val detail = assetDetail(sku.id).asset
        val graph = get("/api/v1/graph?databaseId=${db.id}&linkKind=DUPLICATES")
        assertEquals(HttpStatusCode.OK, graph.status, graph.bodyAsText())
        val overview = get("/api/v1/overview").body<OverviewResponse>()
        val candidates = get("/api/v1/duplicate-candidates?databaseId=${db.id}&q=sku").body<PageResponse<DuplicateCandidate>>()
        fun McpOutcome.paths() = items.map { it["path"]!!.jsonPrimitive.content }
        return Seen(
            classifiedList = classified.body<AssetPage>().items.any { it.id == sku.id },
            detailClassifications = detail.classifications.map { it.key } + detail.inheritedClassifications.map { it.key },
            detailDescription = detail.description,
            describedList = described.body<AssetPage>().items.any { it.id == sku.id },
            query = queryPage("MATCH (c:Column) WHERE '$key' IN c.classifications RETURN c").items.any { it.id == sku.id },
            duplicateEdgeInGraph = graph.body<GraphResponse>().edges.any { it.kind == LinkKind.DUPLICATES },
            usage = overview.classifications.single { it.classification.key == key }.columns,
            stillACandidate = candidates.items.any { group -> group.columns.size == 2 && group.linkedIds.isEmpty() },
            searchByClassification = mcp.call("search_assets", mcpArgs("kind" to "COLUMN", "within" to db.name, "classification" to key))
                .paths().contains(sku.path),
            searchByWord = mcp.call("search_assets", mcpArgs("kind" to "COLUMN", "within" to db.name, "q" to word))
                .paths().contains(sku.path),
            getAssetKeys = mcp.call("get_asset", mcpArgs("path" to sku.path)).data.keys,
        )
    }

    @Test
    fun `a waiting classification, description and link show on no surface of the confirmed catalog, and on all once a person approves`() =
        testApplication {
            configureApp("integration.enabled" to "true")
            startApplication()
            val admin = catalogAdmin()
            val tag = UUID.randomUUID().toString().take(8).filter { it.isLetterOrDigit() }.lowercase()
            val db = admin.addDatabase()
            fun table(name: String) = TableSnapshot(
                name,
                columns = listOf(columnOf("id", "integer", nullable = false), columnOf("sku$tag", "text")),
                keys = listOf(pkOf(name, "id")),
            )
            admin.importSchemas(db.id, SchemaSnapshot("public", null, listOf(table("t1"), table("t2"))))
            val classification = admin.addClassification()
            val sku = admin.assetAt(db.id, "${db.name}.public.t1.sku$tag")
            val other = admin.assetAt(db.id, "${db.name}.public.t2.sku$tag")
            val word = "zz${UUID.randomUUID().toString().take(8).filter { it.isLetterOrDigit() }.lowercase()}"
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                val control = admin.seen(db, sku, classification.key, word, agent)
                assertFalse(control.classifiedList || control.query || control.duplicateEdgeInGraph || control.searchByWord, "nothing yet")
                assertTrue(control.stillACandidate, "the two columns are candidates before anybody links them")

                val annotated = agent.call(
                    "annotate_assets",
                    mcpArgs(
                        "items" to listOf(
                            mapOf(
                                "path" to sku.path,
                                "description" to "The $word code",
                                "addClassifications" to listOf(classification.key),
                            ),
                        ),
                    ),
                )
                val linked = agent.call(
                    "add_links",
                    mcpArgs("links" to listOf(mapOf("kind" to "DUPLICATES", "source" to sku.path, "target" to other.path))),
                )
                assertEquals(listOf(2, 1), listOf(annotated.int("suggested"), linked.int("suggested")), "three suggestions wait")

                // Waiting: the confirmed catalog says nothing of any of it.
                val waiting = admin.seen(db, sku, classification.key, word, agent)
                assertFalse(waiting.classifiedList, "the column list filtered by the classification")
                assertEquals(emptyList(), waiting.detailClassifications, "the detail, its own marks and inherited ones")
                assertEquals(null, waiting.detailDescription)
                assertFalse(waiting.describedList)
                assertFalse(waiting.query, "the query language")
                assertFalse(waiting.duplicateEdgeInGraph, "the graph")
                assertEquals(0, waiting.usage, "the overview's usage of the classification")
                assertTrue(waiting.stillACandidate, "the pair is still a duplicate candidate")
                assertFalse(waiting.searchByClassification, "search_assets by classification")
                assertFalse(waiting.searchByWord, "search_assets by a word of the description")
                assertEquals(setOf("path", "kind"), setOf("path", "kind", "description").intersect(waiting.getAssetKeys), "no description")
                assertFalse("classifications" in waiting.getAssetKeys || "links" in waiting.getAssetKeys)
                assertTrue("suggestions" in waiting.getAssetKeys, "what waits is told apart, under its own key")

                // The positive control: the same questions, after a person approved the same three.
                val listed = admin.get("/api/v1/suggestions?databaseId=${db.id}&clientId=${agent.clientId}&pageSize=100")
                val waitingIds = listed.body<SuggestionPage>().items.map { it.id }
                assertEquals(3, waitingIds.size)
                val decision = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(waitingIds))
                assertEquals(HttpStatusCode.OK, decision.status, decision.bodyAsText())
                assertEquals(3, decision.body<SuggestionDecisionResponse>().decided)

                val approved = admin.seen(db, sku, classification.key, word, agent)
                assertTrue(approved.classifiedList)
                assertEquals(listOf(classification.key), approved.detailClassifications)
                assertEquals("The $word code", approved.detailDescription)
                assertTrue(approved.describedList)
                assertTrue(approved.query)
                assertTrue(approved.duplicateEdgeInGraph)
                assertEquals(1, approved.usage)
                assertFalse(approved.stillACandidate, "linked now, no longer a candidate")
                assertTrue(approved.searchByClassification)
                assertTrue(approved.searchByWord)
                assertTrue(setOf("description", "classifications", "links").all { it in approved.getAssetKeys })
                assertFalse("suggestions" in approved.getAssetKeys, "nothing waits any more")
            }
        }
}
