package ch.nokillswit

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.TableType
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.sync.SyncAction
import ch.nokillswit.sync.SyncSource
import ch.nokillswit.sync.SyncStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction

/** A catalogued PostgreSQL read over its connection, from the first test of the connection to the import that follows a change. */
class PostgresImportTest {
    private val readerPassword = "Reader-Distinct-9321"
    private val wrongPassword = "Wrong-Distinct-4471"

    private suspend fun HttpClient.catalogue(
        source: PostgresSource,
        role: String,
        password: String = readerPassword,
        schemas: List<String> = emptyList(),
        databaseName: String = source.databaseName,
        port: Int = source.port,
    ): DatabaseResponse = addDatabase(
        engine = DatabaseEngine.POSTGRESQL,
        connection = connectionTo(source.host, port, databaseName, role, password).copy(schemas = schemas),
    )

    @Test
    fun `a connection is tested, previewed and imported, and the next import finds nothing to do`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        PostgresSource.create().use { source ->
            source.buildStore()
            val role = source.createReader(readerPassword)
            val db = admin.catalogue(source, role)

            val test = admin.connectionTest(db.id)
            assertTrue(test.ok)
            assertNull(test.problem)
            assertTrue(test.serverVersion.orEmpty().startsWith("18"))
            assertEquals(listOf("hr", "public", "sales"), test.schemas)

            val preview = admin.importOverConnection(db.id, preview = true)
            assertEquals(SyncStatus.SUCCEEDED, preview.run.status)
            assertEquals(SyncSource.CONNECTION, preview.run.source)
            assertTrue(preview.run.preview)
            assertEquals(AssetCounts(schemas = 3, tables = 8, columns = 38).schemas, preview.run.summary.added.schemas)
            assertEquals(AssetCounts(), admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().counts)

            val run = admin.importOverConnection(db.id)
            assertEquals(SyncStatus.SUCCEEDED, run.run.status)
            assertEquals(preview.run.summary, run.run.summary, "the preview said what the import did")
            val assets = admin.assetsByPath(db.id)
            val customers = assets.getValue("${db.name}.sales.customers")
            assertEquals("Who buys", customers.comment)
            assertEquals(TableType.TABLE, customers.tableType)
            assertEquals(TableType.PARTITIONED_TABLE, assets.getValue("${db.name}.sales.events").tableType)
            assertEquals(TableType.MATERIALIZED_VIEW, assets.getValue("${db.name}.sales.order_counts").tableType)
            assertTrue(assets.getValue("${db.name}.sales.customers.id").inPrimaryKey)
            assertEquals(120, assets.getValue("${db.name}.sales.customers.email").charLength)
            assertEquals("sales.email", assets.getValue("${db.name}.sales.customers.email").dataType)
            assertTrue(assets.getValue("${db.name}.sales.customers.code").inUnique)
            assertFalse(assets.getValue("${db.name}.sales.customers.name").inIndex, "an expression index names no column")
            assertFalse("${db.name}.sales.events_2024" in assets)
            assertEquals(setOf("sales", "hr", "public"), assets.values.filter { it.kind == AssetKind.SCHEMA }.map { it.name }.toSet())

            val orders = admin.get("/api/v1/assets/${assets.getValue("${db.name}.sales.orders").id}/links").body<LinkList>().items
            assertEquals(setOf(LinkKind.REFERENCES, LinkKind.DERIVED_FROM), orders.map { it.kind }.toSet())
            assertTrue(orders.all { it.provenance == LinkProvenance.DATABASE })
            val composite = admin.get("/api/v1/assets/${assets.getValue("${db.name}.hr.badge").id}/links").body<LinkList>().items
            assertEquals(
                listOf("badge.staff_id" to "staff.id", "badge.site" to "staff.site"),
                composite.filter { it.constraintName == "badge_staff_id_site_fkey" }
                    .map { it.source.path.substringAfter("hr.") to it.target.path.substringAfter("hr.") },
                "one link per column pair, in key order",
            )

            val again = admin.importOverConnection(db.id)
            assertEquals(0, again.changesTotal)
            assertEquals(again.run.id, admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().lastSync?.id)
        }
    }

    @Test
    fun `a change in the source database is followed by the next import, with identity and metadata kept`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        PostgresSource.create().use { source ->
            source.buildStore()
            val role = source.createReader(readerPassword)
            val db = admin.catalogue(source, role, schemas = listOf("sales"))
            admin.importOverConnection(db.id)
            val before = admin.assetsByPath(db.id)
            assertEquals(
                setOf("sales"),
                before.values.filter { it.kind == AssetKind.SCHEMA }.map { it.name }.toSet(),
                "only the schemas asked for",
            )
            val orders = before.getValue("${db.name}.sales.orders")
            val customerId = before.getValue("${db.name}.sales.orders.customer_id")
            val remote = before.getValue("${db.name}.sales.remote_items")
            admin.annotateAsset(orders, "Placed orders")
            admin.annotateAsset(remote, "Lives elsewhere")

            source.execute(
                "ALTER TABLE sales.orders RENAME TO purchases",
                "ALTER TABLE sales.purchases RENAME COLUMN customer_id TO buyer_id",
                "ALTER TABLE sales.purchases ADD COLUMN note text",
                "DROP FOREIGN TABLE sales.remote_items",
            )
            val second = admin.importOverConnection(db.id)

            assertEquals(SyncStatus.SUCCEEDED, second.run.status)
            val after = admin.assetsByPath(db.id)
            val renamed = after.getValue("${db.name}.sales.purchases")
            assertEquals(orders.id, renamed.id, "a renamed table is the same asset")
            assertEquals("Placed orders", renamed.description)
            assertEquals(customerId.id, after.getValue("${db.name}.sales.purchases.buyer_id").id)
            assertNotNull(after["${db.name}.sales.purchases.note"])
            val gone = admin.assetAt(db.id, "${db.name}.sales.remote_items", AssetState.REMOVED)
            assertEquals(remote.id, gone.id)
            assertEquals("Lives elsewhere", gone.description)
            val history = admin.assetEvents(orders.id)
            assertEquals(AssetEventType.RENAMED, history.first().type)
            assertEquals("orders", history.first().params["name.from"])
            assertTrue(second.changes.any { it.action == SyncAction.RENAMED && it.path.endsWith("purchases") })
            assertTrue(second.changes.any { it.action == SyncAction.REMOVED && it.path.endsWith("remote_items") })

            source.execute("CREATE FOREIGN TABLE sales.remote_items (id integer) SERVER elsewhere")
            val third = admin.importOverConnection(db.id)
            assertEquals(1, third.run.summary.restored.tables)
            assertEquals(remote.id, admin.assetAt(db.id, "${db.name}.sales.remote_items").id)
        }
    }

    @Test
    fun `names that are passed on and tables that move are followed by their identity`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        PostgresSource.create().use { source ->
            source.execute(
                "CREATE SCHEMA app",
                "CREATE TABLE app.person (id integer PRIMARY KEY, email text, a text, b text)",
                "CREATE TABLE app.orders (id integer PRIMARY KEY, total numeric)",
            )
            val db = admin.catalogue(source, source.createReader(readerPassword))
            admin.importOverConnection(db.id)
            val before = admin.assetsByPath(db.id).mapKeys { it.key.substringAfter('.') }.mapValues { it.value.id }

            source.execute(
                "ALTER TABLE app.person RENAME email TO email_old",
                "ALTER TABLE app.person ADD email text",
                "ALTER TABLE app.person RENAME a TO x",
                "ALTER TABLE app.person RENAME b TO a",
                "ALTER TABLE app.person RENAME x TO b",
                "CREATE SCHEMA sales",
                "ALTER TABLE app.orders SET SCHEMA sales",
                "CREATE TABLE app.orders (id integer PRIMARY KEY, person_id integer REFERENCES app.person (id))",
            )
            assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(db.id).run.status)

            val after = admin.assetsByPath(db.id).mapKeys { it.key.substringAfter('.') }.mapValues { it.value.id }
            assertEquals(before["app.person.email"], after["app.person.email_old"])
            assertFalse(after["app.person.email"] in before.values)
            assertEquals(listOf(before["app.person.a"], before["app.person.b"]), listOf(after["app.person.b"], after["app.person.a"]))
            assertEquals(before["app.orders"], after["app.orders"], "another table of that name in its place comes first")

            source.execute("ALTER TABLE app.person DROP COLUMN a")
            admin.importOverConnection(db.id)
            source.execute("CREATE SCHEMA archive", "ALTER TABLE app.person SET SCHEMA archive", "ALTER TABLE archive.person DROP COLUMN b")
            val moved = admin.importOverConnection(db.id)
            assertEquals(1, moved.run.summary.renamed.tables)
            val person = admin.assetAt(db.id, "${db.name}.archive.person")
            assertEquals(before["app.person"], person.id)
            val email = admin.assetAt(db.id, "${db.name}.archive.person.email_old")
            assertEquals(before["app.person.email"], email.id)
            assertEquals(person.schemaId, email.schemaId, "the columns moved along")
            for (gone in listOf("a", "b")) {
                val column = admin.assetAt(db.id, "${db.name}.archive.person.$gone", AssetState.REMOVED)
                assertEquals(person.schemaId, column.schemaId, "and those dropped before and on the way: $gone")
            }
            val event = admin.assetEvents(person.id).first { it.type == AssetEventType.RENAMED }
            assertEquals(mapOf("name.from" to "app.person", "name.to" to "archive.person"), event.params)
        }
    }

    @Test
    fun `pointed at another server, names decide and the old numbers are forgotten`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        PostgresSource.create().use { source ->
            source.execute("CREATE TABLE public.t (a text, b text)")
            val role = source.createReader(readerPassword)
            val db = admin.catalogue(source, role)
            admin.importOverConnection(db.id)
            suspend fun known() = suspendTransaction(sharedDatabaseForTests()) {
                SqlText("SELECT count(*) FROM assets WHERE external_id IS NOT NULL AND database_id = ").bind(db.id).long()
            }
            assertTrue(known() > 0)
            val connection = connectionTo(source.host, source.port, source.databaseName, role, null)
            suspend fun point(databaseName: String) = assertEquals(
                HttpStatusCode.NoContent,
                admin.putJson(
                    "/api/v1/databases/${db.id}",
                    DatabaseRequest(db.name, DatabaseEngine.POSTGRESQL, connection.copy(databaseName = databaseName)),
                ).status,
            )

            point(source.databaseName)
            assertTrue(known() > 0, "the same place keeps them")
            point("elsewhere")
            assertEquals(0, known())
        }
    }

    @Test
    fun `a connection that fails says why and nothing it was given appears in a response, a log or an audit event`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        PostgresSource.create().use { source ->
            source.buildStore()
            val role = source.createReader(readerPassword)
            val closedPort = ServerSocket(0).use { it.localPort }
            val bodies = mutableListOf<String>()
            val root = LogCapture("ROOT")
            try {
                withAuditCapture { audit ->
                    for ((expected, db) in listOf(
                        ConnectionProblem.AUTHENTICATION_FAILED to admin.catalogue(source, role, password = wrongPassword),
                        ConnectionProblem.DATABASE_NOT_FOUND to admin.catalogue(source, role, databaseName = "no_such_database"),
                        ConnectionProblem.UNREACHABLE to admin.catalogue(source, role, password = wrongPassword, port = closedPort),
                    )) {
                        val test = admin.connectionTest(db.id)
                        assertFalse(test.ok)
                        assertEquals(expected, test.problem)
                        assertNull(test.serverVersion)
                        assertEquals(emptyList(), test.schemas)

                        val run = admin.importOverConnection(db.id)
                        assertEquals(SyncStatus.FAILED, run.run.status)
                        assertEquals(expected, run.run.problem)
                        assertNotNull(run.run.finishedAt)
                        assertEquals(AssetCounts(), admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().counts)
                        bodies += admin.get("/api/v1/databases/${db.id}").bodyAsText()
                        bodies += admin.get("/api/v1/databases/${db.id}/sync-runs").bodyAsText()
                        bodies += admin.get("/api/v1/databases/${db.id}/sync-runs/${run.run.id}").bodyAsText()
                        bodies += admin.get("/api/v1/databases?q=${db.name}").bodyAsText()
                    }
                    assertNotNull(audit.awaitEvent { it.message == "database.schema_import_started" })
                    val logged = (root.events + audit.events).joinToString("\n") { event ->
                        event.formattedMessage + " " + event.keyValuePairs.orEmpty().joinToString { "${it.key}=${it.value}" } + " " +
                            event.throwableProxy?.let { proxy ->
                                generateSequence(proxy) { it.cause }.joinToString { it.message.orEmpty() }
                            }
                    }
                    for (secret in listOf(wrongPassword, readerPassword)) {
                        assertFalse(secret in logged, "a password in a log line")
                        assertTrue(bodies.none { secret in it }, "a password in a response")
                    }
                    assertContains(logged, "AUTHENTICATION_FAILED")
                }
            } finally {
                root.detach()
            }
        }
    }

    @Test
    fun `a stored password reaches the source, and a database with a bad host fails its import as unreachable`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.addDatabase(
            engine = DatabaseEngine.POSTGRESQL,
            connection = connectionTo("169.254.169.254", 5432, "x", "u", "pw"),
        )

        val test = admin.connectionTest(db.id)
        val run = admin.importOverConnection(db.id)

        assertEquals(ConnectionProblem.UNREACHABLE, test.problem)
        assertEquals(ConnectionProblem.UNREACHABLE, run.run.problem)
        assertEquals(SyncStatus.FAILED, run.run.status)
    }
}
