package ch.nokillswit

import ch.nokillswit.catalog.AssetKind
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.RedisScan
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.text
import ch.nokillswit.sync.SyncStatus
import io.ktor.client.call.body
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A real Redis, catalogued through the whole application: what it brings into the catalog, and what stays out of it. */
class RedisImportTest {
    private fun RedisSource.connection(
        username: String = "default",
        password: String? = RedisSource.PASSWORD,
        scanMaxKeys: Int? = null,
        scanMaxSeconds: Int? = null,
    ): DatabaseConnectionRequest {
        val target = target()
        return connectionTo(target.host, target.port, "0", username, password, passwordToUnverifiedServer = true)
            .copy(scanMaxKeys = scanMaxKeys, scanMaxSeconds = scanMaxSeconds)
    }

    /** Everything the catalog keeps about [databaseId] as text: its assets, their history and its imports. */
    private suspend fun catalogText(databaseId: UInt): String = suspendTransaction(sharedDatabaseForTests()) {
        val assets = SqlText("SELECT a::text AS t FROM assets a WHERE a.database_id = ").bind(databaseId).rows { it.text("t") }
        val events = SqlText("SELECT e::text AS t FROM asset_events e JOIN assets a ON a.id = e.asset_id WHERE a.database_id = ")
            .bind(databaseId).rows { it.text("t") }
        val runs = SqlText("SELECT r::text AS t FROM sync_runs r WHERE r.database_id = ").bind(databaseId).rows { it.text("t") }
        (assets + events + runs).joinToString("\n").lowercase()
    }

    @Test
    fun `a Redis is imported as key patterns with fields, and nothing it holds reaches the catalog or a log`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val source = RedisSource.PLAIN.shop()
        val root = LogCapture("ROOT")
        try {
            val db = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = source.connection())
            val shown = admin.get("/api/v1/databases/${db.id}").body<DatabaseResponse>().connection
            // What was set; none was, so the import is held to the defaults and the connection says nothing of them.
            assertEquals(null to null, checkNotNull(shown).scanMaxKeys to shown.scanMaxSeconds)

            val test = admin.connectionTest(db.id)
            assertTrue(test.ok, "${test.problem}")
            assertTrue(checkNotNull(test.serverVersion).startsWith("Redis 8."))
            assertEquals(listOf("db0", "db1"), test.schemas)

            val run = admin.importOverConnection(db.id)
            assertEquals(SyncStatus.SUCCEEDED, run.run.status, "${run.run.problem}")
            assertFalse(run.run.summary.sampled)
            val assets = admin.assetsByPath(db.id)
            assertEquals(setOf("db0", "db1"), assets.values.filter { it.kind == AssetKind.SCHEMA }.map { it.name }.toSet())
            val users = assets.getValue("${db.name}.db0.user:{id}")
            assertEquals(TableType.KEY_PATTERN, users.tableType)
            assertEquals(30L, users.rowEstimate)
            val fields = assets.keys.filter { it.startsWith("${db.name}.db0.user:{id}.") }.map { it.substringAfterLast("}.") }
            assertEquals(setOf("name", "email", "age", "{email}"), fields.toSet())
            assertTrue("${db.name}.db1.lock:{id}" in assets)
            assertTrue(assets.keys.none { "kowalski" in it.lowercase() })

            // What a person writes about a pattern stays through a second import, which finds nothing to change.
            admin.annotateAsset(users, description = "Accounts of the shop")
            assertEquals(0, admin.importOverConnection(db.id).changesTotal)
            assertEquals("Accounts of the shop", admin.assetDetail(users.id).asset.description)

            val kept = catalogText(db.id)
            for (word in RedisSource.FORBIDDEN) assertFalse(word in kept, "\"$word\" is kept in the catalog")
            val logged = root.text().lowercase()
            for (word in RedisSource.FORBIDDEN - "secret") assertFalse(word in logged, "\"$word\" is in a log")
            assertFalse(RedisSource.PASSWORD in root.text(), "the password is in a log")
        } finally {
            root.detach()
        }
    }

    @Test
    fun `a pattern that is gone is removed with what people wrote, and a partial import removes nothing`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val own = RedisSource.own()
        own.script(
            "for i = 1, 25 do redis.call('SET', 'order:' .. i, 'v') end for i = 1, 25 do redis.call('SET', 'invoice:' .. i, 'v') end",
        )
        val db = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = own.connection())
        assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(db.id).run.status)
        val invoices = admin.assetsByPath(db.id).getValue("${db.name}.db0.invoice:{id}")
        admin.annotateAsset(invoices, description = "What was billed")

        // A scan that stops early says so, and takes nothing for gone.
        own.script("for i = 1, 25 do redis.call('DEL', 'invoice:' .. i) end")
        val partial = own.connection(scanMaxKeys = 5)
        val updated = admin.putJson(
            "/api/v1/databases/${db.id}",
            DatabaseRequest(db.name, DatabaseEngine.REDIS, partial.copy(password = null)),
        )
        assertEquals(HttpStatusCode.NoContent, updated.status, updated.bodyAsText())
        val sampled = admin.importOverConnection(db.id)
        assertTrue(sampled.run.summary.sampled)
        assertEquals(AssetState.ACTIVE, admin.assetDetail(invoices.id).asset.state)
        // The five keys it saw were `order:` ones, and `order:` is a word that the catalog has: no `{x}:{id}` twin of the pattern.
        val patterns = admin.assetsByPath(db.id).values.filter { it.kind == AssetKind.TABLE }.map { it.name }
        assertEquals(setOf("order:{id}", "invoice:{id}"), patterns.toSet())

        // A complete one does.
        val complete = admin.putJson(
            "/api/v1/databases/${db.id}",
            DatabaseRequest(db.name, DatabaseEngine.REDIS, own.connection().copy(password = null)),
        )
        assertEquals(HttpStatusCode.NoContent, complete.status, complete.bodyAsText())
        val full = admin.importOverConnection(db.id)
        assertFalse(full.run.summary.sampled)
        val gone = admin.assetDetail(invoices.id).asset
        assertEquals(AssetState.REMOVED, gone.state)
        assertEquals("What was billed", gone.description)
        assertEquals(AssetState.ACTIVE, admin.assetDetail(admin.assetsByPath(db.id).getValue("${db.name}.db0.order:{id}").id).asset.state)
    }

    @Test
    fun `a Redis that was emptied has no patterns left, and a database that is named and empty is there with none`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val own = RedisSource.own()
        own.script("for i = 1, 25 do redis.call('SET', 'order:' .. i, 'v') end")
        val db = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = own.connection())
        assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(db.id).run.status)
        val orders = admin.assetsByPath(db.id).getValue("${db.name}.db0.order:{id}")
        admin.annotateAsset(orders, description = "What was ordered")

        own.cli("FLUSHALL")
        val flushed = admin.importOverConnection(db.id)
        assertEquals(SyncStatus.SUCCEEDED, flushed.run.status, "${flushed.run.problem}")
        assertEquals(AssetState.REMOVED, admin.assetDetail(orders.id).asset.state)
        assertEquals("What was ordered", admin.assetDetail(orders.id).asset.description)

        // A database that is named and has no keys, one that is out of range for this server included, is there with no tables.
        val named = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = own.connection().copy(schemas = listOf("db3", "db99")))
        assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(named.id).run.status)
        val schemas = admin.assetsByPath(named.id).values.filter { it.kind == AssetKind.SCHEMA }
        assertEquals(setOf("db3", "db99"), schemas.map { it.name }.toSet())
    }

    @Test
    fun `a Redis has no database name to give and names its logical databases as db and a number`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val base = connectionTo("redis.example.test", 6379, "0", "default", "redis-pw-x", passwordToUnverifiedServer = true)
        suspend fun create(connection: DatabaseConnectionRequest) =
            admin.postJson("/api/v1/databases", DatabaseRequest(freshName("r"), DatabaseEngine.REDIS, connection))

        assertEquals(HttpStatusCode.Created, create(base.copy(schemas = listOf("db0", "db12"))).status)
        val refused = create(base.copy(databaseName = "shop"))
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertContains(refused.bodyAsText(), "databaseName must be 0")
        for (name in listOf("0", "shop", "DB1", "db", "db-1", "db123456", "db01", "db00")) {
            assertEquals(HttpStatusCode.BadRequest, create(base.copy(schemas = listOf(name))).status, name)
        }
        // Another engine's database name is its own business.
        val postgres = DatabaseRequest(freshName("pg"), DatabaseEngine.POSTGRESQL, connectionTo("db.example.test", 5432, "shop", "u", "pw"))
        assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/databases", postgres).status)
    }

    @Test
    fun `an account with only the documented commands imports, and one short of a command is told so`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val source = RedisSource.PLAIN.shop()
        source.user("hypatia-api", RedisSource.READER_RULES)
        source.user("hypatia-api-noscan", "~* resetchannels -@all +type +pttl +hrandfield +json.objkeys +info +select")
        val good = admin.addDatabase(
            engine = DatabaseEngine.REDIS,
            connection = source.connection("hypatia-api", RedisSource.READER_PASSWORD),
        )
        assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(good.id).run.status)
        val bad = admin.addDatabase(
            engine = DatabaseEngine.REDIS,
            connection = source.connection("hypatia-api-noscan", RedisSource.READER_PASSWORD),
        )
        // The test of a connection only asks what the server is; scanning is what is missing.
        assertTrue(admin.connectionTest(bad.id).ok)
        assertEquals(ConnectionProblem.PERMISSION_DENIED, admin.importOverConnection(bad.id).run.problem)
        val wrong = admin.addDatabase(engine = DatabaseEngine.REDIS, connection = source.connection(password = "not-the-password"))
        assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, admin.connectionTest(wrong.id).problem)
    }

    @Test
    fun `a Redis password goes only to a server that is checked, or to one an administrator named`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val unguarded = connectionTo("redis.example.test", 6379, "0", "default", "redis-pw-x")
        for (tls in listOf(TlsMode.DISABLED, TlsMode.REQUIRED)) {
            val request = DatabaseRequest(freshName("r"), DatabaseEngine.REDIS, unguarded.copy(tls = tls))
            val refused = admin.postJson("/api/v1/databases", request)
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertContains(refused.bodyAsText(), "Redis is given the password as it is")
        }
        val verified = DatabaseRequest(freshName("r"), DatabaseEngine.REDIS, unguarded.copy(tls = TlsMode.VERIFIED))
        assertEquals(HttpStatusCode.Created, admin.postJson("/api/v1/databases", verified).status)
        assertEquals(
            HttpStatusCode.Created,
            admin.postJson(
                "/api/v1/databases",
                DatabaseRequest(freshName("r"), DatabaseEngine.REDIS, unguarded.copy(passwordToUnverifiedServer = true)),
            ).status,
        )
    }

    @Test
    fun `how far a scan may go is set for Redis alone, within bounds, and shown as it is`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val base = connectionTo("redis.example.test", 6379, "0", "default", "redis-pw-x", passwordToUnverifiedServer = true)
        suspend fun create(engine: DatabaseEngine, connection: DatabaseConnectionRequest) =
            admin.postJson("/api/v1/databases", DatabaseRequest(freshName("lim"), engine, connection))

        val outOfBounds = listOf(
            base.copy(scanMaxKeys = 0),
            base.copy(scanMaxKeys = RedisScan.MAX_KEYS + 1),
            base.copy(scanMaxSeconds = 0),
            base.copy(scanMaxSeconds = RedisScan.MAX_SECONDS + 1),
        )
        for (bad in outOfBounds) {
            assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.REDIS, bad).status)
        }
        assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.POSTGRESQL, base.copy(scanMaxKeys = 10)).status)
        assertEquals(HttpStatusCode.BadRequest, create(DatabaseEngine.CLICKHOUSE, base.copy(scanMaxSeconds = 10)).status)

        val created = create(DatabaseEngine.REDIS, base.copy(scanMaxKeys = 5_000, scanMaxSeconds = 20))
        assertEquals(HttpStatusCode.Created, created.status, created.bodyAsText())
        val connection = checkNotNull(created.body<DatabaseResponse>().connection)
        assertEquals(5_000 to 20, connection.scanMaxKeys to connection.scanMaxSeconds)

        val postgres = admin.addDatabase(connection = connectionTo("db.example.test", 5432, "x", "u", "pw"))
        assertNull(checkNotNull(postgres.connection).scanMaxKeys)
    }
}
