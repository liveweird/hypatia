package ch.nokillswit

import ch.nokillswit.catalog.AssetLineageChecks
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LineageCheck
import ch.nokillswit.catalog.LineageCheckService
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageExemptionResponse
import ch.nokillswit.catalog.LineageSilence
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One row of a column's page, by what tells it apart: the classification, the source and the decision. */
private typealias ColumnRow = Triple<UInt, UInt, UInt?>

/**
 * What one column is to check for, and what was decided about it (`GET /api/v1/assets/{id}/lineage-checks`). The rule is that of the
 * list, which `LineageCheckListTest` holds; here it is the column as a result, the three kinds of row, their order and the cap.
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

    private suspend fun HttpClient.columnChecks(id: UInt): AssetLineageChecks {
        val response = get("/api/v1/assets/$id/lineage-checks")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private fun AssetLineageChecks.rows(): List<ColumnRow> = items.map { ColumnRow(it.classification.id, it.from.id, it.exemptionId) }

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
        }
        assertEquals(HttpStatusCode.NotFound, person.get("/api/v1/assets/999999999/lineage-checks").status)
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

        val whole = LineageCheckService(sharedDatabaseForTests(), maxOfColumn = 3).ofResult(y)
        assertEquals(all, checkNotNull(whole).rows())
        assertEquals(false, whole.truncated)

        val cut = checkNotNull(LineageCheckService(sharedDatabaseForTests(), maxOfColumn = 2).ofResult(y))
        assertEquals(listOf(ColumnRow(id, b, null), ColumnRow(id, c, null)), cut.rows())
        assertTrue(cut.truncated)

        // Decisions alone past the cap say so too.
        for (source in listOf(b, c)) person.exempt(source, y, classification)
        admin.mark(f.asset("s.res.y"), classification)
        val decisions = checkNotNull(LineageCheckService(sharedDatabaseForTests(), maxOfColumn = 2).ofResult(y))
        assertEquals(2, decisions.items.size)
        assertTrue(decisions.truncated)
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

        DamagedRows.forget()
        try {
            damage("databases", "engine = 'NOT_OURS'", result.database.id)
            assertEquals(HttpStatusCode.NotFound, person.get("/api/v1/assets/$y/lineage-checks").status)
        } finally {
            damage("databases", "engine = 'POSTGRESQL'", result.database.id)
            DamagedRows.forget()
        }

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${source.database.id}").status)
        assertEquals(AssetLineageChecks(emptyList(), false), person.columnChecks(y))
    }
}
