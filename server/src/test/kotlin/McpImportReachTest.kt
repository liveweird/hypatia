package ch.nokillswit

import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.OutOfReachException
import ch.nokillswit.catalog.OutOfSightException
import ch.nokillswit.catalog.Reach
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.id
import ch.nokillswit.infra.db.long
import ch.nokillswit.integration.AccessOutcome
import ch.nokillswit.integration.IntegrationScope
import ch.nokillswit.integration.KeyAccess
import ch.nokillswit.integration.MAX_KEY_DATABASES
import ch.nokillswit.sync.ImportContent
import ch.nokillswit.sync.SchemaDocumentRequest
import ch.nokillswit.sync.SyncServiceKey
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/**
 * `import_schema` and what a key reaches: which databases it finds, which it may write to, and the one it makes, which joins its
 * chosen lists in the transaction that makes it.
 */
class McpImportReachTest {

    private suspend fun ApplicationTestBuilder.enabled() {
        configureApp("integration.enabled" to "true")
        startApplication()
    }

    /** Both lists chosen: it sees [sees] and changes [changes] of them. */
    private fun chosen(sees: List<UInt>, changes: List<UInt>, scope: IntegrationScope = IntegrationScope.WRITE) =
        KeyAccess(scope, seesAll = false, sees, changesAll = false, changes)

    private fun seeing(sees: List<UInt>, scope: IntegrationScope = IntegrationScope.WRITE) =
        KeyAccess(scope, seesAll = false, sees, changesAll = true, emptyList())

    private fun changing(changes: List<UInt>, scope: IntegrationScope = IntegrationScope.WRITE) =
        KeyAccess(scope, seesAll = true, emptyList(), changesAll = false, changes)

    private fun schemas(table: String = "t", vararg extra: Pair<String, Any>) = listOf(
        mapOf(
            "name" to "app",
            "tables" to listOf(mapOf("name" to table, "columns" to listOf(mapOf("name" to "c", "dataType" to "string")), *extra)),
        ),
    )

    private val reference = mapOf("columns" to listOf("c"), "targetTable" to "nowhere", "targetColumns" to listOf("c"))

    /** The arguments of an import; [engine] and [preview] are left out when they say nothing. */
    private fun importArgs(
        database: String,
        engine: String? = null,
        preview: Boolean = false,
        complete: Boolean = false,
        schemas: List<Any> = schemas(),
    ): JsonObject {
        val asked = buildList<Pair<String, Any?>> {
            add("database" to database)
            engine?.let { add("engine" to it) }
            if (preview) add("preview" to true)
            if (complete) add("complete" to true)
            add("schemas" to schemas)
        }
        return mcpArgs(*asked.toTypedArray())
    }

    private suspend fun McpAgent.import(database: String, engine: String? = null, preview: Boolean = false) =
        call("import_schema", importArgs(database, engine, preview))

    /** Several calls in one POST, as a JSON-RPC batch; the outcomes in the order of the calls. */
    private suspend fun McpAgent.batch(vararg calls: Pair<String, JsonObject>): List<McpOutcome> {
        val messages = calls.mapIndexed { index, (tool, arguments) ->
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", index)
                put("method", "tools/call")
                put("params", buildJsonObject { put("name", tool); put("arguments", arguments) })
            }
        }
        val response = http.post("/integration/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json, text/event-stream")
            header(HttpHeaders.Authorization, "Bearer $key")
            setBody(JsonArray(messages).toString())
        }
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return Json.parseToJsonElement(response.bodyAsText()).jsonArray.map { it.jsonObject }
            .sortedBy { it["id"]!!.jsonPrimitive.content.toInt() }
            .map {
                val result = it["result"]!!.jsonObject
                McpOutcome(result["isError"]?.jsonPrimitive?.boolean == true, result["structuredContent"]!!.jsonObject)
            }
    }

    // --- What is stored ---------------------------------------------------------------------------------------------------------

    private suspend fun <T> query(block: suspend () -> T): T = suspendTransaction(sharedDatabaseForTests()) { block() }

    /** Whatever its state, so that a row that was only marked would be seen. */
    private suspend fun databasesNamed(name: String): List<UInt> = query {
        SqlText("SELECT id FROM databases WHERE LOWER(name) = LOWER(").bind(name).sql(")").rows { it.id("id") }
    }

    private suspend fun runsOf(databaseId: UInt): Long = query {
        SqlText("SELECT count(*) FROM sync_runs WHERE database_id = ").bind(databaseId).long()
    }

    private suspend fun rowsOf(clientId: UInt): Map<UInt, Boolean> = query {
        SqlText("SELECT database_id, may_change FROM integration_client_databases WHERE client_id = ").bind(clientId)
            .rows { it.id("database_id") to it.bool("may_change") }.toMap()
    }

    private suspend fun revisionOf(clientId: UInt): Long = query {
        SqlText("SELECT access_revision FROM integration_clients WHERE id = ").bind(clientId).long()
    }

    private fun LogCapture.of(message: String, clientId: UInt) =
        events.filter { it.message == message && it.hasKeyValue("clientId", clientId.toLong()) }

    // --- A database that is there ---------------------------------------------------------------------------------------------

    @Test
    fun `an import into a database the key sees and may not change is refused before anything is said of it`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val readOnly = admin.shopDatabase()
        val connected = admin.addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", "pw"))
        val changeable = admin.addDatabase()
        val ids = listOf(readOnly.id, connected.id, changeable.id)
        val runs = runsOf(readOnly.id)
        for (access in listOf(chosen(ids, listOf(changeable.id)), changing(listOf(changeable.id)))) {
            withAuditCapture { capture ->
                withMcpAgent(access) { agent ->
                    var refused = 0
                    for (database in listOf(readOnly, connected)) {
                        // No engine, the right one and a wrong one; applied, previewed and with a document that leads nowhere.
                        for (engine in listOf(null, "POSTGRESQL", "REDIS")) {
                            for (preview in listOf(false, true)) {
                                agent.import(database.name, engine, preview).assertFailed(
                                    "FORBIDDEN",
                                    "This key sees ${database.name} but may not change it, so nothing of this call was stored.",
                                )
                                refused++
                            }
                        }
                        val asked = database.name.uppercase()
                        val unreadable = importArgs(asked, schemas = schemas("t", "references" to listOf(reference)))
                        agent.call("import_schema", unreadable).assertFailed("FORBIDDEN", "This key sees $asked but may not change it")
                        refused++
                    }
                    val denials = capture.of("integration.limit_denied", agent.clientId)
                    assertEquals(refused, denials.size)
                    assertTrue(denials.all { it.hasKeyValue("limit", "changes") && it.hasKeyValue("tool", "import_schema") })
                    assertEquals(
                        setOf(readOnly.id, connected.id),
                        setOf(readOnly.id, connected.id).filter { id -> denials.any { it.hasKeyValue("databaseId", id.toLong()) } }.toSet(),
                    )
                    assertEquals(emptyList(), capture.of("database.schema_import_started", agent.clientId))
                    assertEquals(listOf(runs, 0L), listOf(runsOf(readOnly.id), runsOf(connected.id)))

                    assertEquals("SUCCEEDED", agent.import(changeable.name).text("status"))
                }
            }
        }
        assertTrue(admin.assetsByPath(readOnly.id).keys.none { ".app" in it }, "nothing of a refused import is stored")
    }

    @Test
    fun `the import judges the reach again under the database's lock, and leaves no run`() = testApplication {
        enabled()
        val (admin, adminId) = catalogAdminAndId()
        val seen = admin.addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", "pw"))
        val hidden = admin.addDatabase()
        val reach = Reach.of(seesAll = false, changesAll = false, listed = mapOf(seen.id to false))
        val sync = application.attributes[SyncServiceKey]
        suspend fun import(database: DatabaseResponse, refuseConnection: Boolean) = sync.importDocument(
            SchemaDocumentRequest(schemas = listOf(SchemaSnapshot("app"))), adminId, ImportContent.STRUCTURE, { reach },
            refuseConnection,
        ) { database.id }

        for (refuseConnection in listOf(true, false)) {
            val refused = assertFailsWith<OutOfReachException> { import(seen, refuseConnection) }
            assertEquals(seen.id, refused.databaseId)
            assertContains(refused.message.orEmpty(), "This key sees ${seen.name} but may not change it")
            val unseen = assertFailsWith<OutOfSightException> { import(hidden, refuseConnection) }
            assertEquals("Database not found", unseen.message)
        }
        assertEquals(listOf(0L, 0L), listOf(runsOf(seen.id), runsOf(hidden.id)))
    }

    @Test
    fun `a name that only a hidden database has is answered as a name nobody has, until it would be created`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val seen = admin.addDatabase()
        val name = "hidden-${UUID.randomUUID().toString().take(8)}"
        val hidden = admin.addDatabase(name, connection = connectionTo("db.example.test", 5432, "x", "u", "pw"))
        val probes = buildList {
            for (asked in listOf(name, name.uppercase())) {
                for (preview in listOf(false, true)) add(importArgs(asked, preview = preview))
                // With its engine and with another one.
                for (engine in listOf("POSTGRESQL", "REDIS")) add(importArgs(asked, engine, preview = true))
                for (preview in listOf(false, true)) {
                    add(importArgs(asked, "POSTGRESQL", preview, schemas = schemas("t", "references" to listOf(reference))))
                }
            }
        }
        // A name nobody has, asked the same ways.
        val unused = "unused-${UUID.randomUUID().toString().take(8)}"
        withAuditCapture { capture ->
            withMcpAgent(chosen(listOf(seen.id), listOf(seen.id))) { agent ->
                fun denials() = capture.of("integration.limit_denied", agent.clientId)

                /** [block] is on record once, as a look at the hidden database. */
                suspend fun <T> denied(what: Any, block: suspend () -> T): T {
                    val before = denials().size
                    val result = block()
                    assertEquals(before + 1, denials().size, "$what")
                    val event = denials().last()
                    assertTrue(event.hasKeyValue("limit", "sees") && event.hasKeyValue("tool", "import_schema"), "$what")
                    assertTrue(event.hasKeyValue("databaseId", hidden.id.toLong()), "$what")
                    assertTrue(event.hasKeyValue("clientName", agent.name), "$what")
                    return result
                }

                assertFalse(agent.import(seen.name, preview = true).isError)
                agent.import(unused).assertFailed("BAD_REQUEST", "give its engine")
                agent.import(unused, "POSTGRESQL", preview = true).assertFailed("BAD_REQUEST", "would be new")
                val unreadable = importArgs(unused, "POSTGRESQL", schemas = schemas("t", "references" to listOf(reference)))
                agent.call("import_schema", unreadable).assertFailed("BAD_REQUEST", "unknown table")
                assertEquals(emptyList(), denials(), "a name that is seen or that nobody has is no denial")

                val whileHidden = probes.map { probe -> denied(probe) { agent.answer("import_schema", probe) } }
                whileHidden.forEach { assertTrue("BAD_REQUEST" in it, it) }
                for (asked in listOf(name, name.uppercase())) {
                    for (engine in listOf("POSTGRESQL", "REDIS")) {
                        val taken = denied("$asked as $engine") { agent.import(asked, engine) }
                        taken.assertFailed("CONFLICT")
                        assertContains(taken.message, "The name '$asked' is taken")
                    }
                }
                val recorded = denials().size
                assertEquals(listOf(hidden.id), databasesNamed(name))
                assertEquals(0L, runsOf(hidden.id))
                assertEquals(mapOf(seen.id to true), rowsOf(agent.clientId))
                assertEquals(0L, revisionOf(agent.clientId))
                for (event in listOf("database.created", "integration_client.database_granted")) {
                    assertEquals(emptyList(), capture.of(event, agent.clientId), event)
                }

                // Now the name really is nobody's: the key cannot tell the two apart.
                assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${hidden.id}").status)
                assertEquals(probes.map { agent.answer("import_schema", it) }, whileHidden)
                assertEquals("SUCCEEDED", agent.import(name, "REDIS").text("status"))
                assertEquals(recorded, denials().size, "nothing is hidden under the name any more")
            }
        }
    }

    // --- A database the key makes -----------------------------------------------------------------------------------------------

    @Test
    fun `a database a key makes joins its chosen lists, and the audit says which`() = testApplication {
        enabled()
        /** [joined]: whether the new database is added to "sees" and to "changes"; [row]: what is then stored of it. */
        class Case(val access: KeyAccess, val joined: Pair<Boolean, Boolean>, val row: Boolean?)
        val cases = listOf(
            Case(KeyAccess.toEverything(IntegrationScope.WRITE), false to false, row = null),
            Case(seeing(emptyList()), true to false, row = false),
            Case(chosen(emptyList(), emptyList()), true to true, row = true),
            Case(changing(emptyList(), IntegrationScope.TRUSTED), false to true, row = true),
        )
        for (case in cases) {
            withAuditCapture { capture ->
                withMcpAgent(case.access) { agent ->
                    val name = freshName("made")
                    assertEquals("SUCCEEDED", agent.import(name, "REDIS").text("status"))
                    val made = databasesNamed(name).single()
                    assertEquals(case.row?.let { mapOf(made to it) }.orEmpty(), rowsOf(agent.clientId), "${case.access}")
                    assertEquals(if (case.row == null) 0L else 1L, revisionOf(agent.clientId), "${case.access}")

                    val granted = capture.of("integration_client.database_granted", agent.clientId)
                    assertEquals(if (case.row == null) 0 else 1, granted.size, "${case.access}")
                    granted.forEach {
                        assertTrue(it.hasKeyValue("byUserId", agent.serviceUserId.toLong()))
                        assertTrue(it.hasKeyValue("databaseId", made.toLong()))
                        assertTrue(it.hasKeyValue("sees", case.joined.first))
                        assertTrue(it.hasKeyValue("changes", case.joined.second))
                    }
                    assertEquals(1, capture.of("database.created", agent.clientId).size)

                    // In a later request, which signs in anew: the key reads it and writes to it.
                    assertFalse(agent.call("get_asset", mcpArgs("path" to "$name.app.t")).isError)
                    val item = mapOf("path" to "$name.app.t", "description" to "Said by an agent")
                    assertFalse(agent.call("annotate_assets", mcpArgs("items" to listOf(item))).isError, "${case.access}")
                    assertEquals("SUCCEEDED", agent.import(name).text("status"))
                }
            }
        }
    }

    @Test
    fun `in one batch a key makes a database and then reads and writes it`() = testApplication {
        enabled()
        for (access in listOf(chosen(emptyList(), emptyList()), changing(emptyList()), seeing(emptyList()))) {
            withMcpAgent(access) { agent ->
                val name = freshName("batch")
                val item = mapOf("path" to "$name.app.t", "description" to "Said by an agent")
                val outcomes = agent.batch(
                    "import_schema" to importArgs(name, "REDIS"),
                    "get_asset" to mcpArgs("path" to "$name.app.t"),
                    "annotate_assets" to mcpArgs("items" to listOf(item)),
                    "search_assets" to mcpArgs("kind" to "TABLE", "within" to name),
                    "import_schema" to importArgs(name),
                )
                outcomes.forEach { assertFalse(it.isError, "$access: ${it.data}") }
                assertEquals(1, outcomes[3].int("total"), "$access")
            }
        }
    }

    @Test
    fun `two calls at once that make one database make it once, and the one refused is told to call again`() = testApplication {
        enabled()
        val name = freshName("twice")
        withMcpAgent(chosen(emptyList(), emptyList())) { agent ->
            val outcomes = coroutineScope {
                List(2) { async(Dispatchers.IO) { agent.import(name, "OTHER") } }.map { it.await() }
            }
            assertTrue(outcomes.any { !it.isError }, outcomes.toString())
            // Whether the second one signed in before the database was there or after is not ours to say; both are right.
            outcomes.filter { it.isError }.forEach {
                it.assertFailed("CONFLICT")
                assertContains(it.message, "call again")
            }
            assertFalse(agent.import(name, "OTHER").isError)
            assertEquals(mapOf(databasesNamed(name).single() to true), rowsOf(agent.clientId))
        }
    }

    @Test
    fun `an import that fails after its database was made leaves it, in the lists of the key and in reach`() = testApplication {
        enabled()
        val keyed = schemas("t", "keys" to listOf(mapOf("kind" to "INDEX", "name" to "t_c", "columns" to listOf("c"))))
        withMcpAgent(chosen(emptyList(), emptyList())) { agent ->
            val name = freshName("failed")
            // The import writes the keys of the tables last but the links: held here, its statement is cancelled, which fails it.
            val holder = holdLocks("LOCK TABLE table_keys IN SHARE MODE")
            val outcomes = try {
                coroutineScope {
                    val call = async(Dispatchers.IO) {
                        agent.batch(
                            "import_schema" to importArgs(name, "REDIS", schemas = keyed),
                            "get_asset" to mcpArgs("path" to name),
                        )
                    }
                    awaitBlockedBy(holder.pid)
                    withTimeout(20_000) {
                        while (!call.isCompleted) {
                            cancelWaitersOf(holder.pid)
                            delay(25)
                        }
                    }
                    call.await()
                }
            } finally {
                holder.release()
            }
            val (imported, read) = outcomes
            assertEquals("FAILED", imported.text("status"), "${imported.data}")
            assertFalse(read.isError, "${read.data}")
            val made = databasesNamed(name).single()
            assertEquals(mapOf(made to true), rowsOf(agent.clientId))
        }
    }

    private suspend fun cancelWaitersOf(holderPid: Int) = withContext(Dispatchers.IO) {
        java.sql.DriverManager.getConnection(
            PostgresTestSupport.jdbcUrl, PostgresTestSupport.user, PostgresTestSupport.password,
        ).use { connection ->
            connection.prepareStatement("SELECT pg_cancel_backend(pid) FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid))")
                .use { it.setInt(1, holderPid); it.executeQuery().close() }
        }
    }

    @Test
    fun `a full list takes the new database back with it`() = testApplication {
        enabled()
        val owner = TestUsers.seed(uniqueEmail("import-full"), "pw")
        // Rows for the lists to point at, left out of the catalog so that no other test meets them.
        val fillers = query {
            SqlText("INSERT INTO databases (name, engine, created_by, created_at, marked_as_deleted) SELECT ")
                .bind("full-${UUID.randomUUID()}-").sql(" || n, 'OTHER', ").bind(owner)
                .sql(", 0, TRUE FROM generate_series(1, $MAX_KEY_DATABASES) n RETURNING id")
                .rows { it.id("id") }
        }
        try {
            // A full list of what it sees, and a full list of what it changes under "sees all".
            for ((access, mayChange) in listOf(seeing(emptyList()) to false, changing(emptyList()) to true)) {
                withAuditCapture { capture ->
                    withMcpAgent(access) { agent ->
                        query {
                            SqlText("INSERT INTO integration_client_databases (client_id, database_id, may_change) SELECT ")
                                .bind(agent.clientId).sql(", id, ").bind(mayChange).sql(" FROM databases WHERE id = ")
                                .bindAnyId(fillers).execute()
                        }
                        val name = freshName("too-many")
                        agent.import(name, "REDIS").assertFailed(
                            "CONFLICT", "The key's list of databases is full: it names at most $MAX_KEY_DATABASES",
                        )
                        assertEquals(emptyList(), databasesNamed(name))
                        val roots = query { SqlText("SELECT count(*) FROM assets WHERE name = ").bind(name).long() }
                        assertEquals(0L, roots)
                        assertEquals(MAX_KEY_DATABASES, rowsOf(agent.clientId).size)
                        assertEquals(0L, revisionOf(agent.clientId))
                        for (event in listOf("database.created", "integration_client.database_granted")) {
                            assertEquals(emptyList(), capture.of(event, agent.clientId), event)
                        }
                    }
                }
            }
        } finally {
            query {
                SqlText("DELETE FROM integration_client_databases WHERE database_id = ").bindAnyId(fillers).execute()
                SqlText("DELETE FROM databases WHERE id = ").bindAnyId(fillers).execute()
            }
        }
    }

    @Test
    fun `a new database joins the lists in effect when it is made, not those the request signed in with`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val listed = admin.addDatabase()
        val narrowed = chosen(listOf(listed.id), listOf(listed.id))
        val everything = KeyAccess.toEverything(IntegrationScope.WRITE)
        // Signed in with the first, changed to the second while the database is being made.
        for ((signedIn, changed) in listOf(everything to narrowed, narrowed to everything)) {
            withAuditCapture { capture ->
                withMcpAgent(signedIn) { agent ->
                    val name = freshName("race")
                    // The new database's row is in, its root asset is not: the grant, the last statement, is still to come.
                    val holder = holdLocks("LOCK TABLE assets IN SHARE MODE")
                    val outcomes = try {
                        coroutineScope {
                            val call = async(Dispatchers.IO) {
                                agent.batch(
                                    "import_schema" to importArgs(name, "REDIS"),
                                    "get_asset" to mcpArgs("path" to "$name.app.t"),
                                )
                            }
                            awaitBlockedBy(holder.pid)
                            val outcome = TestIntegrationClients.service.setAccess(agent.clientId, changed, 0).outcome
                            assertEquals(AccessOutcome.CHANGED, outcome)
                            holder.release()
                            call.await()
                        }
                    } finally {
                        holder.release()
                    }
                    outcomes.forEach { assertFalse(it.isError, "${it.data}") }
                    val made = databasesNamed(name).single()
                    val granted = capture.of("integration_client.database_granted", agent.clientId)
                    if (changed == narrowed) {
                        assertEquals(mapOf(listed.id to true, made to true), rowsOf(agent.clientId))
                        assertEquals(2L, revisionOf(agent.clientId))
                        assertTrue(granted.single().let { it.hasKeyValue("sees", true) && it.hasKeyValue("changes", true) })
                    } else {
                        assertEquals(emptyMap(), rowsOf(agent.clientId))
                        assertEquals(1L, revisionOf(agent.clientId))
                        assertEquals(emptyList(), granted)
                    }
                    // A form read before the database was made is told to read anew, whenever that would take it off a list.
                    val stale = TestIntegrationClients.service.setAccess(agent.clientId, narrowed, 0).outcome
                    assertEquals(AccessOutcome.STALE_REVISION, stale)
                }
            }
        }
    }

    // --- What a document and an answer can say of another database --------------------------------------------------------------

    @Test
    fun `a document cannot point into another database`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        val seen = admin.shopDatabase()
        val vault = "vault-${UUID.randomUUID().toString().take(8)}"
        val other = admin.addDatabase()
        val secrets = TableSnapshot("secrets", columns = listOf(columnOf("id", "integer", nullable = false)))
        admin.importSchemas(other.id, SchemaSnapshot(vault, tables = listOf(secrets)), shopSchema())
        val target = mapOf("schema" to vault, "table" to "secrets")
        val column = mapOf("name" to "c", "dataType" to "string", "derivedFrom" to listOf(target + ("column" to "id")))
        val pointing = listOf(
            "refers to an unknown table: secrets" to schemas(
                "t",
                "references" to listOf(
                    mapOf("columns" to listOf("c"), "targetSchema" to vault, "targetTable" to "secrets", "targetColumns" to listOf("id")),
                ),
            ),
            "reads an unknown table: secrets" to schemas("t", "derivedFrom" to listOf(target)),
            "comes from an unknown table: secrets" to schemas("t", "columns" to listOf(column)),
            // There is no such field, in any of them.
            "database" to schemas("t", "derivedFrom" to listOf(mapOf("database" to other.name, "table" to "orders"))),
        )
        // Not even a key that sees both can, so it is the document that cannot say it.
        val accesses = listOf(seeing(listOf(seen.id), IntegrationScope.TRUSTED), KeyAccess.toEverything(IntegrationScope.TRUSTED))
        for (access in accesses) {
            withMcpAgent(access) { agent ->
                for ((words, document) in pointing) {
                    for (database in listOf(seen.name, freshName("new"))) {
                        val arguments = importArgs(database, "POSTGRESQL", schemas = document)
                        agent.call("import_schema", arguments).assertFailed("BAD_REQUEST", words)
                    }
                }
                // A table that both databases have is the one of the database being imported.
                val name = freshName("own")
                val reading = schemas("t", "derivedFrom" to listOf(mapOf("schema" to "public", "table" to "orders")))
                val orders = schemas("t", "derivedFrom" to listOf(mapOf("schema" to "public", "table" to "orders"))) + mapOf(
                    "name" to "public",
                    "tables" to listOf(mapOf("name" to "orders", "columns" to listOf(mapOf("name" to "c", "dataType" to "string")))),
                )
                agent.call("import_schema", importArgs(name, "POSTGRESQL", schemas = reading))
                    .assertFailed("BAD_REQUEST", "reads an unknown table: orders")
                assertEquals("SUCCEEDED", agent.call("import_schema", importArgs(name, "POSTGRESQL", schemas = orders)).text("status"))
                val crossing = query {
                    SqlText(
                        "SELECT count(*) FROM asset_links l JOIN assets s ON s.id = l.source_id JOIN assets t ON t.id = l.target_id " +
                            "JOIN databases d ON d.id = s.database_id WHERE s.database_id <> t.database_id AND d.name = ",
                    ).bind(name).long()
                }
                assertEquals(0L, crossing)
            }
        }
    }

    @Test
    fun `what an import removes and counts says nothing of a database the key does not see`() = testApplication {
        enabled()
        val admin = catalogAdmin()
        // Drops the foreign key of the orders, the view over them and the columns of the customers.
        fun columns(vararg names: String) = names.map { mapOf("name" to it, "dataType" to "integer") }
        val orders = mapOf("name" to "orders", "columns" to columns("id", "customer_id", "total"))
        val kept = listOf(mapOf("name" to "public", "tables" to listOf(mapOf("name" to "customers"), orders)))
        for (scope in listOf(IntegrationScope.WRITE, IntegrationScope.TRUSTED)) {
            // Two databases alike, but one is linked with a hidden one in all ways.
            val linked = admin.shopDatabase()
            val alone = admin.shopDatabase()
            val hidden = admin.shopDatabase("hidden-${UUID.randomUUID().toString().take(8)}")
            val mine = admin.assetsByPath(linked.id)
            val theirs = admin.assetsByPath(hidden.id)
            suspend fun across(kind: LinkKind, source: String, target: String, outward: Boolean) {
                val (from, to) = if (outward) mine to theirs else theirs to mine
                val (a, b) = if (outward) linked to hidden else hidden to linked
                admin.addLink(kind, from.getValue("${a.name}.$source").id, to.getValue("${b.name}.$target").id)
            }
            across(LinkKind.DERIVED_FROM, "public.orders.total", "public.orders.id", outward = true)
            across(LinkKind.DERIVED_FROM, "public.orders.total", "public.orders.total", outward = false)
            across(LinkKind.REFERENCES, "public.orders.customer_id", "public.customers.id", outward = true)
            across(LinkKind.REFERENCES, "public.orders.customer_id", "public.customers.id", outward = false)
            across(LinkKind.DUPLICATES, "public.customers.email", "public.customers.email", outward = true)

            val access = seeing(listOf(linked.id, alone.id), scope)
            withMcpAgent(access) { agent ->
                suspend fun answer(database: DatabaseResponse, preview: Boolean): String {
                    val arguments = importArgs(database.name, preview = preview, complete = true, schemas = kept)
                    val outcome = agent.call("import_schema", arguments)
                    assertEquals("SUCCEEDED", outcome.text("status"), "${outcome.data}")
                    // The foreign key of the orders, and nothing of the links that cross: only the database's own are counted.
                    assertEquals("1", outcome.data["summary"]!!.jsonObject["linksRemoved"]?.jsonPrimitive?.content, "${outcome.data}")
                    return outcome.data.toString().replace(database.name, "the-database")
                }
                for (preview in listOf(true, false)) {
                    val told = answer(linked, preview)
                    assertEquals(answer(alone, preview), told, "$scope, preview=$preview")
                    assertFalse(hidden.name in told, told)
                }
            }
        }
    }
}
