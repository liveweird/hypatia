package ch.nokillswit

import ch.nokillswit.catalog.KeyKind
import ch.nokillswit.catalog.LinkTransformation
import ch.nokillswit.catalog.TableType
import ch.nokillswit.catalog.TlsMode
import ch.nokillswit.connectors.ColumnSnapshot
import ch.nokillswit.connectors.ColumnSource
import ch.nokillswit.connectors.ConnectionProblem
import ch.nokillswit.connectors.ConnectorException
import ch.nokillswit.connectors.PostgresConnector
import ch.nokillswit.connectors.ReferenceSnapshot
import ch.nokillswit.connectors.SchemaLimits
import ch.nokillswit.connectors.SchemaSnapshot
import ch.nokillswit.connectors.TableName
import ch.nokillswit.connectors.TableSnapshot
import java.io.DataInputStream
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** [PostgresConnector] against a real PostgreSQL: what it reads from the system catalog, and how it fails. */
class PostgresConnectorTest {
    private val connector = PostgresConnector()
    private lateinit var source: PostgresSource

    @BeforeTest
    fun createSource() {
        source = PostgresSource.create()
    }

    @AfterTest
    fun dropSource() = source.close()

    private fun read(schemas: List<String> = emptyList()): Map<String, SchemaSnapshot> =
        connector.read(source.target(schemas = schemas)).associateBy { it.name }

    private fun Map<String, SchemaSnapshot>.table(schema: String, table: String): TableSnapshot =
        getValue(schema).tables.single { it.name == table }

    private fun TableSnapshot.column(name: String): ColumnSnapshot = columns.single { it.name == name }

    private fun problemOf(block: () -> Unit): ConnectionProblem = assertFailsWith<ConnectorException> { block() }.problem

    @Test
    fun `a connection test returns the server version and the schemas that are not the engine's own`() {
        source.buildStore()

        val facts = connector.test(source.target())

        assertTrue(facts.version.startsWith("18"), facts.version)
        assertEquals(listOf("hr", "public", "sales"), facts.schemas)
        assertEquals(listOf("sales"), connector.test(source.target(schemas = listOf("sales", "missing"))).schemas)
    }

    @Test
    fun `schemas, their comments and the engine's own identity are read, and the schemas filter narrows them`() {
        source.buildStore()

        val all = read()

        assertEquals(setOf("hr", "public", "sales"), all.keys)
        assertEquals("Sales data", all.getValue("sales").comment)
        assertNull(all.getValue("hr").comment)
        assertNotNull(all.getValue("sales").externalId)
        assertEquals(setOf("sales"), read(listOf("sales")).keys)
        assertEquals(
            setOf("customers", "orders", "events", "big_orders", "order_counts", "remote_items", "moods"),
            all.getValue("sales").tables.map { it.name }.toSet(),
        )
        assertEquals(setOf("staff", "badge"), all.getValue("hr").tables.map { it.name }.toSet())
        assertEquals(emptyList(), all.getValue("public").tables, "what an extension owns is not the database's")
    }

    @Test
    fun `table types are told apart and a partition is folded into its partitioned table`() {
        source.buildStore()

        val sales = read().getValue("sales").tables.associateBy { it.name }

        assertEquals(TableType.TABLE, sales.getValue("customers").type)
        assertEquals(TableType.PARTITIONED_TABLE, sales.getValue("events").type)
        assertEquals(TableType.VIEW, sales.getValue("big_orders").type)
        assertEquals(TableType.MATERIALIZED_VIEW, sales.getValue("order_counts").type)
        assertEquals(TableType.FOREIGN_TABLE, sales.getValue("remote_items").type)
        assertFalse("events_2024" in sales)
        assertEquals("Who buys", sales.getValue("customers").comment)
        assertNull(sales.getValue("orders").comment)
        assertNotNull(sales.getValue("customers").externalId)
        assertEquals(0L, sales.getValue("customers").rowEstimate, "analyzed and empty")
        assertNull(sales.getValue("orders").rowEstimate, "never analyzed: unknown, not zero")
        assertNull(sales.getValue("remote_items").rowEstimate)
        assertNull(sales.getValue("big_orders").rowEstimate)
    }

    @Test
    fun `a column of an enumeration, an array or a domain of one carries its values in their declared order`() {
        source.buildStore()
        val moods = read().table("sales", "moods")
        for (name in listOf("one", "many", "good", "goods", "better")) {
            assertEquals("""["happy","so-so","sad"]""", moods.column(name).facts?.allowedValues, name)
        }
        assertNull(moods.column("words").facts?.allowedValues)
    }

    @Test
    fun `columns carry their type, nullability, default, comment, generation and the sizes the engine knows`() {
        source.buildStore()
        val customers = read().table("sales", "customers")

        assertEquals(
            listOf("id", "email", "mood", "name", "balance", "tags", "flags", "code", "full_name"),
            customers.columns.map { it.name },
        )
        val id = customers.column("id")
        assertEquals("integer", id.dataType)
        assertFalse(id.nullable)
        assertEquals("identity", id.defaultExpression)
        assertEquals(4L, id.facts?.byteLength)
        assertEquals("1", id.externalId)

        val email = customers.column("email")
        assertEquals("sales.email", email.dataType, "a domain keeps its own name")
        assertEquals("Contact address", email.comment)
        assertEquals(120, email.facts?.charLength, "and the sizes of the type under it")
        assertEquals(480L, email.facts?.byteLength)

        assertEquals("sales.mood", customers.column("mood").dataType)
        val name = customers.column("name")
        assertEquals("character varying(50)", name.dataType)
        assertEquals("'anon'::character varying", name.defaultExpression)
        assertEquals(50, name.facts?.charLength)
        val balance = customers.column("balance")
        assertEquals("numeric(12,3)", balance.dataType)
        assertEquals(12, balance.facts?.precision)
        assertEquals(3, balance.facts?.scale)
        assertEquals("text[]", customers.column("tags").dataType)
        assertEquals(2L, customers.column("flags").facts?.byteLength, "bit(12) takes two bytes")
        assertEquals("character(3)", customers.column("code").dataType)
        val generated = customers.column("full_name")
        assertTrue(generated.generated)
        assertContains(generated.defaultExpression.orEmpty(), "name")
        assertFalse(customers.column("name").generated)
        assertEquals("timestamp with time zone", read().table("sales", "orders").column("placed").dataType)
        assertContains(read().table("sales", "orders").column("placed").defaultExpression.orEmpty(), "now()")
    }

    @Test
    fun `primary keys, unique constraints, checks and indexes are keys with their columns and definitions`() {
        source.buildStore()

        val keys = read().table("sales", "customers").keys.associateBy { it.name }

        assertEquals(KeyKind.PRIMARY_KEY, keys.getValue("customers_pkey").kind)
        assertEquals(listOf("id"), keys.getValue("customers_pkey").columns)
        assertNull(keys.getValue("customers_pkey").definition)
        assertEquals(KeyKind.UNIQUE, keys.getValue("customers_email_key").kind)
        val check = keys.getValue("positive_balance")
        assertEquals(KeyKind.CHECK, check.kind)
        assertEquals(listOf("balance"), check.columns)
        assertTrue(check.definition.orEmpty().startsWith("CHECK"), check.definition)
        val partial = keys.getValue("customers_code_idx")
        assertEquals(KeyKind.UNIQUE, partial.kind, "a unique index is a unique key")
        assertEquals(listOf("code"), partial.columns)
        assertContains(partial.definition.orEmpty(), "WHERE")
        val expression = keys.getValue("customers_name_idx")
        assertEquals(KeyKind.INDEX, expression.kind)
        assertContains(expression.definition.orEmpty(), "lower")
        assertEquals(emptyList(), expression.columns, "an expression is not a column")
        assertEquals(5, keys.size, "the primary key's own index is not listed twice")

        val events = read().table("sales", "events")
        assertEquals(listOf("id", "day"), events.keys.single().columns, "the copies on partitions are not repeated")
    }

    @Test
    fun `foreign keys, composite and across schemas, become references, and views list what they read`() {
        source.buildStore()
        val store = read()

        assertEquals(
            listOf(ReferenceSnapshot("orders_customer_id_fkey", listOf("customer_id"), "sales", "customers", listOf("id"))),
            store.table("sales", "orders").references,
        )
        assertEquals(
            listOf(ReferenceSnapshot("staff_boss_id_site_fkey", listOf("boss_id", "site"), "hr", "staff", listOf("id", "site"))),
            store.table("hr", "staff").references,
        )
        val badge = store.table("hr", "badge").references.associateBy { it.name }
        assertEquals(
            ReferenceSnapshot("badge_customer_id_fkey", listOf("customer_id"), "sales", "customers", listOf("id")),
            badge["badge_customer_id_fkey"],
        )
        assertEquals(listOf("staff_id", "site"), badge.getValue("badge_staff_id_site_fkey").columns)
        assertEquals(
            setOf(TableName("sales", "orders"), TableName("sales", "customers")),
            store.table("sales", "big_orders").derivedFrom.toSet(),
        )
        assertEquals(listOf(TableName("sales", "orders")), store.table("sales", "order_counts").derivedFrom)
        assertEquals(
            listOf(
                listOf(ColumnSource("sales", "orders", "id", LinkTransformation.COPY)),
                listOf(ColumnSource("sales", "customers", "email", LinkTransformation.COPY)),
            ),
            store.table("sales", "big_orders").columns.map { it.derivedFrom },
        )
        assertEquals(
            listOf(listOf(ColumnSource("sales", "orders", "customer_id", LinkTransformation.COPY)), emptyList()),
            store.table("sales", "order_counts").columns.map { it.derivedFrom },
        )
        assertTrue(store.table("sales", "big_orders").columns.all { it.externalId != null && it.facts != null })
        assertEquals(emptyList(), store.table("sales", "orders").derivedFrom)
    }

    @Test
    fun `a foreign key into a schema that was not asked for is left out`() {
        source.buildStore()

        val store = read(listOf("hr"))

        assertEquals(setOf("hr"), store.keys)
        val badge = store.table("hr", "badge")
        assertEquals(listOf("badge_staff_id_site_fkey"), badge.references.mapNotNull { it.name })
        assertEquals(setOf("customer_id"), badge.columnsReferringOutside, "still a key column, only its target is unknown")
        assertEquals(emptySet(), read().table("hr", "badge").columnsReferringOutside)
    }

    @Test
    fun `reading leaves the database as it was and keeps no row`() {
        source.buildStore()
        source.execute("INSERT INTO sales.customers (email, name) VALUES ('secret-person@example.test', 'Secret Person')")

        val snapshot = read().toString()

        assertFalse("secret-person" in snapshot)
        assertFalse("Secret Person" in snapshot)
        source.admin().use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM sales.customers").use {
                    it.next()
                    assertEquals(1, it.getInt(1))
                }
            }
        }
    }

    @Test
    fun `a wrong password, an unknown database and a role without access are told apart`() {
        source.buildStore()
        source.execute(
            "CREATE ROLE no_access_${source.databaseName} LOGIN PASSWORD 'pw'",
            "REVOKE CONNECT ON DATABASE \"${source.databaseName}\" FROM PUBLIC",
        )
        try {
            assertEquals(
                ConnectionProblem.AUTHENTICATION_FAILED,
                problemOf { connector.test(source.target(password = "not the password")) },
            )
            assertEquals(
                ConnectionProblem.AUTHENTICATION_FAILED,
                problemOf { connector.read(source.target(username = "nobody-like-this")) },
            )
            assertEquals(ConnectionProblem.DATABASE_NOT_FOUND, problemOf { connector.test(source.target(database = "no_such_database")) })
            assertEquals(
                ConnectionProblem.PERMISSION_DENIED,
                problemOf { connector.read(source.target(username = "no_access_${source.databaseName}", password = "pw")) },
            )
        } finally {
            source.execute(
                "REASSIGN OWNED BY no_access_${source.databaseName} TO ${PostgresTestSupport.user}",
                "DROP OWNED BY no_access_${source.databaseName}",
            )
            source.execute("DROP ROLE IF EXISTS no_access_${source.databaseName}")
        }
    }

    @Test
    fun `a port nobody listens on, a name that does not resolve and an address nobody has are unreachable`() {
        val closed = ServerSocket(0).use { it.localPort }

        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.test(source.target(portNumber = closed)) })
        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.read(source.target(hostName = "no-such-host.invalid")) })
        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.test(source.target(hostName = "169.254.169.254")) })
        assertEquals(ConnectionProblem.UNREACHABLE, problemOf { connector.test(source.target(hostName = "0.0.0.0")) })
    }

    @Test
    fun `asking for TLS from a server without it fails and says nothing the driver said`() {
        val required = assertFailsWith<ConnectorException> { connector.test(source.target(tls = TlsMode.REQUIRED)) }
        val verified = assertFailsWith<ConnectorException> { connector.test(source.target(tls = TlsMode.VERIFIED)) }

        for (failure in listOf(required, verified)) {
            assertEquals(ConnectionProblem.TLS_FAILED, failure.problem)
            assertContains(failure.detail.orEmpty(), "offers no TLS")
            assertFalse(PostgresTestSupport.password in failure.message.orEmpty())
        }
    }

    @Test
    fun `a server whose certificate was not checked does not get the password in clear text`() {
        ServerSocket(0).use { server ->
            val sent = CompletableFuture<ByteArray>()
            thread(isDaemon = true) {
                server.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    input.readNBytes(input.readInt() - Int.SIZE_BYTES)
                    // AuthenticationCleartextPassword
                    client.getOutputStream().write(byteArrayOf('R'.code.toByte(), 0, 0, 0, 8, 0, 0, 0, 3))
                    sent.complete(input.readAllBytes())
                }
            }

            val problem = problemOf { connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1")) }

            assertEquals(ConnectionProblem.TLS_FAILED, problem, "which is what to change")
            assertFalse(PostgresTestSupport.password in sent.get(10, TimeUnit.SECONDS).decodeToString())
        }
    }

    @Test
    fun `a comment and an expression of any length arrive cut`() {
        source.execute("CREATE TABLE wordy (id int, note text DEFAULT repeat('a', 1) || '${"y".repeat(50_000)}')")
        source.execute("COMMENT ON TABLE wordy IS '${"x".repeat(2_000_000)}'")
        source.execute("COMMENT ON COLUMN wordy.note IS '${"z".repeat(2_000_000)}'")

        val wordy = read().table("public", "wordy")

        assertEquals("x".repeat(SchemaLimits.MAX_COMMENT - 1) + "…", wordy.comment)
        assertEquals("z".repeat(SchemaLimits.MAX_COMMENT - 1) + "…", wordy.column("note").comment)
        val default = wordy.column("note").defaultExpression.orEmpty()
        assertEquals(SchemaLimits.MAX_EXPRESSION, default.length)
        assertTrue(default.endsWith("…"))
    }

    @Test
    fun `signing in to a server that answers a byte at a time ends with the reader and leaves no thread behind`() {
        ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { client ->
                        val input = DataInputStream(client.getInputStream())
                        input.readNBytes(input.readInt() - Int.SIZE_BYTES)
                        // AuthenticationOk, then a parameter that never ends.
                        client.getOutputStream().write(byteArrayOf('R'.code.toByte(), 0, 0, 0, 8, 0, 0, 0, 0))
                        client.getOutputStream().write(byteArrayOf('S'.code.toByte(), 1, 0, 0, 0))
                        while (true) {
                            client.getOutputStream().write('x'.code)
                            Thread.sleep(20)
                        }
                    }
                }
            }
            val target = source.target(portNumber = server.localPort, hostName = "127.0.0.1")
            val reader = Thread.ofVirtual().start { runCatching { connector.test(target) } }
            Thread.sleep(500)
            assertTrue(reader.isAlive, "it is still reading what trickles in")

            reader.interrupt()

            assertTrue(reader.join(java.time.Duration.ofSeconds(5)), "interrupting it closes its socket")
            val drivers = Thread.getAllStackTraces().keys.filter { "PostgreSQL JDBC driver connection" in it.name }
            assertEquals(emptyList(), drivers, "the driver signs in on our thread")
        }
    }

    @Test
    fun `a server that accepts and never answers ends as timed out`() {
        ServerSocket(0).use { silent ->
            val problem = problemOf { connector.test(source.target(portNumber = silent.localPort, hostName = "127.0.0.1")) }

            assertEquals(ConnectionProblem.TIMED_OUT, problem)
        }
    }
}
