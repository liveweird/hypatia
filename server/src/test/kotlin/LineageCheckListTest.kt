package ch.nokillswit

import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageCheck
import ch.nokillswit.catalog.LineageCheckFilter
import ch.nokillswit.catalog.LineageCheckPage
import ch.nokillswit.catalog.LineageCheckService
import ch.nokillswit.catalog.LineageCheckState
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.LineagePair
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LineageSilence
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkUpdateRequest
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.db.text
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val CHECKS = "/api/v1/lineage/checks"
private const val HELD_MILLIS = 20_000L

/** One row of the list, by what tells it apart. */
private typealias Row = Triple<UInt, UInt, UInt>

/**
 * The results to check across the catalog (`GET /api/v1/lineage/checks`): what it lists, in which order, how it is filtered and paged,
 * and its bounds. That it names what the lineage read names is held here against the lineage read, which `LineageCheckTest` holds
 * against the rule. The catalog is shared, so every question is narrowed to a classification or a database of this test's own.
 */
class LineageCheckListTest {

    private class Fixture(val database: DatabaseResponse, private val assets: Map<String, AssetResponse>) {
        fun asset(path: String): AssetResponse = checkNotNull(assets[path]) { "no asset $path" }

        fun id(path: String): UInt = asset(path).id
    }

    private fun table(name: String, vararg columns: String): TableSnapshot =
        tbl(name, *columns.map { col(it, "bigint") }.toTypedArray())

    private suspend fun HttpClient.fixture(prefix: String, vararg schemas: SchemaSnapshot): Fixture {
        val database = addDatabase(uniqueDatabaseName(prefix))
        importSchemas(database.id, *schemas)
        val root = get("/api/v1/assets?kind=DATABASE&databaseId=${database.id}").body<AssetPage>().items.single()
        return Fixture(database, assetsBelow(database.id) + ("" to root))
    }

    private suspend fun HttpClient.mark(asset: AssetResponse, vararg classifications: ClassificationResponse) =
        annotateAsset(asset, classificationIds = classifications.map { it.id })

    /**
     * A source database with the columns `a` and `b` and two databases of results, `first` before `second` by name. [root] is on the
     * whole source database, [one] on the column `b` alone, and it comes before [root] in the registry. The column `y` of `r1` stands
     * before its column `b`; `r2.id` sums `b` up, and the table `r2` is derived from the table `a`, which neither is judged by.
     */
    private class Shop(
        val source: Fixture,
        val first: Fixture,
        val second: Fixture,
        val root: ClassificationResponse,
        val one: ClassificationResponse,
    ) {
        val a = source.id("s.a.id")
        val b = source.id("s.b.id")

        private fun row(classification: ClassificationResponse, from: UInt, to: UInt) = Row(classification.id, from, to)

        /** The rows of [root], in the list's order: by the place of the result, then by the source. */
        val ofRoot: List<Row> = listOf(
            row(root, a, first.id("s.r1.y")),
            row(root, b, first.id("s.r1.y")),
            row(root, a, first.id("s.r1.b")),
            row(root, a, first.id("s.r2.id")),
            row(root, a, first.id("t.z.id")),
            row(root, a, second.id("s.w.id")),
        )

        val ofOne: List<Row> = listOf(row(one, b, first.id("s.r1.y")))

        /** The rows of the first database of results: the classification first in the registry first. */
        val ofFirst: List<Row> = ofOne + ofRoot.dropLast(1)
    }

    private suspend fun HttpClient.shop(): Shop {
        val source = fixture("lls", schema("s", table("a", "id"), table("b", "id")))
        val first = fixture("lla", schema("s", table("r1", "y", "b"), table("r2", "id")), schema("t", table("z", "id")))
        val second = fixture("llz", schema("s", table("w", "id")))
        val a = source.id("s.a.id")
        val b = source.id("s.b.id")
        // Entered in another order than the list's.
        for (result in listOf(second.id("s.w.id"), first.id("t.z.id"), first.id("s.r2.id"), first.id("s.r1.b"), first.id("s.r1.y"))) {
            link(LinkKind.DERIVED_FROM, result, a, COPY)
        }
        link(LinkKind.DERIVED_FROM, first.id("s.r1.y"), b, null)
        link(LinkKind.DERIVED_FROM, first.id("s.r2.id"), b, AGGREGATED)
        link(LinkKind.DERIVED_FROM, first.id("s.r2"), source.id("s.a"), COPY)
        val root = addClassification(position = 2)
        val one = addClassification(position = 1)
        mark(source.asset(""), root)
        mark(source.asset("s.b.id"), one)
        return Shop(source, first, second, root, one)
    }

    private suspend fun HttpClient.checks(query: String): LineageCheckPage {
        val response = get("$CHECKS?$query")
        assertEquals(HttpStatusCode.OK, response.status, "$query: ${response.bodyAsText()}")
        return response.body()
    }

    private fun LineageCheckPage.rows(): List<Row> = items.map { Row(it.classification.id, it.from.id, it.to.id) }

    private suspend fun HttpClient.assertLists(query: String, expected: List<Row>) {
        val page = checks("$query&pageSize=100")
        assertEquals(expected, page.rows(), query)
        assertEquals(expected.size.toLong(), page.total, query)
    }

    private suspend fun HttpClient.exempt(fromId: UInt, toId: UInt, classification: ClassificationResponse, note: String? = null) =
        postJson("/api/v1/lineage/exemptions", LineageExemptionRequest(fromId, toId, classification.id, note)).let { response ->
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            response.body<LineageExemptionResponse>()
        }

    private suspend fun ApplicationTestBuilder.person(): HttpClient = seededClient("check-list-person", UserRole.USER)

    @Test
    fun `the list is by classification, place of the result and source, and its pages add up to its total`() = testApplication {
        usePostgresTestcontainer()
        val shop = catalogAdmin().shop()
        val person = person()

        person.assertLists("classification=${shop.root.key}", shop.ofRoot)
        person.assertLists("databaseId=${shop.first.database.id}", shop.ofFirst)

        val query = "databaseId=${shop.first.database.id}"
        for (size in listOf(1, 4)) {
            val pages = (1..(shop.ofFirst.size + size - 1) / size).map { person.checks("$query&pageSize=$size&page=$it") }
            assertEquals(shop.ofFirst, pages.flatMap { it.rows() }, "pages of $size")
            assertTrue(pages.all { it.total == shop.ofFirst.size.toLong() && it.pageSize == size }, "pages of $size")
        }
        val past = person.checks("$query&pageSize=100&page=2")
        assertEquals(emptyList(), past.items)
        assertEquals(shop.ofFirst.size.toLong(), past.total)
        assertEquals(20, person.checks(query).pageSize)

        val row = person.checks("classification=${shop.one.key}").items.single()
        assertEquals(shop.one.key, row.classification.key)
        assertEquals(shop.source.asset("s.b.id").path, row.from.path)
        assertEquals(shop.first.asset("s.r1.y").path, row.to.path)
        assertEquals(
            LineageCheck(row.classification, row.from, row.to, null, null, null, null, null),
            row,
            "what is to check has no decision",
        )
    }

    @Test
    fun `it is filtered by classification and by the database of the result, and what is unknown finds nothing`() = testApplication {
        usePostgresTestcontainer()
        val shop = catalogAdmin().shop()
        val person = person()
        val (first, second) = shop.first.database.id to shop.second.database.id

        person.assertLists("classification=${shop.one.key}", shop.ofOne)
        person.assertLists("classification=${shop.root.key}&databaseId=$second", shop.ofRoot.takeLast(1))
        person.assertLists("databaseId=$second", shop.ofRoot.takeLast(1))
        person.assertLists("classification=${shop.one.key}&databaseId=$second", emptyList())
        person.assertLists("databaseId=${shop.source.database.id}", emptyList())
        person.assertLists("classification=no-such-key", emptyList())
        person.assertLists("classification=no-such-key&databaseId=$first", emptyList())
        person.assertLists("databaseId=999999999", emptyList())
        person.assertLists("classification=${shop.root.key}&databaseId=&state=", shop.ofRoot)
    }

    @Test
    fun `it names the pairs that the lineage read names, to check and decided about, and a decision moves a row`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shop()
        val person = person()
        val withNote = person.exempt(shop.a, shop.first.id("s.r1.y"), shop.root, "They are hashed.")
        val without = person.exempt(shop.a, shop.second.id("s.w.id"), shop.root)
        val decidedRows = listOf(shop.ofRoot[0], shop.ofRoot.last())

        person.assertLists("classification=${shop.root.key}", shop.ofRoot - decidedRows.toSet())
        person.assertLists("classification=${shop.root.key}&state=TO_CHECK", shop.ofRoot - decidedRows.toSet())
        person.assertLists("classification=${shop.root.key}&state=EXEMPT", decidedRows)
        person.assertLists("databaseId=${shop.second.database.id}&state=EXEMPT", decidedRows.takeLast(1))
        person.assertLists("classification=${shop.one.key}&state=EXEMPT", emptyList())

        val decided = person.checks("classification=${shop.root.key}&state=EXEMPT").items
        val (first, last) = decided
        assertEquals(withNote.id, first.exemptionId)
        assertEquals("They are hashed.", first.note)
        assertEquals(withNote.createdAt, first.exemptedAt)
        assertEquals("Test", first.exemptedByName)
        assertEquals(without.id, last.exemptionId)
        assertNull(last.note)
        assertNotNull(last.exemptedAt)

        // The picture of every flow that touches the source's database holds every link of the shop.
        val picture = person.ok("/api/v1/lineage?databaseId=${shop.source.database.id}").body<LineageResponse>()
        for (classification in listOf(shop.root, shop.one)) {
            val entry = picture.classifications.single { it.classification.id == classification.id }
            suspend fun listed(state: String) = person.checks("classification=${classification.key}&state=$state&pageSize=100")
                .items.map { LineagePair(it.from.id, it.to.id) }.toSet()
            assertEquals(entry.toCheck.toSet(), listed("TO_CHECK"), "to check for ${classification.key}")
            assertEquals(entry.exempt.map { LineagePair(it.fromId, it.toId) }.toSet(), listed("EXEMPT"), classification.key)
        }

        // A decision about a pair that would not be to check now says nothing, in either list.
        admin.mark(shop.first.asset("s.r1.y"), shop.root)
        person.assertLists("classification=${shop.root.key}&state=EXEMPT", decidedRows.takeLast(1))
        person.assertLists("classification=${shop.root.key}", shop.ofRoot.subList(2, 5))
    }

    @Test
    fun `a decision whose result is marked afterwards is listed as silent, with why, and in neither other list`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shop()
        val person = person()
        val result = shop.first.id("s.r1.y")
        val decided = person.exempt(shop.a, result, shop.root, "They are hashed.")
        admin.mark(shop.first.asset("s.r1.y"), shop.root)

        val row = person.checks("classification=${shop.root.key}&state=SILENT").items.single()

        assertEquals(Row(shop.root.id, shop.a, result), Row(row.classification.id, row.from.id, row.to.id))
        assertEquals(decided.id, row.exemptionId)
        assertEquals("They are hashed.", row.note)
        assertEquals(decided.createdAt, row.exemptedAt)
        assertEquals("Test", row.exemptedByName)
        assertEquals(LineageSilence.RESULT_MARKED, row.silentBecause)
        person.assertLists("classification=${shop.root.key}&state=EXEMPT", emptyList())
        assertTrue(person.checks("classification=${shop.root.key}&pageSize=100").items.none { it.to.id == result })
    }

    /** Why each silent decision of [classification] says nothing, by its id; the decisions that apply are those of `EXEMPT`. */
    private suspend fun HttpClient.silent(classification: ClassificationResponse): Map<UInt?, LineageSilence?> {
        val page = checks("classification=${classification.key}&state=SILENT&pageSize=100")
        assertEquals(page.items.size.toLong(), page.total)
        return page.items.associate { it.exemptionId to it.silentBecause }
    }

    private suspend fun HttpClient.applying(classification: ClassificationResponse): Set<UInt?> =
        checks("classification=${classification.key}&state=EXEMPT&pageSize=100").items.map {
            assertNull(it.silentBecause)
            it.exemptionId
        }.toSet()

    @Test
    fun `each decision is in exactly one of the two lists, and a silent one says the first reason that holds`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val columns = listOf("applies", "unlinked", "aggregated", "marked", "gone", "unmarked", "both", "lost")
        val sources = arrayOf("a", "removed", "u")
        val whole = schema("s", table("src", *sources), table("res", *columns.toTypedArray()))
        val f = admin.fixture("lsr", whole)
        val (a, removed, u) = sources.map { f.id("s.src.$it") }
        val classification = admin.addClassification()
        for (source in sources) admin.mark(f.asset("s.src.$source"), classification)
        // Each result has one source: `lost` the column that an import takes away, `unmarked` the one that loses its mark.
        val from = columns.associateWith { a } + ("lost" to removed) + ("unmarked" to u)
        val links = columns.associateWith { admin.link(LinkKind.DERIVED_FROM, f.id("s.res.$it"), from.getValue(it), COPY) }
        val decided = columns.associateWith {
            person.exempt(from.getValue(it), f.id("s.res.$it"), classification).id
        }
        val all = decided.values.toSet<UInt?>()
        assertEquals(all, person.applying(classification))
        assertEquals(emptyMap(), person.silent(classification))

        for (unlinked in listOf("unlinked", "both")) {
            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/${links.getValue(unlinked)}").status)
        }
        val change = admin.putJson("/api/v1/links/${links.getValue("aggregated")}", LinkUpdateRequest(AGGREGATED, null))
        assertEquals(HttpStatusCode.NoContent, change.status, change.bodyAsText())
        for (result in listOf("marked", "both")) admin.mark(f.asset("s.res.$result"), classification)
        admin.annotateAsset(admin.assetDetail(u).asset, classificationIds = emptyList())
        admin.importSchemas(
            f.database.id,
            schema(
                "s",
                table("src", "a", "u"),
                table("res", *(columns - "gone").toTypedArray()),
            ),
        )

        val silent = person.silent(classification)
        val expected = mapOf(
            "unlinked" to LineageSilence.NO_FLOW,
            "aggregated" to LineageSilence.NO_FLOW,
            "marked" to LineageSilence.RESULT_MARKED,
            "gone" to LineageSilence.COLUMN_REMOVED,
            "unmarked" to LineageSilence.SOURCE_UNMARKED,
            "both" to LineageSilence.NO_FLOW,
            "lost" to LineageSilence.COLUMN_REMOVED,
        )
        assertEquals(expected.mapKeys { decided.getValue(it.key) }, silent.mapKeys { checkNotNull(it.key) })
        val applying = person.applying(classification)
        assertEquals(setOf<UInt?>(decided.getValue("applies")), applying)
        assertEquals(emptySet(), applying.intersect(silent.keys))
        assertEquals(all, applying + silent.keys)

        // The mark goes, and the decision speaks again.
        admin.annotateAsset(admin.assetDetail(f.id("s.res.marked")).asset, classificationIds = emptyList())
        assertEquals(setOf<UInt?>(decided.getValue("applies"), decided.getValue("marked")), person.applying(classification))
        assertEquals(expected.size - 1, person.silent(classification).size)
    }

    @Test
    fun `the silent decisions are filtered, ordered and paged as the results to check are`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shop()
        val person = person()
        for (classification in listOf(shop.root, shop.one)) {
            for ((_, fromId, toId) in if (classification == shop.root) shop.ofRoot else shop.ofOne) {
                person.exempt(fromId, toId, classification)
            }
        }
        // Marked from above, so that every one of the decisions says nothing.
        admin.mark(shop.first.asset(""), shop.root, shop.one)
        admin.mark(shop.second.asset(""), shop.root)
        val (first, second) = shop.first.database.id to shop.second.database.id

        person.assertLists("classification=${shop.root.key}&state=SILENT", shop.ofRoot)
        person.assertLists("classification=${shop.one.key}&state=SILENT", shop.ofOne)
        person.assertLists("databaseId=$first&state=SILENT", shop.ofFirst)
        person.assertLists("classification=${shop.root.key}&databaseId=$second&state=SILENT", shop.ofRoot.takeLast(1))
        person.assertLists("classification=${shop.one.key}&databaseId=$second&state=SILENT", emptyList())
        person.assertLists("classification=no-such-key&state=SILENT", emptyList())
        person.assertLists("databaseId=${shop.source.database.id}&state=SILENT", emptyList())
        person.assertLists("databaseId=$first&state=EXEMPT", emptyList())

        val query = "databaseId=$first&state=SILENT"
        for (size in listOf(1, 4)) {
            val pages = (1..(shop.ofFirst.size + size - 1) / size).map { person.checks("$query&pageSize=$size&page=$it") }
            assertEquals(shop.ofFirst, pages.flatMap { it.rows() }, "pages of $size")
            assertTrue(pages.all { it.total == shop.ofFirst.size.toLong() && it.pageSize == size }, "pages of $size")
        }
        val past = person.checks("$query&pageSize=100&page=2")
        assertEquals(emptyList(), past.items)
        assertEquals(shop.ofFirst.size.toLong(), past.total)
    }

    @Test
    fun `a silent decision is not listed when an end of it is in a damaged database or left with its database`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shop()
        val person = person()
        val result = shop.first.id("s.r1.y")
        val decided = person.exempt(shop.a, result, shop.root)
        admin.mark(shop.first.asset("s.r1.y"), shop.root)
        val query = "classification=${shop.root.key}&state=SILENT"
        val row = listOf(Row(shop.root.id, shop.a, result))
        person.assertLists(query, row)

        for (database in listOf(shop.first.database.id, shop.source.database.id)) {
            DamagedRows.forget()
            try {
                damage("databases", "engine = 'NOT_OURS'", database)
                person.assertLists(query, emptyList())
            } finally {
                damage("databases", "engine = 'POSTGRESQL'", database)
                DamagedRows.forget()
            }
        }
        person.assertLists(query, row)

        // The decision stays on its row, and no list shows it: the backlog has this.
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${shop.source.database.id}").status)
        person.assertLists(query, emptyList())
        person.assertLists("classification=${shop.root.key}&state=EXEMPT", emptyList())
        assertEquals(HttpStatusCode.NoContent, person.delete("/api/v1/lineage/exemptions/${decided.id}").status)
    }

    @Test
    fun `a silent decision is cleared by taking it back, with its history line and its audit event`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shop()
        val person = person()
        val result = shop.first.id("s.r1.y")
        val decided = person.exempt(shop.a, result, shop.root)
        admin.mark(shop.first.asset("s.r1.y"), shop.root)

        withAuditCapture { capture ->
            assertEquals(HttpStatusCode.NoContent, person.delete("/api/v1/lineage/exemptions/${decided.id}").status)

            assertNotNull(
                capture.awaitEvent {
                    it.message == "lineage_exemption.deleted" && it.hasKeyValue("exemptionId", decided.id.toLong())
                },
            )
        }

        person.assertLists("classification=${shop.root.key}&state=SILENT", emptyList())
        person.assertLists("classification=${shop.root.key}&state=EXEMPT", emptyList())
        assertContains(admin.assetEvents(result).map { it.type }, AssetEventType.EXEMPTION_REMOVED)
    }

    private suspend fun HttpClient.clearSilent(id: UInt, onlySilent: String = "true") =
        delete("/api/v1/lineage/exemptions/$id?onlySilent=$onlySilent")

    @Test
    fun `with onlySilent a decision that says nothing is taken back, also for another reason than it was seen with`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shop()
        val person = person()
        val result = shop.first.id("s.r1.y")
        val decided = person.exempt(shop.a, result, shop.root)
        // Seen as silent because the result is marked; by the time it is cleared the source has lost the mark instead.
        admin.mark(shop.first.asset("s.r1.y"), shop.root)
        admin.mark(shop.source.asset(""))
        admin.mark(shop.first.asset("s.r1.y"))
        assertEquals(mapOf<UInt?, LineageSilence?>(decided.id to LineageSilence.SOURCE_UNMARKED), person.silent(shop.root))

        withAuditCapture { capture ->
            val cleared = person.clearSilent(decided.id)

            assertEquals(HttpStatusCode.NoContent, cleared.status, cleared.bodyAsText())
            assertNotNull(
                capture.awaitEvent {
                    it.message == "lineage_exemption.deleted" && it.hasKeyValue("exemptionId", decided.id.toLong())
                },
            )
        }

        person.assertLists("classification=${shop.root.key}&state=SILENT", emptyList())
        assertContains(admin.assetEvents(result).map { it.type }, AssetEventType.EXEMPTION_REMOVED)
        // Gone is gone, not a decision that applies.
        assertEquals(HttpStatusCode.NotFound, person.clearSilent(decided.id).status)
    }

    @Test
    fun `with onlySilent a decision that applies again is refused and stays, and without it is taken back`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val shop = admin.shop()
        val person = person()
        val result = shop.first.id("s.r1.y")
        val decided = person.exempt(shop.a, result, shop.root)
        admin.mark(shop.first.asset("s.r1.y"), shop.root)
        admin.mark(shop.first.asset("s.r1.y"))
        val history = admin.assetEvents(result)
        val exempt = "classification=${shop.root.key}&state=EXEMPT"
        val row = listOf(Row(shop.root.id, shop.a, result))

        withAuditCapture { capture ->
            val refused = person.clearSilent(decided.id)

            assertEquals(HttpStatusCode.Conflict, refused.status, refused.bodyAsText())
            assertEquals("urn:hypatia:lineage-decision-applies", refused.body<ProblemDetail>().type)
            for (value in listOf("yes", "TRUE", "1")) {
                assertEquals(HttpStatusCode.BadRequest, person.clearSilent(decided.id, value).status, value)
            }
            assertTrue(capture.events.none { it.message.startsWith("lineage_exemption.") })
        }
        assertEquals(history, admin.assetEvents(result))
        person.assertLists(exempt, row)

        val takenBack = person.delete("/api/v1/lineage/exemptions/${decided.id}")
        assertEquals(HttpStatusCode.NoContent, takenBack.status, takenBack.bodyAsText())
        person.assertLists(exempt, emptyList())
    }

    @Test
    fun `a damaged database and a damaged classification are left out of the rows and of the total`() = testApplication {
        usePostgresTestcontainer()
        val shop = catalogAdmin().shop()
        val person = person()
        val first = "databaseId=${shop.first.database.id}"
        suspend fun whileDamaged(table: String, column: String, id: UInt, sound: String, block: suspend () -> Unit) {
            DamagedRows.forget()
            try {
                damage(table, "$column = 'NOT_OURS'", id)
                block()
            } finally {
                damage(table, "$column = '$sound'", id)
                DamagedRows.forget()
            }
        }

        whileDamaged("databases", "engine", shop.first.database.id, "POSTGRESQL") {
            person.assertLists("classification=${shop.root.key}", shop.ofRoot.takeLast(1))
            person.assertLists(first, emptyList())
        }
        whileDamaged("databases", "engine", shop.source.database.id, "POSTGRESQL") {
            person.assertLists("classification=${shop.root.key}", emptyList())
        }
        whileDamaged("classifications", "category", shop.one.id, "OTHER") {
            person.assertLists("classification=${shop.one.key}", emptyList())
            person.assertLists(first, shop.ofFirst.drop(1))
        }
        person.assertLists(first, shop.ofFirst)

        // The rule finds no decision of a damaged classification, so only the silent list's own condition keeps it out of the total.
        person.exempt(shop.b, shop.first.id("s.r1.y"), shop.one)
        whileDamaged("classifications", "category", shop.one.id, "OTHER") {
            person.assertLists("$first&state=SILENT", emptyList())
        }
    }

    @Test
    fun `what is malformed is refused, and neither an anonymous caller nor a key reads the list`() = testApplication {
        usePostgresTestcontainer()
        val person = person()
        val refused = listOf(
            "page=0", "pageSize=101", "page=x", "sort=id", "sort=-path", "state=to_check", "state=ALL", "databaseId=x", "databaseId=-1",
            "classification=a&classification=b", "databaseId=1&databaseId=2", "state=EXEMPT&state=TO_CHECK",
        )
        for (query in refused) {
            assertEquals(HttpStatusCode.BadRequest, person.get("$CHECKS?$query").status, query)
        }
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get(CHECKS).status)
        withMcpAgent(IntegrationScope.TRUSTED) { agent ->
            val asked = jsonClient().get(CHECKS) { header(HttpHeaders.Authorization, "Bearer ${agent.key}") }
            assertEquals(HttpStatusCode.Unauthorized, asked.status)
        }
    }

    @Test
    fun `two reads run at once, another is refused, and one that takes too long is told how to narrow it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        // A classification that nothing carries: the read is quick once nothing holds it back.
        val query = "classification=${admin.addClassification().key}"
        val held = holdLocks("LOCK TABLE lineage_exemptions IN ACCESS EXCLUSIVE MODE")
        try {
            coroutineScope {
                val reads = List(2) { async(Dispatchers.IO) { person.get("$CHECKS?$query") } }
                awaitBlockedCount(held.pid, 2)

                val third = person.get("$CHECKS?$query")

                assertEquals(HttpStatusCode.TooManyRequests, third.status, third.bodyAsText())
                assertContains(third.body<ProblemDetail>().detail.orEmpty(), "Too many lists of results to check")
                // Well under the 30 s that any statement has: it is the list's own bound that stops them.
                for (read in withTimeout(HELD_MILLIS) { reads.awaitAll() }) {
                    assertEquals(HttpStatusCode.BadRequest, read.status, read.bodyAsText())
                    assertContains(read.body<ProblemDetail>().detail.orEmpty(), "took longer than 5 seconds")
                }
            }
        } finally {
            held.release()
        }
        // Both places are free again: two are admitted, and wait at the lock together.
        val again = holdLocks("LOCK TABLE lineage_exemptions IN ACCESS EXCLUSIVE MODE")
        try {
            coroutineScope {
                val reads = List(2) { async(Dispatchers.IO) { person.get("$CHECKS?$query") } }
                awaitBlockedCount(again.pid, 2)
                again.release()
                for (read in reads.awaitAll()) assertEquals(HttpStatusCode.OK, read.status, read.bodyAsText())
            }
        } finally {
            again.release()
        }
    }

    @Test
    fun `the read of one column is not one of the two, and runs beside them`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val column = admin.fixture("lcp", schema("s", table("a", "id"))).id("s.a.id")
        val query = "classification=${admin.addClassification().key}"
        val held = holdLocks("LOCK TABLE lineage_exemptions IN ACCESS EXCLUSIVE MODE")
        try {
            coroutineScope {
                val reads = List(2) { async(Dispatchers.IO) { person.get("$CHECKS?$query") } }
                awaitBlockedCount(held.pid, 2)
                // Both places are taken. A read that is refused never waits at the lock: this one is admitted.
                val ofColumn = async(Dispatchers.IO) { person.get("/api/v1/assets/$column/lineage-checks") }
                awaitBlockedCount(held.pid, 3)

                assertEquals(HttpStatusCode.TooManyRequests, person.get("$CHECKS?$query").status)

                held.release()
                for (read in reads.awaitAll() + ofColumn.await()) assertEquals(HttpStatusCode.OK, read.status, read.bodyAsText())
            }
        } finally {
            held.release()
        }
    }

    @Test
    fun `a read has its own transaction set up with five seconds a statement, no merge join and no compiling`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        var settings = emptyList<String>()
        val service = LineageCheckService(sharedDatabaseForTests()) {
            settings = listOf("statement_timeout", "enable_mergejoin", "jit")
                .map { name -> SqlText("SELECT current_setting('$name') AS value").rows { it.text("value") }.single() }
        }

        service.list(LineageCheckFilter(null, 999_999_999u, LineageCheckState.TO_CHECK), PageRequest(1, 20, emptyList()))

        assertEquals(listOf("5s", "off", "off"), settings)
    }

    @Test
    fun `a read that needs more temporary space than the database gives it is told how to narrow it`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        val service = LineageCheckService(sharedDatabaseForTests()) {
            SqlText("SET LOCAL temp_file_limit = 0").execute()
            SqlText("SELECT count(*) FROM (SELECT g FROM generate_series(1, 500000) g ORDER BY g DESC OFFSET 1) s").long()
        }

        val refused = assertFailsWith<BadRequestException> {
            service.list(LineageCheckFilter(null, 999_999_999u, LineageCheckState.TO_CHECK), PageRequest(1, 20, emptyList()))
        }

        assertContains(refused.message.orEmpty(), "more temporary disk space")
        assertContains(refused.message.orEmpty(), "a classification or a database with fewer results may be listed")
    }

    /** Waits until [count] backends wait for a lock that [holderPid] holds. */
    private suspend fun awaitBlockedCount(holderPid: Int, count: Long) = withTimeout(15_000) {
        suspend fun blocked() = suspendTransaction(sharedDatabaseForTests()) {
            SqlText("SELECT count(*) FROM pg_stat_activity WHERE $holderPid = ANY(pg_blocking_pids(pid))").long()
        }
        while (blocked() < count) delay(25)
    }
}
