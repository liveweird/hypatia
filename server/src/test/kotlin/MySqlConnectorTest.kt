package ch.nokillswit

import ch.nokillswit.catalog.DatabaseEngine
import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkTransformation.COPY
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectionTarget
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.KeySnapshot
import ch.nokillswit.connectors.MeteredSocket
import ch.nokillswit.connectors.MySqlConnector
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import ch.nokillswit.connectors.TooMuchReceivedException
import ch.nokillswit.connectors.quotedNames
import ch.nokillswit.connectors.tablesReadBy
import ch.nokillswit.sync.SyncStatus
import io.ktor.server.testing.testApplication
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [MySqlConnector] against a real MySQL and a real MariaDB: what it reads from their catalogs, and how it fails. */
class MySqlConnectorTest {
    private class Case(val engine: DatabaseEngine, val source: MySqlSource) {
        val mariaDb = engine == DatabaseEngine.MARIADB
        val connector = MySqlConnector(engine)
    }

    private fun onBoth(check: Case.() -> Unit) {
        Case(DatabaseEngine.MYSQL, MySqlSource.MYSQL.shop()).check()
        Case(DatabaseEngine.MARIADB, MySqlSource.MARIADB.shop()).check()
    }

    private fun List<SchemaSnapshot>.table(schema: String, table: String): TableSnapshot =
        single { it.name == schema }.tables.single { it.name == table }

    private fun TableSnapshot.column(name: String): ColumnSnapshot = columns.single { it.name == name }

    private fun TableSnapshot.key(name: String): KeySnapshot = keys.single { it.name == name }

    private fun failureOf(block: () -> Unit): ConnectorException = assertFailsWith<ConnectorException> { block() }

    @Test
    fun `a connection test returns the version and the databases that are not the engine's own`() = onBoth {
        val reader = source.createReader()
        val facts = connector.test(source.target(reader))
        assertEquals(mariaDb, "MariaDB" in facts.version, facts.version)
        assertEquals(listOf("hr", "sales"), facts.schemas)
        assertEquals(listOf("hr"), connector.test(source.target(reader, schemas = listOf("hr", "nope"))).schemas)
    }

    @Test
    fun `tables, their comments and kinds are read by an account that can read no row`() = onBoth {
        val schemas = connector.read(source.target(source.createReader()))
        assertEquals(setOf("hr", "sales"), schemas.map { it.name }.toSet())
        assertEquals(
            mapOf(
                "big" to TableType.VIEW, "customers" to TableType.TABLE, "events" to TableType.PARTITIONED_TABLE,
                "notes" to TableType.TABLE, "orders" to TableType.TABLE,
            ),
            schemas.single { it.name == "sales" }.tables.associate { it.name to it.type },
        )
        assertEquals("Who buys", schemas.table("sales", "customers").comment)
        assertNotNull(schemas.table("sales", "customers").rowEstimate)
        assertNull(schemas.table("sales", "big").comment)
        assertNull(schemas.table("sales", "big").rowEstimate)
        assertNull(schemas.table("sales", "customers").externalId)
        assertEquals(emptyList(), schemas.table("sales", "big").derivedFrom, "this account may not see the view's text")
    }

    @Test
    fun `columns carry their types, sizes, defaults and allowed values`() = onBoth {
        val customers = connector.read(source.target(source.createReader())).table("sales", "customers")
        val id = customers.column("id")
        assertEquals("int unsigned", id.facts?.typeName)
        assertEquals(4L, id.facts?.byteLength)
        assertEquals("auto_increment", id.defaultExpression)
        assertEquals("Row id", id.comment)
        assertFalse(id.nullable)

        val name = customers.column("full_name")
        assertEquals("varchar(40)", name.dataType)
        assertEquals(40, name.facts?.charLength)
        assertEquals(160L, name.facts?.byteLength)
        assertEquals("'it''s'", name.defaultExpression)
        assertTrue(name.nullable)
        assertNull(name.comment)

        assertEquals("''", customers.column("nothing").defaultExpression, "an empty text is a default")
        assertNull(customers.column("email").defaultExpression)
        assertNull(customers.column("note").defaultExpression)
        assertEquals("""["new","pa,id","a'b","c\\d"]""", customers.column("state").facts?.allowedValues)
        assertEquals("enum", customers.column("state").facts?.typeName)
        assertEquals("""["x","y"]""", customers.column("tags").facts?.allowedValues)
        assertEquals(Triple(10, 2, 5L), customers.column("balance").facts?.run { Triple(precision, scale, byteLength) })
        assertEquals("0.00", customers.column("balance").defaultExpression)
        assertEquals("current_timestamp(3)", customers.column("seen").defaultExpression?.lowercase())
        assertEquals(7L, customers.column("seen").facts?.byteLength)
        assertEquals("b'101'", customers.column("flags").defaultExpression)
        assertEquals(1L, customers.column("flags").facts?.byteLength)
        assertEquals(65_535L, customers.column("note").facts?.byteLength)
        assertEquals(16L, customers.column("digest").facts?.byteLength)
        assertEquals(if (mariaDb) "x'6162'" else "0x6162", customers.column("digest").defaultExpression)
        val computed = customers.column("email_lower")
        assertTrue(computed.generated)
        assertContains(computed.defaultExpression.orEmpty(), "(`email`)")
        assertFalse(name.generated)
    }

    @Test
    fun `keys, indexes, checks and foreign keys are read in their order`() = onBoth {
        val schemas = connector.read(source.target(source.createReader()))
        val customers = schemas.table("sales", "customers")
        assertEquals(KeySnapshot(KeyKind.PRIMARY_KEY, "PRIMARY", listOf("id")), customers.key("PRIMARY"))
        assertEquals(KeySnapshot(KeyKind.UNIQUE, "uq_email", listOf("email"), "BTREE (email)"), customers.key("uq_email"))
        val byName = KeySnapshot(KeyKind.INDEX, "ix_name", listOf("full_name", "id"), "BTREE (full_name(10), id)")
        assertEquals(byName, customers.key("ix_name"))
        assertEquals("FULLTEXT (note)", customers.key("ft_note").definition)
        val check = customers.key("ck_balance")
        assertEquals(KeyKind.CHECK, check.kind)
        assertEquals(listOf("full_name", "balance"), check.columns, "a value is no column, and does not hide those after it")
        val value = "'e\\\\ma\\'il'"
        val definition = if (mariaDb) "CHECK (`full_name` <> $value and `balance` >= 0)"
        else "CHECK (((`full_name` <> _utf8mb4$value) and (`balance` >= 0)))"
        assertEquals(definition, check.definition)
        assertEquals(listOf("team", "id"), schemas.table("hr", "staff").key("PRIMARY").columns)

        val references = schemas.table("sales", "orders").references.associateBy { it.name }
        assertEquals(setOf("fk_customer", "fk_staff"), references.keys)
        val staff = references.getValue("fk_staff")
        assertEquals(listOf("team", "staff"), staff.columns)
        assertEquals("hr" to "staff", staff.targetSchema to staff.targetTable)
        assertEquals(listOf("team", "id"), staff.targetColumns)

        val writer = schemas.table("sales", "notes").references.single()
        assertEquals(listOf("Writer") to listOf("id"), writer.columns to writer.targetColumns)

        val alone = connector.read(source.target(source.createReader(), schemas = listOf("sales"))).table("sales", "orders")
        assertEquals(listOf("fk_customer"), alone.references.map { it.name })
        assertEquals(setOf("team", "staff"), alone.columnsReferringOutside)
    }

    @Test
    fun `a key on a column the account may not see is drawn nowhere and costs nothing else`() = onBoth {
        val account = source.createReaderOf("REFERENCES ON sales.orders", "REFERENCES (email) ON sales.customers")
        val schemas = connector.read(source.target(account))
        assertEquals(listOf("email"), schemas.table("sales", "customers").columns.map { it.name })
        val orders = schemas.table("sales", "orders")
        assertEquals(emptyList(), orders.references)
        assertTrue("customer_id" in orders.columnsReferringOutside)
    }

    @Test
    fun `an account that may see a view's text learns what the view reads`() = onBoth {
        val schemas = connector.read(source.target(source.createReader("SELECT, SHOW VIEW")))
        assertEquals(
            setOf(TableName("sales", "orders"), TableName("sales", "customers"), TableName("hr", "staff"), TableName("sales", "events")),
            schemas.table("sales", "big").derivedFrom.toSet(),
        )
        assertEquals(listOf(TableName("sales", "big")), schemas.table("hr", "bigger").derivedFrom)
        assertEquals(
            listOf(
                listOf(ColumnSource("sales", "orders", "id", COPY), ColumnSource("sales", "events", "id", COPY)),
                listOf(ColumnSource("sales", "customers", "email", COPY)),
                emptyList(),
            ),
            schemas.table("sales", "big").columns.map { it.derivedFrom },
        )
        assertEquals(listOf(ColumnSource("sales", "big", "mail", COPY)), schemas.table("hr", "bigger").column("mail").derivedFrom)
        assertNotNull(schemas.table("hr", "bigger").column("mail").facts)
    }

    @Test
    fun `every failure has its problem and none quotes the server`() = onBoth {
        val reader = source.createReader()
        val failures = listOf(
            ConnectionProblem.AUTHENTICATION_FAILED to source.target(reader, password = "wrong"),
            ConnectionProblem.DATABASE_NOT_FOUND to source.target(reader, database = "nope"),
            ConnectionProblem.PERMISSION_DENIED to source.target(source.createReader("PROCESS"), database = "sales"),
        )
        for ((problem, target) in failures) {
            val failure = failureOf { connector.test(target) }
            assertEquals(problem, failure.problem)
            assertFalse(reader in failure.detail.orEmpty() + failure.message)
        }
        val closed = ServerSocket(0).use { it.localPort }
        val nobody = ConnectionTarget("127.0.0.1", closed, "x", "u", "pw", TlsMode.DISABLED, emptyList())
        assertEquals(ConnectionProblem.UNREACHABLE, failureOf { connector.test(nobody) }.problem)
    }

    @Test
    fun `without TLS a password is proved or not sent at all`() {
        val mariaDb = Case(DatabaseEngine.MARIADB, MySqlSource.MARIADB.shop())
        mariaDb.run { assertEquals(2, connector.test(source.target(source.createReader(), tls = TlsMode.DISABLED)).schemas.size) }
        // MySQL has to see a new account's password once, and would hand out a key anybody on the way could replace.
        val mySql = Case(DatabaseEngine.MYSQL, MySqlSource.MYSQL.shop())
        mySql.run {
            val failure = failureOf { connector.test(source.target(source.createReader(), tls = TlsMode.DISABLED)) }
            assertEquals(ConnectionProblem.TLS_FAILED, failure.problem)
            assertContains(failure.detail.orEmpty(), "only over a connection with TLS")
        }
    }

    @Test
    fun `a MySQL that wants the password itself gets it only if verified or allowed, a MariaDB that proves it needs none`() {
        val mySql = Case(DatabaseEngine.MYSQL, MySqlSource.MYSQL.shop())
        mySql.run {
            val reader = source.createReader()
            val failure = failureOf { connector.test(source.target(reader, permitted = false)) }
            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, failure.problem)
            assertNull(failure.detail)
            assertFalse(MySqlSource.READER_PASSWORD in failure.message.orEmpty())
            assertEquals(2, connector.test(source.target(reader, permitted = true)).schemas.size)
        }
        val mariaDb = Case(DatabaseEngine.MARIADB, MySqlSource.MARIADB.shop())
        mariaDb.run { assertEquals(2, connector.test(source.target(source.createReader(), permitted = false)).schemas.size) }
    }

    @Test
    fun `an account that proves its password with the native plugin signs in under REQUIRED without the word, a wrong password does not`() {
        val mySql = Case(DatabaseEngine.MYSQL, MySqlSource.MYSQL.shop())
        mySql.run {
            val native = source.createReader(plugin = "mysql_native_password")
            assertEquals(2, connector.test(source.target(native, permitted = false)).schemas.size)
            assertEquals(2, connector.read(source.target(native, permitted = false)).size)
            val wrong = failureOf { connector.test(source.target(native, password = "not-it", permitted = false)) }
            assertEquals(ConnectionProblem.AUTHENTICATION_FAILED, wrong.problem)
            // A password the server could not tell from an account's is no more than it was: this one asks for it as it is.
            val sha2 = source.createReader()
            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, failureOf { connector.test(source.target(sha2, permitted = false)) }.problem)
            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, failureOf { connector.read(source.target(sha2, permitted = false)) }.problem)
        }
    }

    /**
     * MySQL hides who exists: for a name it does not know it draws one of its sign-in plugins, caching_sha2_password among them, and that
     * looks like an account that wants the password itself. Several names, so that each of the ways comes up.
     */
    @Test
    fun `a user the server does not know is a failure to sign in and says nothing of TLS`() = onBoth {
        fun failures(permitted: Boolean) =
            List(20) { failureOf { connector.test(source.target("nobody_$it", permitted = permitted)) } }
        val withheld = setOf(ConnectionProblem.AUTHENTICATION_FAILED, ConnectionProblem.PASSWORD_WITHHELD)
        val problems = if (engine == DatabaseEngine.MYSQL) withheld else setOf(ConnectionProblem.AUTHENTICATION_FAILED)
        val without = failures(permitted = false)
        assertEquals(emptySet(), without.map { it.problem }.toSet() - problems)
        val with = failures(permitted = true)
        assertEquals(setOf(ConnectionProblem.AUTHENTICATION_FAILED), with.map { it.problem }.toSet())
        assertFalse((without + with).any { "TLS" in it.detail.orEmpty() })
    }

    @Test
    fun `a verified connection takes a certificate the JVM trusts, for the host it connects to, and no other`() = onBoth {
        val target = source.target(source.createReader(), tls = TlsMode.VERIFIED)
        assertEquals("localhost", target.host)
        // With its defaults the driver would connect to this one.
        assertEquals(ConnectionProblem.CERTIFICATE_NOT_TRUSTED, failureOf { connector.test(target) }.problem)
        source.trusted {
            assertEquals(2, connector.test(target).schemas.size)
            val elsewhere = source.target(target.username, tls = TlsMode.VERIFIED, host = "127.0.0.1")
            assertEquals(ConnectionProblem.CERTIFICATE_OTHER_HOST, failureOf { connector.test(elsewhere) }.problem)
        }
    }

    @Test
    fun `a MySQL is catalogued through the whole application`() = testApplication {
        usePostgresTestcontainer()
        val admin = catalogAdmin()
        val source = MySqlSource.MYSQL.shop()
        val target = source.target(source.createReader("SELECT, SHOW VIEW"))
        // The container's certificate is its own, and MySQL 8 wants the password itself: the way to say that this is meant.
        val connection = connectionTo(target.host, target.port, "sales", target.username, target.password, TlsMode.REQUIRED)
            .copy(passwordToUnverifiedServer = true)
        val db = admin.addDatabase(engine = DatabaseEngine.MYSQL, connection = connection)
        val run = admin.importOverConnection(db.id)
        assertEquals(SyncStatus.SUCCEEDED, run.run.status)
        assertEquals(2, run.run.summary.added.schemas)
        assertTrue(admin.assetsByPath(db.id).getValue("${db.name}.sales.orders.customer_id").inForeignKey)
        assertEquals(0, admin.importOverConnection(db.id).changesTotal, "a second look finds nothing new")
    }

    @Test
    fun `through the whole application a MySQL that wants the password itself is withheld, tested and imported, until it is allowed`() =
        testApplication {
            usePostgresTestcontainer()
            val admin = catalogAdmin()
            val source = MySqlSource.MYSQL.shop()
            val target = source.target(source.createReader("SELECT, SHOW VIEW"))
            val connection = connectionTo(target.host, target.port, "sales", target.username, target.password, TlsMode.REQUIRED)
            val db = admin.addDatabase(engine = DatabaseEngine.MYSQL, connection = connection)

            val test = admin.connectionTest(db.id)
            assertFalse(test.ok)
            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, test.problem)
            val run = admin.importOverConnection(db.id).run
            assertEquals(SyncStatus.FAILED, run.status)
            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, run.problem)

            val allowed = admin.addDatabase(engine = DatabaseEngine.MYSQL, connection = connection.copy(passwordToUnverifiedServer = true))
            assertTrue(admin.connectionTest(allowed.id).ok)
            assertEquals(SyncStatus.SUCCEEDED, admin.importOverConnection(allowed.id).run.status)
        }

    @Test
    fun `what a view reads is found in the engine's own spelling of it`() {
        val views = mapOf(
            "select `a`.`x` AS `x` from `s`.`a`" to listOf("s.a"),
            "select 1 from ((`s`.`a` `t` left join `s`.`b` on((`t`.`c` = `s`.`b`.`c`))) join `r`.`c``c`)" to listOf("s.a", "s.b", "r.c`c"),
            "select 'from `s`.`no`' AS `from`,\"it\\\"s from `s`.`no`\" from dual" to emptyList(),
            "with `cte` as (select 1 from `s`.`a`) select `cte`.`x` AS `x` from `cte`" to listOf("s.a"),
            "select (select max(`s`.`b`.`c`) from `s`.`b`) from (select 1 from `s`.`a`) `d`" to listOf("s.b", "s.a"),
            "select `unfinished" to emptyList(),
            "select 'unfinished\\" to emptyList(),
            "" to emptyList(),
        )
        for ((sql, expected) in views) assertEquals(expected, tablesReadBy(sql).map { "${it.schema}.${it.table}" }, sql)
        assertEquals(listOf("a", "b`c", ""), quotedNames("`a` > 'x`y`' and `b``c` `"))
    }

    @Test
    fun `a server that never stops sending is cut off`() {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) { runCatching { server.accept().use { it.getOutputStream().write(ByteArray(100_000)) } } }
            MeteredSocket(limit = 50_000).use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", server.localPort))
                val input = socket.getInputStream()
                assertEquals(0, input.read())
                var taken = 1
                assertFailsWith<TooMuchReceivedException> { while (true) taken += input.read(ByteArray(8_192)).also { check(it > 0) } }
                assertTrue(taken in 50_000 - 8_192..50_000, "it handed on $taken bytes")
            }
        }
    }
}
