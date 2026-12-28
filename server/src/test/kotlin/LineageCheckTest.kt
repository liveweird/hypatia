package ch.nokillswit

import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.CHECK_PLAN_SETTINGS
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.LineageCheckRole
import ch.nokillswit.catalog.LineageCheckState
import ch.nokillswit.catalog.LineageExemptionRequest
import ch.nokillswit.catalog.LineageLimits
import ch.nokillswit.catalog.LineagePair
import ch.nokillswit.catalog.LineagePathLevel
import ch.nokillswit.catalog.LineagePathLimits
import ch.nokillswit.catalog.LineagePathService
import ch.nokillswit.catalog.LineagePathsResponse
import ch.nokillswit.catalog.LineageResponse
import ch.nokillswit.catalog.LineageSelection
import ch.nokillswit.catalog.LineageService
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.LinkTransformation.AGGREGATED
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.LinkTransformation.TRANSFORMED
import ch.nokillswit.catalog.MAX_ASSET_LINEAGE_CHECKS
import ch.nokillswit.catalog.checkCountStatement
import ch.nokillswit.catalog.checksOfColumnStatement
import ch.nokillswit.catalog.checksOfLinksStatement
import ch.nokillswit.catalog.decisionsOfColumnStatement
import ch.nokillswit.catalog.silentCountStatement
import ch.nokillswit.catalog.silentPageStatement
import ch.nokillswit.catalog.stepChecksStatement
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.r2dbc.transactions.TransactionManager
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
 * The oracle of the paths: a step is to check for a classification exactly when the lineage read of the same flows lists a pair to
 * check under it, and the classifications of the answer are those, in the order of the registry.
 */
private fun LineagePathsResponse.assertChecksAsTheLineage(lineage: LineageResponse) {
    val tableOfColumn = lineage.tables.flatMap { table -> table.columns.map { it.id to table.id } }.toMap()
    fun node(columnId: UInt) = if (level == LineagePathLevel.TABLE) tableOfColumn.getValue(columnId) else columnId
    val expected = steps.associate { step ->
        val under = lineage.classifications.filter { entry ->
            entry.toCheck.any { node(it.fromId) == step.fromId && node(it.toId) == step.toId }
        }
        (step.fromId to step.toId) to under.map { it.classification.id }
    }
    assertEquals(expected, steps.associate { (it.fromId to it.toId) to it.toCheck }, "each step, at $level")
    val told = expected.values.flatten().toSet()
    val inOrder = lineage.classifications.map { it.classification.id }.filter { it in told }
    assertEquals(inOrder, classifications.map { it.id }, "the classifications of the steps, in the order of the registry")
    assertFalse(checksLeftOut)
}

/**
 * The results to check (`.claude/docs/catalog-model.md` "Results to check"): which pairs of columns the lineage read lists under each
 * classification, what the steps of the paths say of them, and the plans of the statements that say it. The answers of `LineageTest`
 * are judged by the same oracle.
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
                val paths = client.paths("databaseId" to f.databaseId)
                assertEquals(listOf(kept.id), paths.classifications.map { it.id })
                assertEquals(listOf(listOf(kept.id)), paths.steps.map { it.toCheck })
                assertFalse(paths.checksLeftOut)
            } finally {
                damage("asset_links", "transformation = 'AGGREGATED'", link)
                damage("classifications", "category = 'OTHER'", damaged.id)
            }
        }

    // --- The paths -------------------------------------------------------------------------------------------------------------

    private suspend fun HttpClient.paths(vararg parameters: Pair<String, Any>): LineagePathsResponse {
        val response = get("/api/v1/lineage/paths") { parameters.forEach { (name, value) -> parameter(name, value) } }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private fun LineagePathsResponse.step(from: UInt, to: UInt) = steps.single { it.fromId == from && it.toId == to }.toCheck

    private suspend fun HttpClient.exempt(from: UInt, to: UInt, classification: ClassificationResponse) {
        val answer = postJson("/api/v1/lineage/exemptions", LineageExemptionRequest(from, to, classification.id))
        assertEquals(HttpStatusCode.Created, answer.status, answer.bodyAsText())
    }

    @Test
    fun `a step of a path says what any pair of columns under it is to check for, in the order of the registry`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val columns = arrayOf("id", "email", "n")
        val tables = listOf("a", "b", "c", "d", "e").map { table(it, *columns) }
        val f = client.fixture(schema("s", *tables.toTypedArray()))
        fun id(path: String) = f.id("s.$path")
        columns.forEach { client.derive(id("b.$it"), id("a.$it"), if (it == "n") AGGREGATED else COPY) }
        // A result that is not marked passes nothing on, a flow that is decided about asks nothing, and a link between tables
        // says nothing of columns.
        client.derive(id("c.id"), id("b.id"), COPY)
        client.derive(id("d.id"), id("a.id"), COPY)
        client.derive(id("e"), id("a"))
        // The registry's order is not the order they were made in.
        val second = client.addClassification(position = 2)
        val first = client.addClassification(position = 1)
        val third = client.addClassification(position = 3)
        client.mark(f.asset("s.a.id"), second)
        client.mark(f.asset("s.a.email"), first, second)
        client.mark(f.asset("s.a.n"), third)
        client.exempt(id("a.id"), id("d.id"), second)

        suspend fun read(level: LineagePathLevel) = client.paths("databaseId" to f.databaseId, "level" to level.name)
            .also { it.assertChecksAsTheLineage(client.lineageOf(f)) }

        val byTable = read(LineagePathLevel.TABLE)
        assertEquals(listOf(first.id, second.id), byTable.step(id("a"), id("b")), "two pairs under one step, each once")
        assertEquals(emptyList(), byTable.step(id("b"), id("c")))
        assertEquals(emptyList(), byTable.step(id("a"), id("d")), "decided about")
        assertEquals(emptyList(), byTable.step(id("a"), id("e")), "a link between the two tables")
        assertEquals(listOf(first, second).map { it.id to it.name }, byTable.classifications.map { it.id to it.name })

        val byColumn = read(LineagePathLevel.COLUMN)
        assertEquals(listOf(second.id), byColumn.step(id("a.id"), id("b.id")))
        assertEquals(listOf(first.id, second.id), byColumn.step(id("a.email"), id("b.email")))
        assertEquals(emptyList(), byColumn.step(id("a.n"), id("b.n")), "an aggregation")

        // Deciding about one of the two pairs under a step leaves the other to say it.
        client.exempt(id("a.id"), id("b.id"), second)
        assertEquals(listOf(first.id, second.id), read(LineagePathLevel.TABLE).step(id("a"), id("b")))
        client.exempt(id("a.email"), id("b.email"), second)
        assertEquals(listOf(first.id), read(LineagePathLevel.TABLE).step(id("a"), id("b")))
        read(LineagePathLevel.COLUMN)

        // Between two ends every way is a path of its own, and its steps say the same.
        val between = client.paths("fromId" to id("a"), "toId" to id("b"))
        assertEquals(listOf(first.id), between.step(id("a"), id("b")))
        assertEquals(listOf(first.id), between.classifications.map { it.id })
    }

    @Test
    fun `past the cap of rows, or when their read takes too long, the paths are listed with no step judged`() = testApplication {
        usePostgresTestcontainer()
        val client = admin()
        val f = client.fixture(schema("s", table("a", "id", "x"), table("r1", "id", "x"), table("r2", "id")))
        fun id(path: String) = f.id("s.$path")
        listOf("r1.id" to "a.id", "r1.x" to "a.x", "r2.id" to "a.id").forEach { (to, from) -> client.derive(id(to), id(from)) }
        val classification = client.addClassification()
        listOf("s.a.id", "s.a.x").forEach { client.mark(f.asset(it), classification) }

        suspend fun answer(level: LineagePathLevel, checks: Int) = LineagePathService(
            sharedDatabaseForTests(),
            LineageService(sharedDatabaseForTests()),
            LineagePathLimits(checks = checks),
        ).paths(level, null, null, f.databaseId)

        fun LineagePathsResponse.assertLeftOut(whole: LineagePathsResponse) {
            assertTrue(checksLeftOut)
            assertEquals(emptyList(), classifications)
            assertEquals(whole.steps.map { it.copy(toCheck = emptyList()) }, steps)
            assertEquals(whole.paths, paths)
            assertEquals(whole.tables, tables)
            assertEquals(whole.truncated, truncated)
        }

        // At TABLE a step is one row for a classification, at COLUMN each pair is one.
        for ((level, rows) in listOf(LineagePathLevel.TABLE to 2, LineagePathLevel.COLUMN to 3)) {
            val whole = answer(level, rows)
            assertFalse(whole.checksLeftOut, "$level")
            assertEquals(rows, whole.steps.sumOf { it.toCheck.size }, "$level")
            assertEquals(listOf(classification.id), whole.classifications.map { it.id })
            answer(level, rows - 1).assertLeftOut(whole)
        }

        // The paths themselves read no decision: only what is to check waits for this lock, until its statement is cancelled.
        val whole = client.paths("databaseId" to f.databaseId)
        val held = holdLocks("LOCK TABLE lineage_exemptions IN ACCESS EXCLUSIVE MODE")
        try {
            client.paths("databaseId" to f.databaseId).assertLeftOut(whole)
        } finally {
            held.release()
        }
        assertEquals(whole, client.paths("databaseId" to f.databaseId))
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
     * [manyDecisions] also puts it on every second table and decides every flow from there: about 10,000 decisions of it, nearly
     * all of which apply.
     */
    private suspend fun plansOverALargeCatalog(
        settings: List<String> = emptyList(),
        manyDecisions: Boolean = false,
        statements: suspend (UInt) -> List<SqlText>,
    ): List<String> {
        val database = sharedDatabaseForTests()
        val databaseId = "(SELECT id FROM databases WHERE name = 'lineage-check-plan-test')"
        // The columns of the tables `t1` to `t2001`, ten each, by the table's number and their own.
        val columns = "(SELECT c.id, c.table_id, c.position AS k, CAST(substr(t.name, 2) AS integer) AS n FROM assets c " +
            "JOIN assets t ON t.id = c.table_id WHERE c.kind = 'COLUMN' AND c.database_id = $databaseId)"
        val planned = "(SELECT id FROM classifications WHERE key = 'lineage-check-plan')"
        val decisions = listOf(
            "INSERT INTO asset_classifications (asset_id, classification_id, added_by, added_at) " +
                "SELECT t.id, $planned, (SELECT min(id) FROM users), 0 FROM assets t WHERE t.database_id = $databaseId " +
                "AND t.kind = 'TABLE' AND CAST(substr(t.name, 2) AS integer) % 2 = 1 AND t.name <> 't7'",
            "INSERT INTO lineage_exemptions (to_id, from_id, classification_id, created_by, created_at) " +
                "SELECT l.source_id, l.target_id, $planned, (SELECT min(id) FROM users), 0 FROM asset_links l " +
                "JOIN asset_classifications m ON m.asset_id = l.target_table_id AND m.classification_id = $planned",
        )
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
        ) + (if (manyDecisions) decisions else emptyList()) + listOf(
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

    /** The page of a column reads this outside the permits of the list, so it has to start from the links of the column. */
    @Test
    fun `the rule over one column as a result or a source reads its links and decisions by an index`() = testApplication {
        usePostgresTestcontainer()
        startApplication()

        val plans = plansOverALargeCatalog { databaseId ->
            val link = "SELECT l.source_id AS result, l.target_id AS source FROM asset_links l JOIN assets a ON a.id = l.source_id " +
                "WHERE a.database_id = $databaseId ORDER BY l.id DESC LIMIT 1"
            val (result, source) = SqlText(link).rows { it.id("result") to it.id("source") }.single()
            listOf(LineageCheckRole.RESULT to result, LineageCheckRole.SOURCE to source).flatMap { (role, column) ->
                listOf(
                    checksOfColumnStatement(column, role, MAX_ASSET_LINEAGE_CHECKS),
                    decisionsOfColumnStatement(column, role, MAX_ASSET_LINEAGE_CHECKS),
                )
            }
        }
        val (asResult, asSource) = plans.chunked(2)

        for (plan in plans) {
            assertFalse("Seq Scan on asset_links" in plan, plan)
            assertFalse("Seq Scan on asset_classifications" in plan, plan)
            assertFalse("Seq Scan on lineage_exemptions" in plan, plan)
        }
        assertContains(asResult.first(), "uq_asset_links_edge")
        assertContains(asResult.last(), "uq_lineage_exemptions_flow")
        // Each of the four places a source has it from starts at the links of this column, never at those of a table.
        val ofSource = asSource.first()
        assertEquals(4, Regex("idx_asset_links_target\\b").findAll(ofSource).count(), ofSource)
        assertFalse("idx_asset_links_target_table" in ofSource, ofSource)
        assertContains(asSource.last(), "idx_lineage_exemptions_source")
    }

    /**
     * The rule joins a decision by its whole flow. An index on the source alone was preferred to the unique one, and then every result
     * of a source read every decision about that source: 6 s for 5,000 results with 5,000 decisions, 0.1 s joined by the flow. The
     * plan asked for is the generic one, which a connection settles on after a few pages of columns.
     */
    @Test
    fun `the rule finds the decision about a flow by both of its ends for a source with many results`() = testApplication {
        usePostgresTestcontainer()
        startApplication()

        val plan = genericPlanOfASourceWithManyDecisions()

        val conditions = Regex("""Scan using \w+ on lineage_exemptions.*\n\s*Index Cond: (.*)""").findAll(plan)
            .map { it.groupValues[1] }.toList()
        assertFalse(conditions.isEmpty(), plan)
        for (condition in conditions) {
            assertContains(condition, "to_id = ", message = plan)
            assertContains(condition, "from_id = ", message = plan)
        }
    }

    /** The generic plan of the rule for a source that 2,000 columns are made from, each with a decision; all of it is rolled back. */
    private suspend fun genericPlanOfASourceWithManyDecisions(): String {
        var plan = ""
        // Nearly every source has one decision, so PostgreSQL expects one of this source too.
        plansOverALargeCatalog(manyDecisions = true) { databaseId ->
            val source = SqlText("SELECT c.id FROM assets c JOIN assets t ON t.id = c.table_id WHERE c.database_id = $databaseId")
                .sql(" AND t.name = 't1' AND c.position = 1").rows { it.id("id") }.single()
            val results = "FROM assets s JOIN assets r ON r.database_id = s.database_id AND r.kind = 'COLUMN' AND r.position = 1 " +
                "AND r.table_id <> s.table_id WHERE s.id = $source ON CONFLICT DO NOTHING"
            SqlText(
                "INSERT INTO asset_links (kind, source_id, target_id, source_table_id, target_table_id, provenance, created_at) " +
                    "SELECT 'DERIVED_FROM', r.id, s.id, r.table_id, s.table_id, 'DATABASE', 0 $results",
            ).execute()
            SqlText(
                "INSERT INTO lineage_exemptions (to_id, from_id, classification_id, created_by, created_at) " +
                    "SELECT r.id, s.id, (SELECT min(id) FROM classifications), (SELECT min(id) FROM users), 0 $results",
            ).execute()
            val transaction = TransactionManager.current()
            transaction.exec("ANALYZE asset_links")
            transaction.exec("ANALYZE lineage_exemptions")
            // The parameters stay unknown to the planner: the statement travels as a text, with `$1` and so on in it.
            transaction.exec(
                "CREATE FUNCTION pg_temp.generic_plan(statement text) RETURNS SETOF text LANGUAGE plpgsql AS " +
                    "'BEGIN RETURN QUERY EXECUTE ''EXPLAIN (GENERIC_PLAN) '' || statement; END'",
            )
            var parameters = 0
            val statement = checksOfColumnStatement(source, LineageCheckRole.SOURCE, MAX_ASSET_LINEAGE_CHECKS).toString()
                .replace(Regex("\\?")) { "\$${++parameters}" }
            plan = SqlText("SELECT * FROM pg_temp.generic_plan(").bind(statement).sql(")")
                .rows { it.get(0, String::class.java).orEmpty() }.joinToString("\n")
            emptyList()
        }
        return plan
    }

    /**
     * The arrays of the ids are read from their text once, in a sub-plan of their own, and never in a condition on a row: the pairs of
     * the steps are a hashed set.
     */
    @Test
    fun `the rule over the steps of the paths reads their links by an index and each array of ids once`() = testApplication {
        usePostgresTestcontainer()
        startApplication()

        val plans = plansOverALargeCatalog { databaseId ->
            val found = "SELECT l.target_table_id AS f, l.source_table_id AS t, l.target_id AS cf, l.source_id AS ct " +
                "FROM asset_links l JOIN assets a ON a.id = l.source_id WHERE a.database_id = $databaseId ORDER BY l.id DESC LIMIT 50"
            val links = SqlText(found).rows { (it.id("f") to it.id("t")) to (it.id("cf") to it.id("ct")) }
            assertEquals(50, links.size)
            listOf(
                stepChecksStatement(LineagePathLevel.TABLE, links.map { it.first }.distinct(), LineagePathLimits().checks),
                stepChecksStatement(LineagePathLevel.COLUMN, links.map { it.second }, LineagePathLimits().checks),
            )
        }

        for (plan in plans) {
            assertFalse("Seq Scan on asset_links" in plan, plan)
            assertFalse("Seq Scan on asset_classifications" in plan, plan)
            assertFalse("cstring" in plan, "no array is parsed on a row:\n$plan")
            assertContains(plan, "hashed SubPlan")
        }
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

    /**
     * The silent list reads what the rule finds as decided once more, so its plans are held as the list's is; and with thousands
     * of decisions that apply, each decision is looked up in a hashed set of that answer and never joined with it row by row.
     */
    @Test
    fun `the silent decisions are counted and paged by an index and a hashed set of the rule`() = testApplication {
        usePostgresTestcontainer()
        startApplication()
        val plans = plansOverALargeCatalog(CHECK_PLAN_SETTINGS, manyDecisions = true) { databaseId ->
            val marked = SqlText("SELECT id FROM classifications WHERE key = 'lineage-check-plan'").rows { it.id("id") }.single()
            val decisions = SqlText("SELECT count(*) FROM lineage_exemptions WHERE classification_id = ").bind(marked).long()
            assertTrue(decisions > 9_000, "$decisions decisions")
            val silent = silentCountStatement(marked, null).long()
            assertTrue(silent < decisions / 100, "nearly all apply: $silent of $decisions say nothing")
            listOf(null, databaseId).flatMap {
                listOf(silentCountStatement(marked, it), silentPageStatement(marked, it, PageRequest(1, 20, emptyList())))
            }
        }

        for (plan in plans) {
            assertFalse("Seq Scan on asset_links" in plan, plan)
            assertFalse("Merge Join" in plan || "Merge Anti Join" in plan, plan)
            assertHashed(plan, "CTE Scan on speaking")
        }
    }

    /** The node [node] of a text plan is all that a sub-plan reads, and that sub-plan is hashed: read once, not for every row. */
    private fun assertHashed(plan: String, node: String) {
        val lines = plan.lines()
        val at = lines.indexOfFirst { node in it }
        val above = lines.getOrNull(at - 1).orEmpty().trim()
        assertTrue(above.startsWith("SubPlan "), "'$node' is under '$above':\n$plan")
        assertContains(plan, "hashed SubPlan ${above.removePrefix("SubPlan ")})", message = "not hashed:\n$plan")
    }
}
