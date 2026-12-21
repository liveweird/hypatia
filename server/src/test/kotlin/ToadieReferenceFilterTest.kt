package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.GraphResponse
import ch.nokillswit.catalog.ToadieReferenceKind
import ch.nokillswit.catalog.ToadieReferenceRequest
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.query.PropertyType
import ch.nokillswit.query.QueryVisibility
import ch.nokillswit.query.SavedQueryRequest
import ch.nokillswit.query.QueryVocabularyResponse
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive

/**
 * The references to Toadie as the lists and the graph filter by them (`toadieReference`) and as the query language reads them
 * (`toadieSameAs`, `toadieUsedBy`): in effect, which is the asset's own and those of its table, schema and database; the same answer
 * from every one of them; without case; and read only for an agent.
 */
class ToadieReferenceFilterTest {
    private val same = ToadieReferenceKind.SAME
    private val usedBy = ToadieReferenceKind.USED_BY

    private suspend fun HttpClient.say(asset: UInt, kind: ToadieReferenceKind, blueprint: String, identifier: String) {
        val response = postJson("/api/v1/assets/$asset/toadie-references", ToadieReferenceRequest(kind, blueprint, identifier))
        assertEquals(HttpStatusCode.Created, response.status, response.bodyAsText())
    }

    /** A database of two schemas, `public` and `archive`, each with the tables of [shopSchema]. */
    private suspend fun HttpClient.twoSchemas(): DatabaseResponse {
        val db = addDatabase()
        importSchemas(db.id, shopSchema("public"), shopSchema("archive"))
        return db
    }

    private suspend fun HttpClient.assetPaths(
        kind: AssetKind,
        db: DatabaseResponse,
        filter: String?,
        state: String = "ACTIVE",
    ): Set<String> {
        val extra = filter?.let { "&toadieReference=$it" }.orEmpty()
        val response = get("/api/v1/assets?kind=$kind&databaseId=${db.id}&state=$state&pageSize=100$extra")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val page: AssetPage = response.body()
        assertEquals(page.items.size.toLong(), page.total, "$kind $filter: the page holds the whole answer, and its total is its size")
        return page.items.map { it.path }.toSet()
    }

    private fun query(db: DatabaseResponse, kind: AssetKind, condition: String): String {
        val from = "MATCH (:Database {name: '${db.name}'})"
        return when (kind) {
            AssetKind.DATABASE -> "MATCH (x:Database {name: '${db.name}'}) WHERE $condition RETURN x"
            AssetKind.SCHEMA -> "$from-[:HAS]->(x:Schema) WHERE $condition RETURN x"
            else -> "$from-[:HAS*]->(x:${kind.name.lowercase().replaceFirstChar { it.uppercase() }}) WHERE $condition RETURN x"
        }
    }

    private suspend fun HttpClient.queried(db: DatabaseResponse, kind: AssetKind, condition: String): Set<String> {
        val page = queryPage(query(db, kind, condition))
        return page.items.map { it.path }.toSet()
    }

    private fun conditionOf(filter: String): String = when (filter) {
        "ANY" -> "x.toadieSameAs IS NOT NULL OR x.toadieUsedBy IS NOT NULL"
        "SAME" -> "x.toadieSameAs IS NOT NULL"
        "USED_BY" -> "x.toadieUsedBy IS NOT NULL"
        else -> "x.toadieSameAs IS NULL AND x.toadieUsedBy IS NULL"
    }

    private val filters = listOf("ANY", "SAME", "USED_BY", "NONE")

    /** Every kind of asset and every filter: the list, the query language and, above columns, the graph give one answer. */
    private suspend fun HttpClient.assertAgree(db: DatabaseResponse): Map<Pair<AssetKind, String>, Set<String>> {
        val answers = mutableMapOf<Pair<AssetKind, String>, Set<String>>()
        for (kind in AssetKind.entries) {
            val everything = assetPaths(kind, db, null)
            for (filter in filters) {
                val listed = assetPaths(kind, db, filter)
                assertEquals(listed, queried(db, kind, conditionOf(filter)), "$kind $filter: the query language says what the list does")
                answers[kind to filter] = listed
            }
            val linked = answers.getValue(kind to "ANY")
            val none = answers.getValue(kind to "NONE")
            assertEquals(everything, linked + none, "$kind: every asset has a reference in effect or has none")
            assertEquals(emptySet(), linked.intersect(none), "$kind: and not both")
            assertEquals(linked, answers.getValue(kind to "SAME") + answers.getValue(kind to "USED_BY"), "$kind: ANY is either kind")
            if (kind == AssetKind.TABLE || kind == AssetKind.SCHEMA) {
                for (filter in filters) {
                    val graph: GraphResponse = get("/api/v1/graph?level=$kind&databaseId=${db.id}&toadieReference=$filter").body()
                    val shown = graph.nodes.map { it.id }.toSet()
                    val ids = get("/api/v1/assets?kind=$kind&databaseId=${db.id}&toadieReference=$filter&pageSize=100").body<AssetPage>()
                        .items.map { it.id }.toSet()
                    assertEquals(ids, shown, "$kind $filter: the graph shows the nodes the list returns")
                }
            }
        }
        return answers
    }

    // --- What counts -------------------------------------------------------------------------------------------------------------

    @Test
    fun `a reference on a database counts for everything in it, and for nothing in another`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.twoSchemas()
        val other = admin.shopDatabase()
        admin.say(admin.assetAt(db.id, db.name).id, usedBy, "service", freshName("checkout"))

        val answers = admin.assertAgree(db)

        for (kind in AssetKind.entries) {
            assertEquals(admin.assetPaths(kind, db, null), answers.getValue(kind to "USED_BY"), "$kind")
            assertEquals(emptySet(), answers.getValue(kind to "SAME"), "$kind: the kind of the reference matters")
            assertEquals(emptySet(), answers.getValue(kind to "NONE"), "$kind")
            assertEquals(emptySet(), admin.assetPaths(kind, other, "ANY"), "$kind: another database has none")
        }
        assertTrue("${db.name}.archive.orders.total" in answers.getValue(AssetKind.COLUMN to "USED_BY"))
    }

    @Test
    fun `a reference on a schema counts for its tables and columns and for it, not for its database or its neighbour`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.twoSchemas()
        admin.say(admin.assetAt(db.id, "${db.name}.public").id, same, "resource", freshName("orders-db"))

        val answers = admin.assertAgree(db)

        assertEquals(setOf("${db.name}.public"), answers.getValue(AssetKind.SCHEMA to "SAME"))
        assertEquals(emptySet(), answers.getValue(AssetKind.DATABASE to "ANY"), "nothing below counts for what is above")
        assertEquals(setOf("${db.name}.archive"), answers.getValue(AssetKind.SCHEMA to "NONE"))
        val tables = answers.getValue(AssetKind.TABLE to "SAME")
        assertEquals(setOf("customers", "orders", "order_totals").map { "${db.name}.public.$it" }.toSet(), tables)
        assertTrue(answers.getValue(AssetKind.COLUMN to "SAME").all { it.startsWith("${db.name}.public.") })
        assertEquals(8, answers.getValue(AssetKind.COLUMN to "SAME").size)
        assertEquals(8, answers.getValue(AssetKind.COLUMN to "NONE").size)
    }

    @Test
    fun `a reference on a table counts for it and its columns, and a column has none of its own and none from below`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.twoSchemas()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        admin.say(orders.id, same, "resource", freshName("orders"))
        admin.say(orders.id, usedBy, "service", freshName("checkout"))
        admin.say(admin.assetAt(db.id, "${db.name}.archive.customers").id, usedBy, "service", freshName("billing"))

        val answers = admin.assertAgree(db)

        assertEquals(setOf("${db.name}.public.orders"), answers.getValue(AssetKind.TABLE to "SAME"))
        assertEquals(
            setOf("${db.name}.public.orders", "${db.name}.archive.customers"),
            answers.getValue(AssetKind.TABLE to "USED_BY"),
        )
        assertEquals(
            setOf("${db.name}.public.orders", "${db.name}.archive.customers"),
            answers.getValue(AssetKind.TABLE to "ANY"),
            "a table with both kinds is one row, not two",
        )
        assertEquals(
            setOf("id", "customer_id", "total").map { "${db.name}.public.orders.$it" }.toSet(),
            answers.getValue(AssetKind.COLUMN to "SAME"),
        )
        assertEquals(emptySet(), answers.getValue(AssetKind.SCHEMA to "ANY"), "nothing below counts for what is above")
        assertEquals(emptySet(), answers.getValue(AssetKind.DATABASE to "ANY"))
        val none = admin.get("/api/v1/assets?kind=TABLE&databaseId=${db.id}&toadieReference=NONE&pageSize=100").body<AssetPage>()
        assertEquals(4L, none.total, "six tables, two of them with one")
    }

    @Test
    fun `an asset that is gone from its database keeps its references, and so do the columns under it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase()
        admin.importSchemas(db.id, shopSchema())
        val view = admin.assetAt(db.id, "${db.name}.public.order_totals")
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        admin.say(view.id, same, "resource", freshName("totals"))
        admin.say(customers.id, usedBy, "service", freshName("crm"))
        admin.importSchemas(db.id, shopSchema().copy(tables = listOf(CUSTOMERS_TABLE, ORDERS_TABLE)), complete = true)

        assertEquals(emptySet(), admin.assetPaths(AssetKind.TABLE, db, "SAME"), "it is not in the active list")
        assertEquals(setOf(view.path), admin.assetPaths(AssetKind.TABLE, db, "SAME", state = "REMOVED"))
        assertEquals(setOf(customers.path), admin.assetPaths(AssetKind.TABLE, db, "ANY"))
        assertEquals(
            setOf("customer_id", "total").map { "${view.path}.$it" }.toSet(),
            admin.assetPaths(AssetKind.COLUMN, db, "SAME", state = "REMOVED"),
        )
        assertEquals(
            emptySet(),
            admin.queried(db, AssetKind.TABLE, "x.toadieSameAs IS NOT NULL"),
            "the query language never matches what is removed",
        )
    }

    // --- The parameter -----------------------------------------------------------------------------------------------------------

    @Test
    fun `an unknown value, another case or a repeated key is a 400 and a blank value is no filter`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        for (path in listOf("/api/v1/assets", "/api/v1/graph")) {
            for (bad in listOf("toadieReference=MAYBE", "toadieReference=same", "toadieReference=ANY&toadieReference=NONE")) {
                val response = admin.get("$path?$bad")
                assertEquals(HttpStatusCode.BadRequest, response.status, "$path?$bad")
            }
            val problem = admin.get("$path?toadieReference=MAYBE").body<ProblemDetail>()
            assertContains(problem.detail.orEmpty(), "Unknown toadieReference: MAYBE (allowed: ANY, SAME, USED_BY, NONE)")
            assertEquals(HttpStatusCode.OK, admin.get("$path?toadieReference=").status, "a blank value is no filter")
        }
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/assets?toadieReference=MAYBE").status, "the guard first")
    }

    // --- The query language ------------------------------------------------------------------------------------------------------

    @Test
    fun `every comparison ignores case, and an identifier with a slash, a percent or a quote is found as it is`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.twoSchemas()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val tag = freshName("Zażółć").replace("-", "")
        val identifier = "team/a%b'c_d\\$tag"
        admin.say(orders.id, usedBy, "Service", identifier)
        admin.say(orders.id, same, "Resource", "Checkout-API")
        fun lit(text: String) = "'" + text.replace("\\", "\\\\").replace("'", "\\'") + "'"
        suspend fun found(condition: String) = admin.queried(db, AssetKind.TABLE, condition)
        val hit = setOf(orders.path)

        for (spelled in listOf("Service $identifier", "service ${identifier.lowercase()}", "SERVICE ${identifier.uppercase()}")) {
            assertEquals(hit, found("${lit(spelled)} IN x.toadieUsedBy"), spelled)
        }
        assertEquals(hit, found("'RESOURCE checkout-api' IN x.toadieSameAs"))
        assertEquals(emptySet(), found("'resource checkout-api' IN x.toadieUsedBy"), "a kind is a kind")
        assertEquals(hit, found("x.toadieUsedBy STARTS WITH 'SERVICE team/'"))
        assertEquals(hit, found("x.toadieUsedBy ENDS WITH ${lit(identifier.uppercase())}"))
        assertEquals(hit, found("x.toadieUsedBy CONTAINS ${lit("%B'C_D")}"))
        assertEquals(hit, found("x.toadieSameAs =~ 'resource .*-api'"), "a pattern ignores case too, with no (?i)")
        assertEquals(hit, found("x.toadieSameAs =~ 'RESOURCE [a-z]+-API'"))
        assertEquals(hit, found("x.toadieSameAs =~ '(?i)resource .*'"))
        assertEquals(emptySet(), found("x.toadieSameAs =~ 'checkout-api'"), "a pattern matches the whole text, blueprint included")
        assertEquals(hit, found("x.toadieUsedBy =~ 'service \\\\w+/.*'"), "\\w is not turned into \\W by a fold of the pattern")
        // A percent and an underscore are what they are, not wildcards.
        assertEquals(emptySet(), found("x.toadieUsedBy CONTAINS 'team/a%c'"))
        assertEquals(emptySet(), found("x.toadieUsedBy CONTAINS 'b\\'c_e'") + found("x.toadieUsedBy CONTAINS 'c-d'"))
        assertEquals(emptySet(), found("'service team/a%b\\'c_dx' IN x.toadieUsedBy"))
        // The blueprint and the identifier are two values joined by one space: the identifier alone or a slash do not match.
        assertEquals(emptySet(), found("${lit(identifier)} IN x.toadieUsedBy"))
        assertEquals(emptySet(), found("${lit("Service/$identifier")} IN x.toadieUsedBy"))
        assertEquals(emptySet(), found("'service' IN x.toadieUsedBy"))
        assertEquals(hit, found("NOT 'service nobody' IN x.toadieUsedBy AND x.toadieUsedBy IS NOT NULL"))
    }

    @Test
    fun `neither a blueprint nor an identifier can hold the space the query language joins them with`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val table = admin.assetAt(db.id, "${db.name}.public.orders")
        val refused = listOf("re source" to "x", "resource" to "a b", "resource" to "a\u00A0b", "resource" to "a\tb", " resource" to "x")
        for ((blueprint, identifier) in refused) {
            val request = ToadieReferenceRequest(same, blueprint, identifier)
            val response = admin.postJson("/api/v1/assets/${table.id}/toadie-references", request)
            assertEquals(HttpStatusCode.BadRequest, response.status, "$blueprint|$identifier: ${response.bodyAsText()}")
        }
    }

    @Test
    fun `a list of references is empty when nothing is in effect, and behaves as a classification list does`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.twoSchemas()
        val customers = admin.assetAt(db.id, "${db.name}.public.customers")
        val unique = freshName("crm")
        admin.say(customers.id, usedBy, "service", unique)
        suspend fun found(kind: AssetKind, condition: String) = admin.queried(db, kind, condition)

        assertEquals(setOf(customers.path), found(AssetKind.TABLE, "'service $unique' IN x.toadieUsedBy"))
        assertEquals(setOf(customers.path), found(AssetKind.TABLE, "x.toadieUsedBy STARTS WITH 'service '"))
        assertEquals(3, found(AssetKind.COLUMN, "x.toadieUsedBy STARTS WITH 'service '").size, "a column has its table's")
        assertEquals(setOf(customers.path), found(AssetKind.TABLE, "x.toadieUsedBy IS NOT NULL"))
        assertEquals(5, found(AssetKind.TABLE, "x.toadieUsedBy IS NULL").size)
        assertEquals(5, found(AssetKind.TABLE, "NOT 'service $unique' IN x.toadieUsedBy").size, "NOT keeps what has none")
        assertEquals(emptySet(), found(AssetKind.TABLE, "x.toadieSameAs IS NOT NULL"))
        assertEquals(emptySet(), found(AssetKind.TABLE, "x.toadieUsedBy IS NULL AND x.toadieUsedBy IS NOT NULL"))
        assertEquals(emptySet(), found(AssetKind.DATABASE, "x.toadieUsedBy IS NOT NULL"), "nothing below counts")
        // Inside EXISTS, and with the table above the column that is asked.
        assertEquals(
            setOf(customers.path),
            admin.queryPage(
                "MATCH (t:Table) WHERE t.name = 'customers' AND " +
                    "EXISTS { (t)-[:HAS]->(c:Column) WHERE 'service $unique' IN c.toadieUsedBy } RETURN t",
            )
                .items.map { it.path }.filter { it.startsWith(db.name) }.toSet(),
        )
        // Not a text, so a comparison is refused as a classification list's is.
        val equal = admin.refusedQuery("MATCH (t:Table) WHERE t.toadieSameAs = 'resource x' RETURN t")
        assertContains(equal.diagnostics.single().message, "A list cannot be compared")
        val inline = admin.refusedQuery("MATCH (t:Table {toadieUsedBy: 'service x'}) RETURN t")
        assertContains(inline.diagnostics.single().message, "is a list")
    }

    @Test
    fun `a reference is compared with a text written out, never with a property, by every operator and under NOT`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val operators = listOf("IN", "STARTS WITH", "ENDS WITH", "CONTAINS", "=~")
        for (list in listOf("toadieUsedBy", "toadieSameAs")) {
            for (operator in operators) {
                val comparison = if (operator == "IN") "c.name IN c.$list" else "c.$list $operator c.name"
                for (condition in listOf(comparison, "NOT ($comparison)")) {
                    val problem = admin.refusedQuery("MATCH (c:Column) WHERE $condition RETURN c")
                    assertTrue(problem.diagnostics.all { it.code == "TYPE_MISMATCH" } && problem.diagnostics.isNotEmpty(), condition)
                }
            }
        }
        val reason = admin.refusedQuery("MATCH (c:Column) WHERE c.name IN c.toadieUsedBy RETURN c").diagnostics.single()
        assertContains(reason.message, "written out in quotes")
        assertEquals(listOf(1, 24, 1, 30), listOf(reason.line, reason.column, reason.endLine, reason.endColumn), "at the property")
        // Literals, and lists of them, stay; so do the lists of classifications and the owners, with a property.
        for (condition in listOf(
            "'a b' IN c.toadieUsedBy", "c.toadieUsedBy STARTS WITH 'a'", "c.toadieSameAs ENDS WITH 'b'", "c.toadieSameAs CONTAINS 'a'",
            "c.toadieUsedBy =~ 'a .*'", "NOT 'a b' IN c.toadieSameAs", "c.name IN ['a b']", "c.classifications STARTS WITH c.name",
        )) {
            assertTrue(admin.checkQuery("MATCH (c:Column) WHERE $condition RETURN c").valid, condition)
        }
    }

    @Test
    fun `the vocabulary offers both lists on every label, with no fixed values, and the language explains them`() = testApplication {
        usePostgresTestcontainer()
        val client = seededClient("toadie-vocabulary", UserRole.USER)
        val vocabulary: QueryVocabularyResponse = client.get("/api/v1/query/vocabulary").body()
        for (label in vocabulary.labels) {
            val properties = label.properties.associateBy { it.name }
            for (name in listOf("toadieSameAs", "toadieUsedBy")) {
                assertEquals(PropertyType.LIST, properties.getValue(name).type, "${label.name} $name")
                assertEquals(null, properties.getValue(name).values, "${label.name} $name: the entities are not a vocabulary Hypatia knows")
                assertContains(properties.getValue(name).description, "ignores case")
            }
        }
        assertTrue(vocabulary.examples.any { it.key == "usedByService" && "toadieUsedBy" in it.query })
    }

    @Test
    fun `a saved query with them runs, and a damaged database stays out of the lists, the graph and the query`() = testApplication {
        usePostgresTestcontainer()
        val s = shops()
        try {
            val unique = freshName("entity")
            val goodOrders = s.client.orders(s)
            val badOrders = s.badOrders
            s.client.say(goodOrders.id, same, "resource", unique)
            s.client.say(badOrders.id, same, "resource", unique)
            val text = "MATCH (t:Table) WHERE 'resource $unique' IN t.toadieSameAs RETURN t"
            val saved = s.client.postJson("/api/v1/saved-queries", SavedQueryRequest(freshName("toadie"), QueryVisibility.PRIVATE, text))
            assertEquals(HttpStatusCode.Created, saved.status, saved.bodyAsText())
            fun ids(page: AssetPage) = page.items.map { it.id }.toSet()
            suspend fun everywhere() = listOf(
                ids(s.client.queryPage(text)),
                s.client.get("/api/v1/assets?toadieReference=SAME&q=${s.tag}&pageSize=100").body<AssetPage>().let(::ids),
                s.client.get("/api/v1/graph?toadieReference=SAME&q=${s.tag}").body<GraphResponse>().nodes.map { it.id }.toSet(),
            )

            assertEquals(setOf(goodOrders.id, badOrders.id), ids(s.client.queryPage(text)))
            DamagedRows.forget()
            damage("databases", "engine = 'NOT_AN_ENGINE'", s.bad.id)
            try {
                everywhere().forEach { assertEquals(setOf(goodOrders.id), it) }
            } finally {
                damage("databases", "engine = 'POSTGRESQL', tls = NULL", s.bad.id)
                DamagedRows.forget()
            }
        } finally {
            s.drop()
        }
    }

    // --- Agents ------------------------------------------------------------------------------------------------------------------

    @Test
    fun `a key reads them through the query tool and has no way to add, remove or list one`() = testApplication {
        configureApp("integration.enabled" to "true")
        startApplication()
        val admin = catalogAdmin()
        val db = admin.twoSchemas()
        val orders = admin.assetAt(db.id, "${db.name}.public.orders")
        val unique = freshName("checkout")
        admin.say(orders.id, usedBy, "service", unique)
        for (scope in IntegrationScope.entries) {
            withMcpAgent(scope) { agent ->
                val asked = "MATCH (t:Table) WHERE 'SERVICE $unique' IN t.toadieUsedBy RETURN t"
                val found = agent.call("run_query", mcpArgs("query" to asked))
                assertEquals(listOf(orders.path), found.items.map { it["path"]!!.jsonPrimitive.content }, "$scope: ${found.message}")
                // Nothing of a reference is in what a tool shows, whatever is asked.
                val shown = agent.call("get_asset", mcpArgs("path" to orders.path))
                assertTrue(unique !in shown.data.toString(), "$scope: get_asset shows no reference")
                // What a key enters is judged by its own tools, which have no field for a reference.
                if (scope != IntegrationScope.READ) {
                    agent.call(
                        "annotate_assets",
                        mcpArgs(
                            "items" to listOf(
                                mapOf("path" to "${db.name}.public.customers", "toadieSameAs" to listOf("resource $unique")),
                            ),
                        ),
                    )
                }
                val direct = jsonClient().post("/api/v1/assets/${orders.id}/toadie-references") {
                    header(HttpHeaders.Authorization, "Bearer ${agent.key}")
                }
                assertEquals(HttpStatusCode.Unauthorized, direct.status, "$scope: a key opens no REST route")
                val language = agent.call("describe_query_language")
                assertContains(language.data.toString(), "toadieUsedBy")
            }
        }
        assertEquals(
            setOf(orders.path),
            admin.queried(db, AssetKind.TABLE, "x.toadieUsedBy IS NOT NULL OR x.toadieSameAs IS NOT NULL"),
            "no key added a reference",
        )
    }
}
