package ch.nokillswit

import ch.nokillswit.catalog.AssetDetailResponse
import ch.nokillswit.catalog.AssetEventType
import ch.nokillswit.catalog.AssetPage
import ch.nokillswit.catalog.AssetState
import ch.nokillswit.catalog.ClassificationResponse
import ch.nokillswit.catalog.DatabaseConnectionRequest
import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.DatabasePage
import ch.nokillswit.catalog.DatabaseRequest
import ch.nokillswit.catalog.DatabaseResponse
import ch.nokillswit.catalog.LinkKind
import ch.nokillswit.catalog.LinkList
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.infra.crypto.FieldCipher
import ch.nokillswit.infra.db.SqlText
import ch.nokillswit.infra.db.bool
import ch.nokillswit.infra.db.textOrNull
import ch.nokillswit.plugins.ProblemDetail
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The catalogued databases over HTTP: who may change them, what is hidden from whom, and what a delete takes with it. */
class DatabaseCatalogTest {
    private val connection = connectionTo("db.example.test", 5432, "orders", "reader", "s3cret-pw", TlsMode.REQUIRED)

    private suspend fun storedPassword(id: UInt): String? = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT password_enc FROM databases WHERE id = ").bind(id)
            .rows { it.textOrNull("password_enc").orEmpty() }.single().takeIf { it.isNotEmpty() }
    }

    private suspend fun storedPermission(id: UInt): Boolean = suspendTransaction(sharedDatabaseForTests()) {
        SqlText("SELECT password_to_unverified FROM databases WHERE id = ").bind(id).rows { it.bool("password_to_unverified") }.single()
    }

    private suspend fun HttpClient.databasePage(query: String): DatabasePage {
        val response = get("/api/v1/databases$query")
        assertEquals(HttpStatusCode.OK, response.status, response.bodyAsText())
        return response.body()
    }

    private suspend fun HttpClient.problem(path: String, status: HttpStatusCode): String {
        val response = get(path)
        assertEquals(status, response.status, path)
        return response.body<ProblemDetail>().detail.orEmpty()
    }

    @Test
    fun `an administrator creates a database with a connection, and the password is stored encrypted and never returned`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()

            val created = admin.addDatabase(connection = connection)

            assertEquals(DatabaseEngine.POSTGRESQL, created.engine)
            assertTrue(created.hasConnection)
            val shown = checkNotNull(created.connection)
            assertEquals("db.example.test", shown.host)
            assertEquals(5432, shown.port)
            assertEquals("orders", shown.databaseName)
            assertEquals("reader", shown.username)
            assertTrue(shown.hasPassword)
            assertEquals(TlsMode.REQUIRED, shown.tls)
            assertEquals(emptyList(), shown.schemas)
            val raw = admin.get("/api/v1/databases/${created.id}").bodyAsText()
            assertFalse("s3cret-pw" in raw)
            val stored = checkNotNull(storedPassword(created.id))
            assertTrue(stored.startsWith(FieldCipher.PREFIX))
            assertNotEquals("s3cret-pw", stored)
            assertFalse("s3cret-pw" in stored)
        }

    @Test
    fun `a database without a connection is created for documents, with a root asset of its name`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()

        val created = admin.addDatabase(engine = DatabaseEngine.REDIS)

        assertFalse(created.hasConnection)
        assertNull(created.connection)
        assertNull(created.lastSync)
        val root = admin.get("/api/v1/assets/${created.assetId}").body<AssetDetailResponse>().asset
        assertEquals(created.name, root.name)
        assertEquals(created.name, root.path)
        assertEquals(created.id, root.databaseId)
        val listed = admin.get("/api/v1/assets?kind=DATABASE&databaseId=${created.id}").body<AssetPage>()
        assertEquals(listOf(created.assetId), listed.items.map { it.id })
    }

    @Test
    fun `only an administrator writes, anybody reads, and only an administrator sees where a database lives`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val user = catalogUser()
        val created = admin.addDatabase(connection = connection)
        val request = DatabaseRequest(freshName("x"), DatabaseEngine.POSTGRESQL, connection)

        assertEquals(HttpStatusCode.Forbidden, user.postJson("/api/v1/databases", request).status)
        assertEquals(HttpStatusCode.Forbidden, user.putJson("/api/v1/databases/${created.id}", request).status)
        assertEquals(HttpStatusCode.Forbidden, user.delete("/api/v1/databases/${created.id}").status)
        assertEquals(HttpStatusCode.Forbidden, user.post("/api/v1/databases/${created.id}/connection-test").status)
        assertEquals(HttpStatusCode.Unauthorized, jsonClient().get("/api/v1/databases").status)

        val seen = user.get("/api/v1/databases/${created.id}").body<DatabaseResponse>()
        assertEquals(created.name, seen.name)
        assertTrue(seen.hasConnection)
        assertNull(seen.connection)
        assertNull(user.databasePage("?q=${created.name}").items.single().connection)
        assertNotNull(admin.databasePage("?q=${created.name}").items.single().connection)
    }

    @Test
    fun `a name is unique among databases ignoring case, on create and on rename, and frees up when the database goes`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val name = freshName("Unique")
            val first = admin.addDatabase(name)
            val other = admin.addDatabase()

            val clash = admin.postJson("/api/v1/databases", DatabaseRequest(name.uppercase(), DatabaseEngine.CLICKHOUSE))
            assertEquals(HttpStatusCode.Conflict, clash.status)
            val rename = admin.putJson("/api/v1/databases/${other.id}", DatabaseRequest(name.lowercase(), DatabaseEngine.POSTGRESQL))
            assertEquals(HttpStatusCode.Conflict, rename.status)

            assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${first.id}").status)
            admin.addDatabase(name.lowercase())
        }

    @Test
    fun `a rename changes the root asset and its paths and leaves a RENAMED event`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.shopDatabase()
        val renamed = freshName("renamed")

        val response = admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(renamed, DatabaseEngine.POSTGRESQL))

        assertEquals(HttpStatusCode.NoContent, response.status)
        assertEquals(renamed, admin.get("/api/v1/databases/${created.id}").body<DatabaseResponse>().name)
        val event = admin.assetEvents(created.assetId).single()
        assertEquals(AssetEventType.RENAMED, event.type)
        assertEquals(created.name, event.params["name.from"])
        assertEquals(renamed, event.params["name.to"])
        assertEquals(renamed, admin.assetDetail(created.assetId).asset.name)
        assertEquals(
            setOf("$renamed.public"),
            admin.get("/api/v1/assets?kind=SCHEMA&databaseId=${created.id}").body<AssetPage>().items.map { it.path }.toSet(),
        )
    }

    @Test
    fun `an update keeps the password only while the host, port and user stay and TLS is not weakened`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addDatabase(connection = connection)
        val before = checkNotNull(storedPassword(created.id))

        val sameTarget = connection.copy(password = null, databaseName = "other", tls = TlsMode.VERIFIED, schemas = listOf("a", "b"))
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(created.name, DatabaseEngine.POSTGRESQL, sameTarget)).status,
        )
        // More TLS changes what the password is sealed with, so it is written again, and it opens under the new seal.
        val sealedAnew = checkNotNull(storedPassword(created.id))
        assertNotEquals(before, sealedAnew)
        val shown = checkNotNull(admin.get("/api/v1/databases/${created.id}").body<DatabaseResponse>().connection)
        assertFalse(shown.passwordUnreadable, "it opens under the seal of what is stored now")
        assertEquals("other", shown.databaseName)
        assertEquals(listOf("a", "b"), shown.schemas)
        assertTrue(shown.hasPassword)

        val moves = listOf(
            sameTarget.copy(host = "elsewhere.example.test"),
            sameTarget.copy(port = 5433),
            sameTarget.copy(username = "writer"),
            sameTarget.copy(tls = TlsMode.REQUIRED),
            sameTarget.copy(tls = TlsMode.DISABLED),
        )
        for (moved in moves) {
            val refused = admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(created.name, DatabaseEngine.POSTGRESQL, moved))
            assertEquals(HttpStatusCode.BadRequest, refused.status)
            assertContains(refused.body<ProblemDetail>().detail.orEmpty(), "password is required")
        }
        assertEquals(sealedAnew, storedPassword(created.id), "every refusal left it as it was")

        val newPassword = sameTarget.copy(host = "elsewhere.example.test", password = "another-pw")
        assertEquals(
            HttpStatusCode.NoContent,
            admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(created.name, DatabaseEngine.POSTGRESQL, newPassword)).status,
        )
        assertNotEquals(sealedAnew, storedPassword(created.id))
    }

    @Test
    fun `removing the connection forgets the password and the word that it may go to an unverified server`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addDatabase(connection = connection.copy(passwordToUnverifiedServer = true))
        assertTrue(storedPermission(created.id))

        admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(created.name, DatabaseEngine.POSTGRESQL))

        val after = admin.get("/api/v1/databases/${created.id}").body<DatabaseResponse>()
        assertFalse(after.hasConnection)
        assertNull(after.connection)
        assertNull(storedPassword(created.id))
        assertFalse(storedPermission(created.id))
    }

    @Test
    fun `sending the password to an unverified server needs the password again to be switched on, never to be kept or switched off`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val created = admin.addDatabase(connection = connection)
            val before = checkNotNull(storedPassword(created.id))
            assertFalse(checkNotNull(created.connection).passwordToUnverifiedServer)
            suspend fun put(connection: DatabaseConnectionRequest) =
                admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(created.name, DatabaseEngine.POSTGRESQL, connection))
            suspend fun shown() = checkNotNull(admin.get("/api/v1/databases/${created.id}").body<DatabaseResponse>().connection)

            // Whoever may edit the connection must not be able to turn it into a way to read the stored password.
            val switchedOn = put(connection.copy(password = null, passwordToUnverifiedServer = true))
            assertEquals(HttpStatusCode.BadRequest, switchedOn.status)
            assertContains(switchedOn.body<ProblemDetail>().detail.orEmpty(), "password is required")
            assertEquals(before, storedPassword(created.id))
            assertFalse(storedPermission(created.id))

            assertEquals(HttpStatusCode.NoContent, put(connection.copy(password = "s3cret-pw", passwordToUnverifiedServer = true)).status)
            assertTrue(shown().passwordToUnverifiedServer)
            assertTrue(storedPermission(created.id))
            val kept = checkNotNull(storedPassword(created.id))

            // Already on, it is no more than it was: the password stays.
            assertEquals(HttpStatusCode.NoContent, put(connection.copy(password = null, passwordToUnverifiedServer = true)).status)
            assertEquals(kept, storedPassword(created.id))
            assertTrue(shown().passwordToUnverifiedServer)

            // Off, which exposes nothing.
            assertEquals(HttpStatusCode.NoContent, put(connection.copy(password = null, passwordToUnverifiedServer = false)).status)
            assertNotEquals(kept, storedPassword(created.id), "the permission is part of the seal: sealed anew")
            assertFalse(shown().passwordUnreadable)
            assertFalse(shown().passwordToUnverifiedServer)

            // A certificate that is checked has no use for it: it is stored as off.
            assertEquals(
                HttpStatusCode.NoContent,
                put(connection.copy(password = "s3cret-pw", tls = TlsMode.VERIFIED, passwordToUnverifiedServer = true)).status,
            )
            assertFalse(shown().passwordToUnverifiedServer)
            assertFalse(storedPermission(created.id))
        }

    @Test
    fun `ClickHouse is given the password with every request, so it needs a checked certificate or the administrator's word`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val clickHouse = connection.copy(host = "ch.example.test", port = 8123)
            suspend fun create(connection: DatabaseConnectionRequest) =
                admin.postJson("/api/v1/databases", DatabaseRequest(freshName("ch"), DatabaseEngine.CLICKHOUSE, connection))

            for (tls in listOf(TlsMode.DISABLED, TlsMode.REQUIRED)) {
                val refused = create(clickHouse.copy(tls = tls))
                assertEquals(HttpStatusCode.BadRequest, refused.status, "$tls")
                assertContains(refused.body<ProblemDetail>().detail.orEmpty(), "ClickHouse is given the password with every request")
            }
            assertEquals(HttpStatusCode.Created, create(clickHouse.copy(tls = TlsMode.VERIFIED)).status)
            val allowed = create(clickHouse.copy(tls = TlsMode.DISABLED, passwordToUnverifiedServer = true))
            assertEquals(HttpStatusCode.Created, allowed.status)
            val id = allowed.body<DatabaseResponse>().id

            val withdrawn = admin.putJson(
                "/api/v1/databases/$id",
                DatabaseRequest("x", DatabaseEngine.CLICKHOUSE, clickHouse.copy(tls = TlsMode.DISABLED, password = null)),
            )
            assertEquals(HttpStatusCode.BadRequest, withdrawn.status)
            assertContains(withdrawn.body<ProblemDetail>().detail.orEmpty(), "ClickHouse is given the password with every request")
            assertTrue(storedPermission(id))
        }

    @Test
    fun `the engine cannot change and an unknown database is a 404`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val created = admin.addDatabase()

        val change = admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(created.name, DatabaseEngine.CLICKHOUSE))
        assertEquals(HttpStatusCode.BadRequest, change.status)
        assertEquals("The engine of a database cannot change", change.body<ProblemDetail>().detail)

        val none = 999_999_999
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/databases/$none").status)
        assertEquals(HttpStatusCode.NotFound, admin.putJson("/api/v1/databases/$none", DatabaseRequest("x", DatabaseEngine.REDIS)).status)
        assertEquals(HttpStatusCode.NotFound, admin.delete("/api/v1/databases/$none").status)
        assertEquals(HttpStatusCode.NotFound, admin.post("/api/v1/databases/$none/connection-test").status)
    }

    @Test
    fun `a request that cannot describe a database is a 400 that says why`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        suspend fun refused(request: DatabaseRequest, message: String) {
            val response = admin.postJson("/api/v1/databases", request)
            assertEquals(HttpStatusCode.BadRequest, response.status, message)
            assertContains(response.body<ProblemDetail>().detail.orEmpty(), message)
        }
        val name = freshName("v")
        refused(DatabaseRequest(" ", DatabaseEngine.POSTGRESQL), "name")
        refused(DatabaseRequest("x".repeat(101), DatabaseEngine.POSTGRESQL), "name must be between 1 and 100")
        refused(DatabaseRequest(name, DatabaseEngine.MONGODB, connection), "has no connection")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(password = null)), "password is required")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(password = "")), "password is required")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(host = "not a host!")), "host must be")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(host = " ")), "host")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(port = 0)), "port must be between 1 and 65535")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(port = 70000)), "port must be between 1 and 65535")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(databaseName = " ")), "databaseName")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(username = "u".repeat(256))), "username must be between")
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(password = "a\nb")), "control characters")
        refused(
            DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(password = "p".repeat(1001))),
            "password must be at most 1000",
        )
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(schemas = listOf("a", "a"))), "schemas must not repeat")
        refused(
            DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(schemas = (1..501).map { "s$it" })),
            "schemas must contain at most 500",
        )
        refused(DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(schemas = listOf("x".repeat(501)))), "schemas")
        assertEquals(0L, admin.databasePage("?q=$name").total, "nothing was created")
        val bracketed = admin.postJson(
            "/api/v1/databases",
            DatabaseRequest(name, DatabaseEngine.POSTGRESQL, connection.copy(host = "[::1]")),
        )
        assertEquals(HttpStatusCode.Created, bracketed.status)
        assertEquals("::1", checkNotNull(bracketed.body<DatabaseResponse>().connection).host, "brackets around an IPv6 address are dropped")
    }

    @Test
    fun `the list filters by text and engine, sorts and pages`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val stem = freshName("listed")
        val a = admin.addDatabase("$stem-Alpha")
        val b = admin.addDatabase("$stem-beta", DatabaseEngine.CLICKHOUSE)
        val c = admin.addDatabase("$stem-gamma", DatabaseEngine.REDIS)

        assertEquals(listOf(a.id, b.id, c.id), admin.databasePage("?q=$stem").items.map { it.id }, "by name, ignoring case")
        assertEquals(listOf(c.id, b.id, a.id), admin.databasePage("?q=$stem&sort=-name").items.map { it.id })
        assertEquals(listOf(b.id), admin.databasePage("?q=$stem&engine=CLICKHOUSE").items.map { it.id })
        assertEquals(listOf(a.id, b.id, c.id), admin.databasePage("?q=${stem.uppercase()}&sort=id").items.map { it.id })
        val second = admin.databasePage("?q=$stem&pageSize=2&page=2")
        assertEquals(listOf(c.id), second.items.map { it.id })
        assertEquals(3L, second.total)
        assertEquals(0L, admin.databasePage("?q=$stem-nothing").total)
        assertContains(admin.problem("/api/v1/databases?engine=ORACL", HttpStatusCode.BadRequest), "engine")
        assertContains(admin.problem("/api/v1/databases?sort=host", HttpStatusCode.BadRequest), "sort field")
        assertContains(admin.problem("/api/v1/databases?q=${"x".repeat(201)}", HttpStatusCode.BadRequest), "at most 200")
    }

    @Test
    fun `a deleted database disappears with its assets, its links and its name`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val db = admin.shopDatabase()
        val other = admin.shopDatabase()
        val mine = admin.assetAt(db.id, "${db.name}.public.orders.total")
        val theirs = admin.assetAt(other.id, "${other.name}.public.orders.total")
        val link = admin.addLink(LinkKind.DUPLICATES, mine.id, theirs.id)
        val classification = admin.addClassification()
        admin.annotateAsset(mine, "gone soon", classificationIds = listOf(classification.id))

        assertEquals(HttpStatusCode.NoContent, admin.delete("/api/v1/databases/${db.id}").status)

        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/databases/${db.id}").status)
        assertEquals(0L, admin.databasePage("?q=${db.name}").total)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/assets/${mine.id}").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/assets/${mine.id}/events").status)
        assertEquals(HttpStatusCode.NotFound, admin.get("/api/v1/links/${link.id}").status)
        assertEquals(emptyList(), admin.get("/api/v1/assets/${theirs.id}/links").body<LinkList>().items)
        for (kind in listOf("DATABASE", "SCHEMA", "TABLE", "COLUMN")) {
            val page = admin.get("/api/v1/assets?kind=$kind&databaseId=${db.id}").body<AssetPage>()
            assertEquals(emptyList(), page.items, kind)
            assertEquals(
                emptyList(),
                admin.get("/api/v1/assets?kind=$kind&databaseId=${db.id}&state=REMOVED").body<AssetPage>().items,
                kind,
            )
        }
        assertEquals(1, admin.get("/api/v1/assets?kind=TABLE&databaseId=${other.id}&q=orders").body<AssetPage>().items.size)
        assertEquals(AssetState.ACTIVE, admin.assetDetail(theirs.id).asset.state)
        admin.addDatabase(db.name)
        val inUse = admin.get("/api/v1/classifications/${classification.id}").body<ClassificationResponse>()
        assertEquals(0L, inUse.assetCount, "a deleted asset no longer holds a classification")
    }

    @Test
    fun `a ClickHouse that was made before the word existed stays editable as it is, and nothing is changed into that state`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val clickHouse = connection.copy(host = "ch.example.test", port = 8123)
            val created = admin.postJson(
                "/api/v1/databases",
                DatabaseRequest(freshName("old"), DatabaseEngine.CLICKHOUSE, clickHouse.copy(tls = TlsMode.VERIFIED)),
            ).body<DatabaseResponse>()
            // As V14 left every connection that was there: no word, and whatever TLS it had.
            suspendTransaction(sharedDatabaseForTests()) {
                SqlText("UPDATE databases SET tls = 'DISABLED', password_to_unverified = FALSE WHERE id = ").bind(created.id).execute()
            }
            suspend fun put(name: String, connection: DatabaseConnectionRequest) =
                admin.putJson("/api/v1/databases/${created.id}", DatabaseRequest(name, DatabaseEngine.CLICKHOUSE, connection))
            val before = checkNotNull(storedPassword(created.id))
            val asItIs = clickHouse.copy(password = null, tls = TlsMode.DISABLED)

            assertEquals(HttpStatusCode.NoContent, put("renamed ${created.name}", asItIs).status)
            assertEquals(before, storedPassword(created.id), "the password stays")
            assertEquals(HttpStatusCode.NoContent, put("renamed ${created.name}", asItIs.copy(databaseName = "other")).status)

            val toEncrypted = put(created.name, asItIs.copy(tls = TlsMode.REQUIRED))
            assertEquals(HttpStatusCode.BadRequest, toEncrypted.status)
            assertContains(toEncrypted.body<ProblemDetail>().detail.orEmpty(), "ClickHouse is given the password with every request")
            val allowed = asItIs.copy(passwordToUnverifiedServer = true, password = "new-pw")
            assertEquals(HttpStatusCode.NoContent, put(created.name, allowed).status)
            assertTrue(storedPermission(created.id))
            // With the word given, taking it back is a change into that state.
            assertEquals(HttpStatusCode.BadRequest, put(created.name, asItIs).status)
        }

    @Test
    fun `where a MySQL driver hands nothing over the word is not kept, so switching it on later needs the password`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        suspend fun create(engine: DatabaseEngine) = admin.postJson(
            "/api/v1/databases",
            DatabaseRequest(freshName("w"), engine, connection.copy(tls = TlsMode.DISABLED, passwordToUnverifiedServer = true)),
        ).body<DatabaseResponse>()

        val mySql = create(DatabaseEngine.MYSQL)
        assertFalse(checkNotNull(mySql.connection).passwordToUnverifiedServer)
        assertFalse(storedPermission(mySql.id))
        assertFalse(storedPermission(create(DatabaseEngine.MARIADB).id))
        // PostgreSQL and ClickHouse hand it over even there.
        assertTrue(checkNotNull(create(DatabaseEngine.POSTGRESQL).connection).passwordToUnverifiedServer)

        val switchedOn = admin.putJson(
            "/api/v1/databases/${mySql.id}",
            DatabaseRequest(
                mySql.name,
                DatabaseEngine.MYSQL,
                connection.copy(password = null, tls = TlsMode.REQUIRED, passwordToUnverifiedServer = true),
            ),
        )
        assertEquals(HttpStatusCode.BadRequest, switchedOn.status)
        assertContains(switchedOn.body<ProblemDetail>().detail.orEmpty(), "password is required")
    }
}
