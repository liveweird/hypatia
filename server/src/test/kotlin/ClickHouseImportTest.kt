package ch.nokillswit

import ch.nokillswit.catalog.AssetCounts
import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.LinkProvenance
import ch.nokillswit.catalog.TableType
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.sync.SyncStatus
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A ClickHouse catalogued over its HTTP interface, read through the whole application. */
class ClickHouseImportTest {
    /** The stub speaks plain HTTP and ClickHouse is given the password with every request, so it needs the administrator's word. */
    private fun clickHouseTo(host: String, port: Int, databaseName: String, username: String, password: String?) =
        connectionTo(host, port, databaseName, username, password, passwordToUnverifiedServer = true)

    @Test
    fun `a ClickHouse database is tested and imported with its keys, its views and its engine's types`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        ClickHouseStub().use { stub ->
            val db = admin.addDatabase(
                engine = DatabaseEngine.CLICKHOUSE,
                connection = clickHouseTo("127.0.0.1", stub.port, "shop", "reader", "ch-secret"),
            )

            val test = admin.connectionTest(db.id)
            assertTrue(test.ok)
            assertEquals("24.8.4.13", test.serverVersion)
            assertEquals(listOf("logs", "shop"), test.schemas)

            val run = admin.importOverConnection(db.id)

            assertEquals(SyncStatus.SUCCEEDED, run.run.status)
            assertEquals(AssetCounts(schemas = 2, tables = 7, columns = 16), run.run.summary.added)
            val assets = admin.assetsByPath(db.id)
            val events = assets.getValue("${db.name}.shop.events")
            assertEquals(TableType.TABLE, events.tableType)
            assertEquals(1_200L, events.rowEstimate)
            assertEquals("What happened", events.comment)
            assertTrue(assets.getValue("${db.name}.shop.events.id").inPrimaryKey)
            assertEquals("Nullable(String)", assets.getValue("${db.name}.shop.events.payload").dataType)
            assertEquals(true, assets.getValue("${db.name}.shop.events.payload").nullable)
            assertTrue(assets.getValue("${db.name}.shop.events.ts").generated)
            assertEquals(listOf("PRIMARY_KEY", "SORTING_KEY", "PARTITION_KEY"), admin.assetDetail(events.id).keys.map { it.kind.name })
            assertFalse("${db.name}.shop..inner.events_daily" in assets)
            assertEquals(setOf("logs", "shop"), assets.values.filter { it.kind == AssetKind.SCHEMA }.map { it.name }.toSet())

            val feeds = admin.get("/api/v1/assets/${events.id}/links").body<LinkList>().items.single()
            assertEquals(LinkKind.DERIVED_FROM, feeds.kind)
            assertEquals(LinkProvenance.DATABASE, feeds.provenance)
            assertEquals("${db.name}.shop.events_daily", feeds.source.path)

            assertEquals(0, admin.importOverConnection(db.id).changesTotal)
            assertTrue(stub.queries.none { "events" in it && "system." !in it })
        }
    }

    @Test
    fun `the databases asked for are the only ones imported`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        ClickHouseStub().use { stub ->
            val connection = clickHouseTo("127.0.0.1", stub.port, "shop", "reader", "ch-secret").copy(schemas = listOf("logs"))
            val db = admin.addDatabase(engine = DatabaseEngine.CLICKHOUSE, connection = connection)

            admin.importOverConnection(db.id)

            assertEquals(setOf("logs"), admin.assetsByPath(db.id).values.filter { it.kind == AssetKind.SCHEMA }.map { it.name }.toSet())
        }
    }

    @Test
    fun `an account with letters beyond ASCII signs in, and none of it is logged when it is refused`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val root = LogCapture("ROOT")
        val user = "czytelnik-\u0142"
        val password = "za\u017c\u00f3\u0142\u0107 \u2013 g\u0119\u015bl\u0105"
        try {
            ClickHouseStub(user, password).use { stub ->
                val good = admin.addDatabase(
                    engine = DatabaseEngine.CLICKHOUSE,
                    connection = clickHouseTo("127.0.0.1", stub.port, "shop", user, password),
                )
                assertTrue(admin.connectionTest(good.id).ok)
                assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(good.id).run.status)

                val wrong = admin.addDatabase(
                    engine = DatabaseEngine.CLICKHOUSE,
                    connection = clickHouseTo("127.0.0.1", stub.port, "shop", user, "$password!"),
                )
                assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, admin.connectionTest(wrong.id).problem)
                assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, admin.importOverConnection(wrong.id).run.problem)
            }
            assertFalse(password in root.text(), "a password in a log")
            assertFalse(user in root.text(), "a user name in a log")
        } finally {
            root.detach()
        }
    }

    @Test
    fun `a user name with a colon is refused for ClickHouse alone`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        fun request(engine: DatabaseEngine) =
            DatabaseRequest(freshName("colon"), engine, clickHouseTo("db.example.test", 9000, "shop", "team:reader", "pw-for-colon"))

        assertEquals(HttpStatusCode.BadRequest, admin.postJson("/api/v1/databases", request(DatabaseEngine.CLICKHOUSE)).status)
        assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/databases", request(DatabaseEngine.POSTGRESQL)).status)
    }

    @Test
    fun `a ClickHouse that refuses is reported as the problem it is and its words never reach a response or a log`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val root = LogCapture("ROOT")
        try {
            ClickHouseStub().use { stub ->
                val db = admin.addDatabase(
                    engine = DatabaseEngine.CLICKHOUSE,
                    connection = clickHouseTo("127.0.0.1", stub.port, "shop", "reader", "wrong-ch-password"),
                )
                val test = admin.connectionTest(db.id)
                assertFalse(test.ok)
                assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, test.problem)

                val good = admin.addDatabase(
                    engine = DatabaseEngine.CLICKHOUSE,
                    connection = clickHouseTo("127.0.0.1", stub.port, "shop", "reader", "ch-secret"),
                )
                stub.fault = StubFault.Fails(500, 497)
                val denied = admin.importOverConnection(good.id)
                assertEquals(SyncStatus.FAILED, denied.run.status)
                assertEquals(ConnectionProblem.PERMISSION_DENIED, denied.run.problem)
                assertNull(denied.run.problemDetail)

                stub.fault = StubFault.Huge(70, 1_000_000)
                assertEquals(ConnectionProblem.TOO_LARGE, admin.importOverConnection(good.id).run.problem)
                stub.fault = StubFault.Garbage("nonsense\n")
                assertEquals(ConnectionProblem.FAILED, admin.importOverConnection(good.id).run.problem)

                val shown = listOf(
                    admin.get("/api/v1/databases/${db.id}").bodyAsText(),
                    admin.get("/api/v1/databases/${good.id}").bodyAsText(),
                    admin.get("/api/v1/databases/${good.id}/sync-runs").bodyAsText(),
                )
                val logged = root.text()
                for (secret in listOf("wrong-ch-password", "ch-secret")) {
                    assertTrue(shown.none { secret in it }, "a password in a response")
                    assertFalse(secret in logged, "a password in a log")
                }
                assertEquals(AssetCounts(), admin.get("/api/v1/databases/${good.id}").body<DatabaseResponse>().counts)
            }
        } finally {
            root.detach()
        }
    }

    @Test
    fun `a ClickHouse without the word is tested and imported without a single request, and says why`() = testApplication {
        val key = strongEncryptionKey()
        configureApp("security.encryption.key" to key)
        startApplication()
        val admin = catalogAdmin()
        ClickHouseStub().use { stub ->
            val db = admin.addDatabase(
                engine = DatabaseEngine.CLICKHOUSE,
                connection = clickHouseTo("127.0.0.1", stub.port, "shop", "reader", "ch-secret"),
            )
            // As V14 left a connection that was there before the word: no word, with a password that was stored for exactly that
            // (the permission is part of what the password is sealed with, so it is sealed again for what the row says now).
            val sealedForNoWord = FieldCipher(key).encrypt("ch-secret", "v2\nCLICKHOUSE\n127.0.0.1\n${stub.port}\nreader\nDISABLED\n0\n")
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("UPDATE databases SET password_to_unverified = FALSE, password_enc = ").bind(sealedForNoWord)
                    .sql(" WHERE id = ").bind(db.id).execute()
            }

            try {
                val test = admin.connectionTest(db.id)
                assertEquals(ConnectionProblem.PASSWORD_WITHHELD, test.problem)
                val run = admin.importOverConnection(db.id).run
                assertEquals(SyncStatus.FAILED, run.status)
                assertEquals(ConnectionProblem.PASSWORD_WITHHELD, run.problem)
                assertEquals(emptyList(), stub.queries.toList(), "a request was sent to a server that may not have the password")
            } finally {
                // The shared database outlives this test, and a password under a key that is gone is a warning at every later start.
                suspendTransaction(sharedDatabaseForTests()) {
                    SqlText("UPDATE databases SET password_enc = NULL WHERE id = ").bind(db.id).execute()
                }
            }
        }
    }
}
