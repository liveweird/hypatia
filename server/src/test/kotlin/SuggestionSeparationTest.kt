package ch.nokillswit

import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.OwnerResponse
import io.ktor.client.request.delete
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageCheckPage
import ch.nokillswit.catalog.LineagePathsResponse
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.OverviewResponse
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.paging.PageResponse
import ch.nokillswit.catalog.DuplicateCandidate
import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.GraphResponse
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.suggestions.SuggestedReferenceAddition
import ch.nokillswit.suggestions.SuggestedReferenceRemoval
import ch.nokillswit.suggestions.SuggestionServiceKey
import ch.nokillswit.suggestions.SuggestedGraphLinks
import ch.nokillswit.suggestions.SuggestedGraphLinksRequest
import ch.nokillswit.suggestions.SuggestionApproveRequest
import ch.nokillswit.suggestions.SuggestionDecisionResponse
import ch.nokillswit.suggestions.SuggestionPage
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import kotlin.io.path.extension
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * A suggestion is not metadata: no surface that shows the confirmed metadata (lists, filters, the query language, the graph, the
 * overview, duplicate candidates, the MCP tools that read them) shows the CONTENT of a suggestion, so an unconfirmed fact never looks
 * confirmed. There is ONE named exception to "nothing reads the table": a person's list of tables or columns may be narrowed to those
 * that have something waiting (`hasWaitingSuggestions`) and told how many (`GET /api/v1/suggestions/counts`), and then it still shows
 * no text of any suggestion. The filter is for people: the graph, the query language, saved queries and the tools of a key do not
 * have it: a key cannot search, filter or enumerate by what waits (only the per-asset number `suggestionsOfOthers` of `get_asset` exists).
 * The SECOND named exception, also for people only: the graph may ask for the lines that waiting link suggestions make between the nodes
 * it shows (`POST /api/v1/graph/suggested-links`), told as where a line runs, its kind, add or remove and how many, and never what was
 * suggested. It is a read of its own: `GET /api/v1/graph` answers the same whether or not anything waits, and no tool of a key, no
 * query and no saved query has it.
 *
 * Part 1 pins SOURCE PATTERNS: no SQL outside `suggestions/` names the table, nothing outside it reaches its Exposed object by any
 * spelling of an import or a qualified name, the package and its directory agree, and the one exception is reached from one place.
 * Part 2 pins BEHAVIOUR: each surface that shows what is confirmed is asked before and after a person approves, and shows it only
 * after; the list with the exception's filter finds the asset and carries nothing suggested; the others do not have the filter.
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
    fun `the one exception, the filter of the list of tables and columns, is reached from the asset filter and nowhere else`() {
        val root = Path.of("src/main/kotlin")
        val sources = Files.walk(root).use { paths -> paths.filter { it.extension == "kt" }.toList() }
        fun relative(path: Path) = root.relativize(path).invariantSeparatorsPathString
        val naming = Regex("""hasWaitingSuggestions|waitingSuggestions|waitingCounts|SuggestionCounts""")
        val outside = sources.filter { !relative(it).startsWith("suggestions/") && naming.containsMatchIn(Files.readString(it)) }
        assertEquals(listOf("catalog/AssetFilter.kt"), outside.map(::relative), "the graph, the query language, the tools: none")

        // Within it only the asset list's own parameters set the flag; `assetFilter`, which the graph reads too, does not.
        val filterSource = Files.readString(root.resolve("catalog/AssetFilter.kt"))
        val sets = Regex("""hasWaitingSuggestions\s*=""").findAll(filterSource).toList()
        assertEquals(1, sets.size, "the flag is set in one place")
        assertTrue(sets.single().range.first > filterSource.indexOf("fun Parameters.assetListFilter()"), "and it is the list's")
    }

    @Test
    fun `suggested lines of the graph are named in the suggestions package only, and the graph does not know them`() {
        val root = Path.of("src/main/kotlin")
        val sources = Files.walk(root).use { paths -> paths.filter { it.extension == "kt" }.toList() }
        fun relative(path: Path) = root.relativize(path).invariantSeparatorsPathString
        val naming =
            Regex("""suggestedGraphLinks|SuggestedGraphLink|SuggestedLinkScope|SuggestedLinkAction|suggested-links|linkFromId|linkToId""")
        val outside = sources.filter { !relative(it).startsWith("suggestions/") && naming.containsMatchIn(Files.readString(it)) }
        assertEquals(emptyList(), outside.map(::relative), "the graph, the query language, the tools: none")
        assertEquals(
            listOf("suggestions/SuggestionRoutes.kt"),
            sources.filter { Files.readString(it).contains("/api/v1/graph/suggested-links") }.map(::relative),
            "its one route is registered with the suggestions' routes, not the graph's",
        )
        // The code of the graph and of lineage never mentions a suggestion, so their answers cannot depend on what waits.
        listOf(
            "catalog/Graph.kt", "catalog/GraphRoutes.kt", "catalog/Lineage.kt", "catalog/LineageRoutes.kt", "catalog/LineagePaths.kt",
            "catalog/LineagePathSearch.kt", "catalog/LineageChecks.kt", "catalog/LineageExemptions.kt",
            "catalog/LineageCheckRoutes.kt",
        ).forEach { assertFalse(Files.readString(root.resolve(it)).contains("uggest", ignoreCase = true), it) }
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
        val getAssetLinkKinds: List<String>,
        val lineageMarks: List<UInt>,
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
        val lineage = get("/api/v1/lineage?databaseId=${db.id}").body<LineageResponse>()
        assertTrue(lineage.tables.any { table -> table.columns.any { it.id == sku.id } }, "the control: lineage lists the column")
        val asset = mcp.call("get_asset", mcpArgs("path" to sku.path)).data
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
            getAssetKeys = asset.keys,
            getAssetLinkKinds = asset["links"]?.jsonArray.orEmpty().map { it.jsonObject["kind"]!!.jsonPrimitive.content },
            lineageMarks = lineage.classifications.filter { it.classification.key == key }
                .flatMap { entry -> entry.tableIds + entry.columnIds + entry.toCheck.flatMap { listOf(it.fromId, it.toId) } },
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
            val source = TableSnapshot(
                "t3",
                columns = listOf(columnOf("id", "integer", nullable = false), columnOf("raw$tag", "text")),
                keys = listOf(pkOf("t3", "id")),
            )
            admin.importSchemas(db.id, SchemaSnapshot("public", null, listOf(table("t1"), table("t2"), source)))
            val classification = admin.addClassification()
            val sku = admin.assetAt(db.id, "${db.name}.public.t1.sku$tag")
            val other = admin.assetAt(db.id, "${db.name}.public.t2.sku$tag")
            // Confirmed lineage, so that the lineage read lists the column whatever waits about it.
            admin.link(LinkKind.DERIVED_FROM, sku.id, admin.assetAt(db.id, "${db.name}.public.t3.raw$tag").id)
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
                assertFalse("classifications" in waiting.getAssetKeys)
                assertEquals(listOf("DERIVED_FROM"), waiting.getAssetLinkKinds, "the confirmed link only")
                assertEquals(emptyList(), waiting.lineageMarks, "the lineage read")
                assertTrue("suggestions" in waiting.getAssetKeys, "what waits is told apart, under its own key")

                // The one exception: the person's list narrowed to what has something waiting finds the asset, and carries none of it.
                val flagged = admin.get("/api/v1/assets?kind=COLUMN&databaseId=${db.id}&hasWaitingSuggestions=true&pageSize=100")
                assertEquals(HttpStatusCode.OK, flagged.status, flagged.bodyAsText())
                val flaggedText = flagged.bodyAsText()
                val flaggedItems = flagged.body<AssetPage>().items
                assertEquals(setOf(sku.id, other.id), flaggedItems.map { it.id }.toSet(), "the column, and the one a link ends at")
                val found = flaggedItems.single { it.id == sku.id }
                assertEquals(null, found.description, "no suggested description")
                assertEquals(emptyList(), found.classifications.map { it.key } + found.inheritedClassifications.map { it.key })
                assertFalse(word in flaggedText || classification.key in flaggedText, "nothing suggested is in the response")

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
                assertTrue(setOf("description", "classifications").all { it in approved.getAssetKeys })
                assertEquals(setOf("DERIVED_FROM", "DUPLICATES"), approved.getAssetLinkKinds.toSet())
                assertEquals(listOf(sku.id), approved.lineageMarks)
                assertFalse("suggestions" in approved.getAssetKeys, "nothing waits any more")
                val after = admin.get("/api/v1/assets?kind=COLUMN&databaseId=${db.id}&hasWaitingSuggestions=true&pageSize=100")
                assertEquals(emptyList(), after.body<AssetPage>().items, "decided, so nothing waits any more")
            }
        }

    @Test
    fun `a waiting correction of a link shows on no surface of the confirmed catalog, and on all once a person approves`() =
        testApplication {
            configureApp("integration.enabled" to "true")
            startApplication()
            val admin = catalogAdmin()
            val db = admin.addDatabase()
            fun table(name: String) = TableSnapshot(name, columns = listOf(columnOf("id", "integer", nullable = false)))
            admin.importSchemas(db.id, SchemaSnapshot("public", null, listOf("a", "b").map(::table)))
            val a = admin.assetAt(db.id, "${db.name}.public.a.id")
            val b = admin.assetAt(db.id, "${db.name}.public.b.id")
            val linkId = admin.link(LinkKind.DERIVED_FROM, a.id, b.id)
            val link = admin.get("/api/v1/assets/${a.id}/links").body<LinkList>().items.single { it.id == linkId }
            settle()
            val word = "zz${UUID.randomUUID().toString().take(8).filter { it.isLetterOrDigit() }.lowercase()}"
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                suspend fun surfaces(): List<String> = listOf(
                    admin.get("/api/v1/assets/${a.id}/links").bodyAsText(),
                    admin.get("/api/v1/graph?databaseId=${db.id}&level=COLUMN").bodyAsText(),
                    admin.get("/api/v1/lineage?databaseId=${db.id}").bodyAsText(),
                    // Without the key's own suggestions, which are told apart under their own key.
                    JsonObject(agent.call("get_asset", mcpArgs("path" to a.path)).data - "suggestions").toString(),
                )
                val before = surfaces()
                withSuggestingKey { key ->
                    val id = key.correct(link, "The $word words", LinkTransformation.AGGREGATED)

                    assertEquals(before, surfaces().map { it.replace(Regex(""",?"suggestionsOfOthers":1"""), "") })

                    val decision = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(listOf(id)))
                    assertEquals(HttpStatusCode.OK, decision.status, decision.bodyAsText())
                    val after = surfaces()
                    assertTrue(listOf(0, 3).all { word in after[it] }, "the link's note, to a person and to a key")
                    assertTrue(listOf(0, 3).all { "AGGREGATED" in after[it] })
                }
            }
        }

    @Test
    fun `a waiting classification neither settles a result to check nor makes one, and both change once a person approves`() =
        testApplication {
            configureApp("integration.enabled" to "true")
            startApplication()
            val admin = catalogAdmin()
            val db = admin.addDatabase()
            fun table(name: String) = TableSnapshot(name, columns = listOf(columnOf("id", "integer", nullable = false)))
            admin.importSchemas(db.id, SchemaSnapshot("public", null, listOf("a", "b", "c", "d").map(::table)))
            suspend fun column(table: String) = admin.assetAt(db.id, "${db.name}.public.$table.id")
            val a = column("a")
            val b = column("b")
            val c = column("c")
            val d = column("d")
            // Two flows: `b` from the marked `a`, and `d` from `c`, which nobody has marked yet.
            admin.link(LinkKind.DERIVED_FROM, b.id, a.id)
            admin.link(LinkKind.DERIVED_FROM, d.id, c.id)
            val classification = admin.addClassification()
            admin.annotateAsset(a, classificationIds = listOf(classification.id))
            // What the lineage read and the list of the results to check say, which is the same.
            suspend fun toCheck(): List<Pair<UInt, UInt>> {
                val picture = admin.get("/api/v1/lineage?databaseId=${db.id}").body<LineageResponse>()
                    .classifications.single { it.classification.id == classification.id }.toCheck.map { it.fromId to it.toId }
                val listed = admin.get("/api/v1/lineage/checks?classification=${classification.key}").body<LineageCheckPage>()
                assertEquals(picture, listed.items.map { it.from.id to it.to.id })
                assertEquals(picture.size.toLong(), listed.total)
                return picture
            }

            withMcpAgent(IntegrationScope.WRITE) { agent ->
                val annotated = agent.call(
                    "annotate_assets",
                    mcpArgs(
                        "items" to listOf(b, c).map { mapOf("path" to it.path, "addClassifications" to listOf(classification.key)) } +
                            mapOf("path" to a.path, "removeClassifications" to listOf(classification.key)),
                    ),
                )
                assertEquals(3, annotated.int("suggested"))
                assertEquals(listOf(a.id to b.id), toCheck(), "what waits on `a`, `b` and `c` takes nothing away, settles and asks nothing")
                // And a person's decision that a result does not need it is judged by the confirmed marks alone.
                suspend fun decide(from: UInt, to: UInt) =
                    admin.postJson("/api/v1/lineage/exemptions", LineageExemptionRequest(from, to, classification.id))
                assertEquals(HttpStatusCode.Conflict, decide(c.id, d.id).status, "the mark that waits on `c` asks nothing")
                val decided = decide(a.id, b.id)
                assertEquals(HttpStatusCode.Created, decided.status, "the mark that waits on `b` settles nothing")
                val decision = decided.body<LineageExemptionResponse>().id
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/lineage/exemptions/$decision").status)

                val waiting = admin.get("/api/v1/suggestions?databaseId=${db.id}&clientId=${agent.clientId}")
                    .body<SuggestionPage>().items.map { it.id }
                val approval = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(waiting))
                assertEquals(3, approval.body<SuggestionDecisionResponse>().decided)
                assertEquals(listOf(c.id to d.id), toCheck())
            }
        }

    @Test
    fun `an owner that waits shows on no surface of the confirmed catalog, and on all once a person approves`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val owner = admin.createOwner()
        // Confirmed lineage, so that the lineage read lists the table whatever waits about it.
        admin.link(LinkKind.DERIVED_FROM, table.id, admin.assetAt(db.id, "${db.name}.public.customers").id)

        class OwnerSeen(
            val ownerOnDetail: String?,
            val filteredByOwner: Boolean,
            val unowned: Boolean,
            val query: Boolean,
            val ownedTables: Int,
            val graphOwner: String?,
            val searchByOwner: Boolean,
            val getAssetOwner: String?,
            val lineageOwner: String?,
        )

        suspend fun seen(mcp: McpAgent): OwnerSeen {
            val graph = admin.get("/api/v1/graph?databaseId=${db.id}")
            assertEquals(HttpStatusCode.OK, graph.status, graph.bodyAsText())
            fun McpOutcome.paths() = items.map { it["path"]!!.jsonPrimitive.content }
            val lineage = admin.get("/api/v1/lineage?databaseId=${db.id}").body<LineageResponse>()
            assertTrue(lineage.tables.any { it.id == table.id }, "the control: lineage lists the table")
            return OwnerSeen(
                ownerOnDetail = admin.assetDetail(table.id).asset.let { it.owner?.key ?: it.inheritedOwner?.owner?.key },
                filteredByOwner = admin.get("/api/v1/assets?kind=TABLE&databaseId=${db.id}&owner=${owner.key}").body<AssetPage>()
                    .items.any { it.id == table.id },
                unowned = admin.get("/api/v1/assets?kind=TABLE&databaseId=${db.id}&unowned=true").body<AssetPage>()
                    .items.any { it.id == table.id },
                query = admin.queryPage("MATCH (t:Table) WHERE t.ownOwner = '${owner.key}' RETURN t").items.any { it.id == table.id },
                ownedTables = admin.get("/api/v1/overview").body<OverviewResponse>().ownedTables,
                graphOwner = graph.body<GraphResponse>().nodes.firstOrNull { it.id == table.id }?.owner?.key,
                searchByOwner = mcp.call("search_assets", mcpArgs("kind" to "TABLE", "within" to db.name, "owner" to owner.key))
                    .paths().contains(table.path),
                getAssetOwner = mcp.call("get_asset", mcpArgs("path" to table.path)).text("owner"),
                lineageOwner = lineage.owners.firstOrNull { table.id in it.tableIds }?.owner?.key,
            )
        }

        withMcpAgent(IntegrationScope.WRITE) { agent ->
            val before = seen(agent)
            assertTrue(before.unowned, "the control: nothing yet")

            val made = agent.call("annotate_assets", mcpArgs("items" to listOf(mapOf("path" to table.path, "owner" to owner.key))))
            assertEquals(1, made.int("suggested"))

            val waiting = seen(agent)
            assertEquals(null, waiting.ownerOnDetail, "the detail, its own owner and the inherited one")
            assertFalse(waiting.filteredByOwner, "the list filtered by the owner")
            assertTrue(waiting.unowned, "the list of tables without one")
            assertFalse(waiting.query, "the query language")
            assertEquals(before.ownedTables, waiting.ownedTables, "the overview")
            assertEquals(null, waiting.graphOwner, "the graph node")
            assertFalse(waiting.searchByOwner, "search_assets by owner")
            assertEquals(null, waiting.getAssetOwner, "get_asset keeps the owner apart from what waits")
            assertEquals(null, waiting.lineageOwner, "the lineage read")
            val flagged = admin.get("/api/v1/assets?kind=TABLE&databaseId=${db.id}&hasWaitingSuggestions=true")
            assertEquals(listOf(table.id), flagged.body<AssetPage>().items.map { it.id })
            assertFalse(owner.key in flagged.bodyAsText(), "the one exception shows that something waits and never what")

            val waitingIds = admin.get("/api/v1/suggestions?databaseId=${db.id}&clientId=${agent.clientId}")
                .body<SuggestionPage>().items.map { it.id }
            val decision = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(waitingIds))
            assertEquals(1, decision.body<SuggestionDecisionResponse>().decided)

            val approved = seen(agent)
            assertEquals(owner.key, approved.ownerOnDetail)
            assertTrue(approved.filteredByOwner)
            assertFalse(approved.unowned)
            assertTrue(approved.query)
            assertEquals(before.ownedTables + 1, approved.ownedTables)
            assertEquals(owner.key, approved.graphOwner)
            assertTrue(approved.searchByOwner)
            assertEquals(owner.key, approved.getAssetOwner)
            assertEquals(owner.key, approved.lineageOwner)
        }
    }

    @Test
    fun `an owner that waits gives nothing beside the one Toadie gives, which counts until a person approves`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie("integration.enabled" to "true")
            val (admin, adminId) = administratorAndId()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val paid = admin.tiedOwner(payments)
            val suggested = admin.createOwner()
            val db = admin.shopDatabase()
            val table = admin.assetAt(db.id, "${db.name}.public.orders")
            admin.say(table.id, store)
            val agent = agent(adminId)
            val ownedTables = admin.get("/api/v1/overview").body<OverviewResponse>().ownedTables

            suspend fun assertOwnedBy(owner: OwnerResponse, other: OwnerResponse) {
                val orders = setOf(table.path)
                assertEquals(orders, admin.listed(db.id, AssetKind.TABLE, "owner=${owner.key}"))
                assertEquals(emptySet(), admin.listed(db.id, AssetKind.TABLE, "owner=${other.key}"))
                assertFalse(table.path in admin.listed(db.id, AssetKind.TABLE, "unowned=true"))
                assertEquals(orders, admin.asked(db.name, AssetKind.TABLE, "x.owner = '${owner.key}'"))
                assertEquals(orders, admin.asked(db.name, AssetKind.TABLE, "x.toadieOwner = '${paid.key}'"))
                assertEquals(ownedTables, admin.get("/api/v1/overview").body<OverviewResponse>().ownedTables)
                val search = mcpArgs("kind" to "TABLE", "within" to db.name, "owner" to other.key)
                assertEquals(emptyList(), agent.call("search_assets", search).items)
                val read = admin.assetDetail(table.id).asset
                assertEquals(paid.key, read.toadieOwner?.owner?.key)
                assertEquals(owner.key, (read.owner ?: read.toadieOwner?.owner)?.key)
                val shown = agent.call("get_asset", mcpArgs("path" to table.path))
                assertEquals(paid.key, shown.text("toadieOwner"))
                assertEquals(owner.key.takeIf { it != paid.key }, shown.text("owner"))
                assertNull(shown.text("inheritedOwner"))
            }

            val item = mapOf("path" to table.path, "owner" to suggested.key)
            assertEquals(1, agent.call("annotate_assets", mcpArgs("items" to listOf(item))).int("suggested"))
            assertOwnedBy(paid, suggested)
            assertEquals(emptySet(), admin.asked(db.name, AssetKind.TABLE, "x.ownOwner IS NOT NULL"))

            val waiting = admin.get("/api/v1/suggestions?databaseId=${db.id}").body<SuggestionPage>().items.map { it.id }
            val decision = admin.postJson("/api/v1/suggestions/approve", SuggestionApproveRequest(waiting))
            assertEquals(1, decision.body<SuggestionDecisionResponse>().decided)
            assertOwnedBy(suggested, paid)
        }
    }

    @Test
    fun `a waiting reference to Toadie changes no answer of the confirmed catalog, and one a person adds changes them all`() =
        testApplication {
            ScheduledCopyDatabase.emptyCopy()
            val fixture = ToadieOwnerFixture()
            with(fixture) {
                readingToadie("integration.enabled" to "true")
                val (admin, adminId) = administratorAndId()
                val payments = team("payments")
                val store = entity("store", payments)
                val other = entity("other", payments)
                toadieSays(payments, store, other)
                val paid = admin.tiedOwner(payments)
                val db = admin.shopDatabase()
                val orders = admin.assetAt(db.id, "${db.name}.public.orders")
                val customers = admin.assetAt(db.id, "${db.name}.public.customers")
                val view = admin.assetAt(db.id, "${db.name}.public.order_totals")
                // One without an owner, one whose owner somebody set (Toadie would ask about it), one with a reference to remove.
                admin.setOwner(customers.id, admin.createOwner().id)
                val said = admin.say(view.id, other)
                admin.link(LinkKind.DERIVED_FROM, orders.id, customers.id)
                val agent = agent(adminId)

                suspend fun query(condition: String) =
                    admin.asked(db.name, AssetKind.TABLE, condition).sorted().toString()
                suspend fun surfaces(): Map<String, String> {
                    suspend fun read(path: String) = admin.get(path).let {
                        assertEquals(HttpStatusCode.OK, it.status, "$path: ${it.bodyAsText()}")
                        it.bodyAsText()
                    }
                    val tables = "/api/v1/assets?kind=TABLE&databaseId=${db.id}&pageSize=100"
                    return mapOf(
                        "the page of the table without an owner" to read("/api/v1/assets/${orders.id}"),
                        "the page of the table with one, and its question" to read("/api/v1/assets/${customers.id}"),
                        "the open owner questions" to read("/api/v1/owner-questions"),
                        "the list by owner" to read("$tables&owner=${paid.key}"),
                        "the list without an owner" to read("$tables&unowned=true"),
                        "the references of the asset" to read("/api/v1/assets/${orders.id}/toadie-references"),
                        "the page of the entity" to
                            read("/api/v1/toadie-references?blueprint=${store.blueprint}&identifier=${store.identifier}"),
                        "a query by reference" to query("'${store.blueprint} ${store.identifier}' IN x.toadieSameAs"),
                        "a query by owner" to query("x.owner = '${paid.key}'"),
                        "the graph" to read("/api/v1/graph?databaseId=${db.id}&level=TABLE"),
                        "lineage" to read("/api/v1/lineage?databaseId=${db.id}"),
                        "the overview" to read("/api/v1/overview"),
                        // Without the key's own suggestions, which are told apart under their own key.
                        "get_asset" to JsonObject(agent.call("get_asset", mcpArgs("path" to orders.path)).data - "suggestions").toString(),
                        "search_assets" to agent
                            .call("search_assets", mcpArgs("kind" to "TABLE", "within" to db.name, "owner" to paid.key)).data.toString(),
                    )
                }
                val before = surfaces()
                fun changed(now: Map<String, String>): Set<String> = before.keys.filterTo(LinkedHashSet()) { before[it] != now[it] }
                val viewBefore = admin.get("/api/v1/assets/${view.id}").bodyAsText()

                val same = ToadieReferenceRequest(ToadieReferenceKind.SAME, store.blueprint, store.identifier)
                val made = app.attributes[SuggestionServiceKey].suggest(
                    agent.clientId, agent.serviceUserId,
                    listOf(
                        SuggestedReferenceAddition(orders.id, same), SuggestedReferenceAddition(customers.id, same),
                        SuggestedReferenceRemoval(said.id),
                    ),
                    Reach.EVERYTHING,
                )
                assertEquals(3, made.suggested)

                assertEquals(emptySet(), changed(surfaces()))
                assertEquals(viewBefore, admin.get("/api/v1/assets/${view.id}").bodyAsText(), "a removal that waits removes nothing")
                assertTrue("suggestions" in agent.call("get_asset", mcpArgs("path" to orders.path)).data, "the key sees that its own waits")

                // The positive control: the same references, said by a person.
                admin.say(orders.id, store)
                admin.say(customers.id, store)
                assertEquals(before.keys, changed(surfaces()))
                admin.unsay(said.id)
                assertNotEquals(viewBefore, admin.get("/api/v1/assets/${view.id}").bodyAsText())
            }
        }

    @Test
    fun `the graph, the query language and the tools of a key do not have the filter, so an agent cannot learn what waits`() =
        testApplication {
            configureApp("integration.enabled" to "true")
            startApplication()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val customers = admin.assetAt(db.id, "${db.name}.public.customers")
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                withMcpAgent(IntegrationScope.WRITE) { other ->
                    val made = other.call(
                        "annotate_assets",
                        mcpArgs("items" to listOf(mapOf("path" to customers.path, "description" to "Written by another key"))),
                    )
                    assertEquals(1, made.int("suggested"))
                    assertEquals(
                        listOf(customers.id),
                        admin.get("/api/v1/assets?databaseId=${db.id}&hasWaitingSuggestions=true").body<AssetPage>().items.map { it.id },
                        "a person's list finds it",
                    )

                    // The graph reads the same parameters as the list, except this one.
                    suspend fun nodes(extra: String) = admin.get("/api/v1/graph?databaseId=${db.id}$extra").also {
                        assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText())
                    }.body<GraphResponse>().nodes.map { it.id }.toSet()
                    val everyTable = nodes("")
                    assertTrue(everyTable.size > 1)
                    assertEquals(everyTable, nodes("&hasWaitingSuggestions=true"), "ignored, as any parameter it does not know")
                    assertEquals(everyTable, nodes("&hasWaitingSuggestions=false"))

                    // The query language has no word for it, and does not tell it in its vocabulary.
                    listOf("t.hasWaitingSuggestions", "t.waitingSuggestions", "t.suggestions", "t.pendingSuggestions").forEach {
                        val refused = admin.runQuery("MATCH (t:Table) WHERE $it = true RETURN t")
                        assertEquals(HttpStatusCode.BadRequest, refused.status, "$it: ${refused.bodyAsText()}")
                    }
                    assertFalse(admin.get("/api/v1/query/vocabulary").bodyAsText().contains("uggest"), "the vocabulary of the language")

                    // The tool of the other key's neighbour ignores the argument: the same tables, waiting or not.
                    val plain = agent.call("search_assets", mcpArgs("kind" to "TABLE", "within" to db.name))
                    assertFalse(plain.isError, plain.message)
                    listOf(true, false).forEach { flag ->
                        val args = mcpArgs("kind" to "TABLE", "within" to db.name, "hasWaitingSuggestions" to flag)
                        val asked = agent.call("search_assets", args)
                        assertFalse(asked.isError, asked.message)
                        assertEquals(plain.items.map { it["path"] }, asked.items.map { it["path"] }, "hasWaitingSuggestions=$flag")
                    }
                    assertEquals(AssetKind.TABLE.name, plain.items.first()["kind"]!!.jsonPrimitive.content)
                }
            }
        }

    @Test
    fun `a waiting classification neither settles a step of a path nor asks for one`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val name = admin.assetAt(db.id, "${db.name}.public.customers.name")
        val total = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val next = admin.assetAt(db.id, "${db.name}.public.orders.customer_id")
        // Stored from the result to its source.
        admin.link(LinkKind.DERIVED_FROM, total.id, name.id)
        admin.link(LinkKind.DERIVED_FROM, next.id, total.id)
        val classification = admin.addClassification()
        admin.annotateAsset(name, classificationIds = listOf(classification.id))
        val path = "/api/v1/lineage/paths?level=COLUMN&fromId=${name.id}"
        suspend fun body() = admin.get(path).also { assertEquals(HttpStatusCode.OK, it.status, it.bodyAsText()) }.bodyAsText()
        val before = body()
        withMcpAgent(IntegrationScope.WRITE) { agent ->
            // It would settle the first step, and make the second one to check.
            val item = mapOf("path" to total.path, "addClassifications" to listOf(classification.key))
            assertEquals(1, agent.call("annotate_assets", mcpArgs("items" to listOf(item))).int("suggested"))
            assertEquals(before, body())
        }
        val steps = admin.get(path).body<LineagePathsResponse>().steps.associate { (it.fromId to it.toId) to it.toCheck }
        assertEquals(listOf(classification.id), steps[name.id to total.id])
        assertEquals(emptyList(), steps[total.id to next.id])
    }

    @Test
    fun `the graph answers the same whether or not link suggestions wait or their lines were asked for, and no key has them`() =
        testApplication {
            configureApp("integration.enabled" to "true")
            startApplication()
            val admin = catalogAdmin()
            val db = admin.shopDatabase()
            val customers = admin.assetAt(db.id, "${db.name}.public.customers")
            val orders = admin.assetAt(db.id, "${db.name}.public.orders")
            val view = admin.assetAt(db.id, "${db.name}.public.order_totals")
            val name = admin.assetAt(db.id, "${db.name}.public.customers.name").id
            val total = admin.assetAt(db.id, "${db.name}.public.orders.total").id
            val person = admin.addLink(LinkKind.DUPLICATES, minOf(name, total), maxOf(name, total))
            val graphs = listOf(
                "/api/v1/graph?databaseId=${db.id}&level=SCHEMA",
                "/api/v1/graph?databaseId=${db.id}&level=TABLE",
                "/api/v1/graph?databaseId=${db.id}&level=TABLE&linkedOnly=true",
                "/api/v1/graph?level=COLUMN&focusId=${orders.id}&depth=2",
                "/api/v1/graph?level=TABLE&focusId=${customers.id}&depth=3",
                "/api/v1/lineage?databaseId=${db.id}",
                "/api/v1/lineage?focusId=${view.id}&upstream=2&downstream=2",
                "/api/v1/lineage/paths?databaseId=${db.id}",
                "/api/v1/lineage/paths?level=COLUMN&fromId=${customers.id}",
            )
            suspend fun bodies() = graphs.map { path ->
                val response = admin.get(path)
                assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
                response.bodyAsText()
            }
            val before = bodies()
            withMcpAgent(IntegrationScope.WRITE) { agent ->
                val linked = agent.call(
                    "add_links",
                    mcpArgs(
                        "links" to listOf(
                            mapOf("kind" to "DERIVED_FROM", "source" to customers.path, "target" to view.path),
                            mapOf("kind" to "REFERENCES", "source" to "${orders.path}.customer_id", "target" to "${customers.path}.email"),
                        ),
                    ),
                )
                assertEquals(2, linked.int("suggested"))
                val removed = agent.call("remove_link", mcpArgs("linkId" to person.id.toInt()))
                assertFalse(removed.isError, removed.message)
                assertEquals(before, bodies(), "the graph, at every level and with a focus, and lineage are as they were")

                // The lines are there for a person who asks, and asking changes nothing of the graph.
                val tables = admin.get("/api/v1/assets?kind=TABLE&databaseId=${db.id}&pageSize=100").body<AssetPage>().items.map { it.id }
                val lines = admin.postJson("/api/v1/graph/suggested-links", SuggestedGraphLinksRequest(GraphLevel.TABLE, tables))
                assertEquals(HttpStatusCode.OK, lines.status, lines.bodyAsText())
                assertTrue(lines.body<SuggestedGraphLinks>().lines.isNotEmpty(), "something waits, and a person sees where")
                assertEquals(before, bodies(), "still as it was")

                // No tool of a key reads them, and the query language knows no word for it.
                val tools = agent.http.post("/integration/mcp") {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, "application/json, text/event-stream")
                    header(HttpHeaders.Authorization, "Bearer ${agent.key}")
                    setBody("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")
                }.bodyAsText()
                assertTrue("search_assets" in tools, "the list of tools was read")
                assertFalse(Regex("suggested-links|linkFromId|linkToId|SuggestedGraph", RegexOption.IGNORE_CASE).containsMatchIn(tools))
                assertFalse(Regex("\"name\":\"[a-z_]*graph[a-z_]*\"").containsMatchIn(tools), "no tool of the graph")
                listOf("t.suggestedLinks", "t.suggestedLinkCount", "t.waitingLinks").forEach {
                    val refused = admin.runQuery("MATCH (t:Table) WHERE $it > 0 RETURN t")
                    assertEquals(HttpStatusCode.BadRequest, refused.status, "$it: ${refused.bodyAsText()}")
                }
            }
        }
}
