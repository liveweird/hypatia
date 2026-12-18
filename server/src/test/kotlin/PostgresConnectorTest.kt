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
import java.io.DataOutputStream
import java.net.ServerSocket
import java.sql.Connection
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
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

    /** Reads [schemas] while another session has dropped `busy.gone` and not committed yet; [meanwhile] can end that session's work. */
    private fun readDuringDrop(schemas: List<String>, meanwhile: (Connection) -> Unit): Map<String, SchemaSnapshot> {
        source.execute(
            "CREATE SCHEMA busy",
            "CREATE TABLE busy.gone (id int PRIMARY KEY, name text DEFAULT lower('X') CHECK (name <> ''))",
            "CREATE INDEX gone_lower ON busy.gone (lower(name)) WHERE id > 0",
            "CREATE TABLE busy.stays (id int PRIMARY KEY)",
            "CREATE SCHEMA calm",
            "CREATE TABLE calm.kept (id int PRIMARY KEY)",
        )
        source.admin().use { other ->
            other.autoCommit = false
            other.createStatement().use { it.execute("DROP TABLE busy.gone") }
            val reading = CompletableFuture.supplyAsync { read(schemas) }
            meanwhile(other)
            return reading.get(20, TimeUnit.SECONDS)
        }
    }

    private fun awaitBlockedReader() = source.admin().use { connection ->
        val blocked = "SELECT count(*) FROM pg_stat_activity WHERE application_name = 'hypatia' AND datname = current_database() " +
            "AND wait_event_type = 'Lock'"
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        connection.createStatement().use { statement ->
            while (statement.executeQuery(blocked).use { it.next() && it.getInt(1) == 0 }) {
                check(System.nanoTime() < deadline) { "the reader never waited for the table that is being dropped" }
                Thread.sleep(20)
            }
        }
    }

    @Test
    fun `a table dropped in a schema that is not imported does not concern the import`() {
        val read = readDuringDrop(listOf("calm")) { }

        assertEquals(listOf("kept"), read.getValue("calm").tables.map { it.name })
    }

    @Test
    fun `a table dropped while its schema is read makes the reader start over`() {
        val read = readDuringDrop(listOf("busy")) { other ->
            awaitBlockedReader()
            other.commit()
        }

        assertEquals(listOf("stays"), read.getValue("busy").tables.map { it.name })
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

    /**
     * A server that asks, as soon as it has been spoken to, for the way to sign in that [request] is (a message of the protocol), and
     * hands what the client says next to [sent]. With [tls] it says yes to the request for TLS and goes on inside it, with a certificate
     * nobody vouches for.
     */
    private fun asking(
        sent: CompletableFuture<ByteArray>,
        request: ByteArray,
        tls: Boolean = false,
        read: (DataInputStream) -> ByteArray,
    ): ServerSocket {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { client ->
                    var input = DataInputStream(client.getInputStream())
                    var output = client.getOutputStream()
                    if (tls) {
                        // The request for TLS: its length and its number. The handshake follows at once, so nothing may be buffered.
                        input.readNBytes(Int.SIZE_BYTES * 2)
                        output.write('S'.code)
                        output.flush()
                        val ssl = unvouchedContext.socketFactory.createSocket(client, null, client.port, true) as SSLSocket
                        ssl.useClientMode = false
                        ssl.startHandshake()
                        input = DataInputStream(ssl.inputStream)
                        output = ssl.outputStream
                    }
                    input.readNBytes(input.readInt() - Int.SIZE_BYTES)
                    output.write(request)
                    output.flush()
                    sent.complete(read(input))
                }
            }
        }
        return server
    }

    /** Says nothing back to what [request] asks for: the bytes the client sends after it, if it does not hang up, are the answer. */
    private fun askingFor(sent: CompletableFuture<ByteArray>, request: ByteArray) = asking(sent, request) { it.readAllBytes() }

    private fun askingForClearText(sent: CompletableFuture<ByteArray>, tls: Boolean = false, read: (DataInputStream) -> ByteArray) =
        asking(sent, CLEAR_TEXT_REQUEST, tls, read)

    private val unvouchedContext by lazy {
        val certificate = HeldCertificate.Builder().commonName("127.0.0.1").addSubjectAlternativeName("127.0.0.1").build()
        HandshakeCertificates.Builder().heldCertificate(certificate).build().sslContext()
    }

    @Test
    fun `a server whose certificate was not checked does not get the password in clear text`() {
        val sent = CompletableFuture<ByteArray>()
        // What the client says next, or nothing when it hangs up.
        askingForClearText(sent) { it.readAllBytes() }.use { server ->
            val failure = assertFailsWith<ConnectorException> {
                connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1"))
            }

            assertEquals(ConnectionProblem.PASSWORD_WITHHELD, failure.problem)
            assertNull(failure.detail)
            assertFalse(PostgresTestSupport.password in sent.get(10, TimeUnit.SECONDS).decodeToString())
        }
    }

    /** The canary: the same server gets the password when an administrator allowed it, so that the test above can see a leak. */
    @Test
    fun `the same server gets the password in clear text when an administrator allowed it`() {
        val sent = CompletableFuture<ByteArray>()
        // A password message: its type, its length, the password and a zero.
        askingForClearText(sent) { it.readByte(); it.readNBytes(it.readInt() - Int.SIZE_BYTES) }.use { server ->
            runCatching { connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1", permitted = true)) }

            assertTrue(PostgresTestSupport.password in sent.get(10, TimeUnit.SECONDS).decodeToString())
        }
    }

    @Test
    fun `inside TLS that nobody vouches for the password in clear text is withheld too, and goes only when allowed`() {
        for (permitted in listOf(false, true)) {
            val sent = CompletableFuture<ByteArray>()
            // A password message: its type, its length, the password and a zero; or nothing, when the client hangs up.
            askingForClearText(sent, tls = true) { reply ->
                if (permitted) {
                    reply.readByte()
                    reply.readNBytes(reply.readInt() - Int.SIZE_BYTES)
                } else {
                    reply.readAllBytes()
                }
            }.use { server ->
                    val target =
                        source.target(portNumber = server.localPort, hostName = "127.0.0.1", tls = TlsMode.REQUIRED, permitted = permitted)
                    val failure = runCatching { connector.test(target) }.exceptionOrNull() as? ConnectorException

                    val received = sent.get(10, TimeUnit.SECONDS).decodeToString()
                    assertEquals(permitted, PostgresTestSupport.password in received, "permitted $permitted")
                    if (!permitted) assertEquals(ConnectionProblem.PASSWORD_WITHHELD, failure?.problem)
                }
        }
    }

    /** GSS and SSPI would sign in with what this machine happens to hold, so they are not among the ways. */
    @Test
    fun `a server that asks for GSS is not answered, and what is said is not from the server`() {
        for (permitted in listOf(false, true)) {
            val sent = CompletableFuture<ByteArray>()
            askingFor(sent, GSS_REQUEST).use { server ->
                val failure = assertFailsWith<ConnectorException> {
                    connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1", permitted = permitted))
                }
                assertEquals(0, sent.get(10, TimeUnit.SECONDS).size, "something was said to a server that asked for GSS")
                val expected = if (permitted) ConnectionProblem.AUTHENTICATION_FAILED else ConnectionProblem.PASSWORD_WITHHELD
                assertEquals(expected, failure.problem)
            }
        }
    }

    /** MD5 and SCRAM prove the password, so a server that asks for either is answered, whether or not the certificate was checked. */
    @Test
    fun `a server that asks for an MD5 proof is answered with the proof and not the password`() {
        val sent = CompletableFuture<ByteArray>()
        // AuthenticationMD5Password with a salt; the answer is a password message: the type, the length, "md5", 32 hex digits, a zero.
        asking(sent, byteArrayOf('R'.code.toByte(), 0, 0, 0, 12, 0, 0, 0, 5, 1, 2, 3, 4)) {
            it.readByte()
            it.readNBytes(it.readInt() - Int.SIZE_BYTES)
        }.use { server ->
            runCatching { connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1")) }

            val answer = sent.get(10, TimeUnit.SECONDS).decodeToString()
            assertTrue(Regex("md5[0-9a-f]{32}\\u0000").matches(answer), "the answer is not a proof")
            assertFalse(PostgresTestSupport.password in answer)
        }
    }

    /**
     * A server that signs in by SCRAM and says [first] after the client's first message and [final] after its proof (nothing, when null).
     * [first] is given the client's nonce so that it can be a message the client accepts.
     */
    private fun scramServer(first: (String) -> String, final: String?): ServerSocket {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            runCatching {
                server.accept().use { client ->
                    val input = DataInputStream(client.getInputStream())
                    val output = DataOutputStream(client.getOutputStream())
                    fun say(code: Int, text: ByteArray) {
                        output.writeByte('R'.code)
                        output.writeInt(Int.SIZE_BYTES * 2 + text.size)
                        output.writeInt(code)
                        output.write(text)
                        output.flush()
                    }
                    fun heard(): String {
                        input.readByte()
                        return input.readNBytes(input.readInt() - Int.SIZE_BYTES).decodeToString()
                    }
                    input.readNBytes(input.readInt() - Int.SIZE_BYTES)
                    say(SASL, "SCRAM-SHA-256\u0000\u0000".toByteArray())
                    val nonce = heard().substringAfter("r=")
                    say(SASL_CONTINUE, first(nonce).toByteArray())
                    if (final != null) {
                        heard()
                        say(SASL_FINAL, final.toByteArray())
                    }
                    input.readAllBytes()
                }
            }
        }
        return server
    }

    /**
     * Whatever the server writes in a SCRAM message is the server's, however much it looks like a sentence of the driver's: only the
     * driver's own refusal is a withholding. And a server that cannot prove that it knows the password is said to be one that cannot.
     */
    @Test
    fun `a server that writes the words of the refusal inside SCRAM does not make a withholding of it`() {
        val valid = { nonce: String -> "r=${nonce}server,s=${Base64.getEncoder().encodeToString(ByteArray(16))},i=4096" }
        val forgeries = mapOf(
            "in the first message" to Pair({ _: String -> "requireAuth" }, null),
            "as an error in the final message" to Pair(valid, "e=requireAuth"),
            "bare in the final message" to Pair(valid, "requireAuth"),
        )
        for (permitted in listOf(false, true)) {
            for ((way, forgery) in forgeries) scramServer(forgery.first, forgery.second).use { server ->
                val failure = assertFailsWith<ConnectorException> {
                    connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1", permitted = permitted))
                }
                assertEquals(ConnectionProblem.TLS_FAILED, failure.problem, "$way, permitted $permitted")
                assertContains(failure.detail.orEmpty(), "did not go on with signing in", message = "$way, permitted $permitted")
            }
            val signature = "v=" + Base64.getEncoder().encodeToString(ByteArray(32))
            scramServer(valid, signature).use { server ->
                val failure = assertFailsWith<ConnectorException> {
                    connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1", permitted = permitted))
                }
                assertEquals(ConnectionProblem.TLS_FAILED, failure.problem, "permitted $permitted")
                assertContains(failure.detail.orEmpty(), "could not prove that it knows the password")
                assertFalse("offers no TLS" in failure.detail.orEmpty())
            }
        }
    }

    /** The driver's words are told from a server's: an error of the server that quotes them is the server's, not a refusal of ours. */
    @Test
    fun `a server that writes the words of the refusal does not make a withholding of it`() {
        val words = "Authentication method is not allowed by requireAuth"
        for (permitted in listOf(false, true)) ServerSocket(0).use { server ->
            thread(isDaemon = true) {
                runCatching {
                    server.accept().use { client ->
                        val input = DataInputStream(client.getInputStream())
                        input.readNBytes(input.readInt() - Int.SIZE_BYTES)
                        val fields = "SFATAL\u0000VFATAL\u0000C08004\u0000M$words\u0000\u0000".toByteArray()
                        DataOutputStream(client.getOutputStream()).run {
                            writeByte('E'.code)
                            writeInt(fields.size + Int.SIZE_BYTES)
                            write(fields)
                            flush()
                        }
                    }
                }
            }
            val failure = assertFailsWith<ConnectorException> {
                connector.test(source.target(portNumber = server.localPort, hostName = "127.0.0.1", permitted = permitted))
            }
            assertEquals(ConnectionProblem.TLS_FAILED, failure.problem, "permitted $permitted")
            assertFalse("offers no TLS" in failure.detail.orEmpty(), "a server's own error is no refusal of TLS")
        }
    }

    /** How often a server that refuses everybody with the state [code] is asked. */
    private fun attemptsAgainst(code: String): Int = ServerSocket(0).use { server ->
        val attempts = AtomicInteger()
        thread(isDaemon = true) {
            runCatching {
                while (true) server.accept().use { client ->
                    attempts.incrementAndGet()
                    val input = DataInputStream(client.getInputStream())
                    input.readNBytes(input.readInt() - Int.SIZE_BYTES)
                    val fields = "SFATAL\u0000VFATAL\u0000C$code\u0000Mno\u0000\u0000".toByteArray()
                    DataOutputStream(client.getOutputStream()).run {
                        writeByte('E'.code)
                        writeInt(fields.size + Int.SIZE_BYTES)
                        write(fields)
                        flush()
                    }
                }
            }
        }
        assertFailsWith<ConnectorException> { connector.read(source.target(portNumber = server.localPort, hostName = "127.0.0.1")) }
        attempts.get()
    }

    @Test
    fun `only an internal error is tried again, and not for ever`() {
        assertEquals(3, attemptsAgainst("XX000"))
        assertEquals(1, attemptsAgainst("28P01"), "a wrong password stays wrong")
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
                        // 8 KiB of it: more than the guard of what a server sends allows is refused at once.
                        client.getOutputStream().write(byteArrayOf('S'.code.toByte(), 0, 0, 0x20, 0))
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

/** AuthenticationCleartextPassword and AuthenticationGSS: the type 'R', the length, the number of the way. */
private const val SASL = 10
private const val SASL_CONTINUE = 11
private const val SASL_FINAL = 12
private val CLEAR_TEXT_REQUEST = byteArrayOf('R'.code.toByte(), 0, 0, 0, 8, 0, 0, 0, 3)
private val GSS_REQUEST = byteArrayOf('R'.code.toByte(), 0, 0, 0, 8, 0, 0, 0, 7)
