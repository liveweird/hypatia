package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.GraphLevel
import ch.nokillswit.catalog.GraphPosition
import ch.nokillswit.catalog.GraphPositionsRequest
import ch.nokillswit.catalog.GraphPositionsResponse
import ch.nokillswit.catalog.KeptGraphPosition
import ch.nokillswit.infra.db.DamagedRows
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.id
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.plugins.ProblemDetail
import ch.nokillswit.users.UserRole
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

private const val PATH = "/api/v1/graph/positions"

/**
 * Positions on the graph over HTTP: they are the caller's alone, what a save leaves out, the limits, the reset, and what goes with a
 * database and with an account, also when a save crosses their deletion.
 */
class GraphPositionTest {

    private data class Person(val client: HttpClient, val id: UInt)

    private suspend fun ApplicationTestBuilder.person(prefix: String = "gp"): Person {
        val email = uniqueEmail(prefix)
        val id = TestUsers.seed(email = email, password = "pw", role = UserRole.USER)
        return Person(authedClient(email, "pw"), id)
    }

    private fun at(assetId: UInt, x: Int = 0, y: Int = 0) = GraphPosition(assetId, x, y)

    private suspend fun HttpClient.keep(level: GraphLevel, positions: List<GraphPosition>): HttpResponse =
        postJson(PATH, GraphPositionsRequest(level, positions))

    private suspend fun HttpClient.keeps(level: GraphLevel, vararg positions: GraphPosition) {
        val response = keep(level, positions.toList())
        assertEquals(HttpStatusCode.NoContent, response.status, response.bodyAsText())
    }

    private suspend fun HttpClient.kept(level: GraphLevel = GraphLevel.TABLE): List<KeptGraphPosition> {
        val response = get("$PATH?level=$level")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        val body = response.body<GraphPositionsResponse>()
        assertEquals(level, body.level)
        return body.positions
    }

    private suspend fun HttpClient.forget(level: GraphLevel, databaseIds: List<UInt>): HttpResponse =
        delete("$PATH?level=$level" + databaseIds.joinToString("") { "&databaseId=$it" })

    private suspend fun HttpClient.forget(level: GraphLevel, databaseId: UInt): HttpResponse = forget(level, listOf(databaseId))

    /** The ids of the tables of a database, in id order. */
    private suspend fun HttpClient.tables(databaseId: UInt): List<UInt> =
        assetsByPath(databaseId).values.filter { it.kind == AssetKind.TABLE }.map { it.id }.sorted()

    private suspend fun execute(sql: String) = suspendTransaction(sharedDatabaseForTests()) { SqlText(sql).execute() }

    private suspend fun ids(sql: String): List<UInt> =
        suspendTransaction(sharedDatabaseForTests()) { SqlText(sql).rows { it.id("id") } }

    /** How many rows are kept where [condition] holds, whoever they are of. */
    private suspend fun rows(condition: String): Long =
        suspendTransaction(sharedDatabaseForTests()) { SqlText("SELECT count(*) FROM graph_positions WHERE $condition").long() }

    /** A database of [columns] columns, and their ids in id order. */
    private suspend fun HttpClient.wideDatabase(columns: Int): Pair<UInt, List<UInt>> {
        val database = addDatabase(freshName("wide"))
        val tables = (0 until columns).chunked(500).mapIndexed { table, chunk ->
            tbl("t$table", *chunk.map { col("c$it", "int") }.toTypedArray())
        }
        importSchemas(database.id, schema("public", *tables.toTypedArray()))
        val found = ids("SELECT id FROM assets WHERE kind = 'COLUMN' AND database_id = ${database.id} ORDER BY id")
        assertEquals(columns, found.size)
        return database.id to found
    }

    /** Waits until [count] backends wait for a lock that [holderPid] holds. */
    private suspend fun awaitBlocked(holderPid: Int, count: Int) = withContext(Dispatchers.IO) {
        DriverManager.getConnection(PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password).use {
            it.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))").use { query ->
                query.setInt(1, holderPid)
                withTimeout(15_000) {
                    while (query.executeQuery().use { result -> result.next(); result.getInt(1) } < count) delay(25)
                }
            }
        }
    }

    @Test
    fun `positions are kept, replaced and read back, and they are the caller's alone`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.shopDatabase()
        val (first, second, third) = admin.tables(database.id)
        val ann = person()
        val bob = person()

        ann.client.keeps(GraphLevel.TABLE, at(second, 10, -20), at(first, -1_000_000, 1_000_000))
        assertEquals(
            listOf(
                KeptGraphPosition(first, database.id, -1_000_000, 1_000_000),
                KeptGraphPosition(second, database.id, 10, -20),
            ),
            ann.client.kept(),
        )
        assertEquals(emptyList(), bob.client.kept().filter { it.databaseId == database.id })
        assertEquals(emptyList(), ann.client.kept(GraphLevel.SCHEMA))

        bob.client.keeps(GraphLevel.TABLE, at(second, 7, 7))
        ann.client.keeps(GraphLevel.TABLE, at(second, 30, 40), at(third, 50, 60))
        assertEquals(listOf(-1_000_000 to 1_000_000, 30 to 40, 50 to 60), ann.client.kept().map { it.x to it.y })
        assertEquals(listOf(KeptGraphPosition(second, database.id, 7, 7)), bob.client.kept())

        assertEquals(HttpStatusCode.NoContent, bob.client.forget(GraphLevel.TABLE, database.id).status)
        assertEquals(emptyList(), bob.client.kept())
        assertEquals(3, ann.client.kept().size, "a reset of one person is nobody else's")
        assertEquals(HttpStatusCode.NotFound, bob.client.forget(GraphLevel.TABLE, database.id).status)
    }

    @Test
    fun `a reset forgets the named databases at one level and says when there was nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val databases = List(3) { admin.shopDatabase() }
        val tables = databases.map { admin.tables(it.id).first() }
        val schemas = ids("SELECT id FROM assets WHERE kind = 'SCHEMA' AND database_id = ${databases[0].id}")
        val ann = person()
        ann.client.keeps(GraphLevel.TABLE, *tables.map { at(it) }.toTypedArray())
        ann.client.keeps(GraphLevel.SCHEMA, at(schemas.single(), 1, 2))

        val reset = ann.client.forget(GraphLevel.TABLE, listOf(databases[0].id, databases[1].id))
        assertEquals(HttpStatusCode.NoContent, reset.status, reset.bodyAsText())
        assertEquals(listOf(databases[2].id), ann.client.kept().map { it.databaseId })
        assertEquals(1, ann.client.kept(GraphLevel.SCHEMA).size, "the other level stays")

        val again = ann.client.forget(GraphLevel.TABLE, listOf(databases[0].id, databases[1].id))
        assertEquals(HttpStatusCode.NotFound, again.status)
        assertEquals("No positions are kept there", again.body<ProblemDetail>().detail)
        assertEquals(HttpStatusCode.NotFound, ann.client.forget(GraphLevel.COLUMN, databases[0].id).status)
        assertEquals(HttpStatusCode.NotFound, ann.client.forget(GraphLevel.TABLE, databases[2].id + 100_000u).status)
        assertEquals(
            HttpStatusCode.NoContent,
            ann.client.forget(GraphLevel.TABLE, listOf(databases[0].id, databases[2].id)).status,
            "one of them is enough",
        )
        assertEquals(emptyList(), ann.client.kept())
    }

    @Test
    fun `what is no asset of the level's kind in a database of the catalog is left out`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.shopDatabase()
        val gone = admin.shopDatabase()
        val damaged = admin.shopDatabase()
        val table = admin.tables(database.id).first()
        val column = ids("SELECT id FROM assets WHERE kind = 'COLUMN' AND database_id = ${database.id} ORDER BY id LIMIT 1").single()
        val ofGone = admin.tables(gone.id).first()
        val ofDamaged = admin.tables(damaged.id).first()
        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${gone.id}").status)
        val ann = person()

        ann.client.keeps(GraphLevel.TABLE, at(ofDamaged))
        execute("UPDATE databases SET engine = 'NOPE' WHERE id = ${damaged.id}")
        try {
            assertEquals(emptyList(), ann.client.kept(), "nothing of a damaged database is shown")
            ann.client.keeps(GraphLevel.TABLE, at(table), at(column), at(ofGone), at(ofDamaged), at(4_000_000_000u))
            assertEquals(listOf(table), ann.client.kept().map { it.assetId })
            assertEquals(1, rows("database_id = ${damaged.id}"), "its row stays, and the save added none")
            ann.client.keeps(GraphLevel.SCHEMA, at(table), at(column))
            assertEquals(emptyList(), ann.client.kept(GraphLevel.SCHEMA), "nothing to keep is no error")
        } finally {
            execute("UPDATE databases SET engine = 'POSTGRESQL' WHERE id = ${damaged.id}")
            DamagedRows.forget()
        }
        ann.client.keeps(GraphLevel.COLUMN, at(column), at(table))
        assertEquals(listOf(column), ann.client.kept(GraphLevel.COLUMN).map { it.assetId })
    }

    @Test
    fun `a removed asset keeps its place and takes a new one`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.shopDatabase()
        val view = admin.assetAt(database.id, "${database.name}.public.order_totals").id
        val ann = person()
        ann.client.keeps(GraphLevel.TABLE, at(view, 5, 6))

        admin.importSchemas(database.id, schema("public", CUSTOMERS_TABLE, ORDERS_TABLE), complete = true)
        assertEquals(view, admin.assetAt(database.id, "${database.name}.public.order_totals", AssetState.REMOVED).id)

        assertEquals(listOf(KeptGraphPosition(view, database.id, 5, 6)), ann.client.kept())
        ann.client.keeps(GraphLevel.TABLE, at(view, 7, 8))
        assertEquals(listOf(7 to 8), ann.client.kept().map { it.x to it.y })
    }

    @Test
    fun `a request is held to its shape, and nothing of a refused one is kept`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.shopDatabase()
        val (first, second, _) = admin.tables(database.id)
        val ann = person()
        suspend fun refused(positions: List<GraphPosition>, what: String) =
            assertEquals(HttpStatusCode.BadRequest, ann.client.keep(GraphLevel.TABLE, positions).status, what)

        refused(emptyList(), "nothing")
        refused(listOf(at(first), at(second), at(first, 1, 1)), "one asset twice")
        for (outside in listOf(1_000_001, -1_000_001, Int.MAX_VALUE, Int.MIN_VALUE)) {
            refused(listOf(at(second), at(first, x = outside)), "x $outside")
            refused(listOf(at(second), at(first, y = outside)), "y $outside")
        }

        suspend fun raw(body: String) = ann.client.post(PATH) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }.status
        fun body(level: String = "\"TABLE\"", assetId: String = "$first", x: String = "1", y: String = "2") =
            """{"level":$level,"positions":[{"assetId":$assetId,"x":$x,"y":$y}]}"""
        for (bad in listOf(
            body(level = "\"DATABASE\""),
            body(level = "null"),
            body(assetId = "-1"),
            body(assetId = "1.5"),
            body(x = "1.5"),
            body(y = "0.1"),
            body(x = "1e999"),
            body(x = "NaN"),
            body(x = "null"),
            """{"level":"TABLE","positions":[{"assetId":$first,"x":1}]}""",
            """{"level":"TABLE"}""",
            """{"positions":[]}""",
            "not json",
        )) {
            assertEquals(HttpStatusCode.BadRequest, raw(bad), bad)
        }
        assertEquals(emptyList(), ann.client.kept())

        for (query in listOf("", "?level=", "?level=table", "?level=DATABASE", "?level=TABLE&level=TABLE")) {
            assertEquals(HttpStatusCode.BadRequest, ann.client.get(PATH + query).status, "GET $query")
        }
        val hundred = (1..100).joinToString("") { "&databaseId=${database.id}" }
        for (query in listOf(
            "",
            "?level=TABLE",
            "?databaseId=${database.id}",
            "?level=TABLE&databaseId=",
            "?level=TABLE&databaseId=abc",
            "?level=TABLE&databaseId=-1",
            "?level=TABLE&databaseId=${database.id}&databaseId=-1",
            "?level=TABLE$hundred&databaseId=${database.id}",
        )) {
            assertEquals(HttpStatusCode.BadRequest, ann.client.delete(PATH + query).status, "DELETE $query")
        }
        assertEquals(HttpStatusCode.NotFound, ann.client.delete("$PATH?level=TABLE$hundred").status, "a hundred are read")
        assertEquals(HttpStatusCode.NoContent, raw(body()), "the body the others each spoil")
    }

    @Test
    fun `one save holds a whole picture, and a person keeps at most 5000 at a level`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (database, columns) = admin.wideDatabase(5_002)
        val table = admin.tables(database).first()
        val ann = person()

        val tooMany = ann.client.keep(GraphLevel.COLUMN, columns.take(501).map { at(it) })
        assertEquals(HttpStatusCode.BadRequest, tooMany.status)
        assertEquals(emptyList(), ann.client.kept(GraphLevel.COLUMN))

        columns.take(4_999).chunked(500).forEach { chunk ->
            ann.client.keeps(GraphLevel.COLUMN, *chunk.map { at(it) }.toTypedArray())
        }
        assertEquals(4_999, ann.client.kept(GraphLevel.COLUMN).size)

        val over = ann.client.keep(GraphLevel.COLUMN, listOf(at(columns[0], 9, 9), at(columns[4_999]), at(columns[5_000])))
        assertEquals(HttpStatusCode.Conflict, over.status, over.bodyAsText())
        assertEquals("urn:hypatia:graph-position-limit", over.body<ProblemDetail>().type)
        assertEquals("You cannot keep more than 5000 positions at one level", over.body<ProblemDetail>().detail)
        val after = ann.client.kept(GraphLevel.COLUMN)
        assertEquals(4_999, after.size, "nothing is written")
        assertEquals(0, after.first { it.assetId == columns[0] }.x, "not even a move")

        ann.client.keeps(GraphLevel.COLUMN, at(columns[0], 9, 9), at(columns[4_999]))
        assertEquals(5_000, ann.client.kept(GraphLevel.COLUMN).size)
        ann.client.keeps(GraphLevel.COLUMN, at(columns[1], 3, 3))
        assertEquals(HttpStatusCode.Conflict, ann.client.keep(GraphLevel.COLUMN, listOf(at(columns[5_000]))).status)
        ann.client.keeps(GraphLevel.TABLE, at(table))
        assertEquals(1, ann.client.kept().size, "each level has its own room")
        person().client.keeps(GraphLevel.COLUMN, at(columns[5_000]))
    }

    @Test
    fun `two saves at once cannot both take the last place`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val (_, columns) = admin.wideDatabase(5_001)
        val ann = person()
        columns.take(4_999).chunked(500).forEach { chunk ->
            ann.client.keeps(GraphLevel.COLUMN, *chunk.map { at(it) }.toTypedArray())
        }

        // Both queue behind the lock on this person's positions, so that neither has counted when the other starts.
        val holder = holdLocks("SELECT pg_advisory_xact_lock(hashtext('hypatia.graph_positions'), ${ann.id})")
        val statuses = coroutineScope {
            val saves = try {
                val both = columns.takeLast(2).map { async { ann.client.keep(GraphLevel.COLUMN, listOf(at(it))).status } }
                awaitBlocked(holder.pid, 2)
                both
            } finally {
                holder.release()
            }
            saves.map { it.await() }
        }

        assertEquals(listOf(HttpStatusCode.NoContent, HttpStatusCode.Conflict), statuses.sortedBy { it.value })
        assertEquals(5_000, ann.client.kept(GraphLevel.COLUMN).size)
    }

    @Test
    fun `a save locks no database, and what crossed the deletion of one is not shown and goes with the next save`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.shopDatabase()
        val other = admin.shopDatabase()
        val table = admin.tables(database.id).first()
        val ofOther = admin.tables(other.id).first()
        val ann = person()

        // What an import and a deletion hold: the database's row and the assets they rewrite. The database is flagged, not committed.
        val holder = holdLocks(
            "SELECT id FROM databases WHERE id = ${database.id} FOR UPDATE",
            "UPDATE assets SET data_type = data_type, state_changed_at = state_changed_at WHERE database_id = ${database.id}",
            "UPDATE databases SET marked_as_deleted = TRUE WHERE id = ${database.id}",
        )
        try {
            withTimeout(15_000) { ann.client.keeps(GraphLevel.TABLE, at(table)) }
            withContext(Dispatchers.IO) { holder.connection.commit() }
        } finally {
            holder.release()
        }
        assertEquals(1, rows("database_id = ${database.id}"), "the save that crossed left its row")
        assertEquals(emptyList(), ann.client.kept(), "which is not shown")

        ann.client.keeps(GraphLevel.TABLE, at(ofOther))
        assertEquals(listOf(other.id), ann.client.kept().map { it.databaseId })
        assertEquals(0, rows("database_id = ${database.id}"))
    }

    @Test
    fun `a save that meets the deletion of its account keeps nothing, and neither waits for the other in a circle`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.shopDatabase()
        val (first, second, _) = admin.tables(database.id)
        val ann = person()
        ann.client.keeps(GraphLevel.TABLE, at(first))

        // A deletion of the account: its row first, then the positions. The save moves a kept box and adds one meanwhile.
        val holder = holdLocks("SELECT id FROM users WHERE id = ${ann.id} FOR UPDATE")
        val status = coroutineScope {
            val save = async { ann.client.keep(GraphLevel.TABLE, listOf(at(first, 1, 1), at(second))).status }
            try {
                awaitBlockedBy(holder.pid)
                withContext(Dispatchers.IO) {
                    holder.connection.createStatement().use {
                        it.execute("SET lock_timeout = '10s'")
                        it.execute("DELETE FROM graph_positions WHERE user_id = ${ann.id}")
                        it.execute("UPDATE users SET marked_as_deleted = TRUE WHERE id = ${ann.id}")
                    }
                    holder.connection.commit()
                }
            } finally {
                holder.release()
            }
            save.await()
        }

        assertEquals(HttpStatusCode.NoContent, status)
        assertEquals(0, rows("user_id = ${ann.id}"))
    }

    @Test
    fun `the deletion of an account takes its positions after its row, so that no save slips in between`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("gp-admin", UserRole.ADMIN)
        val database = catalogAdmin().shopDatabase()
        val (first, second, _) = admin.tables(database.id)
        val ann = person()
        ann.client.keeps(GraphLevel.TABLE, at(first))

        // The real deletion is stopped at the positions, holding whatever it took before them; a save that adds a box comes then.
        val holder = holdLocks("SELECT 1 FROM graph_positions WHERE user_id = ${ann.id} FOR UPDATE")
        val statuses = coroutineScope {
            val both = try {
                val deletion = async { admin.delete("/api/v1/users/${ann.id}").status }
                awaitBlockedBy(holder.pid)
                val save = async { ann.client.keep(GraphLevel.TABLE, listOf(at(second))).status }
                awaitBlockedBehindWaiterOf(holder.pid)
                listOf(deletion, save)
            } finally {
                holder.release()
            }
            both.map { it.await() }
        }

        assertEquals(listOf(HttpStatusCode.NoContent, HttpStatusCode.NoContent), statuses)
        assertEquals(0, rows("user_id = ${ann.id}"))
    }

    @Test
    fun `a save and a reset that find their lock held for too long are told to try again, and change nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val database = admin.shopDatabase()
        val (first, second, _) = admin.tables(database.id)
        val ann = person()
        ann.client.keeps(GraphLevel.TABLE, at(first, 1, 2))

        val holder = holdLocks("SELECT pg_advisory_xact_lock(hashtext('hypatia.graph_positions'), ${ann.id})")
        val answers = try {
            withTimeout(20_000) {
                coroutineScope {
                    val save = async { ann.client.keep(GraphLevel.TABLE, listOf(at(first, 9, 9), at(second))) }
                    val reset = async { ann.client.forget(GraphLevel.TABLE, database.id) }
                    listOf(save.await(), reset.await())
                }
            }
        } finally {
            holder.release()
        }

        for (answer in answers) {
            assertEquals(HttpStatusCode.Conflict, answer.status, answer.bodyAsText())
            val problem = answer.body<ProblemDetail>()
            assertEquals("urn:hypatia:database-busy", problem.type)
            assertEquals("Your positions are held by another change. Nothing was changed; try again shortly", problem.detail)
            assertEquals(emptyList(), problem.databases)
        }
        assertEquals(listOf(KeptGraphPosition(first, database.id, 1, 2)), ann.client.kept())
    }

    @Test
    fun `deleting a database takes everybody's positions of it`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val doomed = admin.shopDatabase()
        val stays = admin.shopDatabase()
        val schemaId = ids("SELECT id FROM assets WHERE kind = 'SCHEMA' AND database_id = ${doomed.id}").single()
        val ann = person()
        val bob = person()
        for (each in listOf(ann, bob)) {
            each.client.keeps(GraphLevel.TABLE, at(admin.tables(doomed.id).first()), at(admin.tables(stays.id).first()))
        }
        ann.client.keeps(GraphLevel.SCHEMA, at(schemaId))

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${doomed.id}").status)

        assertEquals(0, rows("database_id = ${doomed.id}"))
        assertEquals(2, rows("database_id = ${stays.id}"))
        assertEquals(listOf(stays.id), ann.client.kept().map { it.databaseId })
        assertEquals(emptyList(), ann.client.kept(GraphLevel.SCHEMA))
    }

    @Test
    fun `deleting an account takes its positions, and nobody else's`() = testApplication {
        usePostgresTestcontainer()
        val admin = seededClient("gp-admin", UserRole.ADMIN)
        val database = catalogAdmin().shopDatabase()
        val table = admin.tables(database.id).first()
        val schemaId = ids("SELECT id FROM assets WHERE kind = 'SCHEMA' AND database_id = ${database.id}").single()
        val leaver = person("gp-leaver")
        val stays = person()
        leaver.client.keeps(GraphLevel.TABLE, at(table))
        leaver.client.keeps(GraphLevel.SCHEMA, at(schemaId))
        stays.client.keeps(GraphLevel.TABLE, at(table))

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/users/${leaver.id}").status)

        assertEquals(0, rows("user_id = ${leaver.id}"))
        assertEquals(1, rows("user_id = ${stays.id}"))
    }

    @Test
    fun `positions need a session, and an integration key reaches none`() = testApplication {
        usePostgresTestcontainer()
        val anonymous = jsonClient()
        val request = GraphPositionsRequest(GraphLevel.TABLE, listOf(GraphPosition(1u, 0, 0)))
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get("$PATH?level=TABLE").status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.get(PATH).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.keep(GraphLevel.TABLE, request.positions).status)
        assertEquals(HttpStatusCode.Unauthorized, anonymous.forget(GraphLevel.TABLE, 1u).status)
        for (scope in IntegrationScope.entries) {
            withMcpAgent(scope) { agent ->
                assertTrue(agent.toolNames().isNotEmpty(), "the key itself works")
                val bearer = "Bearer ${agent.key}"
                val answers = listOf(
                    agent.http.get("$PATH?level=TABLE") { header(HttpHeaders.Authorization, bearer) },
                    agent.http.post(PATH) {
                        header(HttpHeaders.Authorization, bearer)
                        contentType(ContentType.Application.Json)
                        setBody(request)
                    },
                    agent.http.delete("$PATH?level=TABLE&databaseId=1") { header(HttpHeaders.Authorization, bearer) },
                )
                assertEquals(List(answers.size) { HttpStatusCode.Unauthorized }, answers.map { it.status }, scope.name)
            }
        }
    }
}
