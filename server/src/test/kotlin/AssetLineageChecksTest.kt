package ch.nokillswit

import ch.nokillswit.catalog.AssetLineageChecks
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageCheck
import ch.nokillswit.catalog.LineageCheckRole
import ch.nokillswit.catalog.LineageCheckService
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.LineagePair
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LineageSilence
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One row of a column's page, by what tells it apart: the classification, the column at the other end and the decision. */
private typealias ColumnRow = Triple<UInt, UInt, UInt?>

/**
 * What one column is to check for, what its results are to check because of it, and what was decided about either
 * (`GET /api/v1/assets/{id}/lineage-checks`, `as`). The rule is that of the list, which `LineageCheckListTest` holds; here it is the
 * column at either end of its flows, the three kinds of row, their order and the cap.
 */
class AssetLineageChecksTest {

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

    private suspend fun ApplicationTestBuilder.person(): HttpClient = seededClient("column-checks-person", UserRole.USER)

    private suspend fun HttpClient.columnChecks(id: UInt, role: LineageCheckRole? = null): AssetLineageChecks {
        val response = get("/api/v1/assets/$id/lineage-checks") { role?.let { parameter("as", it.name) } }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.sourceChecks(id: UInt): AssetLineageChecks = columnChecks(id, LineageCheckRole.SOURCE)

    private fun AssetLineageChecks.rows(): List<ColumnRow> = items.map { ColumnRow(it.classification.id, it.from.id, it.exemptionId) }

    private fun AssetLineageChecks.sourceRows(): List<ColumnRow> = items.map { ColumnRow(it.classification.id, it.to.id, it.exemptionId) }

    private suspend fun HttpClient.exempt(fromId: UInt, toId: UInt, classification: ClassificationResponse, note: String? = null) =
        postJson("/api/v1/lineage/exemptions", LineageExemptionRequest(fromId, toId, classification.id, note)).let { response ->
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
            response.body<LineageExemptionResponse>()
        }

    @Test
    fun `a column made from two marked sources has a row for each classification and source, in order`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val f = admin.fixture("alc", schema("s", table("a", "id"), table("b", "id"), table("res", "y")))
        val (a, b, y) = listOf("s.a.id", "s.b.id", "s.res.y").map { f.id(it) }
        // Entered in another order than the answer's, and created in another order than the registry's.
        admin.link(LinkKind.DERIVED_FROM, y, b, COPY)
        admin.link(LinkKind.DERIVED_FROM, y, a, null)
        val late = admin.addClassification(position = 2)
        val early = admin.addClassification(position = 1)
        for (source in listOf("s.b.id", "s.a.id")) admin.mark(f.asset(source), late, early)

        val answer = person().columnChecks(y)

        assertEquals(
            listOf(ColumnRow(early.id, a, null), ColumnRow(early.id, b, null), ColumnRow(late.id, a, null), ColumnRow(late.id, b, null)),
            answer.rows(),
        )
        assertEquals(false, answer.truncated)
        val row = answer.items.first()
        assertEquals(early.key, row.classification.key)
        assertEquals(f.asset("s.a.id").path, row.from.path)
        assertEquals(f.asset("s.res.y").path, row.to.path)
        assertEquals(
            LineageCheck(row.classification, row.from, row.to, null, null, null, null, null),
            row,
            "what is to check has no decision",
        )
    }

    @Test
    fun `a decided row carries its decision, and says why once the decision says nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val whole = schema("s", table("src", "a"), table("res", "y"))
        val f = admin.fixture("ald", whole)
        val (a, y) = listOf("s.src.a", "s.res.y").map { f.id(it) }
        admin.link(LinkKind.DERIVED_FROM, y, a, COPY)
        val classification = admin.addClassification()
        admin.mark(f.asset("s.src.a"), classification)
        val decided = person.exempt(a, y, classification, "a surrogate key")

        val applying = person.columnChecks(y).items.single()
        assertEquals(decided.id, applying.exemptionId)
        assertEquals("a surrogate key", applying.note)
        assertNotNull(applying.exemptedAt)
        assertEquals("Test", applying.exemptedByName)
        assertNull(applying.silentBecause)
        // The column as a result only: what it is a source of is not told.
        assertEquals(AssetLineageChecks(emptyList(), false), person.columnChecks(a))

        admin.mark(f.asset("s.res.y"), classification)
        val marked = person.columnChecks(y).items.single()
        assertEquals(decided.id, marked.exemptionId)
        assertEquals(LineageSilence.RESULT_MARKED, marked.silentBecause)

        admin.importSchemas(f.database.id, schema("s", table("src", "a"), table("res", "other")))
        val removed = person.columnChecks(y).items.single()
        assertEquals(decided.id, removed.exemptionId)
        assertEquals("a surrogate key", removed.note)
        assertEquals(LineageSilence.COLUMN_REMOVED, removed.silentBecause)
    }

    @Test
    fun `anything but a column has no rows, and an unknown asset is not found`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val f = admin.fixture("alk", schema("s", table("src", "a"), table("res", "y")))
        admin.link(LinkKind.DERIVED_FROM, f.id("s.res.y"), f.id("s.src.a"), COPY)
        admin.mark(f.asset("s.src.a"), admin.addClassification())

        for (path in listOf("", "s", "s.res")) {
            assertEquals(AssetLineageChecks(emptyList(), false), person.columnChecks(f.id(path)), "'$path'")
            assertEquals(AssetLineageChecks(emptyList(), false), person.sourceChecks(f.id(path)), "'$path' as a source")
        }
        assertEquals(HttpStatusCode.NotFound, person.get("/api/v1/assets/999999999/lineage-checks").status)
        assertEquals(HttpStatusCode.NotFound, person.get("/api/v1/assets/999999999/lineage-checks?as=SOURCE").status)
    }

    @Test
    fun `past the cap the rows of the rule are kept first, and the answer says that there are more`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val f = admin.fixture("alm", schema("s", table("src", "a", "b", "c"), table("res", "y")))
        val (a, b, c) = listOf("s.src.a", "s.src.b", "s.src.c").map { f.id(it) }
        val y = f.id("s.res.y")
        val links = listOf(a, b, c).associateWith { admin.link(LinkKind.DERIVED_FROM, y, it, COPY) }
        val classification = admin.addClassification()
        admin.mark(f.asset("s.src"), classification)
        // The first by path says nothing once its link is gone.
        val silent = person.exempt(a, y, classification).id
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/${links.getValue(a)}").status)
        val all = listOf(
            ColumnRow(classification.id, a, silent),
            ColumnRow(classification.id, b, null),
            ColumnRow(classification.id, c, null),
        )
        val id = classification.id

        val whole = LineageCheckService(sharedDatabaseForTests(), maxOfColumn = 3).ofColumn(y, LineageCheckRole.RESULT)
        assertEquals(all, checkNotNull(whole).rows())
        assertEquals(false, whole.truncated)

        val cut = checkNotNull(LineageCheckService(sharedDatabaseForTests(), maxOfColumn = 2).ofColumn(y, LineageCheckRole.RESULT))
        assertEquals(listOf(ColumnRow(id, b, null), ColumnRow(id, c, null)), cut.rows())
        assertTrue(cut.truncated)

        // Decisions alone past the cap say so too.
        for (source in listOf(b, c)) person.exempt(source, y, classification)
        admin.mark(f.asset("s.res.y"), classification)
        val decisions = checkNotNull(LineageCheckService(sharedDatabaseForTests(), maxOfColumn = 2).ofColumn(y, LineageCheckRole.RESULT))
        assertEquals(2, decisions.items.size)
        assertTrue(decisions.truncated)
    }

    @Test
    fun `at either end a column lists what the lineage read says of its flows, whatever level a classification is on`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val person = person()
            val f = admin.fixture(
                "alo",
                schema(
                    "s",
                    table("src", "own", "other"),
                    table("marked", "x"),
                    table("res", "copied", "unstated", "transformed", "summed", "carrying", "decided"),
                    table("markedres", "y"),
                ),
                schema("m", table("deep", "x")),
                schema("mr", table("res", "y")),
            )
            val whole = admin.fixture("alw", schema("w", table("src", "x"), table("res", "y")))
            val own = f.id("s.src.own")
            val sources = listOf(own, f.id("s.marked.x"), f.id("m.deep.x"), whole.id("w.src.x"))
            val results = listOf("s.res.copied", "s.markedres.y", "mr.res.y").map { f.id(it) } + whole.id("w.res.y")
            for (source in sources) for (result in results) admin.link(LinkKind.DERIVED_FROM, result, source, COPY)
            admin.link(LinkKind.DERIVED_FROM, f.id("s.res.unstated"), own, null)
            admin.link(LinkKind.DERIVED_FROM, f.id("s.res.summed"), own, AGGREGATED)
            admin.link(LinkKind.DERIVED_FROM, f.id("s.res.transformed"), own, TRANSFORMED)
            admin.link(LinkKind.DERIVED_FROM, f.id("s.res.carrying"), own, COPY)
            admin.link(LinkKind.DERIVED_FROM, f.id("s.res.decided"), own, COPY)
            admin.link(LinkKind.DERIVED_FROM, f.id("s.src.other"), own, COPY)
            val first = admin.addClassification(position = 1)
            val second = admin.addClassification(position = 2)
            admin.mark(f.asset("s.src.own"), first, second)
            admin.mark(f.asset("s.marked"), first)
            admin.mark(f.asset("m"), first)
            admin.mark(whole.asset(""), second)
            admin.mark(f.asset("s.res.carrying"), first)
            admin.mark(f.asset("s.markedres"), first)
            admin.mark(f.asset("mr"), second)
            val decided = person.exempt(own, f.id("s.res.decided"), first)

            val lineage = person.get("/api/v1/lineage") { parameter("databaseId", f.database.id) }.body<LineageResponse>()
            lineage.assertChecksAsTheBrowserJudged()

            /** What the answer says of the flows that have [columnId] at the end [end], by classification and the other end. */
            fun told(columnId: UInt, end: (LineagePair) -> UInt, other: (LineagePair) -> UInt) = lineage.classifications.flatMap { entry ->
                val id = entry.classification.id
                entry.toCheck.filter { end(it) == columnId }.map { Triple(id, other(it), false) } +
                    entry.exempt.filter { end(LineagePair(it.fromId, it.toId)) == columnId }
                        .map { Triple(id, other(LineagePair(it.fromId, it.toId)), true) }
            }.toSet()

            fun AssetLineageChecks.said(other: (LineageCheck) -> UInt) =
                items.map { Triple(it.classification.id, other(it), it.exemptionId != null) }.toSet()

            for (column in lineage.tables.flatMap { table -> table.columns.map { it.id } }) {
                val asSource = person.sourceChecks(column)
                assertEquals(told(column, LineagePair::fromId, LineagePair::toId), asSource.said { it.to.id }, "$column as a source")
                assertTrue(asSource.items.all { it.from.id == column && it.silentBecause == null })
                val asResult = person.columnChecks(column)
                assertEquals(told(column, LineagePair::toId, LineagePair::fromId), asResult.said { it.from.id }, "$column as a result")
            }
            // The answer was asked about something: each of the four levels, both classifications, and not the aggregation.
            val ofOwn = person.sourceChecks(own)
            assertEquals(decided.id, ofOwn.items.single { it.exemptionId != null }.exemptionId)
            assertTrue(ofOwn.items.none { it.to.id == f.id("s.res.summed") })
            for (source in sources) assertTrue(person.sourceChecks(source).items.isNotEmpty(), "$source")
        }

    @Test
    fun `as a source the rows are in the order of the registry and then of the results`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val f = admin.fixture("alr", schema("s", table("src", "a"), table("b", "y"), table("a", "y")))
        val a = f.id("s.src.a")
        val (inB, inA) = listOf("s.b.y", "s.a.y").map { f.id(it) }
        admin.link(LinkKind.DERIVED_FROM, inB, a, COPY)
        admin.link(LinkKind.DERIVED_FROM, inA, a, COPY)
        val late = admin.addClassification(position = 2)
        val early = admin.addClassification(position = 1)
        admin.mark(f.asset("s.src.a"), late, early)

        val answer = person().sourceChecks(a)

        assertEquals(
            listOf(
                ColumnRow(early.id, inA, null),
                ColumnRow(early.id, inB, null),
                ColumnRow(late.id, inA, null),
                ColumnRow(late.id, inB, null),
            ),
            answer.sourceRows(),
        )
        assertEquals(false, answer.truncated)
    }

    @Test
    fun `as a source a decided row carries its decision, and says why once the decision says nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val f = admin.fixture("ale", schema("s", table("src", "a"), table("res", "y")))
        val (a, y) = listOf("s.src.a", "s.res.y").map { f.id(it) }
        val link = admin.link(LinkKind.DERIVED_FROM, y, a, COPY)
        val classification = admin.addClassification()
        admin.mark(f.asset("s.src.a"), classification)
        val decided = person.exempt(a, y, classification, "a surrogate key")

        val applying = person.sourceChecks(a).items.single()
        assertEquals(decided.id, applying.exemptionId)
        assertEquals("a surrogate key", applying.note)
        assertNotNull(applying.exemptedAt)
        assertEquals("Test", applying.exemptedByName)
        assertNull(applying.silentBecause)
        // The column as a source only: the flow that ends at the result is not one of its own.
        assertEquals(AssetLineageChecks(emptyList(), false), person.sourceChecks(y))

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/$link").status)
        assertEquals(LineageSilence.NO_FLOW, person.sourceChecks(a).items.single().silentBecause)

        admin.importSchemas(f.database.id, schema("s", table("src", "a"), table("res", "other")))
        val removed = person.sourceChecks(a).items.single()
        assertEquals(decided.id, removed.exemptionId)
        assertEquals(y, removed.to.id)
        assertEquals(LineageSilence.COLUMN_REMOVED, removed.silentBecause)
    }

    @Test
    fun `the column is the result unless it is asked as a source, and any other value is refused`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val f = admin.fixture("alv", schema("s", table("src", "a"), table("res", "y")))
        val y = f.id("s.res.y")
        admin.link(LinkKind.DERIVED_FROM, y, f.id("s.src.a"), COPY)
        admin.mark(f.asset("s.src.a"), admin.addClassification())

        assertEquals(1, person.columnChecks(y).items.size)
        assertEquals(person.columnChecks(y), person.columnChecks(y, LineageCheckRole.RESULT))
        for (query in listOf("as=BOTH", "as=source", "as=SOURCE&as=SOURCE", "as=RESULT&as=SOURCE")) {
            assertEquals(HttpStatusCode.BadRequest, person.get("/api/v1/assets/$y/lineage-checks?$query").status, query)
        }
    }

    @Test
    fun `past the cap a source lists as many results, the rule's kept first`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val f = admin.fixture("aln", schema("s", table("src", "a"), table("res", "x", "y", "z")))
        val a = f.id("s.src.a")
        val (x, y, z) = listOf("s.res.x", "s.res.y", "s.res.z").map { f.id(it) }
        val links = listOf(x, y, z).associateWith { admin.link(LinkKind.DERIVED_FROM, it, a, COPY) }
        val classification = admin.addClassification()
        val id = classification.id
        admin.mark(f.asset("s.src.a"), classification)
        // The first by path says nothing once its link is gone.
        val silent = person.exempt(a, x, classification).id
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/links/${links.getValue(x)}").status)
        suspend fun capped(rows: Int) = checkNotNull(
            LineageCheckService(sharedDatabaseForTests(), maxOfColumn = rows).ofColumn(a, LineageCheckRole.SOURCE),
        )

        val whole = capped(3)
        assertEquals(listOf(ColumnRow(id, x, silent), ColumnRow(id, y, null), ColumnRow(id, z, null)), whole.sourceRows())
        assertEquals(false, whole.truncated)

        val cut = capped(2)
        assertEquals(listOf(ColumnRow(id, y, null), ColumnRow(id, z, null)), cut.sourceRows())
        assertTrue(cut.truncated)
    }

    @Test
    fun `what no read can tell is left out, a damaged column and a source that left the catalog`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val person = person()
        val source = admin.fixture("als", schema("s", table("src", "a")))
        val result = admin.fixture("alt", schema("s", table("res", "y")))
        val a = source.id("s.src.a")
        val y = result.id("s.res.y")
        admin.link(LinkKind.DERIVED_FROM, y, a, COPY)
        val classification = admin.addClassification()
        admin.mark(source.asset("s.src.a"), classification)
        person.exempt(a, y, classification)
        assertEquals(1, person.columnChecks(y).items.size)

        assertEquals(1, person.sourceChecks(a).items.size)

        DamagedRows.forget()
        try {
            damage("databases", "engine = 'NOT_OURS'", result.database.id)
            assertEquals(HttpStatusCode.NotFound, person.get("/api/v1/assets/$y/lineage-checks").status)
            // Neither the result nor the decision about it.
            assertEquals(AssetLineageChecks(emptyList(), false), person.sourceChecks(a))
        } finally {
            damage("databases", "engine = 'POSTGRESQL'", result.database.id)
            DamagedRows.forget()
        }

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${source.database.id}").status)
        assertEquals(AssetLineageChecks(emptyList(), false), person.columnChecks(y))

        // And a result that leaves the catalog with its database takes the decision about it along.
        val other = admin.fixture("alu", schema("s", table("src", "a")))
        val further = admin.fixture("aly", schema("s", table("res", "y")))
        val b = other.id("s.src.a")
        val z = further.id("s.res.y")
        admin.link(LinkKind.DERIVED_FROM, z, b, COPY)
        admin.mark(other.asset("s.src.a"), classification)
        person.exempt(b, z, classification)
        assertEquals(1, person.sourceChecks(b).items.size)
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${further.database.id}").status)
        assertEquals(AssetLineageChecks(emptyList(), false), person.sourceChecks(b))
    }
}
