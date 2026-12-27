package ch.nokillswit

import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.CHECK_PLAN_SETTINGS
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.LineageCheckState
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageLimits
import ch.nokillswit.catalog.LineagePair
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LineageSelection
import ch.nokillswit.catalog.LineageService
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED
import ch.nokillswit.catalog.checkCountStatement
import ch.nokillswit.catalog.checksOfLinksStatement
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private val BY_ENDS = compareBy<LineagePair>({ it.fromId }, { it.toId })

/**
 * The oracle: the rule as the browser judged it before it moved to the server (`classificationMarks` of the web), over what an answer
 * says of its links and of what carries each classification. Every answer a lineage test reads must list exactly these, in order,
 * each either to check or decided about (`exempt`), never both.
 */
internal fun LineageResponse.assertChecksAsTheBrowserJudged() {
    val tableOfColumn = tables.flatMap { table -> table.columns.map { it.id to table.id } }.toMap()
    val pairs = links.filter { it.fromId != it.fromTableId }.groupBy { LineagePair(it.fromId, it.toId) }
    for (entry in classifications) {
        fun carries(columnId: UInt) = columnId in entry.columnIds || tableOfColumn[columnId] in entry.tableIds
        val judged = pairs.filter { (pair, stored) ->
            carries(pair.fromId) && !carries(pair.toId) && stored.any { it.transformation != AGGREGATED }
        }
        val decided = entry.exempt.map { LineagePair(it.fromId, it.toId) }
        val key = entry.classification.key
        assertEquals(judged.keys.sortedWith(BY_ENDS), (entry.toCheck + decided).sortedWith(BY_ENDS), "to check or decided for $key")
        assertEquals(entry.toCheck.sortedWith(BY_ENDS), entry.toCheck, "to check for $key, in order")
        assertEquals(decided.sortedWith(BY_ENDS), decided, "decided for $key, in order")
    }
}

/**
 * The results to check (`.claude/docs/catalog-model.md` "Results to check"): which pairs of columns the lineage read lists under each
 * classification, and the plan of the statement that says it. The answers of `LineageTest` are judged by the same oracle.
 */
class LineageCheckTest {

    private suspend fun ApplicationTestBuilder.admin(): HttpClient = seededClient("lineage-check", UserRole.ADMIN)

    /** A database of its own and its assets by `schema.table.column`; `` is the database itself. */
    private class Fixture(val databaseId: UInt, private val assets: Map<String, AssetResponse>) {
        fun asset(path: String): AssetResponse = checkNotNull(assets[path]) { "no asset $path" }

        fun id(path: String): UInt = asset(path).id
    }

    private suspend fun HttpClient.fixture(vararg schemas: SchemaSnapshot): Fixture {
        val database = addDatabase(uniqueDatabaseName("lc"))
        importSchemas(database.id, *schemas)
        val root = get("/api/v1/assets?kind=DATABASE&databaseId=${database.id}").body<AssetPage>().items.single()
        return Fixture(database.id, assetsBelow(database.id) + ("" to root))
    }

    private fun table(name: String, vararg columns: String): TableSnapshot =
        tbl(name, *columns.map { col(it, "bigint") }.toTypedArray())

    /** [result] is derived from [source]. */
    private suspend fun HttpClient.derive(result: UInt, source: UInt, how: LinkTransformation? = null) =
        link(LinkKind.DERIVED_FROM, result, source, how)

    private suspend fun HttpClient.mark(asset: AssetResponse, vararg classifications: ClassificationResponse) =
        annotateAsset(asset, classificationIds = classifications.map { it.id })

    private suspend fun HttpClient.lineage(vararg parameters: Pair<String, Any>): LineageResponse {
        val response = get("/api/v1/lineage") { parameters.forEach { (name, value) -> parameter(name, value) } }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body<LineageResponse>().also { it.assertChecksAsTheBrowserJudged() }
    }

    private suspend fun HttpClient.lineageOf(fixture: Fixture) = lineage("databaseId" to fixture.databaseId)

    private fun LineageResponse.toCheck(classification: ClassificationResponse): List<LineagePair> =
        classifications.single { it.classification.id == classification.id }.toCheck

    private fun pairs(vararg ends: Pair<UInt, UInt>) = ends.map { LineagePair(it.first, it.second) }.sortedWith(BY_ENDS)

    @Test
    fun `a result of a copy, a transformation or a link that says nothing is to check, one of an aggregation is not`() =
        testApplication {
            usePostgresTestcontainer()
            val client = admin()
            val results = listOf("copied", "transformed", "unstated", "summed")
            val f = client.fixture(
                schema("s", table("source", "id"), *results.map { table(it, "id") }.toTypedArray()),
            )
            val source = f.id("s.source.id")
            for ((result, how) in results.zip(listOf(COPY, TRANSFORMED, null, AGGREGATED))) {
                client.derive(f.id("s.$result.id"), source, how)
            }
            val classification = client.addClassification()
            client.mark(f.asset("s.source.id"), classification)

            val expected = pairs(*listOf("copied", "transformed", "unstated").map { source to f.id("s.$it.id") }.toTypedArray())
            assertEquals(expected, client.lineageOf(f).toCheck(classification))
            val around = client.lineage("focusId" to source)
            assertEquals(expected, around.toCheck(classification), "around the source")
            val one = client.lineage("focusId" to f.id("s.copied.id"))
            assertEquals(pairs(source to f.id("s.copied.id")), one.toCheck(classification), "only the links of the answer")
        }

    @Test
    fun `two links of one pair are judged together, and only those the answer holds`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val source = table("a", "id", "x", "y")
        val f = client.fixture(schema("s", source, table("b", "id", "x", "y")))
        fun from(name: String) = f.id("s.a.$name")
        fun to(name: String) = f.id("s.b.$name")
        // The person first: what the database declares is refused to a person afterwards, an import adds its own beside theirs.
        client.derive(to("id"), from("id"), AGGREGATED)
        client.derive(to("x"), from("x"), AGGREGATED)
        client.derive(to("y"), from("y"), COPY)
        val declared = listOf("id" to COPY, "x" to AGGREGATED, "y" to AGGREGATED).map { (name, how) ->
            col(name, "bigint").copy(derivedFrom = listOf(ColumnSource(null, "a", name, how)))
        }
        client.importSchemas(f.databaseId, schema("s", source, tbl("b", *declared.toTypedArray())))
        val classification = client.addClassification()
        client.mark(f.asset("s.a"), classification)

        val answer = client.lineageOf(f)
        assertEquals(6, answer.links.size)
        assertEquals(pairs(from("id") to to("id"), from("y") to to("y")), answer.toCheck(classification))

        // With the links cut, a pair is judged by those of its links that are left.
        for (links in 1..6) {
            val cut = LineageService(sharedDatabaseForTests(), LineageLimits(links = links))
                .lineage(LineageSelection.Everything(f.databaseId))
            assertEquals(links, cut.links.size)
            cut.assertChecksAsTheBrowserJudged()
        }
    }

    @Test
    fun `the source carries it from any level, and the result has it from any level or is to check`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val source = client.fixture(schema("s", table("source", "id")))
        val out = client.fixture(
            schema("s", table("plain", "id"), table("own", "id"), table("tabled", "id")),
            schema("sc", table("schemed", "id")),
        )
        val rooted = client.fixture(schema("s", table("rooted", "id")))
        val from = source.id("s.source.id")
        val results = listOf(out.id("s.plain.id"), out.id("s.own.id"), out.id("s.tabled.id"), out.id("sc.schemed.id"))
        for (result in results + rooted.id("s.rooted.id")) client.derive(result, from, COPY)

        // One classification for each level of the source, so that each is carried one way only.
        val byColumn = client.addClassification(position = 1)
        val byTable = client.addClassification(position = 2)
        val bySchema = client.addClassification(position = 3)
        val byDatabase = client.addClassification(position = 4)
        val all = arrayOf(byColumn, byTable, bySchema, byDatabase)
        client.mark(source.asset("s.source.id"), byColumn)
        client.mark(source.asset("s.source"), byTable)
        client.mark(source.asset("s"), bySchema)
        client.mark(source.asset(""), byDatabase)
        // And each result but `plain` has all of them, each at a level of its own.
        client.mark(out.asset("s.own.id"), *all)
        client.mark(out.asset("s.tabled"), *all)
        client.mark(out.asset("sc"), *all)
        client.mark(rooted.asset(""), *all)

        val answer = client.lineageOf(source)
        assertEquals(6, answer.tables.size)
        for (classification in all) {
            assertEquals(pairs(from to out.id("s.plain.id")), answer.toCheck(classification), classification.key)
        }

        // Carried at two levels at once, a source is still one pair.
        client.mark(source.asset("s.source.id"), byColumn, byTable)
        assertEquals(pairs(from to out.id("s.plain.id")), client.lineageOf(source).toCheck(byTable))
    }

    @Test
    fun `one step at a time - a result that is not marked passes nothing on`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val f = client.fixture(schema("s", table("a", "id"), table("b", "id"), table("c", "id")))
        val (a, b, c) = listOf("a", "b", "c").map { f.id("s.$it.id") }
        client.derive(b, a)
        client.derive(c, b)
        val classification = client.addClassification()
        client.mark(f.asset("s.a.id"), classification)

        assertEquals(pairs(a to b), client.lineageOf(f).toCheck(classification))
        client.mark(f.asset("s.b.id"), classification)
        assertEquals(pairs(b to c), client.lineageOf(f).toCheck(classification))
        client.mark(f.asset("s.c.id"), classification)
        assertEquals(emptyList(), client.lineageOf(f).toCheck(classification), "listed, and nothing to check")
    }

    @Test
    fun `a link between two tables is never judged, and a flow inside one table is`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val f = client.fixture(schema("s", table("a", "id", "x"), table("b", "id")))
        client.derive(f.id("s.b"), f.id("s.a"), COPY)
        client.derive(f.id("s.a.x"), f.id("s.a.id"), COPY)
        val onTable = client.addClassification(position = 1)
        val onColumn = client.addClassification(position = 2)
        client.mark(f.asset("s.a"), onTable)
        client.mark(f.asset("s.a.id"), onColumn)

        val answer = client.lineageOf(f)
        assertEquals(emptyList(), answer.toCheck(onTable), "a column beside it has it from the table, and `b` is not judged")
        assertEquals(pairs(f.id("s.a.id") to f.id("s.a.x")), answer.toCheck(onColumn))
    }

    @Test
    fun `two marked sources of one result are two pairs, under each classification its own`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val f = client.fixture(schema("s", table("a", "id"), table("b", "id"), table("r", "id")))
        val (a, b, r) = listOf("a", "b", "r").map { f.id("s.$it.id") }
        client.derive(r, a)
        client.derive(r, b)
        val both = client.addClassification(position = 1)
        val one = client.addClassification(position = 2)
        client.mark(f.asset("s.a.id"), both)
        client.mark(f.asset("s.b.id"), both, one)

        val answer = client.lineageOf(f)
        assertEquals(pairs(a to r, b to r), answer.toCheck(both))
        assertEquals(pairs(b to r), answer.toCheck(one))
    }

    @Test
    fun `a damaged transformation is judged as none stated, and a damaged classification is left out with its results`() =
        testApplication {
            usePostgresTestcontainer()
            val client = admin()
            val f = client.fixture(schema("s", table("a", "id"), table("r", "id")))
            val (a, r) = listOf("a", "r").map { f.id("s.$it.id") }
            val link = client.derive(r, a, AGGREGATED)
            val kept = client.addClassification(position = 1)
            val damaged = client.addClassification(position = 2)
            client.mark(f.asset("s.a.id"), kept, damaged)
            assertEquals(emptyList(), client.lineageOf(f).toCheck(kept))
            try {
                damage("asset_links", "transformation = 'NOT_OURS'", link)
                damage("classifications", "category = 'NOT_OURS'", damaged.id)

                val answer = client.lineageOf(f)
                assertEquals(listOf(kept.id), answer.classifications.map { it.classification.id })
                assertEquals(pairs(a to r), answer.toCheck(kept))
            } finally {
                damage("asset_links", "transformation = 'AGGREGATED'", link)
                damage("classifications", "category = 'OTHER'", damaged.id)
            }
        }

    @Test
    fun `past the cap of results to check no classification is listed, and the owners still are`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val results = listOf("r1", "r2", "r3")
        val f = client.fixture(schema("s", table("a", "id"), *results.map { table(it, "id") }.toTypedArray()))
        results.forEach { client.derive(f.id("s.$it.id"), f.id("s.a.id")) }
        val owner = client.createOwner()
        client.setOwner(f.id(""), owner.id)
        val classification = client.addClassification()
        client.mark(f.asset("s.a.id"), classification)
        // One mark and three results to check.
        suspend fun answer(marks: Int, checks: Int) =
            LineageService(sharedDatabaseForTests(), LineageLimits(marks = marks, checks = checks))
                .lineage(LineageSelection.Everything(f.databaseId)).also { it.assertChecksAsTheBrowserJudged() }

        // More results to check than marks: the two numbers are not one.
        val whole = answer(marks = 1, checks = 3)
        assertFalse(whole.classificationsTruncated)
        assertEquals(listOf(classification.id), whole.classifications.map { it.classification.id })
        assertEquals(3, whole.toCheck(classification).size)

        val cut = answer(marks = 1, checks = 2)
        assertTrue(cut.classificationsTruncated)
        assertEquals(emptyList(), cut.classifications)
        assertEquals(listOf(owner.id), cut.owners.map { it.owner.id })

        // A pair that is decided about counts as one to check does.
        val from = f.id("s.a.id")
        val decided = client.postJson("/api/v1/lineage/exemptions", LineageExemptionRequest(from, f.id("s.r1.id"), classification.id))
        assertEquals(HttpStatusCode.Created, decided.status, decided.bodyAsText())
        assertTrue(answer(marks = 1, checks = 2).classificationsTruncated)
        val three = answer(marks = 1, checks = 3)
        assertEquals(2 to 1, three.toCheck(classification).size to three.classifications.single().exempt.size)

        // What a classification that is not listed would find is neither read nor counted.
        val damaged = client.addClassification(position = 2)
        client.mark(f.asset("s.a.id"), classification, damaged)
        try {
            damage("classifications", "category = 'NOT_OURS'", damaged.id)
            val beside = answer(marks = 2, checks = 3)
            assertFalse(beside.classificationsTruncated)
            assertEquals(listOf(classification.id), beside.classifications.map { it.classification.id })
        } finally {
            damage("classifications", "category = 'OTHER'", damaged.id)
        }
    }

    /**
     * The plans of what [statements] makes of the catalog's database id, with sequential scans off and after [settings]. A catalog of
     * 20,000 links between columns is inserted, analyzed and ROLLED BACK in the same transaction, as `LineageTest` does for the walk.
     * The classification `lineage-check-plan` is on five columns and on one table, the first of the registry on many columns.
     */
    private suspend fun plansOverALargeCatalog(
        settings: List<String> = emptyList(),
        statements: suspend (UInt) -> List<SqlText>,
    ): List<String> {
        val database = sharedDatabaseForTests()
        val databaseId = "(SELECT id FROM databases WHERE name = 'lineage-check-plan-test')"
        // The columns of the tables `t1` to `t2001`, ten each, by the table's number and their own.
        val columns = "(SELECT c.id, c.table_id, c.position AS k, CAST(substr(t.name, 2) AS integer) AS n FROM assets c " +
            "JOIN assets t ON t.id = c.table_id WHERE c.kind = 'COLUMN' AND c.database_id = $databaseId)"
        val catalog = listOf(
            "INSERT INTO databases (name, engine, schemas, created_by, created_at) " +
                "SELECT 'lineage-check-plan-test', 'POSTGRESQL', '[]', min(id), 0 FROM users",
            "INSERT INTO assets (kind, database_id, name, state_changed_at, created_at) SELECT 'DATABASE', id, name, 0, 0 " +
                "FROM databases WHERE id = $databaseId",
            "INSERT INTO assets (kind, database_id, parent_id, name, state_changed_at, created_at) " +
                "SELECT 'SCHEMA', database_id, id, 'public', 0, 0 FROM assets WHERE kind = 'DATABASE' AND database_id = $databaseId",
            "INSERT INTO assets (kind, database_id, parent_id, schema_id, name, state_changed_at, created_at, table_type) " +
                "SELECT 'TABLE', s.database_id, s.id, s.id, 't' || g, 0, 0, 'BASE_TABLE' " +
                "FROM assets s, generate_series(1, 2001) g WHERE s.kind = 'SCHEMA' AND s.database_id = $databaseId",
            "INSERT INTO assets (kind, database_id, parent_id, schema_id, table_id, name, position, state_changed_at, created_at) " +
                "SELECT 'COLUMN', t.database_id, t.id, t.schema_id, t.id, 'c' || g, g, 0, 0 " +
                "FROM assets t, generate_series(1, 10) g WHERE t.kind = 'TABLE' AND t.database_id = $databaseId",
            // Without statistics of the columns just inserted, the join that links them can be planned as a nested loop of minutes.
            "ANALYZE assets",
            "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, created_at) " +
                "SELECT 'DERIVED_FROM', r.id, s.id, r.table_id, s.table_id, 'DATABASE', 0 " +
                "FROM $columns s JOIN $columns r ON r.n = s.n + 1 AND r.k = s.k",
            // Marks on many columns and on one of each level above them.
            "INSERT INTO asset_classifications (asset_id, classification_id, added_by, added_at) " +
                "SELECT a.id, (SELECT min(id) FROM classifications), (SELECT min(id) FROM users), 0 FROM assets a " +
                "WHERE a.database_id = $databaseId AND (a.kind <> 'COLUMN' OR a.position = 1) " +
                "AND (a.kind <> 'TABLE' OR a.name = 't1')",
            // Decisions about one flow in ten, which the statement joins.
            "INSERT INTO lineage_exemptions (to_id, from_id, classification_id, created_by, created_at) " +
                "SELECT l.source_id, l.target_id, (SELECT min(id) FROM classifications), (SELECT min(id) FROM users), 0 " +
                "FROM asset_links l JOIN assets a ON a.id = l.source_id WHERE a.database_id = $databaseId AND l.id % 10 = 0",
            "INSERT INTO classifications (key, name, category, color, position) " +
                "VALUES ('lineage-check-plan', 'Lineage check plan', 'OTHER', 'red', 100)",
            "INSERT INTO asset_classifications (asset_id, classification_id, added_by, added_at) " +
                "SELECT a.id, (SELECT id FROM classifications WHERE key = 'lineage-check-plan'), (SELECT min(id) FROM users), 0 " +
                "FROM assets a WHERE a.database_id = $databaseId AND ((a.kind = 'TABLE' AND a.name = 't7') OR " +
                "(a.kind = 'COLUMN' AND a.position = 2 AND a.table_id IN (SELECT t.id FROM assets t WHERE t.database_id = " +
                "$databaseId AND t.kind = 'TABLE' AND t.name IN ('t11', 't12', 't13', 't14', 't15'))))",
            "ANALYZE asset_links",
            "ANALYZE asset_classifications",
            "ANALYZE lineage_exemptions",
        )
        val plans = suspendTransaction(database) {
            catalog.forEach { exec(it) }
            exec("SET LOCAL enable_seqscan = off")
            settings.forEach { exec(it) }
            val id = SqlText("SELECT d.id FROM databases d WHERE d.id = $databaseId").rows { it.id("id") }.single()
            val explained = statements(id).map { statement ->
                SqlText("EXPLAIN ").add(statement).rows { it.get(0, String::class.java).orEmpty() }.joinToString("\n")
            }
            rollback()
            explained
        }
        // relpages and reltuples are not transactional: what the rolled-back ANALYZE left is corrected for the next test.
        suspendTransaction(database) {
            exec("ANALYZE assets")
            exec("ANALYZE asset_links")
            exec("ANALYZE asset_classifications")
            exec("ANALYZE lineage_exemptions")
        }
        return plans
    }

    @Test
    fun `the rule over the links of an answer reads them by their key and joins the side of the result`() = testApplication {
        usePostgresTestcontainer()
        startApplication()

        val plan = plansOverALargeCatalog { databaseId ->
            val links = SqlText("SELECT l.id FROM asset_links l JOIN assets a ON a.id = l.source_id WHERE a.database_id = $databaseId")
                .sql(" ORDER BY l.id DESC LIMIT 50").rows { it.id("id") }
            assertEquals(50, links.size)
            val first = SqlText("SELECT min(id) AS id FROM classifications").rows { it.id("id") }
            listOf(checksOfLinksStatement(links, first, LineageLimits().checks))
        }.single()

        assertEquals(4, plan.split("asset_links_pkey").size - 1, "each of the four places a source has it from:\n$plan")
        assertFalse("Seq Scan on asset_links" in plan, plan)
        assertFalse("Seq Scan on asset_classifications" in plan, plan)
        assertFalse("Seq Scan on lineage_exemptions" in plan, plan)
        assertEquals(4, plan.split("Anti Join").size - 1, "the four places a result may have it from are joined:\n$plan")
    }

    /**
     * What the list sets for its transaction holds whatever PostgreSQL expects: nothing is merged on the classification alone. At this
     * size it reads every derivation link for each level a mark can be on (by an index, as sequential scans are off here).
     */
    @Test
    fun `the count of the list reads the marks of its classification by their index and merges nothing`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        val plans = plansOverALargeCatalog(CHECK_PLAN_SETTINGS) { databaseId ->
            val marked = SqlText("SELECT id FROM classifications WHERE key = 'lineage-check-plan'").rows { it.id("id") }.single()
            listOf(null, databaseId).map { checkCountStatement(marked, it, LineageCheckState.TO_CHECK) }
        }

        for (plan in plans) {
            assertContains(plan, "idx_asset_classifications_classification")
            assertFalse("Seq Scan on asset_links" in plan, plan)
            assertFalse("Merge Join" in plan || "Merge Anti Join" in plan, plan)
            assertEquals(8, plan.split("Anti Join").size - 1, "for the result's four levels and the four decisions:\n$plan")
        }
    }
}
