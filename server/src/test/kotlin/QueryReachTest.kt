package ch.nokillswit

import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetResponse
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkRequest
import ch.nokillswit.catalog.Reach
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.catalog.inSoundDatabase
import ch.nokillswit.catalog.linkEndsSound
import ch.nokillswit.catalog.soundDatabase
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.paging.PageRequest
import ch.nokillswit.query.QueryBinder
import ch.nokillswit.query.QueryCode
import ch.nokillswit.query.QueryService
import ch.nokillswit.query.idsOf
import ch.nokillswit.query.parseQuery
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** The query language for a reach that does not see a database (`query/QuerySql.kt`): it answers as if that database did not exist. */
class QueryReachTest {

    // --- The text of the statements -----------------------------------------------------------------------------------------------

    /** The statements of [QUERIES] as they are written without a reach, and, when [limited], with what a reach that hides adds. */
    private class Expected(private val limited: Boolean) {
        private val ends = linkEndsSound("l")
        private val columns = "SELECT l.provenance, l.transformation, l.constraint_name, l.note"

        private fun only(text: String) = if (limited) text else ""

        private fun node(alias: String, kind: String) =
            "($alias.state = 'ACTIVE' AND ${inSoundDatabase(alias)} AND $alias.kind IN ('$kind')" +
                "${only(" AND $alias.database_id = ANY(?)")})"

        private fun seen(alias: String) = "($alias.database_id = ANY(?))"

        private fun guarded(condition: String, vararg seen: String) =
            if (limited) "CASE WHEN ${seen.joinToString(" AND ")} THEN $condition END" else condition

        private fun seenAsset(id: String) = "(SELECT v.database_id FROM assets v WHERE v.id = $id) = ANY(?)"

        private fun links(kind: String, from: String, to: String) =
            "$columns, l.${from}_id AS from_id, l.${from}_table_id AS from_table_id, l.${to}_id AS to_id, " +
                "l.${to}_table_id AS to_table_id FROM asset_links l WHERE l.active AND $ends AND l.kind IN ('$kind')"

        private fun bothWays(kind: String) = "${links(kind, "source", "target")} UNION ALL ${links(kind, "target", "source")}"

        private fun carriers(matching: String) =
            "SELECT ac.asset_id FROM asset_classifications ac JOIN classifications c ON c.id = ac.classification_id WHERE $matching"

        private fun classified(a: String, matching: String) =
            "COALESCE($a.id IN (${carriers(matching)}) OR $a.table_id IN (${carriers(matching)}) OR " +
                "$a.schema_id IN (${carriers(matching)}) OR $a.database_id IN (SELECT r.database_id FROM assets r WHERE " +
                "r.kind = 'DATABASE' AND r.id IN (${carriers(matching)})) OR $a.id IN (SELECT k.table_id FROM assets k WHERE " +
                "k.table_id IS NOT NULL AND k.state = 'ACTIVE' AND k.id IN (${carriers(matching)})), FALSE)"

        private fun toadie(a: String): String {
            val (blueprint, identifier) = listOf("blueprint", "identifier").map { "COALESCE(e.$it, x.toadie_last_$it, x.$it)" }
            val item = "$blueprint || ' ' || $identifier ~* ?"
            val match = if (limited) "CASE WHEN ${seenAsset("x.asset_id")} THEN $item END" else item
            val taken = "COALESCE(x.toadie_id, x.toadie_last_id) IS NOT NULL AND (e.id IS NULL OR e.gone_since IS NOT NULL) " +
                "AND EXISTS (SELECT 1 FROM toadie_entities p WHERE p.gone_since IS NULL " +
                "AND LOWER(p.blueprint) = LOWER($blueprint) AND LOWER(p.identifier) = LOWER($identifier))"
            val carriers = "SELECT x.asset_id FROM asset_toadie_references x " +
                "LEFT JOIN toadie_entities e ON e.id = x.toadie_id WHERE x.kind = 'USED_BY' AND ($match) AND NOT ($taken)"
            return "COALESCE($a.id IN ($carriers) OR $a.table_id IN ($carriers) OR $a.schema_id IN ($carriers) OR " +
                "$a.database_id IN (SELECT r.database_id FROM assets r WHERE r.kind = 'DATABASE' AND r.id IN ($carriers)), FALSE)"
        }

        /** By a whole name: a reach that hides is refused the other comparisons of this list, so nothing of it stands in here. */
        private fun users(a: String): String {
            val match = "LOWER(u.blueprint || ' ' || u.identifier) = LOWER(?)"
            val carriers = "SELECT x.asset_id FROM toadie_connection c JOIN toadie_relations r ON r.relation = ANY(c.usage_relations) " +
                "JOIN toadie_entities u ON u.id = r.from_id AND u.gone_since IS NULL AND r.from_id <> r.to_id " +
                "JOIN asset_toadie_references x ON x.toadie_id = r.to_id AND x.kind = 'SAME' " +
                "WHERE c.id = 1 AND c.enabled AND ($match)"
            return "COALESCE($a.id IN ($carriers) OR $a.table_id IN ($carriers) OR $a.schema_id IN ($carriers) OR " +
                "$a.database_id IN (SELECT r.database_id FROM assets r WHERE r.kind = 'DATABASE' AND r.id IN ($carriers)), FALSE)"
        }

        private fun values(predicate: String) =
            "EXISTS (SELECT 1 FROM jsonb_array_elements_text(CAST(n0.allowed_values AS jsonb)) AS v(item) WHERE $predicate)"

        fun statements(): List<String> = listOf(
            "SELECT a.id FROM assets a JOIN databases d ON d.id = a.database_id AND " +
                "${soundDatabase("d")} LEFT JOIN assets s ON s.id = a.schema_id " +
                "LEFT JOIN assets t ON t.id = a.table_id WHERE a.id IN (SELECT DISTINCT r.id FROM assets n0, assets n1, " +
                "LATERAL (VALUES (n0.id), (n1.id)) r(id) WHERE ${node("n0", "TABLE")} AND ${node("n1", "COLUMN")} AND " +
                "((n1.table_id = n0.id AND n0.kind = 'TABLE' AND n1.kind = 'COLUMN')) AND " +
                "((${guarded("(n1.name) ~ ?", seen("n1"))}) AND (${guarded("strpos((n1.name), ?) > 0", seen("n1"))}))) " +
                "ORDER BY LOWER(d.name), d.id, LOWER(s.name) NULLS FIRST, s.id NULLS FIRST, LOWER(t.name) NULLS FIRST, " +
                "t.id NULLS FIRST, CASE WHEN a.kind = 'COLUMN' THEN a.position END, LOWER(a.name), a.id LIMIT ?",

            "SELECT DISTINCT r.id FROM assets n0, assets n1, (${links("REFERENCES", "source", "target")}) e2, " +
                "LATERAL (VALUES (n0.id)) r(id) WHERE ${node("n0", "COLUMN")} AND ${node("n1", "COLUMN")} AND " +
                "(e2.from_id = n0.id AND e2.to_id = n1.id) AND " +
                "((${guarded(
                    "starts_with((e2.note), ?)",
                    "(${seen("n0")} AND ${seen("n1")} AND (e2.from_id = n0.id AND e2.to_id = n1.id))",
                )}) AND (${guarded("right((n0.name), length((n1.name))) = (n1.name)", seen("n0"), seen("n1"))}))",

            "SELECT DISTINCT r.id FROM assets n0, assets n1, LATERAL (WITH RECURSIVE walk(id, depth) AS (SELECT n0.id, 0 UNION " +
                "SELECT s.next, w.depth + 1 FROM walk w, LATERAL (SELECT l.target_id AS next FROM asset_links l WHERE l.active " +
                "AND $ends AND l.kind IN ('DERIVED_FROM') AND l.source_id = w.id) s WHERE ${only("${seenAsset("s.next")} AND ")}" +
                "w.depth < 3) SELECT DISTINCT walk.id FROM walk WHERE walk.depth >= 1) e2(id), " +
                "LATERAL (VALUES (n0.id), (n1.id)) r(id) WHERE ${node("n0", "COLUMN")} AND ${node("n1", "COLUMN")} AND (e2.id = n1.id)",

            "SELECT DISTINCT r.id FROM assets n0, assets n1, LATERAL (WITH RECURSIVE walk(id, depth) AS (SELECT n0.id, 0 UNION " +
                "SELECT s.to_table_id, w.depth + 1 FROM walk w JOIN (${bothWays("DERIVED_FROM")}) s ON s.from_table_id = w.id " +
                "WHERE ${only("${seenAsset("s.to_table_id")} AND ")}w.depth < 10) SELECT DISTINCT walk.id FROM walk " +
                "WHERE walk.depth >= 1) e2(id), LATERAL (VALUES (n1.id)) r(id) WHERE ${node("n0", "TABLE")} AND " +
                "${node("n1", "TABLE")} AND (e2.id = n1.id)",

            "SELECT DISTINCT r.id FROM assets n0, LATERAL (VALUES (n0.id)) r(id) WHERE ${node("n0", "TABLE")} AND " +
                "(NOT (EXISTS (SELECT 1 FROM assets n1, (${bothWays("DUPLICATES")}) e2 WHERE ${node("n1", "COLUMN")} AND " +
                "(e2.from_table_id = n0.id AND e2.to_id = n1.id))))",

            "SELECT DISTINCT r.id FROM assets n0, LATERAL (VALUES (n0.id)) r(id) WHERE ${node("n0", "COLUMN")} AND " +
                "((${guarded(
                    classified(
                        "n0",
                        if (limited) "c.id = ANY(ARRAY(SELECT y.id FROM classifications y WHERE y.key ~ ?))" else "c.key ~ ?",
                    ),
                    seen("n0"),
                )}) OR (n0.id IN (${carriers("c.key = ?")})))",

            "SELECT DISTINCT r.id FROM assets n0, LATERAL (VALUES (n0.id)) r(id) WHERE ${node("n0", "TABLE")} AND " +
                "(${guarded(toadie("n0"), seen("n0"))})",

            "SELECT DISTINCT r.id FROM assets n0, LATERAL (VALUES (n0.id)) r(id) WHERE ${node("n0", "COLUMN")} AND " +
                "((${guarded(values("v.item = ?"), seen("n0"))}) AND (${guarded(values("TRUE"), seen("n0"))}))",

            "SELECT DISTINCT r.id FROM assets n0, LATERAL (VALUES (n0.id)) r(id) WHERE ${node("n0", "TABLE")} AND " +
                "(${users("n0")})",
        )
    }

    private fun compiled(text: String, reach: Reach, teams: Boolean = true): String {
        val binder = QueryBinder(listOf("x", "gdpr"), emptyList(), teams, reach)
        return idsOf(checkNotNull(binder.bind(parseQuery(text))) { binder.diagnostics.toString() }, reach).toString()
    }

    private fun compiled(reach: Reach): List<String> = QUERIES.map { compiled(it, reach) }

    /** The subqueries of [statement] that read who carries a classification or a reference, each from its parenthesis to its match. */
    private fun lookUps(statement: String): List<String> = Regex("""\(SELECT (ac|x)\.asset_id """).findAll(statement).map { start ->
        var depth = 0
        val length = statement.substring(start.range.first).indexOfFirst {
            if (it == '(') depth++ else if (it == ')') depth--
            depth == 0
        }
        statement.substring(start.range.first, start.range.first + length + 1)
    }.toList()

    @Test
    fun `who carries a classification or a reference is read once for a query, never again for each row`() {
        val reach = Reach.of(seesAll = false, changesAll = true, listed = mapOf(1u to false))
        val row = Regex("""\b[ne]\d+\.""")
        for (list in listOf("classifications", "ownClassifications", "toadieSameAs", "toadieUsedBy", "toadieUsers")) {
            // Against a property they would be read, hidden carriers too, once a row, and the time would tell how many there are.
            for (comparison in listOf("c.name IN c.$list", "c.$list CONTAINS c.name", "c.$list STARTS WITH c.name")) {
                val binder = QueryBinder(emptyList(), emptyList(), teams = true, reach = Reach.EVERYTHING)
                assertNull(binder.bind(parseQuery("MATCH (c:Column) WHERE $comparison RETURN c")), comparison)
                assertEquals(listOf(QueryCode.TYPE_MISMATCH.name), binder.diagnostics.map { it.code }, comparison)
            }
            for (comparison in listOf("'x' IN c.$list", "c.$list CONTAINS 'x'", "c.$list =~ 'x'", "c.$list IS NULL")) {
                // A reach that hides is refused a part of a user's name (`QueryBinder`), so only another reach compiles one.
                val refused = list == "toadieUsers" && ("CONTAINS" in comparison || "=~" in comparison)
                for (teams in listOf(true, false)) {
                    val asker = if (refused) Reach.EVERYTHING else reach
                    val found = lookUps(compiled("MATCH (c:Column) WHERE $comparison RETURN c", asker, teams))
                    assertTrue(found.isNotEmpty(), comparison)
                    assertEquals(emptyList(), found.filter(row::containsMatchIn), "a look-up asks nothing of the row: $comparison")
                }
            }
        }
    }

    @Test
    fun `without a chosen list to see, a query compiles word for word as it does without a reach`() {
        val changesOne = Reach.of(seesAll = true, changesAll = false, listed = mapOf(1u to true))
        for (reach in listOf(Reach.EVERYTHING, changesOne)) {
            assertEquals(Expected(limited = false).statements(), compiled(reach))
        }
    }

    @Test
    fun `for a reach that hides, every node, every walk and every text operator heeds it`() {
        for (listed in listOf(mapOf(1u to false), emptyMap())) {
            val reach = Reach.of(seesAll = false, changesAll = true, listed = listed)
            assertEquals(Expected(limited = true).statements(), compiled(reach))
        }
    }

    // --- What it answers ------------------------------------------------------------------------------------------------------------

    /** A seen database and a hidden one with links of every kind between them, and lineage that only leads through the hidden one. */
    private class Fixture(
        val admin: HttpClient,
        val seen: DatabaseResponse,
        val hidden: DatabaseResponse,
        val common: String,
        val hiddenOnly: String,
        val owner: String,
    ) {
        val without = Reach.of(seesAll = false, changesAll = true, listed = mapOf(seen.id to false))
        val both = Reach.of(seesAll = false, changesAll = true, listed = mapOf(seen.id to false, hidden.id to false))

        /** `sales.orders` for the seen database's, `#vault.stage` for the hidden one's, `@` and `#` for the two databases. */
        fun short(asset: AssetResponse): String {
            val mark = if (asset.databaseId == hidden.id) "#" else ""
            val inside = asset.path.substringAfter('.', "")
            return if (inside.isEmpty()) mark.ifEmpty { "@" } else mark + inside
        }
    }

    private fun sales() = SchemaSnapshot(
        "sales",
        tables = listOf(
            TableSnapshot(
                "orders",
                columns = listOf(
                    columnOf("id", "integer", nullable = false),
                    columnOf("total", "integer"),
                    columnOf("email", "text"),
                    columnOf("customer", "integer"),
                    columnOf("status", "text", allowedValues = listOf("open", "closed")),
                ),
            ),
            TableSnapshot("report", columns = listOf(columnOf("total", "integer"), columnOf("name", "text"))),
            TableSnapshot("copy", columns = listOf(columnOf("name", "text"))),
            TableSnapshot("contacts", columns = listOf(columnOf("email", "text"))),
            TableSnapshot("summary", columns = listOf(columnOf("total", "integer"))),
            TableSnapshot("archive", columns = listOf(columnOf("total", "integer"))),
        ),
    )

    private fun vault() = SchemaSnapshot(
        "vault",
        tables = listOf(
            TableSnapshot("stage", columns = listOf(columnOf("total", "integer"))),
            TableSnapshot(
                "customers",
                columns = listOf(
                    columnOf("id", "integer", nullable = false),
                    columnOf("email", "text"),
                    columnOf("tier", "text", allowedValues = listOf("gold", "silver")),
                ),
            ),
            TableSnapshot("orders", columns = listOf(columnOf("id", "integer"))),
        ),
    )

    private suspend fun ApplicationTestBuilder.fixture(): Fixture {
        usePostgresTestcontainer()
        val (admin, _) = catalogAdminAndId()
        val seen = admin.addDatabase(freshName("seen"))
        admin.importSchemas(seen.id, sales())
        // Sorts before the seen one, so that a limit or a page over both would start in it.
        val hidden = admin.addDatabase(freshName("hidden"))
        admin.importSchemas(hidden.id, vault())
        val common = admin.addClassification()
        val hiddenOnly = admin.addClassification()
        val owner = admin.createOwner()
        val assets = admin.assetsByPath(seen.id) + admin.assetsByPath(hidden.id)
        fun at(path: String) = assets.getValue(if (path.startsWith("vault.")) "${hidden.name}.$path" else "${seen.name}.$path").id

        suspend fun link(kind: LinkKind, source: String, target: String, note: String? = null) {
            val response = admin.postJson("/api/v1/links", LinkRequest(kind, at(source), at(target), note = note))
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        }
        // Two steps through the hidden database, between columns and, by those links and their own, between tables.
        link(LinkKind.DERIVED_FROM, "sales.report.total", "vault.stage.total")
        link(LinkKind.DERIVED_FROM, "vault.stage.total", "sales.orders.total")
        link(LinkKind.DERIVED_FROM, "sales.summary", "vault.stage")
        link(LinkKind.DERIVED_FROM, "vault.stage", "sales.archive")
        // Two steps that stay in the seen one.
        link(LinkKind.DERIVED_FROM, "sales.report.name", "sales.copy.name")
        link(LinkKind.DERIVED_FROM, "sales.copy.name", "sales.contacts.email")
        link(LinkKind.REFERENCES, "sales.orders.customer", "vault.customers.id", "crosses")
        link(LinkKind.REFERENCES, "sales.summary.total", "sales.orders.id", "stays")
        link(LinkKind.DUPLICATES, "sales.orders.email", "vault.customers.email")
        link(LinkKind.DUPLICATES, "sales.contacts.email", "sales.copy.name")

        suspend fun classify(path: String, classification: UInt) {
            val asset = assets.getValue(if (path.startsWith("vault.")) "${hidden.name}.$path" else "${seen.name}.$path")
            admin.annotateAsset(asset, classificationIds = listOf(classification))
        }
        classify("sales.orders.email", common.id)
        classify("vault.stage.total", common.id)
        classify("vault.customers", hiddenOnly.id)
        classify("vault.customers.email", common.id)
        admin.setOwner(at("sales.report"), owner.id)
        admin.setOwner(at("vault.stage"), owner.id)
        for ((path, identifier) in listOf("sales.report" to "checkout", "vault.stage" to "checkout", "vault.customers" to "safe")) {
            val request = ToadieReferenceRequest(ToadieReferenceKind.USED_BY, "service", identifier)
            val response = admin.postJson("/api/v1/assets/${at(path)}/toadie-references", request)
            assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
        }
        return Fixture(admin, seen, hidden, common.key, hiddenOnly.key, owner.key)
    }

    private val queries get() = QueryService(sharedDatabaseForTests())

    private suspend fun page(query: String, reach: Reach, page: Int = 1, size: Int = 100): AssetPage =
        queries.run(query, PageRequest(page, size, emptyList()), 1u, reach, teams = true)

    /** Each query with what a key that sees only the first database is answered. One that sees both is answered something else. */
    private fun probes(f: Fixture): Map<String, String> {
        val tables = "sales.archive sales.contacts sales.copy sales.orders sales.report sales.summary"
        val chain = "sales.contacts.email sales.copy.name sales.report.name"
        return mapOf(
            // Nodes, named and not, and containment.
            "MATCH (d:Database) RETURN d" to "@",
            "MATCH (:Database)-[:HAS]->(:Schema)-[:HAS]->(t:Table) RETURN t" to tables,
            "MATCH (d:Database)-[:HAS*]->(c:Column {name: 'email'}) RETURN d, c" to "@ sales.contacts.email sales.orders.email",
            "MATCH (s:Schema)-[:HAS]->(:Table)-[:HAS]->(:Column {name: 'tier'}) RETURN s" to "",
            "MATCH (d:Database {name: '${f.hidden.name}'}) RETURN d" to "",
            "MATCH (c:Column {name: 'email'}) RETURN c LIMIT 1" to "sales.contacts.email",
            "MATCH (a:Table), (b:Table) WHERE a.name = b.name AND a.database <> b.database RETURN a" to "",
            // EXISTS and NOT EXISTS.
            "MATCH (c:Column) WHERE EXISTS { (c)-[:DUPLICATES]-(:Column) } RETURN c" to "sales.contacts.email sales.copy.name",
            "MATCH (t:Table) WHERE NOT EXISTS { (t)-[:REFERENCES]->(:Column) } RETURN t" to
                "sales.archive sales.contacts sales.copy sales.orders sales.report",
            "MATCH (t:Table) WHERE EXISTS { (t)-[:HAS]->(c:Column) WHERE c.name =~ 'tier|status' } RETURN t" to "sales.orders",
            "MATCH (a:Column) WHERE EXISTS { (a)-[:DERIVED_FROM*2]->(:Column) } RETURN a" to "sales.report.name",
            // Chains: the only middle of some is hidden. The walk goes from either end.
            "MATCH (a:Column)-[:DERIVED_FROM*1..3]->(b:Column) RETURN a, b" to chain,
            "MATCH (a:Column)-[:DERIVED_FROM*2]->(b:Column {name: 'total'}) RETURN a" to "",
            "MATCH (a:Column)-[:DERIVED_FROM*1..3]->(b:Column {table: 'orders'}) RETURN a" to "",
            "MATCH (a:Column)-[:DERIVED_FROM*]-(b:Column) WHERE a.table = 'orders' RETURN b" to "",
            "MATCH (a:Table)-[:DERIVED_FROM*1..3]->(b:Table) RETURN a, b" to "sales.contacts sales.copy sales.report",
            "MATCH (a:Table {name: 'summary'})-[:DERIVED_FROM*]->(b:Table) RETURN b" to "",
            "MATCH (a:Table)-[:DERIVED_FROM*]->(b:Table {name: 'archive'}) RETURN a" to "",
            // Single steps between tables: their own links and their columns'.
            "MATCH (a:Table)-[:DERIVED_FROM]->(b:Table) RETURN a, b" to "sales.contacts sales.copy sales.report",
            "MATCH (a:Table)-[:DUPLICATES]-(b:Table) RETURN a" to "sales.contacts sales.copy",
            "MATCH (t:Table)-[:REFERENCES]->(c:Column {name: 'id'}) RETURN t, c" to "sales.orders.id sales.summary",
            // Properties of a link.
            "MATCH (a:Column)-[r:REFERENCES]->(b:Column) WHERE r.note =~ '.*' RETURN a" to "sales.summary.total",
            "MATCH (a:Column)-[r:REFERENCES]->(b:Column) WHERE r.note CONTAINS 'cross' RETURN a" to "",
            "MATCH (a:Column)-[r:REFERENCES]->(b:Column) WHERE r.note = 'crosses' RETURN a" to "",
            // Text operators, on a node's own texts and between two nodes.
            "MATCH (c:Column) WHERE c.name =~ '.*' AND c.name ENDS WITH 'ier' RETURN c" to "",
            "MATCH (t:Table) WHERE t.database STARTS WITH 'hidden' RETURN t" to "",
            "MATCH (a:Table), (b:Table) WHERE a.name = b.name AND b.database STARTS WITH a.database RETURN a" to tables,
            "MATCH (t:Table) WHERE t.owner =~ '${f.owner}' RETURN t" to "sales.report",
            // Lists.
            "MATCH (t:Table) WHERE t.toadieUsedBy =~ 'service .*' RETURN t" to "sales.report",
            "MATCH (t:Table) WHERE t.toadieUsedBy CONTAINS 'safe' RETURN t" to "",
            "MATCH (t:Table) WHERE 'service safe' IN t.toadieUsedBy RETURN t" to "",
            "MATCH (c:Column) WHERE c.classifications =~ '${f.hiddenOnly}' RETURN c" to "",
            "MATCH (t:Table) WHERE t.classifications CONTAINS '${f.common}' RETURN t" to "sales.orders",
            "MATCH (c:Column) WHERE c.allowedValues =~ 'gold|open' RETURN c" to "sales.orders.status",
            "MATCH (c:Column) WHERE c.allowedValues IS NOT NULL RETURN c" to "sales.orders.status",
        )
    }

    private suspend fun answers(probes: Map<String, String>, reach: Reach): Map<String, AssetPage> =
        probes.keys.associateWith { page(it, reach) }

    /** Every result of [query] one by one, with the total each page told. */
    private suspend fun paged(query: String, reach: Reach): List<Pair<Long, List<AssetResponse>>> =
        (1..4).map { page(query, reach, it, 1).let { found -> found.total to found.items } }

    @Test
    fun `an owner that Toadie gives finds nothing in a database the key does not see`() = testApplication {
        ScheduledCopyDatabase.emptyCopy()
        val fixture = ToadieOwnerFixture()
        with(fixture) {
            readingToadie()
            val admin = administrator()
            val payments = team("payments")
            val store = entity("store", payments)
            toadieSays(payments, store)
            val owner = admin.tiedOwner(payments)
            val seen = admin.shopDatabase()
            val hidden = admin.shopDatabase()
            for (db in listOf(seen, hidden)) admin.say(admin.assetAt(db.id, db.name).id, store)
            val queries = QueryService(ScheduledCopyDatabase.database)
            val reach = Reach.of(seesAll = false, changesAll = false, listed = mapOf(seen.id to false))

            suspend fun databases(condition: String, reach: Reach) =
                queries.run("MATCH (a:Database) WHERE $condition RETURN a", PageRequest(1, 100, emptyList()), 1u, reach, teams = true)
                    .items.map { it.databaseId }.toSet()

            for (condition in listOf(
                "a.owner = '${owner.key}'",
                "a.toadieOwner = '${owner.key}'",
                "a.toadieOwner =~ '${owner.key}'",
                "a.owner CONTAINS '${owner.key}'",
            )) {
                assertEquals(setOf(seen.id, hidden.id), databases(condition, Reach.EVERYTHING), condition)
                assertEquals(setOf(seen.id), databases(condition, reach), condition)
            }
        }
    }

    @Test
    fun `a key that does not see a database is answered as if the database did not exist`() = testApplication {
        val f = fixture()
        val probes = probes(f)
        val without = answers(probes, f.without)
        val both = answers(probes, f.both)
        for ((query, expected) in probes) {
            val found = without.getValue(query)
            assertEquals(expected.split(" ").filter { it.isNotEmpty() }.sorted(), found.items.map(f::short).sorted(), query)
            assertEquals(found.items.size.toLong(), found.total, "total of $query")
            assertNotEquals(found, both.getValue(query), "the hidden database has no say in: $query")
        }
        val long = "MATCH (a:Column)-[:DERIVED_FROM*1..3]->(b:Column) RETURN a, b"
        val pages = paged(long, f.without)
        assertEquals(List(4) { 3L }, pages.map { it.first })
        assertEquals(without.getValue(long).items, pages.flatMap { it.second })

        assertEquals(HttpStatusCode.NoContent, f.admin.delete("/api/v1/databases/${f.hidden.id}").status)
        // The catalog really is without it now: what was answered then is answered still, also to who saw it.
        assertEquals(without, answers(probes, f.without))
        assertEquals(without, answers(probes, f.both))
        assertEquals(pages, paged(long, f.without))
    }

    @Test
    fun `a list of values that cannot be read in a hidden database does not fail a query`() = testApplication {
        val f = fixture()
        suspend fun damage(value: String) = suspendTransaction(sharedDatabaseForTests()) {
            SqlText("UPDATE assets SET allowed_values = ").bind(value).sql(" WHERE name = 'tier' AND database_id = ")
                .bind(f.hidden.id).execute()
        }
        val query = "MATCH (c:Column) WHERE c.allowedValues IS NOT NULL RETURN c"
        damage("5")
        try {
            assertEquals(listOf("sales.orders.status"), page(query, f.without).items.map(f::short))
            assertFails("the damage must be one a reader of it notices") { page(query, f.both) }
        } finally {
            damage("""["gold","silver"]""")
        }
    }

    private companion object {
        /** One of each place the reach is heeded in, and one of each it is not; [Expected] has their statements in this order. */
        val QUERIES = listOf(
            "MATCH (t:Table)-[:HAS]->(c:Column) WHERE c.name =~ 'x.*' AND c.name CONTAINS 'a' RETURN t, c LIMIT 5",
            "MATCH (a:Column)-[r:REFERENCES]->(b:Column) WHERE r.note STARTS WITH 'n' AND a.name ENDS WITH b.name RETURN a",
            "MATCH (a:Column)-[:DERIVED_FROM*1..3]->(b:Column) RETURN a, b",
            "MATCH (a:Table)-[:DERIVED_FROM*]-(b:Table) RETURN b",
            "MATCH (a:Table) WHERE NOT EXISTS { (a)-[:DUPLICATES]-(:Column) } RETURN a",
            "MATCH (c:Column) WHERE c.classifications =~ 'g.*' OR 'x' IN c.ownClassifications RETURN c",
            "MATCH (t:Table) WHERE t.toadieUsedBy =~ 's.*' RETURN t",
            "MATCH (c:Column) WHERE 'a' IN c.allowedValues AND c.allowedValues IS NOT NULL RETURN c",
            "MATCH (t:Table) WHERE 'service s' IN t.toadieUsers RETURN t",
        )
    }
}
